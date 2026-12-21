package dev.cinemaengine.engine.nativebridge

import dev.cinemaengine.engine.source.MediaSource
import java.nio.ByteBuffer

/** Thin JNI surface over the native engine (app/src/main/cpp/jni_bridge.cpp). */
object NativeBridge {
    const val READ_EOF = -1
    const val READ_ERROR = -2
    const val READ_ABORTED = -3
    const val READ_NO_SPACE = -4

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
    external fun lastError(handle: Long): String
    external fun seek(handle: Long, positionUs: Long): Boolean
    external fun stats(handle: Long): String
    external fun abort(handle: Long)
    external fun close(handle: Long)
    external fun drainLogs(): Array<String>
}
