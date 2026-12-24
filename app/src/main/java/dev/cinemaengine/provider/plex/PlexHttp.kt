package dev.cinemaengine.provider.plex

import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.diagnostics.Redact
import dev.cinemaengine.engine.source.HttpRedirects
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A Plex request that got an HTTP error status. 401 means the token was missing, wrong or revoked. */
class PlexHttpException(val code: Int, message: String) : IOException(message)

/**
 * The identity CinemaEngine presents to plex.tv and to every server. The client identifier is a
 * random id made once per installation; plex.tv lists the app under it in Authorized Devices.
 */
data class PlexClientIdentity(
    val clientId: String,
    val version: String,
    val platformVersion: String,
    val device: String,
    val deviceName: String,
) {
    fun headers(token: String?): Map<String, String> = buildMap {
        put("Accept", "application/json")
        put("X-Plex-Product", PRODUCT)
        put("X-Plex-Version", version)
        put("X-Plex-Client-Identifier", clientId)
        put("X-Plex-Platform", "Android")
        put("X-Plex-Platform-Version", platformVersion)
        put("X-Plex-Device", device)
        put("X-Plex-Device-Name", deviceName)
        // Always a header, never a URL parameter: URLs end up in logs and HTTP diagnostics.
        if (!token.isNullOrEmpty()) put("X-Plex-Token", token)
    }

    companion object {
        const val PRODUCT = "CinemaEngine"
    }
}

/**
 * Small blocking HTTP client for the Plex APIs. Every request has finite connect and read
 * timeouts, logs a redacted line, and turns error statuses into [PlexHttpException]. A request with
 * a token only follows redirects on the same server ([HttpRedirects]).
 */
object PlexHttp {
    const val CONNECT_TIMEOUT_MS = 5_000
    const val READ_TIMEOUT_MS = 10_000
    private const val MAX_BODY = 16 * 1024 * 1024

    data class Response(val code: Int, val body: ByteArray, val ms: Long) {
        val text: String get() = String(body, Charsets.UTF_8)
    }

    fun query(params: Map<String, Any?>): String =
        params.entries.filter { it.value != null }.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v.toString(), "UTF-8")}"
        }

    fun withQuery(url: String, params: Map<String, Any?>): String {
        val q = query(params)
        return if (q.isEmpty()) url else url + (if ('?' in url) "&" else "?") + q
    }

    fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        form: Map<String, Any?>? = null,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        maxBytes: Int = MAX_BODY,
    ): Response {
        // A redirected PUT or POST isn't repeated elsewhere: its 3xx is reported as an error.
        val guarded = HttpRedirects.carriesToken(headers)
        var target = url
        repeat(HttpRedirects.MAX_HOPS) {
            val (response, location) = exchange(method, target, headers, form, connectTimeoutMs, readTimeoutMs, maxBytes, guarded)
            if (response != null) return response
            target = HttpRedirects.next(target, location)
        }
        throw IOException("$method ${pathOf(Redact.url(url))}: too many redirects")
    }

    /** One request: its response, or (null, Location) for a redirect the caller has to check. */
    private fun exchange(
        method: String,
        url: String,
        headers: Map<String, String>,
        form: Map<String, Any?>?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        maxBytes: Int,
        guarded: Boolean,
    ): Pair<Response?, String?> {
        val t0 = System.nanoTime()
        val safe = Redact.url(url)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = !guarded
            useCaches = false
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            if (method == "POST" || method == "PUT") {
                val body = (form?.let { query(it) } ?: "").toByteArray()
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                throw IOException("$method $safe: ${Redact.text(e.message) ?: e.javaClass.simpleName}", e)
            }
            if (guarded && method == "GET" && HttpRedirects.isRedirect(code)) return null to conn.getHeaderField("Location")
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) throw IOException("$method $safe: response larger than ${maxBytes / 1024 / 1024} MB")
                }
                out.toByteArray()
            } ?: ByteArray(0)
            val ms = (System.nanoTime() - t0) / 1_000_000
            DiagnosticsLog.d("plex", "$method ${pathOf(safe)}", mapOf("status" to code, "ms" to ms, "bytes" to body.size))
            if (code !in 200..299) {
                val hint = when (code) {
                    401 -> " (not signed in, or the token was refused)"
                    403 -> " (this account has no access)"
                    404 -> " (not found on the server)"
                    else -> ""
                }
                throw PlexHttpException(code, "HTTP $code from ${pathOf(safe)}$hint")
            }
            return Response(code, body, ms) to null
        } finally {
            conn.disconnect()
        }
    }

    fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int = CONNECT_TIMEOUT_MS, readTimeoutMs: Int = READ_TIMEOUT_MS): String =
        request("GET", url, headers, connectTimeoutMs = connectTimeoutMs, readTimeoutMs = readTimeoutMs).text

    /** Host and path only: enough to tell requests apart in the log without query strings. */
    fun pathOf(url: String): String = runCatching {
        val u = URL(url)
        "${u.host}${if (u.port > 0) ":${u.port}" else ""}${u.path}"
    }.getOrDefault(url.substringBefore('?'))
}

/**
 * Guards the one thing Plex may stream to the engine: a part file, `/library/parts/<id>/<stamp>/<name>`.
 * Plex serves those byte for byte. Transcode, universal and session URLs are refused outright.
 */
object PlexPartUrl {
    private val PART_PATH = Regex("""^/library/parts/\d+/""")
    private val FORBIDDEN = Regex("""(?i)(transcode|/video/:/|/universal/|session)""")

    /** The reason a part key can't be streamed, or null when it is a plain part file. */
    fun problem(key: String): String? = when {
        key.isEmpty() -> "Plex lists no file for this version"
        FORBIDDEN.containsMatchIn(key) -> "Plex offered a transcode URL ($key); CinemaEngine only streams original files"
        !PART_PATH.containsMatchIn(key) -> "Not a Plex part file URL ($key)"
        '?' in key -> "Part URL carries parameters ($key); only the plain file URL is used"
        else -> null
    }
}

/**
 * The one transcode endpoint CinemaEngine calls: Plex's image shrinker, `/photo/:/transcode`, for
 * posters and backdrops only, so a card downloads a card-sized picture instead of the original.
 * It never touches a film's video, audio or subtitles. Only the server's own artwork paths
 * (`/library/metadata/<id>/thumb|art|...`) are sent to it; anything else gets no request.
 */
object PlexImageResize {
    const val PATH = "/photo/:/transcode"
    private val ARTWORK_PATH = Regex("""^/library/(metadata|collections)/\d+/[a-zA-Z]+(/\d+)?$""")

    /** The shrinker's path and query for [imagePath] at [widthPx] wide, or null when it isn't server artwork. */
    fun request(imagePath: String, widthPx: Int): String? {
        if (widthPx <= 0 || !ARTWORK_PATH.matches(imagePath)) return null
        // Fit inside width x (2 x width): every poster and backdrop is then limited by its width.
        // upscale=0: a small original is returned at its own size, never enlarged.
        return PlexHttp.withQuery(PATH, mapOf("width" to widthPx, "height" to widthPx * 2, "minSize" to 0, "upscale" to 0, "url" to imagePath))
    }
}

/**
 * Guards the subtitle files Plex keeps beside a film: `/library/streams/<id>`, served as stored.
 * Anything that would make the server convert or transcode is refused, as for [PlexPartUrl].
 */
object PlexSubtitleUrl {
    private val STREAM_PATH = Regex("""^/library/streams/\d+$""")
    private val FORBIDDEN = Regex("""(?i)(transcode|/video/:/|/universal/|session)""")

    fun problem(key: String): String? = when {
        key.isEmpty() -> "Plex lists no file for this subtitle"
        FORBIDDEN.containsMatchIn(key) -> "Plex offered a converted subtitle ($key); CinemaEngine only reads original files"
        '?' in key -> "Subtitle URL carries parameters ($key); only the plain file URL is used"
        !STREAM_PATH.matches(key) -> "Not a Plex subtitle file URL ($key)"
        else -> null
    }
}

/**
 * Finds FFmpeg's stream for the audio track chosen in Plex. Plex's `index` is the container's
 * stream index, which FFmpeg uses too for Matroska and MP4; the codec has to agree as well.
 * Falls back to the same position among audio tracks, then to codec and language.
 */
object PlexStreamMap {

    /** Codec family names shared by Plex and FFmpeg ("dca" is Plex's name for DTS). */
    fun family(codec: String): String {
        val c = codec.lowercase()
        return when {
            c == "dca" || c.startsWith("dts") -> "dts"
            c.startsWith("pcm") || c == "lpcm" -> "pcm"
            c == "e-ac3" || c == "eac3" -> "eac3"
            c == "a_aac" || c == "aac" -> "aac"
            else -> c
        }
    }

    data class Match(val index: Int?, val how: String)

    /**
     * [ffAudio] is FFmpeg's audio streams as (stream index, codec name, language).
     * Returns the index to play, or null for "the file's default track" with the reason.
     */
    fun audioIndex(chosen: PlexStream?, plexAudio: List<PlexStream>, ffAudio: List<Triple<Int, String, String>>): Match {
        if (chosen == null) return Match(null, "no Plex audio selection: the file's default track")
        val fam = family(chosen.codec)
        ffAudio.firstOrNull { it.first == chosen.index && family(it.second) == fam }?.let {
            return Match(it.first, "stream #${it.first} by container index")
        }
        val ordinal = plexAudio.indexOfFirst { it.id == chosen.id }
        ffAudio.getOrNull(ordinal)?.takeIf { family(it.second) == fam }?.let {
            return Match(it.first, "stream #${it.first} by position among audio tracks")
        }
        val lang = chosen.languageCode.lowercase()
        ffAudio.firstOrNull { family(it.second) == fam && lang.isNotEmpty() && it.third.lowercase() == lang }?.let {
            return Match(it.first, "stream #${it.first} by codec and language")
        }
        return Match(null, "Plex's ${chosen.label} has no matching stream in the file: the file's default track")
    }
}
