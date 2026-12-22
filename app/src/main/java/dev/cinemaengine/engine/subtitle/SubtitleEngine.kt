package dev.cinemaengine.engine.subtitle

import android.graphics.Bitmap
import dev.cinemaengine.engine.demux.EngineSession
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.nativebridge.NativeBridge
import org.json.JSONObject

/**
 * The subtitles of one film: an embedded track read and decoded by the native engine on a thread
 * of its own (cues arrive ahead of time, as far as the read-ahead goes), or a whole external file
 * handed over parsed. The screen asks [at] for what to show at the presentation clock.
 *
 * The thread never waits more than [READ_WAIT_MS] at a time, so [release] returns within about
 * that long; it must be called before the session closes.
 */
class SubtitleEngine(private val session: EngineSession) {
    companion object {
        const val READ_WAIT_MS = 200
        const val STOP_WAIT_MS = 2_000L
        private const val MAX_PICTURE_PIXELS = 4096 * 2160
    }

    private val timeline = SubtitleTimeline()
    @Volatile private var thread: Thread? = null
    @Volatile private var running = false
    /** Changes with every selection, so a cue decoded for the previous track is dropped. */
    @Volatile private var serial = 0L
    @Volatile private var embeddedIndex = -1

    @Volatile var cuesRead = 0L
        private set

    fun at(us: Long): List<SubtitleCue> = timeline.at(us)

    /** Subtitles off. */
    @Synchronized fun off() {
        stopThread()
        serial++
        timeline.clear()
        if (embeddedIndex >= 0) NativeBridge.selectSubtitle(session.handle, -1)
        embeddedIndex = -1
    }

    /** Shows an embedded track (FFmpeg stream index). Returns an error, or null when it started. */
    @Synchronized fun selectEmbedded(streamIndex: Int): String? {
        off()
        val r = JSONObject(NativeBridge.selectSubtitle(session.handle, streamIndex))
        if (!r.optBoolean("ok")) {
            val e = r.optString("error")
            DiagnosticsLog.e("subtitles", "Could not show subtitle stream #$streamIndex: $e")
            return e
        }
        embeddedIndex = streamIndex
        DiagnosticsLog.i("subtitles", "Showing subtitle stream #$streamIndex", mapOf("codec" to r.optString("codec"), "pictures" to r.optBoolean("bitmap")))
        startThread(serial)
        return null
    }

    /** Shows cues parsed from an external file (already on the stream clock). */
    @Synchronized fun selectExternal(cues: List<SubtitleCue>, label: String) {
        off()
        timeline.setAll(cues)
        DiagnosticsLog.i("subtitles", "Showing an external subtitle file", mapOf("track" to label, "cues" to cues.size))
    }

    @Synchronized fun release() {
        off()
    }

    private fun startThread(forSerial: Long) {
        running = true
        thread = Thread({ readLoop(forSerial) }, "CinemaEngine-subtitles").also { it.start() }
    }

    private fun stopThread() {
        running = false
        val t = thread ?: return
        thread = null
        t.join(STOP_WAIT_MS)
        if (t.isAlive) DiagnosticsLog.w("subtitles", "The subtitle reader did not stop within ${STOP_WAIT_MS} ms")
    }

    private fun readLoop(forSerial: Long) {
        var generation = Long.MIN_VALUE
        var failures = 0
        var first = true
        var why = "stopped"
        while (running && serial == forSerial) {
            val r = NativeBridge.readSubtitle(session.handle, READ_WAIT_MS)
            when {
                r == 1 -> {
                    failures = 0
                    if (serial != forSerial) break
                    val cue = runCatching { cueFromNative() }.onFailure {
                        DiagnosticsLog.w("subtitles", "A subtitle could not be read: ${it.javaClass.simpleName}: ${it.message}")
                    }.getOrNull() ?: continue
                    // A seek or reposition: what was read before it no longer applies.
                    if (cue.first != generation) {
                        generation = cue.first
                        timeline.clear()
                    }
                    timeline.add(cue.second)
                    cuesRead++
                    if (first) {
                        first = false
                        DiagnosticsLog.i("subtitles", "First subtitle", mapOf("startUs" to cue.second.startUs, "endUs" to cue.second.endUs, "pictures" to cue.second.pictures.size))
                    }
                }
                r == 0 || r == NativeBridge.READ_WOULD_BLOCK -> Unit
                r == NativeBridge.READ_EOF -> Thread.sleep(READ_WAIT_MS.toLong())  // a seek back may bring more
                r == NativeBridge.READ_ABORTED -> { why = "source aborted"; break }
                else -> {
                    // Off, or the track went away: try a few times, then stop quietly.
                    if (++failures > 5) { why = "read failed ($r): ${NativeBridge.lastError(session.handle)}"; break }
                    Thread.sleep(READ_WAIT_MS.toLong())
                }
            }
        }
        DiagnosticsLog.i("subtitles", "Subtitle reader ended: $why", mapOf("cues" to cuesRead))
    }

    private fun cueFromNative(): Pair<Long, SubtitleCue>? {
        val o = JSONObject(NativeBridge.lastSubtitle(session.handle))
        val start = o.optLong("startUs", -1)
        if (start < 0) return null
        val rects = o.optJSONArray("rects")
        val text = ArrayList<String>()
        val pictures = ArrayList<SubtitlePicture>()
        if (rects != null) for (i in 0 until rects.length()) {
            val r = rects.getJSONObject(i)
            if (r.has("text")) {
                r.optString("text").takeIf { it.isNotBlank() }?.let { text += it }
                continue
            }
            val w = r.optInt("w")
            val h = r.optInt("h")
            if (w <= 0 || h <= 0 || w.toLong() * h > MAX_PICTURE_PIXELS) continue
            val px = IntArray(w * h)
            if (!NativeBridge.lastSubtitleBitmap(session.handle, i, px)) continue
            pictures += SubtitlePicture(r.optInt("x"), r.optInt("y"), w, h, Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888))
        }
        return o.optLong("generation") to SubtitleCue(start, o.optLong("endUs", -1), text, pictures, o.optInt("canvasW"), o.optInt("canvasH"))
    }
}
