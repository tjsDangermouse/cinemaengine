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
 * packet reader into input buffers, and a renderer that releases decoded frames against the audio
 * clock: frames more than [LATE_US] behind are dropped and counted, frames due within [EARLY_US]
 * are released with a vsync-aligned timestamp. The audio clock is the master (basic lip-sync;
 * drift monitoring, offset and refresh-rate matching come in Phase 3).
 */
class VideoEngine(
    private val session: EngineSession,
    private val config: VideoConfig,
    private val plan: VideoPlan,
    private val surface: Surface,
    /** Audio clock in µs, or -1 while audio isn't playing (paused, starting, seeking). */
    private val clockUs: () -> Long,
) {
    companion object {
        const val LATE_US = 40_000L
        const val EARLY_US = 30_000L
        const val STARVATION_LIMIT_MS = 30_000L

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
    )

    private val _stats = MutableStateFlow(Stats(decoder = plan.decoderName, outputLabel = plan.outputLabel))
    val stats: StateFlow<Stats> = _stats
    private fun update(f: (Stats) -> Stats) { _stats.value = f(_stats.value) }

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
            c.start()
        } catch (e: Exception) {
            runCatching { c.release() }
            fail(FailureCategory.VIDEO_DECODER, "${plan.decoderName} rejected ${plan.mime} ${config.width}x${config.height}: ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        codec = c
        return true
    }

    fun start() {
        if (running || codec == null) return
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
    }
    @Volatile private var diag = Diag()
    private val queuedAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    @Volatile private var lastOutPts = Long.MIN_VALUE
    private var diagThread: Thread? = null

    /**
     * Logs one line per second (DEBUG, in the session log) describing what went into and came out of
     * the decoder, and a WARN when output stops advancing or decoding falls behind.
     */
    private fun diagLoop() {
        var stalledSeconds = 0
        while (running) {
            try { Thread.sleep(1000) } catch (e: InterruptedException) { return }
            val d = diag
            diag = Diag().also { it.lastInPtsUs = d.lastInPtsUs; it.lastOutPtsUs = d.lastOutPtsUs }
            val clock = clockUs()
            if (clock < 0) continue  // paused or (re)starting
            val avgLatency = if (d.latencyCount > 0) d.latencySumMs / d.latencyCount else -1
            val fields = mapOf(
                "clockUs" to clock, "inPackets" to d.inPackets, "inMbps" to "%.1f".format(d.inBytes * 8 / 1e6),
                "inKeyframes" to d.inKeyframes, "outFrames" to d.outFrames, "rendered" to d.rendered, "dropped" to d.dropped,
                "avgDecodeMs" to avgLatency, "maxDecodeMs" to d.maxLatencyMs, "outOfOrder" to d.nonMonotonic,
                "lastInPtsUs" to d.lastInPtsUs, "lastOutPtsUs" to d.lastOutPtsUs,
                "freeInputs" to inputs.size, "pendingOutputs" to outputs.size, "inFlight" to queuedAt.size,
            )
            DiagnosticsLog.d("video", "Video second", fields)
            stalledSeconds = if (d.outFrames == 0L) stalledSeconds + 1 else 0
            if (stalledSeconds == 2 || d.maxLatencyMs > 1500 || d.nonMonotonic > 0) {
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
            var released = false
            while (running && !released) {
                val clock = clockUs()
                if (clock < 0) {
                    Thread.sleep(5)  // audio paused or (re)starting: hold the frame
                    continue
                }
                val diff = o.ptsUs - clock
                try {
                    when {
                        diff < -LATE_US -> {
                            c.releaseOutputBuffer(o.index, false)
                            update { it.copy(framesDropped = it.framesDropped + 1, lastPtsUs = o.ptsUs) }
                            diag.dropped++
                            released = true
                        }
                        diff > EARLY_US -> Thread.sleep(((diff - EARLY_US) / 1000).coerceIn(1, 10))
                        else -> {
                            c.releaseOutputBuffer(o.index, System.nanoTime() + diff * 1000)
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
