package dev.cinemaengine.provider.plex

import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.source.HttpRedirects
import dev.cinemaengine.provider.MediaResource
import dev.cinemaengine.provider.OriginalEvidence
import dev.cinemaengine.provider.ResolvedMedia
import dev.cinemaengine.provider.Resolution
import dev.cinemaengine.provider.ResourceCandidate
import java.net.URL

/**
 * One connected Plex Media Server (documented API: https://developer.plex.tv/pms/).
 *
 * Only library, metadata, timeline, part-file and artwork endpoints are used. CinemaEngine never starts a
 * transcode session: video plays from `/library/parts/...` (the original file, byte for byte).
 * The one exception is artwork, which the server shrinks to card size (`/photo/:/transcode`,
 * [PlexImageResize]), falling back to the image's own URL.
 * All calls block; run them off the main thread.
 */
class PlexServer(
    val machineId: String,
    val name: String,
    val version: String,
    /** Scheme, host and port, no trailing slash, e.g. https://192-168-1-10.abc.plex.direct:32400. */
    val baseUrl: String,
    private val token: String?,
    private val identity: PlexClientIdentity,
    val connection: PlexConnection,
) {
    companion object {
        const val PAGE_SIZE = 60
        const val PROBE_TIMEOUT_MS = 3_000

        /** Reachability and identity of a server address (no sign-in needed). Bounded by [PROBE_TIMEOUT_MS]. */
        fun probe(uri: String, identity: PlexClientIdentity): PlexIdentity =
            PlexParser.identity(PlexHttp.get("$uri/identity", identity.headers(null), PROBE_TIMEOUT_MS, PROBE_TIMEOUT_MS))
    }

    val headers: Map<String, String> get() = identity.headers(token)
    val signedIn: Boolean get() = !token.isNullOrEmpty()

    private fun url(path: String, params: Map<String, Any?> = emptyMap()): String =
        PlexHttp.withQuery(baseUrl + (if (path.startsWith('/')) path else "/$path"), params)

    private fun get(path: String, params: Map<String, Any?> = emptyMap()): String = PlexHttp.get(url(path, params), headers)

    /** Checks the token against the server's root (401 when the server needs a sign-in). */
    fun root(): PlexIdentity = PlexParser.identity(get("/"))

    fun sections(): List<PlexSection> = PlexParser.sections(get("/library/sections"))

    /** One page of any item list: a section's `/all`, a collection's or show's `/children`... */
    fun page(path: String, start: Int, size: Int = PAGE_SIZE): PlexPage {
        val p = PlexParser.page(get(path, mapOf("X-Plex-Container-Start" to start, "X-Plex-Container-Size" to size)), start)
        return if (p.start != start) p.copy(start = start) else p
    }

    /** Full metadata of a film or episode, with versions, parts, streams and intro/credits markers. */
    fun metadata(ratingKey: String): PlexItem =
        PlexParser.items(PlexParser.container(get("/library/metadata/$ratingKey", mapOf("includeMarkers" to 1)))).firstOrNull()
            ?: throw PlexHttpException(404, "Plex returned no metadata for item $ratingKey")

    /**
     * Every episode of a show, in order (season by season, specials first as Plex lists them), with
     * their watched state. Read page by page, at most [limit] episodes.
     */
    fun episodes(showRatingKey: String, limit: Int = 3_000): List<PlexItem> {
        val all = mutableListOf<PlexItem>()
        var start = 0
        while (all.size < limit) {
            val p = page("/library/metadata/$showRatingKey/allLeaves", start, 200)
            all += p.items
            if (!p.hasMore || p.returned == 0) break
            start = p.start + p.returned
        }
        return all.filter { it.type == "episode" }
    }

    /**
     * "More like this": the films in the server's related hubs for [ratingKey] (similar films,
     * more by the director, more with the cast), in hub order, without the film itself.
     * Servers without the endpoint (404/400) give an empty list.
     */
    fun related(ratingKey: String, limit: Int = 20): List<PlexItem> = try {
        PlexParser.hubs(get("/library/metadata/$ratingKey/related", mapOf("count" to limit)))
            .flatMap { it.items }
            .filter { it.type == "movie" && it.ratingKey != ratingKey && it.ratingKey.isNotEmpty() }
            .distinctBy { it.ratingKey }
            .take(limit)
    } catch (e: PlexHttpException) {
        if (e.code != 404 && e.code != 400) throw e
        emptyList()
    }

    fun search(query: String, limit: Int = 30): List<PlexHub> =
        PlexParser.hubs(get("/hubs/search", mapOf("query" to query, "limit" to limit, "includeCollections" to 1)))
            .filter { it.items.isNotEmpty() }

    /** Films and episodes in progress. Uses the hub on current servers and On Deck on older ones. */
    fun continueWatching(size: Int = 24): List<PlexItem> = try {
        PlexParser.items(PlexParser.container(get("/hubs/continueWatching/items", mapOf("X-Plex-Container-Start" to 0, "X-Plex-Container-Size" to size))))
    } catch (e: PlexHttpException) {
        if (e.code != 404 && e.code != 400) throw e
        page("/library/onDeck", 0, size).items
    }

    fun recentlyAdded(size: Int = 24): List<PlexItem> = page("/library/recentlyAdded", 0, size).items

    /**
     * Playback progress, as every Plex player reports it. The server stores the resume point,
     * shows the session on its dashboard, and marks the item watched past its threshold (90 %).
     */
    fun timeline(ratingKey: String, state: String, timeMs: Long, durationMs: Long?) {
        PlexHttp.request(
            "GET",
            url(
                "/:/timeline",
                mapOf(
                    "ratingKey" to ratingKey, "key" to "/library/metadata/$ratingKey", "state" to state,
                    "time" to timeMs.coerceAtLeast(0), "duration" to durationMs, "hasMDE" to 1,
                ),
            ),
            headers, readTimeoutMs = 5_000, connectTimeoutMs = 3_000,
        )
    }

    fun setWatched(ratingKey: String, watched: Boolean) {
        get(if (watched) "/:/scrobble" else "/:/unscrobble", mapOf("identifier" to "com.plexapp.plugins.library", "key" to ratingKey))
    }

    /** Saves the chosen audio / subtitle track for this file on the server (0 = subtitles off). */
    fun selectStreams(partId: Long, audioStreamId: Long? = null, subtitleStreamId: Long? = null) {
        PlexHttp.request(
            "PUT",
            url("/library/parts/$partId", mapOf("audioStreamID" to audioStreamId, "subtitleStreamID" to subtitleStreamId, "allParts" to 1)),
            headers,
        )
    }

    /**
     * The bytes of a subtitle file kept beside the film, as stored (no conversion). The token
     * travels as a header to this server only. Refused for anything but `/library/streams/<id>`.
     */
    fun subtitleFile(stream: PlexStream, maxBytes: Int = 8 * 1024 * 1024): ByteArray {
        PlexSubtitleUrl.problem(stream.key)?.let { throw IllegalArgumentException(it) }
        return PlexHttp.request("GET", baseUrl + stream.key, headers + ("Accept" to "*/*"), maxBytes = maxBytes).body
    }

    /**
     * Artwork shrunk by the server to [widthPx] wide ([PlexImageResize]), or null when [path]
     * isn't this server's own artwork. Throws when the server can't shrink it.
     */
    fun resizedImageBytes(path: String, widthPx: Int, maxBytes: Int = 4 * 1024 * 1024): ByteArray? {
        val request = PlexImageResize.request(path, widthPx) ?: return null
        return PlexHttp.request("GET", baseUrl + request, headers + ("Accept" to "image/*"), connectTimeoutMs = 4_000, readTimeoutMs = 8_000, maxBytes = maxBytes).body
    }

    /** Artwork bytes from the image's own URL, full size. The token goes only to this server. */
    fun imageBytes(path: String, maxBytes: Int = 8 * 1024 * 1024): ByteArray {
        val absolute = path.startsWith("http://", true) || path.startsWith("https://", true)
        val target = if (absolute) path else url(path)
        val sameServer = !absolute || runCatching { HttpRedirects.sameServer(URL(path), URL(baseUrl)) }.getOrDefault(false)
        return PlexHttp.request("GET", target, if (sameServer) headers else mapOf("Accept" to "image/*"), connectTimeoutMs = 4_000, readTimeoutMs = 8_000, maxBytes = maxBytes).body
    }

    /**
     * The stream for one part of one version. The URL is the part file itself; the token travels
     * as a request header so it never appears in a URL, log line or diagnostic export.
     */
    fun resolve(item: PlexItem, media: PlexMedia, part: PlexPart): Resolution {
        val candidates = item.media.flatMap { m ->
            m.parts.map { p ->
                val problem = PlexPartUrl.problem(p.key)
                ResourceCandidate(
                    resource(p, m),
                    accepted = problem == null,
                    reason = problem ?: "Plex part file${if (p.id == part.id) " (chosen)" else ""}: ${m.label}",
                    score = if (p.id == part.id) 1 else 0,
                )
            }
        }
        val title = item.fullTitle
        PlexPartUrl.problem(part.key)?.let { reason ->
            DiagnosticsLog.e("plex", "Part rejected: $reason", mapOf("item" to title))
            return Resolution.Rejected(title, reason, candidates)
        }
        val res = resource(part, media)
        DiagnosticsLog.i(
            "plex", "Selected part",
            mapOf(
                "item" to title, "server" to name, "connection" to connection.label, "part" to part.key,
                "file" to part.fileName, "size" to part.size, "version" to media.label,
            ),
        )
        return Resolution.Ok(
            ResolvedMedia(
                title = title,
                url = res.url,
                requestHeaders = headers - "Accept",
                providerName = "Plex · $name (${connection.label})",
                resource = res,
                evidence = OriginalEvidence.PLEX_PART,
                candidates = candidates,
            ),
        )
    }

    private fun resource(part: PlexPart, media: PlexMedia): MediaResource {
        val container = part.container.ifEmpty { media.container }
        return MediaResource(
            url = url(part.key),
            protocolInfo = "http-get:*:${mimeFor(container)}:*",
            size = part.size,
            duration = (part.durationMs ?: media.durationMs)?.let { ms ->
                val s = ms / 1000
                "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
            },
            // MediaResource carries DLNA's bytes per second.
            bitrate = media.bitrateKbps?.let { it * 1000L / 8 },
            resolution = if (media.width != null && media.height != null) "${media.width}x${media.height}" else null,
            audioChannels = media.audioChannels,
            sampleFrequency = null,
        )
    }

    private fun mimeFor(container: String): String = when (container.lowercase()) {
        "mkv" -> "video/x-matroska"
        "mp4", "m4v", "mov" -> "video/mp4"
        "ts", "m2ts", "mpegts" -> "video/mp2t"
        "avi" -> "video/x-msvideo"
        "webm" -> "video/webm"
        else -> "application/octet-stream"
    }
}
