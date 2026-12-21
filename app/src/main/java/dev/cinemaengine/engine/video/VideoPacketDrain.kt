package dev.cinemaengine.engine.video

import dev.cinemaengine.engine.demux.EngineSession
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.nativebridge.NativeBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer

/**
 * Phase 2 step 2 stand-in for the video decoder: takes the selected video stream's packets from
 * the shared packet reader in time with the audio clock and counts them, without decoding.
 * It proves audio and video are demuxed together at the file's full bitrate; step 3 replaces it
 * with MediaCodec. Nothing is shown on screen.
 */
class VideoPacketDrain(
    private val session: EngineSession,
    /** Audio clock in µs, or -1 while audio isn't playing. */
    private val clockUs: () -> Long,
) {
    data class Stats(
        val running: Boolean = false,
        val packets: Long = 0,
        val keyframes: Long = 0,
        val bytes: Long = 0,
        val lastDtsUs: Long = -1,
        /** Audio clock minus the last packet's decode time when it was taken; positive = video behind. */
        val lagMs: Long = 0,
        /** Worst lag after the first 3 s of each (re)start; at (re)start video begins at the keyframe before the audio. */
        val maxLagMs: Long = 0,
        val waitingForDataMs: Long = 0,
        val longestDataWaitMs: Long = 0,
        val error: String? = null,
        val startedAtMs: Long = 0,
    ) {
        fun mbps(nowMs: Long): Double {
            val s = (nowMs - startedAtMs) / 1000.0
            return if (s > 0.5) bytes * 8 / s / 1_000_000 else 0.0
        }
    }

    private val _stats = MutableStateFlow(Stats())
    val stats: StateFlow<Stats> = _stats

    @Volatile private var running = false
    private var thread: Thread? = null

    // Large enough for any single UHD Blu-ray access unit (an I-frame is a few MB at most).
    private val buffer: ByteBuffer = ByteBuffer.allocateDirect(16 * 1024 * 1024)

    fun start() {
        if (running) return
        running = true
        _stats.value = Stats(running = true, startedAtMs = System.currentTimeMillis())
        thread = Thread({ loop() }, "CinemaEngine-video-drain").also { it.start() }
    }

    fun stop() {
        running = false
        thread?.join(2000)
        thread = null
        _stats.value = _stats.value.copy(running = false)
    }

    private fun loop() {
        val info = LongArray(3)
        var packets = 0L; var keys = 0L; var bytes = 0L; var maxLag = 0L
        var waitStart = 0L; var longestWait = 0L
        // Hand packets over this far ahead of the audio clock, as a decoder would want them.
        val leadUs = 500_000L
        var pending = false
        var clockStartedMs = 0L
        while (running) {
            if (!pending) {
                buffer.clear()
                val n = NativeBridge.readVideoPacket(session.handle, buffer, 250)
                when {
                    n == NativeBridge.READ_WOULD_BLOCK -> {
                        val now = System.currentTimeMillis()
                        if (waitStart == 0L) waitStart = now
                        val waited = now - waitStart
                        longestWait = maxOf(longestWait, waited)
                        _stats.value = _stats.value.copy(waitingForDataMs = waited, longestDataWaitMs = longestWait)
                        continue
                    }
                    n == NativeBridge.READ_EOF -> {
                        DiagnosticsLog.i("video", "Video packets: end of stream", mapOf("packets" to packets))
                        break
                    }
                    n < 0 -> {
                        val err = if (n == NativeBridge.READ_ABORTED) "aborted" else NativeBridge.lastError(session.handle)
                        if (n != NativeBridge.READ_ABORTED) DiagnosticsLog.e("video", "Video packet read failed: $err")
                        _stats.value = _stats.value.copy(error = err)
                        break
                    }
                }
                waitStart = 0L
                NativeBridge.lastVideoPacket(session.handle, info)
                packets++; bytes += n
                if (info[2] == 1L) keys++
                pending = true
            }
            val dts = if (info[1] >= 0) info[1] else info[0]
            val clock = clockUs()
            if (clock < 0) clockStartedMs = 0L
            else if (clockStartedMs == 0L) clockStartedMs = System.currentTimeMillis()
            if (clock < 0 || (dts >= 0 && dts > clock + leadUs)) {
                // Not due yet (or audio paused/not started): wait, re-checking often enough to stop promptly.
                Thread.sleep(10)
                continue
            }
            pending = false
            val lagMs = if (dts >= 0) (clock - dts) / 1000 else 0
            if (System.currentTimeMillis() - clockStartedMs > 3000) maxLag = maxOf(maxLag, lagMs)
            _stats.value = _stats.value.copy(
                packets = packets, keyframes = keys, bytes = bytes, lastDtsUs = dts,
                lagMs = lagMs, maxLagMs = maxLag, waitingForDataMs = 0, longestDataWaitMs = longestWait,
            )
        }
        running = false
        _stats.value = _stats.value.copy(running = false)
    }
}
