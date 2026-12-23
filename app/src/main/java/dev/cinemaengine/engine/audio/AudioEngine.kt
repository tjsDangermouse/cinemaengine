package dev.cinemaengine.engine.audio

import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.Process
import dev.cinemaengine.engine.clock.AudioTrackClock
import dev.cinemaengine.engine.demux.EngineSession
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.diagnostics.FailureCategory
import dev.cinemaengine.engine.diagnostics.PlaybackFailure
import dev.cinemaengine.engine.nativebridge.NativeBridge
import dev.cinemaengine.engine.player.RebufferPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/**
 * Feeds one audio stream of an [EngineSession] to an AudioTrack using an [OutputPlan].
 *
 * The native side produces complete units (an access unit, a TrueHD group, an IEC 61937 burst,
 * or a block of PCM); this class writes each unit whole with WRITE_BLOCKING and records
 * exactly what Android accepted. It never claims HDMI output; only the receiver can confirm that.
 */
class AudioEngine(private val session: EngineSession) {
    companion object {
        /** Longest a rebuffer may take before playback fails with BUFFER_STARVATION. */
        const val STARVATION_LIMIT_MS = 30_000L
        /** After a (re)start: log how the audio clock got its first value, or that it had none, by then. */
        private const val CLOCK_START_LOG_MS = 3_000L
        /** Mode B, [cleanBitstreamEdges]: bitstream silence before the film's sound at each (re)start. */
        const val BITSTREAM_LEAD_IN_MS = 200
        /** Mode B, [cleanBitstreamEdges]: bitstream silence after the film's sound when the film stops. */
        const val BITSTREAM_END_MS = 200
        /** Longest [endBitstreamCleanly] waits for the queued sound and the silence to be played. */
        private const val BITSTREAM_END_TIMEOUT_MS = 1_500L
    }

    /**
     * Mode B (IEC 61937) only. Stopping used to pause the output in the middle of the sound and
     * Fire OS then switched HDMI back to its own output: the receiver's sound jumped from the
     * film's level to nothing, a click as loud as the film was. With this on, a film's stop first
     * lets the queued sound finish and ends it with [BITSTREAM_END_MS] of pause bursts (bitstream
     * silence; [endBitstreamCleanly]), and each (re)start begins with [BITSTREAM_LEAD_IN_MS] of
     * them, so what Fire OS drops at the start of an output (~90 ms) is silence, not sound. Set by
     * the app from the user's setting.
     */
    @Volatile var cleanBitstreamEdges: Boolean = true

    /** Bytes of the last film burst written (Mode B): the length of the pause bursts. */
    @Volatile private var lastBurstBytes = 0
    /** Set by [endBitstreamCleanly]; the playback thread ends the sound and counts it down. */
    @Volatile private var endRequest: java.util.concurrent.CountDownLatch? = null

    /** BUFFERING: the read-ahead ran dry; output is paused (clock stopped) until it has refilled. */
    enum class State { IDLE, STARTING, PLAYING, BUFFERING, PAUSED, STOPPED, ENDED, FAILED }

    data class Status(
        val state: State = State.IDLE,
        val plan: OutputPlan? = null,
        val nativeDescription: String = "",
        val directSupported: Boolean? = null,
        val trackInit: String = "not created",
        val bufferSizeBytes: Int = 0,
        val bytesWritten: Long = 0,
        val unitsWritten: Long = 0,
        val writeErrors: Long = 0,
        val zeroWrites: Long = 0,
        val underruns: Int = 0,
        val positionUs: Long = -1,
        val lastWrittenPtsUs: Long = -1,
        val clockSource: String = "",
        val headPosition: Long = 0,
        val routedDevice: String = "",
        val routingChanges: Int = 0,
        val failure: PlaybackFailure? = null,
        /** How long the audio thread has currently been waiting for packets (0 = has data). */
        val starvedMs: Long = 0,
        val longestStarvationMs: Long = 0,
        val nativeStats: JSONObject? = null,
        val playingSinceMs: Long = 0,
        /** Completed rebuffers since start, and what the current one is waiting for. */
        val rebuffers: Int = 0,
        val bufferingSinceMs: Long = 0,
        val bufferingDetail: String = "",
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    private var track: AudioTrack? = null
    private var clock: AudioTrackClock? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private val bytesWritten = AtomicLong()
    private val unitsWritten = AtomicLong()
    private val writeErrors = AtomicLong()
    private val zeroWrites = AtomicLong()
    @Volatile private var starvedSinceMs = 0L
    @Volatile private var longestStarvationMs = 0L
    private var routingChanges = 0
    @Volatile private var rebuffers = 0
    private var loggedResumeJumpUs = 0L
    @Volatile private var bufferingSinceMs = 0L
    @Volatile private var bufferingDetail = ""

    /**
     * Set by the player: true when the video decoder has been waiting for packets and the reader
     * holds none, so playback should rebuffer even though audio still has data.
     */
    @Volatile var videoStarved: () -> Boolean = { false }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val routingListener = AudioRouting.OnRoutingChangedListener { router ->
        routingChanges++
        val dev = AudioCapabilityProbe.describeDevice(router.routedDevice)
        DiagnosticsLog.w("audio", "Audio routing changed", mapOf("device" to dev, "changes" to routingChanges))
        update { it.copy(routedDevice = dev, routingChanges = routingChanges) }
    }

    // Native units are at most one TrueHD group / MAT burst / DTS-HD frame; 2 MB is ample.
    private val buffer: ByteBuffer = ByteBuffer.allocateDirect(2 * 1024 * 1024).order(ByteOrder.LITTLE_ENDIAN)

    // The UI poll, the playback thread and control calls all update the status: serialise them, or
    // a poll can write back a stale state over start()'s PLAYING (seen after an audio track
    // switch: state stuck at STOPPED, so the video held its first frame while audio played).
    private val statusLock = Any()
    private fun update(f: (Status) -> Status) {
        synchronized(statusLock) { _status.value = f(_status.value) }
    }

    private fun fail(category: FailureCategory, message: String) {
        val failure = PlaybackFailure(category, message)
        DiagnosticsLog.e("audio", failure.toString())
        update { it.copy(state = State.FAILED, failure = failure) }
    }

    /** Configures the native packetizer and creates the AudioTrack. Does not start playback. */
    fun prepare(plan: OutputPlan, streamIndex: Int): Boolean {
        release()
        bytesWritten.set(0); unitsWritten.set(0); writeErrors.set(0); zeroWrites.set(0); routingChanges = 0; rebuffers = 0
        starvedSinceMs = 0L; longestStarvationMs = 0L
        update { Status(state = State.STARTING, plan = plan) }
        DiagnosticsLog.i(
            "audio", "Preparing output",
            mapOf(
                "mode" to plan.mode.name, "requested" to plan.requested.name, "codecKey" to plan.codecKey.name,
                "encoding" to plan.encodingName, "sampleRate" to plan.sampleRate,
                "channelMask" to AudioEncodings.channelMaskName(plan.channelMask), "options" to plan.options.toJson().toString(),
            ),
        )
        plan.notes.forEach { DiagnosticsLog.w("audio", it) }

        val cfgJson = JSONObject(
            NativeBridge.configure(
                session.handle, streamIndex, plan.mode.nativeMode, plan.options.truehdChunk,
                plan.options.dtsCoreOnly, plan.dtshdRate, plan.channelCount, plan.options.pcmFloat,
            ),
        )
        if (!cfgJson.optBoolean("ok")) {
            fail(FailureCategory.UNSUPPORTED_MEDIA, "Native configure failed: ${cfgJson.optString("error")}")
            return false
        }
        val nativeDesc = cfgJson.optString("description")

        // PCM: the decoder decides the final layout.
        var p = plan
        if (plan.mode == ConcreteMode.PCM) {
            val ch = cfgJson.optInt("pcmChannels", plan.channelCount)
            val sr = cfgJson.optInt("pcmSampleRate", plan.sampleRate)
            p = plan.copy(channelCount = ch, sampleRate = sr, channelMask = AudioEncodings.channelMaskFor(ch), maxBytesPerSecond = sr * ch * (if (plan.options.pcmFloat) 4 else 2))
        }

        val direct = AudioCapabilityProbe.isDirectSupported(p.encoding, p.sampleRate, p.channelMask)
        val minBuf = runCatching { AudioTrack.getMinBufferSize(p.sampleRate, p.channelMask, p.encoding) }.getOrDefault(-1)

        // Buffer: ~0.5 s of the maximum stream rate for compressed, ~0.25 s for IEC/PCM, never below min.
        val seconds = if (p.mode == ConcreteMode.RAW) 0.5 else 0.25
        var bufferSize = maxOf(minBuf.coerceAtLeast(0) * 2, (p.maxBytesPerSecond * seconds).toInt())
        if (p.mode != ConcreteMode.RAW) {
            val frameBytes = p.channelCount * (if (p.encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2)
            bufferSize = (bufferSize + frameBytes - 1) / frameBytes * frameBytes
        }

        val attempts = listOf(bufferSize, maxOf(minBuf, 0) * 4, maxOf(minBuf, 0)).filter { it > 0 }.distinct()
        var created: AudioTrack? = null
        val errors = mutableListOf<String>()
        for (size in attempts) {
            try {
                val t = AudioTrack.Builder()
                    .setAudioAttributes(AudioCapabilityProbe.movieAttributes)
                    .setAudioFormat(AudioCapabilityProbe.format(p.encoding, p.sampleRate, p.channelMask))
                    .setBufferSizeInBytes(size)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                if (t.state != AudioTrack.STATE_INITIALIZED) {
                    errors += "buffer $size: state ${t.state}"
                    t.release()
                    continue
                }
                created = t
                bufferSize = size
                break
            } catch (e: Exception) {
                errors += "buffer $size: ${e.javaClass.simpleName}: ${e.message}"
            }
        }

        if (created == null) {
            val lastErr = errors.joinToString("; ")
            update {
                it.copy(
                    plan = p, nativeDescription = nativeDesc, directSupported = direct,
                    trackInit = "FAILED: $lastErr (minBufferSize=$minBuf)",
                )
            }
            // Fire OS refuses bitstream tracks while HDMI audio isn't negotiated (TV or receiver in
            // standby, input switched away, just after a display mode change): a routing limitation.
            // It also refuses them for a moment while it rebuilds the HDMI output (the app coming back
            // from the background, with a display mode switch), even though it still reports the
            // format as supported: also a routing limitation, which the Player retries.
            val routing = direct != null && p.mode != ConcreteMode.PCM
            fail(
                if (routing) FailureCategory.ROUTING else FailureCategory.AUDIO_INIT,
                (if (routing) "HDMI audio output refuses ${p.encodingName} right now (TV/receiver off or in standby, or HDMI re-negotiating" +
                    (if (direct == true) "; Fire OS reports the format as supported, so its HDMI output is probably being rebuilt" else "") + "). " else "") +
                    "AudioTrack rejected ${p.encodingName} @ ${p.sampleRate} Hz ${AudioEncodings.channelMaskName(p.channelMask)}: $lastErr. " +
                    "isDirectPlaybackSupported=$direct, getMinBufferSize=$minBuf",
            )
            return false
        }

        val t = created
        t.addOnRoutingChangedListener(routingListener, mainHandler)
        track = t
        clock = AudioTrackClock(t, p.sampleRate)
        val routed = AudioCapabilityProbe.describeDevice(t.routedDevice)
        DiagnosticsLog.i(
            "audio", "AudioTrack initialised",
            mapOf(
                "encoding" to p.encodingName, "sampleRate" to p.sampleRate, "channelMask" to AudioEncodings.channelMaskName(p.channelMask),
                "bufferBytes" to bufferSize, "minBufferSize" to minBuf, "directSupported" to direct,
                "routedDevice" to routed, "native" to nativeDesc,
                "actualBufferFrames" to t.bufferSizeInFrames,
            ),
        )
        update {
            it.copy(
                state = State.STOPPED, plan = p, nativeDescription = nativeDesc, directSupported = direct,
                trackInit = "OK (buffer $bufferSize B, ${t.bufferSizeInFrames} frames)", bufferSizeBytes = bufferSize,
                routedDevice = routed,
            )
        }
        return true
    }

    /**
     * Starts the playback thread. With [paused], audio is written into the track but it doesn't
     * play until [resume] (a seek made while paused stays paused).
     */
    fun start(paused: Boolean = false) {
        val t = track ?: return
        if (running) return
        running = true
        clock?.anchorPtsUs = -1
        clock?.resetPauses()
        clockStartLogged = false
        update { it.copy(state = if (paused) State.PAUSED else State.PLAYING, failure = null, playingSinceMs = System.currentTimeMillis()) }
        thread = Thread({ playbackLoop(t, paused) }, "CinemaEngine-audio").also { it.start() }
    }

    fun pause() {
        val t = track ?: return
        val st = _status.value.state
        if (st != State.PLAYING && st != State.BUFFERING) return
        // While buffering the track is already paused; the user's pause takes over from the rebuffer.
        if (st == State.PLAYING) clock?.markPausing()
        runCatching { t.pause() }
        update { it.copy(state = State.PAUSED) }
        DiagnosticsLog.i("audio", "Paused", mapOf("positionUs" to (clock?.positionUs() ?: -1)))
    }

    fun resume() {
        val t = track ?: return
        if (_status.value.state != State.PAUSED) return
        runCatching { t.play() }
        clock?.markPlayed()
        update { it.copy(state = State.PLAYING) }
        DiagnosticsLog.i("audio", "Resumed")
    }

    /** True while this engine has an AudioTrack and its playback thread. */
    val isActive: Boolean get() = running

    /** Stops output immediately and discards buffered audio. The session stays open. */
    fun stop() {
        val t = track ?: return
        running = false
        runCatching { t.pause() }
        runCatching { t.flush() }
        thread?.join(3000)
        if (thread?.isAlive == true) {
            // Blocked in a source read: abort the session so the thread can exit before anything is freed.
            DiagnosticsLog.w("audio", "Playback thread did not stop within 3 s; aborting the source")
            session.source.abort()
            NativeBridge.abort(session.handle)
            thread?.join(3000)
            fail(FailureCategory.NETWORK, "Source read was blocked and had to be aborted; reopen the source")
        }
        thread = null
        // The thread may have finished a blocking write after the flush above, leaving the tail of
        // a burst in the track: it would be the first thing played after the next start.
        runCatching { t.flush() }
        bufferingSinceMs = 0L
        bufferingDetail = ""
        val st = _status.value.state
        if (st == State.PLAYING || st == State.PAUSED || st == State.BUFFERING) {
            update { it.copy(state = State.STOPPED) }
        }
    }

    /**
     * Before a film stops (Mode B, [cleanBitstreamEdges], while playing): the playback thread stops
     * reading the film, lets what is queued play, adds [BITSTREAM_END_MS] of pause bursts and waits
     * until they have been played, so the receiver's decoder ends quietly before the output is
     * paused and Fire OS switches HDMI back. Blocks for up to [BITSTREAM_END_TIMEOUT_MS] (usually
     * 0.3-0.5 s). Call [stop] or [release] afterwards: no more film sound is read.
     */
    fun endBitstreamCleanly() {
        val plan = _status.value.plan ?: return
        if (!cleanBitstreamEdges || plan.mode != ConcreteMode.IEC61937) return
        if (_status.value.state != State.PLAYING || !running || thread?.isAlive != true) return
        val done = java.util.concurrent.CountDownLatch(1)
        endRequest = done
        val started = System.currentTimeMillis()
        if (!done.await(BITSTREAM_END_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            DiagnosticsLog.w("audio", "Ending the bitstream took over $BITSTREAM_END_TIMEOUT_MS ms; stopping anyway")
        } else {
            DiagnosticsLog.i("audio", "Bitstream ended with silence", mapOf("ms" to System.currentTimeMillis() - started))
        }
        endRequest = null
    }

    /** Playback thread: writes [ms] of pause bursts after what is queued; returns the track frames written. */
    private fun writePauseBursts(t: AudioTrack, plan: OutputPlan, ms: Int, bytesPerFrame: Long, atFrame: Long): Long {
        val burstBytes = lastBurstBytes
        val pause = Iec61937Pause.burst(burstBytes) ?: return 0
        val count = Iec61937Pause.count(ms, burstBytes, plan.sampleRate, bytesPerFrame)
        clock?.addPause(atFrame, count * (burstBytes / bytesPerFrame))
        var frames = 0L
        for (i in 0 until count) {
            var off = 0
            var zeroStreak = 0
            while (off < pause.size && running) {
                val w = t.write(pause, off, pause.size - off, AudioTrack.WRITE_BLOCKING)
                if (w < 0) return frames
                if (w == 0) {
                    if (++zeroStreak > 200) return frames  // 1 s with no room: give up, bounded
                    Thread.sleep(5)
                    continue
                }
                zeroStreak = 0
                off += w
                frames += w / bytesPerFrame
            }
            if (!running) return frames
        }
        return frames
    }

    /**
     * Playback thread, on [endRequest]: the silence after the film's sound, then waits until the
     * output has presented everything written ([totalFrames]), by AudioTrack timestamps (the
     * play-head position runs ahead of what is heard on Fire OS), bounded.
     */
    private fun endWithSilence(t: AudioTrack, plan: OutputPlan, bytesPerFrame: Long, totalFrames: Long, runStartedNs: Long) {
        val frames = totalFrames + writePauseBursts(t, plan, BITSTREAM_END_MS, bytesPerFrame, totalFrames)
        val deadline = System.nanoTime() + BITSTREAM_END_TIMEOUT_MS * 1_000_000L
        val ts = android.media.AudioTimestamp()
        // Without timestamps: the whole track buffer plus the HAL's own (~85 ms), after the last write.
        val fallbackNs = System.nanoTime() + (t.bufferSizeInFrames.toLong() * 1_000_000_000L / plan.sampleRate) + 120_000_000L
        while (running && System.nanoTime() < deadline) {
            val now = System.nanoTime()
            // A timestamp from before this run's flush can come back on Fire OS: only this run's count.
            val presented = if (runCatching { t.getTimestamp(ts) }.getOrDefault(false) && ts.nanoTime >= runStartedNs) {
                ts.framePosition + (now - ts.nanoTime).coerceAtLeast(0) * plan.sampleRate / 1_000_000_000L
            } else -1L
            if (presented >= frames || (presented < 0 && now >= fallbackNs)) break
            Thread.sleep(5)
        }
    }

    /** Dashboard seek (no video). [positionUs] is relative to the container's start. */
    fun seekTo(positionUs: Long): Boolean {
        val wasPlaying = running
        stop()
        val ok = NativeBridge.seek(session.handle, positionUs.coerceAtLeast(0), true)
        DiagnosticsLog.i("audio", "Seek", mapOf("targetUs" to positionUs, "ok" to ok))
        if (!ok) fail(FailureCategory.CONTAINER, "Seek failed: ${NativeBridge.lastError(session.handle)}")
        else if (wasPlaying) start()
        return ok
    }

    fun release() {
        stop()
        track?.let {
            runCatching { it.removeOnRoutingChangedListener(routingListener) }
            runCatching { it.release() }
        }
        track = null
        clock = null
    }

    /** Where the audio clock's value currently comes from (timestamp, pause point, head position). */
    fun clockSource(): String = clock?.source ?: ""

    /** Audio clock in µs while playing, else -1. Safe from any thread; drives video pacing. */
    fun clockUs(): Long =
        if (_status.value.state == State.PLAYING) clock?.positionUs() ?: -1 else -1

    /** Called periodically by the UI to refresh counters. */
    fun poll() {
        val t = track ?: return
        val c = clock
        val pos = c?.positionUs() ?: -1
        c?.lastResumeJumpUs?.let { j ->
            if (j != loggedResumeJumpUs) {
                loggedResumeJumpUs = j
                DiagnosticsLog.log(
                    if (kotlin.math.abs(j) > 40_000) DiagnosticsLog.Level.WARN else DiagnosticsLog.Level.INFO,
                    "audio", "Output position across the last pause/resume moved ${j / 1000} ms beyond real time",
                    mapOf("encoding" to (_status.value.plan?.encodingName ?: "")),
                )
            }
        }
        val stats = runCatching { JSONObject(NativeBridge.stats(session.handle)) }.getOrNull()
        update {
            it.copy(
                bytesWritten = bytesWritten.get(),
                unitsWritten = unitsWritten.get(),
                writeErrors = writeErrors.get(),
                zeroWrites = zeroWrites.get(),
                underruns = runCatching { t.underrunCount }.getOrDefault(-1),
                positionUs = pos,
                lastWrittenPtsUs = NativeBridge.lastChunkPtsUs(session.handle),
                clockSource = c?.source ?: "",
                headPosition = c?.lastHeadPosition ?: 0,
                nativeStats = stats,
                starvedMs = starvedSinceMs.let { s -> if (s == 0L) 0 else System.currentTimeMillis() - s },
                longestStarvationMs = longestStarvationMs,
                rebuffers = rebuffers,
                bufferingSinceMs = bufferingSinceMs,
                bufferingDetail = bufferingDetail,
            )
        }
    }

    private fun readerStats(): JSONObject? =
        runCatching { JSONObject(NativeBridge.stats(session.handle)).optJSONObject("reader") }.getOrNull()

    private fun failStarved(t: AudioTrack, waitedMs: Long) {
        running = false
        runCatching { t.pause(); t.flush() }
        val reader = readerStats()
        fail(
            FailureCategory.BUFFER_STARVATION,
            "No data for ${waitedMs / 1000} s: waiting for the network " +
                "(reader ${reader?.optString("state") ?: "?"}, longest read ${reader?.optLong("longestReadMs") ?: -1} ms, " +
                "${bufferingDetail.ifEmpty { "nothing read ahead" }})",
        )
    }

    /**
     * Buffer recovery: pauses the AudioTrack (the clock stops, so video holds its frame instead of
     * dropping), waits until the read-ahead has [RebufferPolicy.TARGET_SEC] of audio and video
     * again, and resumes. What's already in the AudioTrack is kept. Returns false if playback
     * ended (failed after [STARVATION_LIMIT_MS], or stopped); the user may pause meanwhile.
     */
    private fun rebuffer(t: AudioTrack, cause: String): Boolean {
        val started = System.currentTimeMillis()
        clock?.markPausing()
        runCatching { t.pause() }
        bufferingSinceMs = started
        update { it.copy(state = State.BUFFERING, bufferingSinceMs = started) }
        DiagnosticsLog.w("audio", "Rebuffering: $cause ran out of data", mapOf("positionUs" to (clock?.positionUs() ?: -1), "reader" to (readerStats()?.toString() ?: "")))
        while (running) {
            val r = readerStats()
            val audioSec = r?.optDouble("audioQueuedSec", 0.0) ?: 0.0
            val videoSec = r?.takeIf { it.optInt("videoStream", -1) >= 0 }?.optDouble("videoQueuedSec", 0.0)
            val state = r?.optString("state") ?: ""
            bufferingDetail = RebufferPolicy.describe(audioSec, videoSec)
            val waited = System.currentTimeMillis() - started
            if (_status.value.state != State.BUFFERING) {
                // Paused by the user while buffering: resume() restarts the track later.
                bufferingSinceMs = 0L; bufferingDetail = ""
                return true
            }
            if (state == "error" || state == "aborted") {
                // The next read reports the reader's error with its category.
                break
            }
            if (RebufferPolicy.ready(audioSec, videoSec, state)) break
            if (waited > STARVATION_LIMIT_MS) {
                failStarved(t, waited)
                return false
            }
            Thread.sleep(100)
        }
        if (!running) return false
        val waited = System.currentTimeMillis() - started
        rebuffers++
        DiagnosticsLog.i("audio", "Rebuffered", mapOf("ms" to waited, "detail" to bufferingDetail, "rebuffers" to rebuffers))
        bufferingSinceMs = 0L; bufferingDetail = ""
        starvedSinceMs = 0L
        runCatching { t.play() }
        clock?.markPlayed()
        update { it.copy(state = State.PLAYING, bufferingSinceMs = 0, bufferingDetail = "", rebuffers = rebuffers) }
        return true
    }

    private fun writeErrorName(code: Int): String = when (code) {
        AudioTrack.ERROR_INVALID_OPERATION -> "ERROR_INVALID_OPERATION"
        AudioTrack.ERROR_BAD_VALUE -> "ERROR_BAD_VALUE"
        AudioTrack.ERROR_DEAD_OBJECT -> "ERROR_DEAD_OBJECT"
        AudioTrack.ERROR -> "ERROR"
        else -> "code $code"
    }

    private fun playbackLoop(t: AudioTrack, startPaused: Boolean) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            if (!startPaused) {
                t.play()
                clock?.markPlayed()
            }
        } catch (e: IllegalStateException) {
            running = false
            fail(FailureCategory.AUDIO_INIT, "AudioTrack.play() failed: ${e.message}")
            return
        }
        DiagnosticsLog.i("audio", "Playback started", mapOf("playState" to t.playState))
        var firstUnit = true
        val plan = _status.value.plan ?: return
        // Bytes per AudioTrack frame, to count output frames for the clock's pause bookkeeping
        // (compressed Mode A tracks never carry inserted pauses, so their value doesn't matter).
        val bytesPerFrame = when {
            plan.mode == ConcreteMode.RAW -> 1L
            plan.encoding == AudioFormat.ENCODING_PCM_FLOAT -> plan.channelCount * 4L
            else -> plan.channelCount * 2L
        }
        var framesSinceStart = 0L
        val loopStartedNs = System.nanoTime()
        var lastLevelCheckNs = 0L
        while (running) {
            endRequest?.let { done ->
                // The film is stopping: no more film sound; end with silence, then idle until stop().
                if (plan.mode == ConcreteMode.IEC61937 && lastBurstBytes > 0) endWithSilence(t, plan, bytesPerFrame, framesSinceStart, loopStartedNs)
                done.countDown()
                while (running) Thread.sleep(10)
                return
            }
            if (_status.value.state == State.PLAYING && videoStarved() && !rebuffer(t, "video")) return
            // Pause before the read-ahead runs dry, while the AudioTrack still holds ~250 ms: an
            // underrun first would let the clock run on without picture (frames dropped after it).
            // Not in the first 2 s after a (re)start, when the read-ahead is still filling.
            val nowNs = System.nanoTime()
            if (_status.value.state == State.PLAYING && nowNs - loopStartedNs > 2_000_000_000L && nowNs - lastLevelCheckNs > 200_000_000L) {
                lastLevelCheckNs = nowNs
                val r = readerStats()
                if (r != null) {
                    val hasVideo = r.optInt("videoStream", -1) >= 0
                    if (RebufferPolicy.low(
                            r.optDouble("audioQueuedSec", 0.0), r.optInt("audioQueuedPackets"),
                            if (hasVideo) r.optDouble("videoQueuedSec", 0.0) else null, r.optInt("videoQueuedPackets"),
                            r.optString("state"),
                        ) && !rebuffer(t, "read-ahead below ${RebufferPolicy.LOW_WATER_SEC} s")
                    ) return
                }
            }
            buffer.clear()
            val n = NativeBridge.readChunk(session.handle, buffer)
            when {
                n == NativeBridge.READ_EOF -> {
                    DiagnosticsLog.i("audio", "End of stream")
                    // Let buffered audio play out.
                    runCatching { t.stop() }
                    running = false
                    update { it.copy(state = State.ENDED) }
                    return
                }
                n == NativeBridge.READ_ABORTED -> {
                    running = false
                    return
                }
                n == NativeBridge.READ_WOULD_BLOCK -> {
                    // Read-ahead is empty: the network is behind. Pause output and refill (bounded).
                    val now = System.currentTimeMillis()
                    if (starvedSinceMs == 0L) starvedSinceMs = now
                    longestStarvationMs = maxOf(longestStarvationMs, now - starvedSinceMs)
                    if (_status.value.state == State.PLAYING) {
                        // Bounded inside; on return the read-ahead has refilled (or the user paused).
                        if (!rebuffer(t, "audio")) return
                        continue
                    }
                    // Paused (or starting) with nothing read ahead: still bounded.
                    if (running && starvedSinceMs != 0L && now - starvedSinceMs > STARVATION_LIMIT_MS) {
                        failStarved(t, now - starvedSinceMs)
                        return
                    }
                    continue
                }
                n < 0 -> {
                    val err = NativeBridge.lastError(session.handle)
                    val cat = when {
                        err.startsWith("network:") -> FailureCategory.NETWORK
                        err.startsWith("demux:") -> FailureCategory.CONTAINER
                        n == NativeBridge.READ_NO_SPACE -> FailureCategory.INTERNAL
                        else -> FailureCategory.UNSUPPORTED_MEDIA
                    }
                    running = false
                    runCatching { t.pause(); t.flush() }
                    fail(cat, "Read failed: $err")
                    return
                }
                n == 0 -> continue
            }
            if (starvedSinceMs != 0L) {
                DiagnosticsLog.w("audio", "Audio waited for network data", mapOf("ms" to System.currentTimeMillis() - starvedSinceMs))
                starvedSinceMs = 0L
            }
            val isPause = NativeBridge.lastChunkIsPause(session.handle)
            if (isPause) {
                val frames = n.toLong() / bytesPerFrame
                clock?.addPause(framesSinceStart, frames)
                DiagnosticsLog.i("audio", "Inserted IEC 61937 pause", mapOf("ms" to frames * 1000 / plan.sampleRate, "atFrame" to framesSinceStart))
            } else if (firstUnit) {
                // Anchor on the first real unit; any pause written before it is subtracted by the clock.
                clock?.anchorPtsUs = NativeBridge.lastChunkPtsUs(session.handle).coerceAtLeast(0)
                firstUnit = false
                if (plan.mode == ConcreteMode.IEC61937) {
                    lastBurstBytes = n
                    if (cleanBitstreamEdges && framesSinceStart == 0L) {
                        framesSinceStart += writePauseBursts(t, plan, BITSTREAM_LEAD_IN_MS, bytesPerFrame, 0)
                        if (!running) return
                        clock?.framesWritten = framesSinceStart
                    }
                }
            }
            if (!isPause && plan.mode == ConcreteMode.IEC61937) lastBurstBytes = n
            buffer.position(0)
            buffer.limit(n)
            var remaining = n
            var zeroStreak = 0
            while (remaining > 0 && running) {
                val w = t.write(buffer, remaining, AudioTrack.WRITE_BLOCKING)
                if (w < 0) {
                    writeErrors.incrementAndGet()
                    running = false
                    // DEAD_OBJECT: the output stream was torn down under the track (HDMI hot-plug,
                    // TV or receiver standby, audio policy re-route).
                    val routing = w == AudioTrack.ERROR_DEAD_OBJECT
                    fail(
                        if (routing) FailureCategory.ROUTING else FailureCategory.AUDIO_WRITE,
                        "AudioTrack.write returned ${writeErrorName(w)} after ${bytesWritten.get()} bytes" +
                            if (routing) " (the audio output went away: HDMI re-negotiation, or TV/receiver standby)" else "",
                    )
                    return
                }
                if (w == 0) {
                    zeroWrites.incrementAndGet()
                    // Paused with a full buffer, or flushed during stop.
                    if (_status.value.state == State.PLAYING && ++zeroStreak > 2000) {
                        running = false
                        fail(FailureCategory.BUFFER_STARVATION, "AudioTrack accepted no data for 10 s (playState=${t.playState})")
                        return
                    }
                    Thread.sleep(5)
                    continue
                }
                zeroStreak = 0
                remaining -= w
                bytesWritten.addAndGet(w.toLong())
                framesSinceStart += w / bytesPerFrame
                // Mode A counts bytes, not frames: no upper bound for the clock there.
                if (plan.mode != ConcreteMode.RAW) clock?.framesWritten = framesSinceStart
            }
            unitsWritten.incrementAndGet()
            if (!clockStartLogged) clockStartLogged = logClockStart()
        }
    }

    @Volatile private var clockStartLogged = false

    /** Once per (re)start: when the audio clock got its first real timestamp after play(), or that it fell back. True when logged. */
    private fun logClockStart(): Boolean {
        val c = clock ?: return true
        val sincePlayMs = c.msSinceFirstPlay() ?: return false
        val firstTsMs = c.firstTimestampMs
        if (firstTsMs == null && sincePlayMs < CLOCK_START_LOG_MS) return false
        DiagnosticsLog.log(
            if (firstTsMs == null) DiagnosticsLog.Level.WARN else DiagnosticsLog.Level.INFO,
            "audio",
            if (firstTsMs != null) "Audio clock: first AudioTrack timestamp $firstTsMs ms after play" else "Audio clock: no AudioTrack timestamp ${sincePlayMs} ms after play",
            mapOf("source" to c.source, "encoding" to (_status.value.plan?.encodingName ?: "")),
        )
        return true
    }
}

/** Convenience used by the dashboard. */
fun AudioFormat.describe(): String = "${AudioEncodings.name(encoding)} @ $sampleRate Hz ${AudioEncodings.channelMaskName(channelMask)}"
