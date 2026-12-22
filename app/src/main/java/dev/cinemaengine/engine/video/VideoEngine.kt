package dev.cinemaengine.engine.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.HandlerThread
import android.os.Handler
import android.view.Surface
import dev.cinemaengine.engine.demux.EngineSession
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.diagnostics.FailureCategory
import dev.cinemaengine.engine.diagnostics.PlaybackFailure
import dev.cinemaengine.engine.nativebridge.NativeBridge
import dev.cinemaengine.engine.player.SyncMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Decodes the selected video stream with a hardware MediaCodec onto a Surface.
 *
 * Three threads: the codec callbacks (a HandlerThread), a feeder that moves packets from the native
 * packet reader into input buffers, and a renderer that releases decoded frames against the
 * presentation clock: frames more than [LATE_US] behind are dropped and counted, frames due within
 * [EARLY_US] are released with a vsync-aligned timestamp. The clock is the audio master plus the
 * user's audio delay (see PlaybackController). After a seek, frames before the target are decoded
 * but not shown (preroll), and the first one at the target is shown at once as a still.
 * Lip-sync is measured from the display's own render times ([SyncMonitor]).
 */
class VideoEngine(
    private val session: EngineSession,
    private val config: VideoConfig,
    private val plan: VideoPlan,
    private val surface: Surface,
    /** Presentation clock in µs, or -1 while audio isn't playing (paused, buffering, starting, seeking). */
    private val clockUs: () -> Long,
    /** Where the clock's value comes from right now, for the log. */
    private val clockSource: () -> String = { "" },
) {
    companion object {
        const val LATE_US = 40_000L
        const val EARLY_US = 30_000L
        const val STARVATION_LIMIT_MS = 30_000L
        /** Per-second video figures kept for the log before a warning, and logged after it. */
        const val RECENT_SECONDS = 10
        const val FOLLOW_SECONDS = 5

        /** The Android emulator (goldfish/ranchu), never a Fire TV. Gates the debug-only software decoder. */
        fun isEmulator(): Boolean =
            Build.HARDWARE in setOf("goldfish", "ranchu") || Build.PRODUCT.startsWith("sdk_gphone") ||
                Build.FINGERPRINT.startsWith("generic")

        fun decoderCandidates(): List<DecoderCandidate> =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }.flatMap { info ->
                info.supportedTypes.map { t ->
                    val caps = runCatching { info.getCapabilitiesForType(t) }.getOrNull()
                    DecoderCandidate(
                        name = info.name,
                        mime = t.lowercase(),
                        hardware = if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else !info.name.startsWith("c2.android") && !info.name.startsWith("OMX.google"),
                        secure = info.name.endsWith(".secure"),
                        profiles = caps?.profileLevels?.map { it.profile }?.toSet() ?: emptySet(),
                    )
                }
            }
    }

    data class Stats(
        val decoder: String = "",
        val outputLabel: String = "",
        val outputFormat: String = "",
        val packetsIn: Long = 0,
        val bytesIn: Long = 0,
        val framesRendered: Long = 0,
        val framesDropped: Long = 0,
        /** How far ahead of its due time (audio clock) the last frame was handed to the display, in ms. */
        val avOffsetMs: Long = 0,
        val lastPtsUs: Long = -1,
        val waitingForDataMs: Long = 0,
        val ended: Boolean = false,
        val failure: PlaybackFailure? = null,
        /** Frames decoded after a seek but before its target, not shown (not counted as dropped). */
        val prerollFrames: Long = 0,
        /**
         * Of [framesDropped], those in the first half second after playback (re)started: the display
         * needs frames ~one display lag ahead, which the first few after a seek can't be.
         */
        val droppedAtStart: Long = 0,
        /** Measured lip-sync (display render time vs clock): mean and largest error over the last frames, ms. Positive = picture late. */
        val syncMeanMs: Long = 0,
        val syncMaxMs: Long = 0,
        val syncDriftMs: Long = 0,
        val syncFrames: Long = 0,
        /** How long after its requested release time the display showed a frame (mean over the window), ms. */
        val displayLagMs: Long = 0,
    )

    private val _stats = MutableStateFlow(Stats(decoder = plan.decoderName, outputLabel = plan.outputLabel))
    val stats: StateFlow<Stats> = _stats
    // Several threads update counters (feeder, renderer, codec callbacks): serialise so none is lost.
    private val statsLock = Any()
    private fun update(f: (Stats) -> Stats) { synchronized(statsLock) { _stats.value = f(_stats.value) } }

    private var codec: MediaCodec? = null
    private val codecThread = HandlerThread("CinemaEngine-video-codec").apply { start() }
    private val inputs = LinkedBlockingQueue<Int>()
    private data class Output(val index: Int, val ptsUs: Long)
    private val outputs = LinkedBlockingDeque<Output>()
    @Volatile private var running = false
    @Volatile private var inputEos = false
    private var feeder: Thread? = null
    private var renderer: Thread? = null
    private val packet: ByteBuffer = ByteBuffer.allocateDirect(16 * 1024 * 1024)
    private var lastFormat = ""
    private var formatChanges = 0L

    /** Frames before this presentation time are decoded but not shown; -1 = none. */
    @Volatile private var prerollUntilUs = -1L
    /** Set once the first frame at or after the preroll target has been shown. */
    @Volatile var firstFramePtsUs: Long = -1L
        private set
    /** When the clock first ran after the last start(); 0 = not yet. */
    @Volatile private var clockStartedNs = 0L
    // Fire OS reports render times for only some frames (about 5 a second at 1080p), so the
    // windows are counted in reports, not frames: 48 reports is 2-10 s.
    private val sync = SyncMonitor(window = 48)
    private val displayLag = SyncMonitor(window = 48)
    /** Requested release time (System.nanoTime) by presentation time, to measure the display's lag. */
    private val releaseAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    // Frames are released at their audio time. Releasing them early by the reported display lag
    // was tried and removed (2026-12-22): on the Fire TV the reported lag rose and fell with the
    // compensation itself (125-280 ms) and the resulting sync jumped after every pause (+30, -72,
    // +15 ms). The reports are shown as a diagnostic; the audio delay setting is the correction.
    /** Last time the clock was seen stopped (paused, buffering, restarting). */
    @Volatile private var heldAtNs = 0L
    private val renderListener = MediaCodec.OnFrameRenderedListener { _, ptsUs, renderedNs ->
        val clock = clockUs()
        if (clock < 0) {
            heldAtNs = System.nanoTime()
            return@OnFrameRenderedListener
        }
        // Just after a pause or rebuffer the display's lag spikes (~200 ms for a second on the
        // Fire TV); following it would over-correct. Those reports are left out.
        if (System.nanoTime() - heldAtNs < 1_500_000_000L) return@OnFrameRenderedListener
        val err = SyncMonitor.frameErrorUs(ptsUs, renderedNs, clock, System.nanoTime(), 0)
        // A frame shown as a still before the clock started, or a stale report: not lip-sync.
        if (kotlin.math.abs(err) > 2_000_000) return@OnFrameRenderedListener
        synchronized(sync) {
            sync.add(err)
            diag.syncSumUs += err; diag.syncN++
            releaseAt.remove(ptsUs)?.let {
                displayLag.add((renderedNs - it) / 1000)
                diag.lagSumUs += (renderedNs - it) / 1000; diag.lagN++
            }
            update {
                it.copy(
                    syncMeanMs = sync.meanUs() / 1000, syncMaxMs = sync.maxAbsUs() / 1000,
                    syncDriftMs = sync.driftUs() / 1000, syncFrames = sync.frames,
                    displayLagMs = displayLag.meanUs() / 1000,
                )
            }
        }
    }

    private fun fail(category: FailureCategory, message: String) {
        val f = PlaybackFailure(category, message)
        DiagnosticsLog.e("video", f.toString())
        running = false
        update { it.copy(failure = f) }
    }

    private fun buildFormat(): MediaFormat {
        val f = MediaFormat.createVideoFormat(plan.mime, config.width, config.height)
        VideoPlanner.splitCsd(config.mime, config.csd).forEachIndexed { i, b -> f.setByteBuffer("csd-$i", ByteBuffer.wrap(b)) }
        plan.dvProfileConstant?.let { f.setInteger(MediaFormat.KEY_PROFILE, it) }
        plan.dvLevelConstant?.let { f.setInteger(MediaFormat.KEY_LEVEL, it) }
        if (config.frameRate > 0) f.setFloat(MediaFormat.KEY_FRAME_RATE, config.frameRate.toFloat())
        when (config.colorPrimaries) {
            VideoConfig.AVCOL_PRI_BT2020 -> f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            VideoConfig.AVCOL_PRI_BT709 -> f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        }
        f.setInteger(
            MediaFormat.KEY_COLOR_TRANSFER,
            when {
                config.isPq -> MediaFormat.COLOR_TRANSFER_ST2084
                config.isHlg -> MediaFormat.COLOR_TRANSFER_HLG
                else -> MediaFormat.COLOR_TRANSFER_SDR_VIDEO
            },
        )
        f.setInteger(
            MediaFormat.KEY_COLOR_RANGE,
            if (config.colorRange == VideoConfig.AVCOL_RANGE_JPEG) MediaFormat.COLOR_RANGE_FULL else MediaFormat.COLOR_RANGE_LIMITED,
        )
        VideoPlanner.hdrStaticInfo(config)?.let { f.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(it)) }
        // UHD Blu-ray I-frames can be several MB; some decoders default to a much smaller input buffer.
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, if (config.width > 1920) 8 * 1024 * 1024 else 3 * 1024 * 1024)
        return f
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) { inputs.put(index) }

        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                runCatching { c.releaseOutputBuffer(index, false) }
                DiagnosticsLog.i("video", "Video end of stream", mapOf("rendered" to _stats.value.framesRendered))
                update { it.copy(ended = true) }
                return
            }
            val now = System.nanoTime()
            queuedAt.remove(info.presentationTimeUs)?.let { t ->
                val ms = (now - t) / 1_000_000
                diag.maxLatencyMs = maxOf(diag.maxLatencyMs, ms)
                diag.latencySumMs += ms; diag.latencyCount++
            }
            if (lastOutPts != Long.MIN_VALUE && info.presentationTimeUs <= lastOutPts) diag.nonMonotonic++
            lastOutPts = info.presentationTimeUs
            diag.outFrames++
            diag.lastOutPtsUs = info.presentationTimeUs
            outputs.put(Output(index, info.presentationTimeUs))
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            fail(FailureCategory.VIDEO_DECODER, "${plan.decoderName}: ${e.diagnosticInfo} (${e.message})")
        }

        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            // Dolby Vision decoders report a "change" with every frame (dynamic metadata); log real changes only.
            val desc = format.toString()
            formatChanges++
            if (desc == lastFormat) return
            lastFormat = desc
            DiagnosticsLog.i("video", "Decoder output format", mapOf("format" to desc, "changeCallbacks" to formatChanges))
            // The visible picture is the crop rectangle; width/height include decoder padding (e.g. 1088 rows).
            val cl = format.getIntegerOrNull("crop-left"); val cr = format.getIntegerOrNull("crop-right")
            val ct = format.getIntegerOrNull("crop-top"); val cb = format.getIntegerOrNull("crop-bottom")
            val w = if (cl != null && cr != null) cr - cl + 1 else format.getIntegerOrNull(MediaFormat.KEY_WIDTH)
            val h = if (ct != null && cb != null) cb - ct + 1 else format.getIntegerOrNull(MediaFormat.KEY_HEIGHT)
            val tr = format.getIntegerOrNull(MediaFormat.KEY_COLOR_TRANSFER)
            update {
                it.copy(outputFormat = "${w}x$h, transfer " + when (tr) {
                    MediaFormat.COLOR_TRANSFER_ST2084 -> "PQ"
                    MediaFormat.COLOR_TRANSFER_HLG -> "HLG"
                    MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> "SDR"
                    null -> "not reported"
                    else -> tr.toString()
                })
            }
        }
    }

    private fun MediaFormat.getIntegerOrNull(key: String): Int? = if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null

    /** Creates and starts the decoder. Returns false (with [stats].failure set) if it can't. */
    fun prepare(): Boolean {
        val format = buildFormat()
        DiagnosticsLog.i(
            "video", "Configuring video decoder",
            mapOf("decoder" to plan.decoderName, "format" to format.toString(), "output" to plan.outputLabel, "notes" to plan.notes.joinToString(" | ")),
        )
        plan.notes.forEach { DiagnosticsLog.w("video", it) }
        val c = try {
            MediaCodec.createByCodecName(plan.decoderName)
        } catch (e: Exception) {
            fail(FailureCategory.VIDEO_DECODER, "Cannot create ${plan.decoderName}: ${e.message}")
            return false
        }
        try {
            c.setCallback(callback, Handler(codecThread.looper))
            c.configure(format, surface, null, 0)
            runCatching { c.setOnFrameRenderedListener(renderListener, Handler(codecThread.looper)) }
                .onFailure { DiagnosticsLog.w("video", "Render-time reports unavailable; lip-sync is not measured: ${it.message}") }
            c.start()
        } catch (e: Exception) {
            runCatching { c.release() }
            fail(FailureCategory.VIDEO_DECODER, "${plan.decoderName} rejected ${plan.mime} ${config.width}x${config.height}: ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        codec = c
        declareFrameRate()
        return true
    }

    /**
     * Tells the compositor the film's frame rate on the video surface (Surface.setFrameRate, API 30),
     * as Android's frame-rate guidance asks of video apps and ExoPlayer does: Plex's video layer
     * shows "23.98fps ExactOrMultiple" on the Fire TV, ours showed nothing (22 Dec).
     */
    private fun declareFrameRate() {
        if (Build.VERSION.SDK_INT < 30 || config.frameRate <= 0) return
        runCatching { surface.setFrameRate(config.frameRate.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE) }
            .onSuccess { DiagnosticsLog.i("video", "Declared the film's frame rate to the compositor", mapOf("fps" to "%.3f".format(config.frameRate))) }
            .onFailure { DiagnosticsLog.w("video", "Could not declare the frame rate: ${it.javaClass.simpleName}: ${it.message}") }
    }

    /**
     * Starts feeding and rendering. Frames before [prerollUntilUs] (an accurate seek's target, -1 =
     * none) are decoded but not shown; the first frame after it is shown at once.
     */
    fun start(prerollUntilUs: Long = -1L) {
        if (running || codec == null) return
        this.prerollUntilUs = prerollUntilUs
        firstFramePtsUs = -1L
        clockStartedNs = 0L
        synchronized(sync) { sync.reset(); displayLag.reset() }
        releaseAt.clear()
        running = true
        inputEos = false
        feeder = Thread({ feedLoop() }, "CinemaEngine-video-feed").also { it.start() }
        renderer = Thread({ renderLoop() }, "CinemaEngine-video-render").also { it.start() }
        diagThread = Thread({ diagLoop() }, "CinemaEngine-video-diag").also { it.start() }
    }

    private fun stopThreads() {
        running = false
        diagThread?.interrupt()
        diagThread = null
        feeder?.join(2000); renderer?.join(2000)
        feeder = null; renderer = null
    }

    /** Before a seek: stop feeding and rendering and discard everything in the decoder. */
    fun flush() {
        stopThreads()
        val c = codec ?: return
        runCatching { c.flush() }
        inputs.clear()
        outputs.clear()
        queuedAt.clear()
        lastOutPts = Long.MIN_VALUE
        update { it.copy(ended = false, waitingForDataMs = 0) }
        // In asynchronous mode the codec must be restarted after flush() to get input buffers again.
        runCatching { c.start() }
    }

    fun release() {
        stopThreads()
        if (Build.VERSION.SDK_INT >= 30) runCatching { if (surface.isValid) surface.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) }
        codec?.let { c ->
            runCatching { c.stop() }
            runCatching { c.release() }
        }
        codec = null
        codecThread.quitSafely()
    }

    private fun feedLoop() {
        val info = LongArray(3)
        var waitStart = 0L
        while (running && !inputEos) {
            packet.clear()
            val n = NativeBridge.readVideoPacket(session.handle, packet, 250)
            when {
                n == NativeBridge.READ_WOULD_BLOCK -> {
                    val now = System.currentTimeMillis()
                    if (waitStart == 0L) waitStart = now
                    update { it.copy(waitingForDataMs = now - waitStart) }
                    if (now - waitStart > STARVATION_LIMIT_MS) {
                        fail(FailureCategory.BUFFER_STARVATION, "No video data for ${(now - waitStart) / 1000} s: waiting for the network")
                        return
                    }
                    continue
                }
                n == NativeBridge.READ_ABORTED -> return
                n == NativeBridge.READ_EOF -> {
                    val idx = takeInput() ?: return
                    runCatching { codec?.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
                    inputEos = true
                    return
                }
                n < 0 -> {
                    fail(FailureCategory.CONTAINER, "Video read failed: ${NativeBridge.lastError(session.handle)}")
                    return
                }
            }
            if (waitStart != 0L) {
                waitStart = 0L
                update { it.copy(waitingForDataMs = 0) }
            }
            NativeBridge.lastVideoPacket(session.handle, info)
            val pts = if (info[0] >= 0) info[0] else info[1].coerceAtLeast(0)
            val idx = takeInput() ?: return
            val c = codec ?: return
            try {
                val buf = c.getInputBuffer(idx) ?: continue
                if (n > buf.capacity()) {
                    fail(FailureCategory.VIDEO_DECODER, "Video packet of $n bytes exceeds the decoder's input buffer (${buf.capacity()})")
                    return
                }
                packet.position(0); packet.limit(n)
                buf.clear(); buf.put(packet)
                val flags = if (info[2] == 1L) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                queuedAt[pts] = System.nanoTime()
                c.queueInputBuffer(idx, 0, n, pts, flags)
                diag.inPackets++; diag.inBytes += n
                if (info[2] == 1L) diag.inKeyframes++
                diag.lastInPtsUs = pts
            } catch (e: IllegalStateException) {
                if (running) fail(FailureCategory.VIDEO_DECODER, "queueInputBuffer failed: ${e.message}")
                return
            }
            update { it.copy(packetsIn = it.packetsIn + 1, bytesIn = it.bytesIn + n) }
        }
    }

    /** Per-second decoder counters (written by the feeder, codec callback and renderer threads). */
    private class Diag {
        @Volatile var inPackets = 0L; @Volatile var inBytes = 0L; @Volatile var inKeyframes = 0L
        @Volatile var outFrames = 0L; @Volatile var rendered = 0L; @Volatile var dropped = 0L
        @Volatile var maxLatencyMs = 0L; @Volatile var latencySumMs = 0L; @Volatile var latencyCount = 0L
        @Volatile var nonMonotonic = 0L; @Volatile var lastInPtsUs = -1L; @Volatile var lastOutPtsUs = -1L
        @Volatile var syncSumUs = 0L; @Volatile var syncN = 0L; @Volatile var lagSumUs = 0L; @Volatile var lagN = 0L
    }
    @Volatile private var diag = Diag()
    private val queuedAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    @Volatile private var lastOutPts = Long.MIN_VALUE
    private var diagThread: Thread? = null

    /**
     * Logs one line per second (DEBUG, in the session log) describing what went into and came out of
     * the decoder, and a WARN when output stops advancing or decoding falls behind.
     */
    /**
     * Seconds in a row, while the clock runs, in which the decoder produced no frame although it
     * was not waiting for network data (0 while paused or starting). Read by the Player's watch.
     */
    @Volatile var stalledSeconds: Int = 0
        private set

    private fun diagLoop() {
        stalledSeconds = 0
        // The per-second figures are kept in memory and written to the log only around a problem
        // (the last RECENT_SECONDS before a warning, and FOLLOW_SECONDS after it): written every
        // second they were 90% of the log during a film.
        val recent = ArrayDeque<Map<String, Any?>>()
        var followSeconds = 0
        var heldCooldown = 0
        while (running) {
            try { Thread.sleep(1000) } catch (e: InterruptedException) { return }
            val d = diag
            diag = Diag().also { it.lastInPtsUs = d.lastInPtsUs; it.lastOutPtsUs = d.lastOutPtsUs }
            // Render times are reported for frames still in flight: drop entries that will never come back.
            val staleNs = System.nanoTime() - 10_000_000_000L
            queuedAt.entries.removeIf { it.value < staleNs }
            releaseAt.entries.removeIf { it.value < staleNs }
            val clock = clockUs()
            if (clock < 0) {  // paused or (re)starting
                heldCooldown = 3
                stalledSeconds = 0
                continue
            }
            // Frames held during a pause or rebuffer make the decode times of the next seconds meaningless.
            val held = heldCooldown > 0
            if (heldCooldown > 0) heldCooldown--
            val avgLatency = if (d.latencyCount > 0) d.latencySumMs / d.latencyCount else -1
            val fields = mapOf(
                "clockUs" to clock, "inPackets" to d.inPackets, "inMbps" to "%.1f".format(d.inBytes * 8 / 1e6),
                "inKeyframes" to d.inKeyframes, "outFrames" to d.outFrames, "rendered" to d.rendered, "dropped" to d.dropped,
                "avgDecodeMs" to avgLatency, "maxDecodeMs" to d.maxLatencyMs, "outOfOrder" to d.nonMonotonic,
                "lastInPtsUs" to d.lastInPtsUs, "lastOutPtsUs" to d.lastOutPtsUs,
                "freeInputs" to inputs.size, "pendingOutputs" to outputs.size, "inFlight" to queuedAt.size,
                "syncMeanMs" to _stats.value.syncMeanMs, "syncMaxMs" to _stats.value.syncMaxMs, "displayLagMs" to _stats.value.displayLagMs, "lagSamples" to displayLag.count,
                // This second only (the means above are moving averages): reports, error and lag.
                "syncReports" to d.syncN, "syncThisSecMs" to (if (d.syncN > 0) d.syncSumUs / d.syncN / 1000 else null),
                "lagThisSecMs" to (if (d.lagN > 0) d.lagSumUs / d.lagN / 1000 else null),
                "clockSource" to clockSource(),
            )
            if (followSeconds > 0) {
                followSeconds--
                DiagnosticsLog.d("video", "Video second", fields)
            } else {
                recent.addLast(fields)
                while (recent.size > RECENT_SECONDS) recent.removeFirst()
            }
            stalledSeconds = if (d.outFrames == 0L && _stats.value.waitingForDataMs == 0L && !_stats.value.ended) stalledSeconds + 1 else 0
            if (!held && (stalledSeconds == 2 || d.maxLatencyMs > 1500 || d.nonMonotonic > 0)) {
                while (recent.isNotEmpty()) DiagnosticsLog.d("video", "Video second", recent.removeFirst())
                followSeconds = FOLLOW_SECONDS
                DiagnosticsLog.w(
                    "video",
                    when {
                        stalledSeconds == 2 -> "Decoder produced no frames for 2 s"
                        d.nonMonotonic > 0 -> "Decoder output went backwards in time"
                        else -> "Decoding is slow (${d.maxLatencyMs} ms for one frame)"
                    },
                    fields,
                )
            }
        }
    }

    /** Waits for a free input buffer, re-checking [running] so stop() is never blocked. */
    private fun takeInput(): Int? {
        while (running) {
            inputs.poll(100, TimeUnit.MILLISECONDS)?.let { return it }
        }
        return null
    }

    private fun renderLoop() {
        while (running) {
            val o = outputs.poll(20, TimeUnit.MILLISECONDS) ?: continue
            val c = codec ?: return
            if (prerollUntilUs >= 0 && o.ptsUs < prerollUntilUs && firstFramePtsUs < 0) {
                // Before the seek target: decoded only to reach it.
                runCatching { c.releaseOutputBuffer(o.index, false) }
                update { it.copy(prerollFrames = it.prerollFrames + 1) }
                continue
            }
            if (firstFramePtsUs < 0) {
                firstFramePtsUs = o.ptsUs
                if (clockUs() < 0) {
                    // Show the picture at the new position right away (also while paused); audio starts against it.
                    runCatching { c.releaseOutputBuffer(o.index, true) }
                    update { it.copy(framesRendered = it.framesRendered + 1, lastPtsUs = o.ptsUs) }
                    DiagnosticsLog.i("video", "First frame", mapOf("ptsUs" to o.ptsUs, "prerollFrames" to _stats.value.prerollFrames))
                    continue
                }
            }
            var released = false
            while (running && !released) {
                val clock = clockUs()
                if (clock < 0) {
                    heldAtNs = System.nanoTime()
                    Thread.sleep(5)  // audio paused or (re)starting: hold the frame
                    continue
                }
                if (clockStartedNs == 0L) clockStartedNs = System.nanoTime()
                val diff = o.ptsUs - clock
                try {
                    when {
                        diff < -LATE_US -> {
                            c.releaseOutputBuffer(o.index, false)
                            val atStart = System.nanoTime() - clockStartedNs < 500_000_000L
                            update { it.copy(framesDropped = it.framesDropped + 1, droppedAtStart = it.droppedAtStart + if (atStart) 1 else 0, lastPtsUs = o.ptsUs) }
                            diag.dropped++
                            released = true
                        }
                        diff > EARLY_US -> Thread.sleep(((diff - EARLY_US) / 1000).coerceIn(1, 10))
                        else -> {
                            val at = System.nanoTime() + diff * 1000
                            releaseAt[o.ptsUs] = at
                            c.releaseOutputBuffer(o.index, at)
                            update { it.copy(framesRendered = it.framesRendered + 1, avOffsetMs = diff / 1000, lastPtsUs = o.ptsUs) }
                            diag.rendered++
                            released = true
                        }
                    }
                } catch (e: IllegalStateException) {
                    break  // flushed while waiting; keep rendering the frames that follow
                }
            }
            if (!released) runCatching { c.releaseOutputBuffer(o.index, false) }
        }
    }
}
