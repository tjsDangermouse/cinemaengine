package dev.cinemaengine.validation

import android.content.Context
import android.os.Build
import dev.cinemaengine.engine.audio.AudioCodecKey
import dev.cinemaengine.engine.audio.ConcreteMode
import dev.cinemaengine.engine.audio.OutputOptions
import dev.cinemaengine.engine.audio.ReceiverFormat
import dev.cinemaengine.engine.audio.Verdict
import dev.cinemaengine.engine.diagnostics.StoragePaths
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * One hardware test. Two clearly separate halves:
 *  - "app*" fields: what the app observed automatically;
 *  - [receiverFormat]: what the user read on the Denon's input signal display.
 * Only the receiver half decides the [verdict].
 */
data class ValidationRecord(
    val id: String,
    val timeMs: Long,
    val codecKey: AudioCodecKey,
    val sourceName: String,
    val streamDescription: String,
    val mode: ConcreteMode,
    val options: OutputOptions,
    val encodingName: String,
    val sampleRate: Int,
    val channelMaskName: String,
    val appDirectSupported: Boolean?,
    val appTrackInit: String,
    val appBytesWritten: Long,
    val appUnderruns: Int,
    val appError: String?,
    val appRoutedDevice: String,
    val receiverFormat: ReceiverFormat,
    val surroundSetting: String,
    val deviceModel: String,
    val deviceBuild: String,
    val notes: String,
    /** Provider, delivery-check status and original-file evidence for the stream that was tested. */
    val sourceDelivery: String = "",
) {
    val verdict: Verdict get() = Verdict.of(codecKey, receiverFormat)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("timeMs", timeMs)
        .put("codecKey", codecKey.name)
        .put("sourceName", sourceName)
        .put("streamDescription", streamDescription)
        .put("mode", mode.name)
        .put("options", options.toJson())
        .put("encoding", encodingName)
        .put("sampleRate", sampleRate)
        .put("channelMask", channelMaskName)
        .put("app", JSONObject()
            .put("directSupported", appDirectSupported ?: JSONObject.NULL)
            .put("trackInit", appTrackInit)
            .put("bytesWritten", appBytesWritten)
            .put("underruns", appUnderruns)
            .put("error", appError ?: JSONObject.NULL)
            .put("routedDevice", appRoutedDevice))
        .put("receiverFormat", receiverFormat.name)
        .put("verdict", verdict.name)
        .put("surroundSetting", surroundSetting)
        .put("deviceModel", deviceModel)
        .put("deviceBuild", deviceBuild)
        .put("notes", notes)
        .put("sourceDelivery", sourceDelivery)

    companion object {
        fun fromJson(o: JSONObject): ValidationRecord? = runCatching {
            val app = o.optJSONObject("app") ?: JSONObject()
            ValidationRecord(
                id = o.getString("id"),
                timeMs = o.getLong("timeMs"),
                codecKey = AudioCodecKey.valueOf(o.getString("codecKey")),
                sourceName = o.optString("sourceName"),
                streamDescription = o.optString("streamDescription"),
                mode = ConcreteMode.valueOf(o.getString("mode")),
                options = OutputOptions.fromJson(o.optJSONObject("options")),
                encodingName = o.optString("encoding"),
                sampleRate = o.optInt("sampleRate"),
                channelMaskName = o.optString("channelMask"),
                appDirectSupported = if (app.isNull("directSupported")) null else app.optBoolean("directSupported"),
                appTrackInit = app.optString("trackInit"),
                appBytesWritten = app.optLong("bytesWritten"),
                appUnderruns = app.optInt("underruns"),
                appError = if (app.isNull("error")) null else app.optString("error"),
                appRoutedDevice = app.optString("routedDevice"),
                receiverFormat = ReceiverFormat.valueOf(o.getString("receiverFormat")),
                surroundSetting = o.optString("surroundSetting"),
                deviceModel = o.optString("deviceModel"),
                deviceBuild = o.optString("deviceBuild"),
                notes = o.optString("notes"),
                sourceDelivery = o.optString("sourceDelivery"),
            )
        }.getOrNull()

        fun newId(): String = UUID.randomUUID().toString()
        fun deviceModel(): String = "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})"
        fun deviceBuild(): String = "${Build.DISPLAY} / SDK ${Build.VERSION.SDK_INT}"
    }
}

/** Persists validation results in app-private storage (validations.json). */
class ValidationStore(private val context: Context) {
    private val file = File(context.filesDir, "validations.json")
    private val _records = MutableStateFlow(load())
    val records: StateFlow<List<ValidationRecord>> = _records

    private fun load(): List<ValidationRecord> = runCatching {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        (0 until arr.length()).mapNotNull { ValidationRecord.fromJson(arr.getJSONObject(it)) }
    }.getOrDefault(emptyList()).sortedByDescending { it.timeMs }

    @Synchronized
    private fun persist(list: List<ValidationRecord>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(arr.toString(2))
        tmp.renameTo(file)
        _records.value = list.sortedByDescending { it.timeMs }
    }

    fun add(record: ValidationRecord) = persist(listOf(record) + _records.value)

    fun delete(id: String) = persist(_records.value.filterNot { it.id == id })

    /**
     * The newest saved Denon reading for this codec sent as full IEC 61937 (what Mode D uses), or
     * null if there is none. Shown as a label only: Mode D plays Dolby/DTS as IEC 61937 either way.
     * A DTS-core-only run doesn't count as a reading of the full stream.
     */
    fun modeBReading(key: AudioCodecKey): ValidationRecord? =
        _records.value
            .filter { it.codecKey == key && it.mode == ConcreteMode.IEC61937 && !it.options.dtsCoreOnly }
            .maxByOrNull { it.timeMs }

    /** Writes a self-contained JSON export next to the logs and returns its path. */
    fun export(): File {
        val dir = StoragePaths.dir(context, "exports")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val out = File(dir, "validations-$stamp.json")
        val arr = JSONArray()
        _records.value.forEach { arr.put(it.toJson()) }
        val summary = JSONObject()
        AudioCodecKey.entries.forEach { key ->
            if (!key.bitstream) return@forEach
            val r = modeBReading(key)
            summary.put(key.name, if (r == null) JSONObject.NULL else JSONObject()
                .put("verdict", r.verdict.name).put("receiverFormat", r.receiverFormat.name).put("timeMs", r.timeMs).put("id", r.id))
        }
        out.writeText(JSONObject().put("records", arr).put("modeBReadings", summary).toString(2))
        return out
    }
}
