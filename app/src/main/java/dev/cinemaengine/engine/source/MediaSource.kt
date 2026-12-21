package dev.cinemaengine.engine.source

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Random-access byte source for the native demuxer.
 *
 * Native code calls [read], [seek] and [size] by name through JNI (see java_media_io.cpp),
 * always from the thread that called into the engine. Implementations must:
 *  - block until at least one byte is available, end of stream, or an error;
 *  - honour their own finite timeouts (never block forever);
 *  - throw [IOException] with a meaningful message on failure.
 *
 * Where the bytes come from (DLNA, a direct URL, later the Plex API) is decided by a
 * [dev.cinemaengine.provider.MediaProvider]; the playback engine only ever sees this interface.
 */
interface MediaSource : Closeable {
    /** Human-readable, credential-free description for diagnostics. */
    val description: String

    /** Reads up to [length] bytes into [dst] from its current position. Returns -1 at end of stream. */
    @Throws(IOException::class)
    fun read(dst: ByteBuffer, length: Int): Int

    /** Moves the read position. Returns false if the position is not reachable. */
    @Throws(IOException::class)
    fun seek(position: Long): Boolean

    /** Total size in bytes, or -1 if unknown. */
    fun size(): Long

    /** Unblocks any in-progress read; subsequent reads fail. Safe to call from any thread. */
    fun abort()

    /** Transport diagnostics (status, throughput, ...). Safe to call from any thread. */
    fun stats(): SourceStats = SourceStats()
}

/** Snapshot of transport-level diagnostics for the dashboard and logs. */
data class SourceStats(
    val transport: String = "",
    val httpStatus: Int = 0,
    val contentType: String? = null,
    val contentLength: Long = -1,
    val rangeSupported: Boolean? = null,
    val acceptRanges: String? = null,
    /** DLNA `contentFeatures.dlna.org` response header, which may carry DLNA.ORG_CI (conversion indicator). */
    val dlnaContentFeatures: String? = null,
    val requests: Int = 0,
    val reconnects: Int = 0,
    val bytesRead: Long = 0,
    /** Time spent blocked inside network reads. */
    val readTimeMs: Long = 0,
    val longestReadMs: Long = 0,
    val stalls: Int = 0,
    val openedAtMs: Long = 0,
    val lastError: String? = null,
)
