package dev.cinemaengine.engine.source

import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.diagnostics.Redact
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

/**
 * HTTP/HTTPS source using byte-range requests. TLS comes from the platform.
 *
 * - Each seek re-opens the connection with `Range: bytes=N-` (DLNA servers and Plex support this).
 * - Connect and read timeouts are finite; a dropped connection is retried a limited number of times
 *   from the current offset before the error is reported.
 * - Asks DLNA servers for `contentFeatures.dlna.org`, which states whether the stream is converted.
 * - Requests that carry a Plex token only follow redirects on the same server ([HttpRedirects]).
 * - The URL may contain credentials (e.g. X-Plex-Token); [description] and every message are redacted.
 */
class HttpMediaSource(
    private val url: String,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 15_000,
    private val maxRetries: Int = 3,
) : MediaSource {

    companion object {
        const val USER_AGENT = "CinemaEngine/0.1 (Android; Fire TV) DLNADOC/1.50 UPnP/1.0"
        private const val STALL_MS = 1_000L
    }

    override val description: String = Redact.url(url)

    private val guarded = HttpRedirects.carriesToken(extraHeaders)
    private var connection: HttpURLConnection? = null
    private var input: InputStream? = null
    private var position = 0L
    private var contentLength = -1L
    private val scratch = ByteArray(256 * 1024)
    @Volatile private var aborted = false

    // Diagnostics (written on the reading thread, read from the UI thread).
    @Volatile private var httpStatus = 0
    @Volatile private var contentType: String? = null
    @Volatile private var acceptRanges: String? = null
    @Volatile private var rangeSupported: Boolean? = null
    @Volatile private var contentFeatures: String? = null
    @Volatile private var requests = 0
    @Volatile private var reconnects = 0
    @Volatile private var bytesRead = 0L
    @Volatile private var readTimeNs = 0L
    @Volatile private var longestReadNs = 0L
    @Volatile private var stalls = 0
    @Volatile private var lastError: String? = null
    private val openedAtMs = System.currentTimeMillis()

    init {
        // Probe size and range support up front so size() is accurate for the demuxer.
        openAt(0)
        DiagnosticsLog.i("source", "HTTP source opened", statsFields())
    }

    private fun openAt(offset: Long) {
        closeConnection()
        if (aborted) throw IOException("aborted")
        val t0 = System.nanoTime()
        var target = url
        var hops = 0
        while (true) {
            val conn = connect(target, offset)
            if (!guarded || !HttpRedirects.isRedirect(httpStatus)) return accept(conn, offset, t0)
            val location = conn.getHeaderField("Location")
            conn.disconnect()
            try {
                if (++hops > HttpRedirects.MAX_HOPS) throw IOException("Too many redirects from $description")
                target = HttpRedirects.next(target, location)
            } catch (e: IOException) {
                lastError = e.message
                DiagnosticsLog.e("source", e.message ?: "Redirect refused")
                throw e
            }
        }
    }

    /** Sends the request for [target] from byte [offset] and waits for its status ([httpStatus]). */
    private fun connect(target: String, offset: Long): HttpURLConnection {
        val conn = (URL(target).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = !guarded
            setRequestProperty("Range", "bytes=$offset-")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("getcontentFeatures.dlna.org", "1")
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        val code = try {
            conn.responseCode
        } catch (e: IOException) {
            conn.disconnect()
            val msg = "HTTP connect failed for $description at byte $offset: ${Redact.text(e.message)}"
            lastError = msg
            DiagnosticsLog.e("source", msg)
            throw IOException(msg, e)
        }
        httpStatus = code
        requests++
        return conn
    }

    /** Takes [conn] as the open stream at [offset], or throws when the answer isn't usable. */
    private fun accept(conn: HttpURLConnection, offset: Long, t0: Long) {
        val code = httpStatus
        when (code) {
            HttpURLConnection.HTTP_PARTIAL -> {
                rangeSupported = true
                val total = conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                if (total != null) contentLength = total
            }
            HttpURLConnection.HTTP_OK -> {
                if (offset != 0L) {
                    conn.disconnect()
                    rangeSupported = false
                    val msg = "Server ignored the Range request (HTTP 200 at byte $offset); seeking is not supported by this server"
                    lastError = msg
                    DiagnosticsLog.e("source", msg)
                    throw IOException(msg)
                }
                if (rangeSupported == null) rangeSupported = false
                contentLength = conn.contentLengthLong
            }
            else -> {
                conn.disconnect()
                val msg = "HTTP $code from $description"
                lastError = msg
                DiagnosticsLog.e("source", msg)
                throw IOException(msg)
            }
        }
        conn.contentType?.let { contentType = it }
        conn.getHeaderField("Accept-Ranges")?.let { acceptRanges = it }
        conn.getHeaderField("contentFeatures.dlna.org")?.let { contentFeatures = it }
        connection = conn
        input = conn.inputStream
        position = offset
        DiagnosticsLog.d(
            "source", "HTTP request",
            mapOf(
                "offset" to offset, "status" to code, "responseMs" to (System.nanoTime() - t0) / 1_000_000,
                "contentType" to contentType, "contentLength" to contentLength, "request" to requests,
            ),
        )
    }

    override fun read(dst: ByteBuffer, length: Int): Int {
        if (contentLength in 0..position) return -1
        val want = minOf(length, scratch.size)
        var attempt = 0
        while (true) {
            if (aborted) throw IOException("aborted")
            try {
                val stream = input ?: run { openAt(position); input!! }
                val t0 = System.nanoTime()
                val n = stream.read(scratch, 0, want)
                val dt = System.nanoTime() - t0
                readTimeNs += dt
                if (dt > longestReadNs) longestReadNs = dt
                if (dt / 1_000_000 >= STALL_MS) {
                    stalls++
                    DiagnosticsLog.w("source", "Network stall", mapOf("ms" to dt / 1_000_000, "atByte" to position))
                }
                if (n < 0) {
                    if (contentLength < 0 || position >= contentLength) return -1
                    throw IOException("connection closed early at byte $position of $contentLength")
                }
                dst.put(scratch, 0, n)
                position += n
                bytesRead += n
                return n
            } catch (e: IOException) {
                if (aborted) throw IOException("aborted")
                if (++attempt > maxRetries) {
                    val msg = "HTTP read failed at byte $position after $maxRetries retries: ${Redact.text(e.message)}"
                    lastError = msg
                    throw IOException(msg, e)
                }
                reconnects++
                DiagnosticsLog.w("source", "Reconnecting", mapOf("attempt" to attempt, "atByte" to position, "error" to Redact.text(e.message)))
                closeConnection()
                Thread.sleep(250L * attempt)
            }
        }
    }

    override fun seek(position: Long): Boolean {
        if (position < 0) return false
        if (position == this.position && input != null) return true
        if (contentLength in 0 until position) return false
        openAt(position)
        return true
    }

    override fun size(): Long = contentLength

    override fun stats(): SourceStats = SourceStats(
        transport = if (url.startsWith("https", ignoreCase = true)) "HTTPS" else "HTTP",
        httpStatus = httpStatus,
        contentType = contentType,
        contentLength = contentLength,
        rangeSupported = rangeSupported,
        acceptRanges = acceptRanges,
        dlnaContentFeatures = contentFeatures,
        requests = requests,
        reconnects = reconnects,
        bytesRead = bytesRead,
        readTimeMs = readTimeNs / 1_000_000,
        longestReadMs = longestReadNs / 1_000_000,
        stalls = stalls,
        openedAtMs = openedAtMs,
        lastError = lastError,
    )

    private fun statsFields(): Map<String, Any?> = stats().let {
        mapOf(
            "url" to description, "status" to it.httpStatus, "contentType" to it.contentType,
            "contentLength" to it.contentLength, "rangeSupported" to it.rangeSupported,
            "acceptRanges" to it.acceptRanges, "contentFeatures" to it.dlnaContentFeatures,
        )
    }

    override fun abort() {
        aborted = true
        // Disconnecting from another thread unblocks a pending read.
        runCatching { connection?.disconnect() }
    }

    private fun closeConnection() {
        // Disconnect first: closing the stream of a partially read response makes the
        // platform drain it (up to ~100 ms) before the next range request can start.
        runCatching { connection?.disconnect() }
        runCatching { input?.close() }
        input = null
        connection = null
    }

    override fun close() {
        aborted = true
        closeConnection()
    }
}
