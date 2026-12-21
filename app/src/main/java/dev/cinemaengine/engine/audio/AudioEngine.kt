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
        const val STARVATION_LIMIT_MS = 30_000L
    }

    enum class State { IDLE, STARTING, PLAYING, PAUSED, STOPPED, ENDED, FAILED }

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
    private val mainHandler = Handler(Looper.getMainLooper())
    private val routingListener = AudioRouting.OnRoutingChangedListener { router ->
        routingChanges++
        val dev = AudioCapabilityProbe.describeDevice(router.routedDevice)
        DiagnosticsLog.w("audio", "Audio routing changed", mapOf("device" to dev, "changes" to routingChanges))
        update { it.copy(routedDevice = dev, routingChanges = routingChanges) }
    }

    // Native units are at most one TrueHD group / MAT burst / DTS-HD frame; 2 MB is ample.
    private val buffer: ByteBuffer = ByteBuffer.allocateDirect(2 * 1024 * 1024).order(ByteOrder.LITTLE_ENDIAN)

    private fun update(f: (Status) -> Status) {
        _status.value = f(_status.value)
    }

    private fun fail(category: FailureCategory, message: String) {
        val failure = PlaybackFailure(category, message)
        DiagnosticsLog.e("audio", failure.toString())
        update { it.copy(state = State.FAILED, failure = failure) }
    }

    /** Configures the native packetizer and creates the AudioTrack. Does not start playback. */
    fun prepare(plan: OutputPlan, streamIndex: Int): Boolean {
        release()
        bytesWritten.set(0); unitsWritten.set(0); writeErrors.set(0); zeroWrites.set(0); routingChanges = 0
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
            fail(
                FailureCategory.AUDIO_INIT,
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

    fun start() {
        val t = track ?: return
        if (running) return
        running = true
        clock?.anchorPtsUs = -1
        clock?.resetPauses()
        thread = Thread({ playbackLoop(t) }, "CinemaEngine-audio").also { it.start() }
        update { it.copy(state = State.PLAYING, failure = null, playingSinceMs = System.currentTimeMillis()) }
    }

    fun pause() {
        val t = track ?: return
        if (_status.value.state != State.PLAYING) return
        t.pause()
        update { it.copy(state = State.PAUSED) }
        DiagnosticsLog.i("audio", "Paused")
    }

    fun resume() {
        val t = track ?: return
        if (_status.value.state != State.PAUSED) return
        t.play()
        update { it.copy(state = State.PLAYING) }
        DiagnosticsLog.i("audio", "Resumed")
    }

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
        if (_status.value.state == State.PLAYING || _status.value.state == State.PAUSED) {
            update { it.copy(state = State.STOPPED) }
        }
    }

    fun seekTo(positionUs: Long): Boolean {
        val wasPlaying = running
        stop()
        val ok = NativeBridge.seek(session.handle, positionUs.coerceAtLeast(0))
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

    /** Audio clock in µs while playing, else -1. Safe from any thread; drives video pacing. */
    fun clockUs(): Long =
        if (_status.value.state == State.PLAYING) clock?.positionUs() ?: -1 else -1

    /** Called periodically by the UI to refresh counters. */
    fun poll() {
        val t = track ?: return
        val c = clock
        val pos = c?.positionUs() ?: -1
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
            )
        }
    }

    private fun writeErrorName(code: Int): String = when (code) {
        AudioTrack.ERROR_INVALID_OPERATION -> "ERROR_INVALID_OPERATION"
        AudioTrack.ERROR_BAD_VALUE -> "ERROR_BAD_VALUE"
        AudioTrack.ERROR_DEAD_OBJECT -> "ERROR_DEAD_OBJECT"
        AudioTrack.ERROR -> "ERROR"
        else -> "code $code"
    }

    private fun playbackLoop(t: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            t.play()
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
        while (running) {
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
                    // Read-ahead is empty: the network is behind. Bounded wait, reported on the dashboard.
                    val now = System.currentTimeMillis()
                    if (starvedSinceMs == 0L) starvedSinceMs = now
                    val waited = now - starvedSinceMs
                    longestStarvationMs = maxOf(longestStarvationMs, waited)
                    if (waited > STARVATION_LIMIT_MS) {
                        running = false
                        runCatching { t.pause(); t.flush() }
                        val reader = runCatching { JSONObject(NativeBridge.stats(session.handle)).optJSONObject("reader") }.getOrNull()
                        fail(
                            FailureCategory.BUFFER_STARVATION,
                            "No audio data for ${waited / 1000} s: waiting for the network " +
                                "(reader ${reader?.optString("state") ?: "?"}, longest read ${reader?.optLong("longestReadMs") ?: -1} ms)",
                        )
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
            }
            buffer.position(0)
            buffer.limit(n)
            var remaining = n
            var zeroStreak = 0
            while (remaining > 0 && running) {
                val w = t.write(buffer, remaining, AudioTrack.WRITE_BLOCKING)
                if (w < 0) {
                    writeErrors.incrementAndGet()
                    running = false
                    fail(FailureCategory.AUDIO_WRITE, "AudioTrack.write returned ${writeErrorName(w)} after ${bytesWritten.get()} bytes")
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
            }
            unitsWritten.incrementAndGet()
        }
    }
}

/** Convenience used by the dashboard. */
fun AudioFormat.describe(): String = "${AudioEncodings.name(encoding)} @ $sampleRate Hz ${AudioEncodings.channelMaskName(channelMask)}"
