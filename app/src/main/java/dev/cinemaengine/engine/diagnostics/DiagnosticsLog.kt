package dev.cinemaengine.engine.diagnostics

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Structured diagnostics. Every event is:
 *  - kept in an in-memory ring for the on-screen log,
 *  - appended as one JSON line to the current session log file,
 *  - mirrored to logcat under the tag "CinemaEngine".
 * Text is passed through [Redact] before it is stored anywhere.
 *
 * Log files are written to [StoragePaths] (normally /sdcard/Download/CinemaEngine/logs/) so they
 * can be pulled with adb.
 */
object DiagnosticsLog {
    enum class Level { DEBUG, INFO, WARN, ERROR }

    data class Event(val timeMs: Long, val level: Level, val module: String, val message: String, val fields: Map<String, Any?>)

    private const val MAX_EVENTS = 600
    private val ring = ArrayDeque<Event>()
    private val _recent = MutableStateFlow<List<Event>>(emptyList())
    val recent: StateFlow<List<Event>> = _recent

    private var logDir: File? = null
    private var sessionFile: File? = null
    private val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun init(context: Context) {
        val dir = StoragePaths.dir(context, "logs")
        logDir = dir
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        sessionFile = File(dir, "session-$stamp.jsonl")
    }

    val logDirectory: File? get() = logDir
    val currentFile: File? get() = sessionFile

    fun d(module: String, message: String, fields: Map<String, Any?> = emptyMap()) = log(Level.DEBUG, module, message, fields)
    fun i(module: String, message: String, fields: Map<String, Any?> = emptyMap()) = log(Level.INFO, module, message, fields)
    fun w(module: String, message: String, fields: Map<String, Any?> = emptyMap()) = log(Level.WARN, module, message, fields)
    fun e(module: String, message: String, fields: Map<String, Any?> = emptyMap()) = log(Level.ERROR, module, message, fields)

    @Synchronized
    fun log(level: Level, module: String, message: String, fields: Map<String, Any?> = emptyMap()) {
        val safeMessage = Redact.text(message) ?: ""
        val safeFields = fields.mapValues { (_, v) -> if (v is String) Redact.text(v) else v }
        val event = Event(System.currentTimeMillis(), level, module, safeMessage, safeFields)
        if (ring.size >= MAX_EVENTS) ring.removeFirst()
        ring.addLast(event)
        _recent.value = ring.toList()

        val priority = when (level) {
            Level.DEBUG -> Log.DEBUG
            Level.INFO -> Log.INFO
            Level.WARN -> Log.WARN
            Level.ERROR -> Log.ERROR
        }
        Log.println(priority, "CinemaEngine", "[$module] $safeMessage ${if (safeFields.isEmpty()) "" else safeFields}")

        sessionFile?.let { f ->
            runCatching {
                val json = JSONObject()
                json.put("t", isoFormat.format(Date(event.timeMs)))
                json.put("level", level.name)
                json.put("module", module)
                json.put("msg", safeMessage)
                if (safeFields.isNotEmpty()) json.put("fields", JSONObject(safeFields.mapValues { it.value ?: JSONObject.NULL }))
                f.appendText(json.toString() + "\n")
            }
        }
    }

    /** Pulls buffered native/FFmpeg log lines into the structured log. */
    fun ingestNative(lines: Array<String>) {
        for (line in lines) {
            val level = when (line.firstOrNull()) {
                'E' -> Level.ERROR
                'W' -> Level.WARN
                'I' -> Level.INFO
                else -> Level.DEBUG
            }
            log(level, "native", line.drop(2))
        }
    }
}
