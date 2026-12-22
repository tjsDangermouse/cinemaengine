package dev.cinemaengine.engine.nativebridge

import dev.cinemaengine.engine.source.MediaSource
import java.nio.ByteBuffer

/** Thin JNI surface over the native engine (app/src/main/cpp/jni_bridge.cpp). */
object NativeBridge {
    const val READ_EOF = -1
    const val READ_ERROR = -2
    const val READ_ABORTED = -3
    const val READ_NO_SPACE = -4
    /** Nothing arrived within the wait (network or read-ahead empty); the caller tracks how long. */
    const val READ_WOULD_BLOCK = -5

    const val MODE_RAW = 0
    const val MODE_IEC61937 = 1
    const val MODE_PCM = 2

    init {
        // FFmpeg libraries first, in dependency order, then the engine.
        System.loadLibrary("avutil")
        System.loadLibrary("swresample")
        System.loadLibrary("avcodec")
        System.loadLibrary("avformat")
        System.loadLibrary("cinemaengine")
    }

    external fun nativeVersionInfo(): String

    /** Opens and probes the source. Returns 0 on failure; see [lastOpenError]. Blocks up to [timeoutMs]. */
    external fun openSession(source: MediaSource, timeoutMs: Int): Long
    external fun lastOpenError(): String
    external fun mediaInfo(handle: Long): String
    external fun configure(
        handle: Long,
        streamIndex: Int,
        mode: Int,
        truehdChunk: Int,
        dtsCoreOnly: Boolean,
        dtshdRate: Int,
        pcmChannels: Int,
        pcmFloat: Boolean,
    ): String

    /** Fills [dst] (direct buffer) with exactly one output unit; returns its size or a READ_* code. */
    external fun readChunk(handle: Long, dst: ByteBuffer): Int
    external fun lastChunkPtsUs(handle: Long): Long
    /** True if the last chunk was an inserted IEC 61937 pause (not film time; the clock leaves it out). */
    external fun lastChunkIsPause(handle: Long): Boolean

    /** Selects the video stream to demux alongside audio (-1 = none). Returns JSON {ok, error}. */
    external fun selectVideo(handle: Long, streamIndex: Int): String
    /** Dolby Vision RPU/EL handling for a plain HEVC decoder: [DV_PASS], [DV_STRIP] or [DV_P7_AUTO]. */
    external fun setVideoDolbyVisionMode(handle: Long, mode: Int): Boolean
    const val DV_PASS = 0
    const val DV_STRIP = 1
    /** Keep RPU and EL while the RPUs say minimal EL; drop both from the first full-EL (or unreadable) RPU. */
    const val DV_P7_AUTO = 2
    /** Rewrite every RPU for Profile 8.1 and drop the EL, for a Dolby Vision Profile 8 decoder. */
    const val DV_TO_P81 = 3
    /** Copies the next video packet into [dst]; returns its size or a READ_* code. Waits up to [timeoutMs]. */
    external fun readVideoPacket(handle: Long, dst: ByteBuffer, timeoutMs: Int): Int
    /** Fills [out] with ptsUs, dtsUs and keyframe (1/0) of the last packet from [readVideoPacket]. */
    external fun lastVideoPacket(handle: Long, out: LongArray)
    external fun lastError(handle: Long): String
    /**
     * Repositions to [positionUs] (relative to the container's start time) at the keyframe at or
     * before it. [accurate]: audio packets before the target are dropped, so audio starts there.
     */
    external fun seek(handle: Long, positionUs: Long, accurate: Boolean): Boolean
    /** Opens the decoder for subtitle stream [streamIndex] (-1 = off). Returns JSON {ok, error, codec, bitmap}. */
    external fun selectSubtitle(handle: Long, streamIndex: Int): String
    /** Waits up to [timeoutMs] for the next subtitle: 1 = a cue (see [lastSubtitle]), 0 = none from that packet, else a READ_* code. */
    external fun readSubtitle(handle: Long, timeoutMs: Int): Int
    /** The last cue: JSON {generation, startUs, endUs, canvasW, canvasH, rects: [{text} | {x, y, w, h}]}. */
    external fun lastSubtitle(handle: Long): String
    /** Copies picture rect [rect] of the last cue into [out] as ARGB (w * h values). */
    external fun lastSubtitleBitmap(handle: Long, rect: Int, out: IntArray): Boolean
    external fun stats(handle: Long): String
    external fun abort(handle: Long)
    external fun close(handle: Long)
    external fun drainLogs(): Array<String>
}
