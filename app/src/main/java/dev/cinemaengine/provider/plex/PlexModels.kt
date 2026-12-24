package dev.cinemaengine.provider.plex

import dev.cinemaengine.engine.audio.AudioCodecKey
import dev.cinemaengine.engine.audio.AudioTrackName
import org.json.JSONArray
import org.json.JSONObject

/*
 * Plex Media Server and plex.tv data, parsed from the JSON the API returns with
 * `Accept: application/json`. Only the fields CinemaEngine uses are kept. Plex is loose about
 * types (ids and numbers sometimes arrive as strings, booleans as 0/1), so every read goes
 * through the tolerant helpers at the bottom of this file.
 */

data class PlexSection(val key: String, val type: String, val title: String) {
    /** Movie and TV libraries are playable here; music and photo libraries are not. */
    val supported: Boolean get() = type == "movie" || type == "show"
}

data class PlexStream(
    val id: Long,
    /** 1 = video, 2 = audio, 3 = subtitle. */
    val streamType: Int,
    /** Index of the stream in the container (FFmpeg's stream index for Matroska and MP4). */
    val index: Int?,
    val codec: String,
    val displayTitle: String,
    val extendedDisplayTitle: String,
    val language: String,
    val languageCode: String,
    val title: String,
    val channels: Int?,
    val audioChannelLayout: String,
    val bitrateKbps: Int?,
    val samplingRate: Int?,
    val profile: String,
    val selected: Boolean,
    val default: Boolean,
    val forced: Boolean,
    val doviProfile: Int?,
    val doviLevel: Int?,
    val doviBlPresent: Boolean?,
    val doviElPresent: Boolean?,
    val colorTrc: String,
    val bitDepth: Int?,
    val width: Int?,
    val height: Int?,
    val frameRate: Double?,
    /** For a subtitle file beside the film (not in it): its address on the server, "/library/streams/<id>". */
    val key: String = "",
) {
    /** A subtitle in its own file beside the film, which Plex serves at [key]. */
    val isExternal: Boolean get() = isSubtitle && key.isNotEmpty()

    val isVideo: Boolean get() = streamType == 1
    val isAudio: Boolean get() = streamType == 2
    val isSubtitle: Boolean get() = streamType == 3

    val label: String get() = extendedDisplayTitle.ifEmpty { displayTitle }.ifEmpty { "$codec #${index ?: id}" }

    private val allText: String get() = "$displayTitle $extendedDisplayTitle $title".lowercase()

    /** Atmos or DTS:X named in Plex's metadata. Unconfirmed: the engine checks the bitstream itself. */
    val mentionsAtmos: Boolean get() = isAudio && "atmos" in allText
    val mentionsDtsX: Boolean get() = isAudio && ("dts:x" in allText || "dts-x" in allText || "dtsx" in allText)

    /**
     * The name in the audio menus, e.g. "Eng AC3 5.1" or "Eng TrueHD Atmos" ([AudioTrackName]).
     * Atmos and DTS:X come from Plex's own wording here (unconfirmed; the engine checks the bitstream).
     */
    val menuName: String get() {
        val key = when (PlexStreamMap.family(codec)) {
            "ac3" -> AudioCodecKey.AC3
            "eac3" -> if (mentionsAtmos) AudioCodecKey.EAC3_JOC else AudioCodecKey.EAC3
            "truehd", "mlp" -> if (mentionsAtmos) AudioCodecKey.TRUEHD_ATMOS else AudioCodecKey.TRUEHD
            "dts" -> when {
                profile.equals("x", true) || mentionsDtsX -> AudioCodecKey.DTS_X
                profile.equals("ma", true) -> AudioCodecKey.DTS_HD_MA
                profile.equals("hra", true) -> AudioCodecKey.DTS_HD_HRA
                else -> AudioCodecKey.DTS
            }
            "aac" -> AudioCodecKey.AAC
            "pcm" -> AudioCodecKey.LPCM
            else -> AudioCodecKey.OTHER
        }
        return AudioTrackName.of(languageCode.ifEmpty { language }, key, codec, channels, audioChannelLayout)
    }

    /** Audio format as Plex describes it, e.g. "DTS-HD MA 7.1" or "TrueHD 7.1". */
    val audioFormat: String get() {
        val name = when (PlexStreamMap.family(codec)) {
            "dts" -> when (profile.lowercase()) {
                "ma" -> "DTS-HD MA"
                "hra" -> "DTS-HD HRA"
                "x" -> "DTS:X"
                else -> "DTS"
            }
            "truehd" -> "TrueHD"
            "eac3" -> "E-AC3"
            "ac3" -> "AC3"
            "aac" -> "AAC"
            "pcm" -> "LPCM"
            else -> codec.uppercase()
        }
        return listOfNotNull(name, audioChannelLayout.ifEmpty { channels?.let { PlexMedia.channelsLabel(it) } }).joinToString(" ")
    }

    /** HDR format as Plex describes it. */
    val hdrLabel: String get() = when {
        doviProfile != null -> "Dolby Vision P$doviProfile" + when {
            doviElPresent == true -> " (with enhancement layer)"
            else -> ""
        }
        colorTrc == "smpte2084" -> "HDR10"
        colorTrc == "arib-std-b67" -> "HLG"
        else -> "SDR"
    }
}

data class PlexPart(
    val id: Long,
    /** e.g. `/library/parts/1234/1700000000/file.mkv`: the original file. */
    val key: String,
    val file: String,
    val size: Long?,
    val container: String,
    val durationMs: Long?,
    val streams: List<PlexStream>,
) {
    val fileName: String get() = file.substringAfterLast('/').substringAfterLast('\\').ifEmpty { key.substringAfterLast('/') }
    val audio: List<PlexStream> get() = streams.filter { it.isAudio }
    val subtitles: List<PlexStream> get() = streams.filter { it.isSubtitle }
    val video: PlexStream? get() = streams.firstOrNull { it.isVideo }
}

data class PlexMedia(
    val id: Long,
    val durationMs: Long?,
    val bitrateKbps: Int?,
    val width: Int?,
    val height: Int?,
    val videoResolution: String,
    val videoCodec: String,
    val videoFrameRate: String,
    val videoProfile: String,
    val audioCodec: String,
    val audioChannels: Int?,
    val container: String,
    val editionTitle: String,
    val parts: List<PlexPart>,
) {
    /** The picture size of this version, measured ("4K", "1080p", "720p", "480p", "SD"; "" if unknown): see [resolutionName]. */
    val resolution: String get() = parts.firstOrNull()?.video.let { v -> resolutionName(v?.width ?: width, v?.height ?: height, videoResolution) }

    val totalSize: Long? get() = parts.mapNotNull { it.size }.takeIf { it.size == parts.size && it.isNotEmpty() }?.sum()

    /** e.g. "4K · HEVC · TRUEHD 7.1 · MKV · 58.2 GB · 62.1 Mb/s". */
    val label: String get() = listOfNotNull(
        editionTitle.takeIf { it.isNotEmpty() },
        resolution.takeIf { it.isNotEmpty() },
        videoCodec.uppercase().takeIf { it.isNotEmpty() },
        listOfNotNull(audioCodec.uppercase().takeIf { it.isNotEmpty() }, audioChannels?.let { channelsLabel(it) }).joinToString(" ").takeIf { it.isNotEmpty() },
        container.uppercase().takeIf { it.isNotEmpty() },
        totalSize?.let { formatBytes(it) },
        bitrateKbps?.let { "%.1f Mb/s".format(it / 1000.0) },
        if (parts.size > 1) "${parts.size} files" else null,
    ).joinToString("  ·  ")

    companion object {
        /**
         * "4K", "1080p", "720p", "480p"/"576p" or "SD" from the picture's real width and height, so a
         * 1080p file is never called 4K whatever its label says. By width, so a 2.39:1 crop (3840×1600)
         * is still 4K and 1920×800 is 1080p ([PlexVersions.resolutionTier]). Falls back to Plex's
         * [label] ("4k", "1080", "sd") only when the size is unknown; "" when nothing is known.
         */
        fun resolutionName(width: Int?, height: Int?, label: String): String {
            val tier = PlexVersions.resolutionTier(width, height, label)
            return when (tier) {
                4 -> "4K"
                3 -> "1080p"
                2 -> "720p"
                1 -> when {
                    (height ?: 0) > 0 -> when {
                        height!! >= 540 -> "576p"
                        height >= 360 || (width ?: 0) >= 640 -> "480p"
                        else -> "SD"
                    }
                    label.toIntOrNull() != null -> "${label}p"
                    else -> "SD"
                }
                else -> ""
            }
        }

        fun channelsLabel(ch: Int): String = when (ch) {
            8 -> "7.1"
            6 -> "5.1"
            2 -> "2.0"
            1 -> "1.0"
            else -> "${ch}ch"
        }
    }
}

data class PlexItem(
    val ratingKey: String,
    /** Where the item leads: its children for shows, seasons and collections, itself for films. */
    val key: String,
    val type: String,
    val title: String,
    val parentTitle: String,
    val grandparentTitle: String,
    val index: Int?,
    val parentIndex: Int?,
    val year: Int?,
    val summary: String,
    val tagline: String,
    val thumb: String,
    val art: String,
    val parentThumb: String,
    val grandparentThumb: String,
    val grandparentArt: String,
    val durationMs: Long?,
    val viewOffsetMs: Long?,
    val viewCount: Int?,
    val leafCount: Int?,
    val viewedLeafCount: Int?,
    val childCount: Int?,
    val contentRating: String,
    val studio: String,
    val originallyAvailableAt: String,
    val genres: List<String>,
    val directors: List<String>,
    val media: List<PlexMedia>,
    /** Full metadata only (`/library/metadata/<id>`); list entries leave these empty. */
    val writers: List<String> = emptyList(),
    val cast: List<PlexPerson> = emptyList(),
    val ratings: List<PlexRating> = emptyList(),
    /** The film's title as a transparent picture (Plex's `clearLogo`), or empty. */
    val logo: String = "",
    /** An episode's season and show (a season's show is its [parentRatingKey]); empty when not given. */
    val parentRatingKey: String = "",
    val grandparentRatingKey: String = "",
    /** Intro and credits markers (full metadata asked with `includeMarkers=1`); empty when the server has none. */
    val markers: List<PlexMarker> = emptyList(),
) {
    /** Films and episodes open a detail page and play; everything else is browsed into. */
    val isPlayable: Boolean get() = type == "movie" || type == "episode" || type == "clip"

    val watched: Boolean get() = when {
        leafCount != null && viewedLeafCount != null && leafCount > 0 -> viewedLeafCount >= leafCount
        else -> (viewCount ?: 0) > 0
    }

    /** Fraction played (0..1) when there's a resume point. */
    val progress: Float? get() {
        val off = viewOffsetMs ?: return null
        val dur = durationMs ?: return null
        return if (off > 0 && dur > 0) (off.toFloat() / dur).coerceIn(0f, 1f) else null
    }

    /** Title for lists: "Show · S1E3 · Episode title" for episodes. */
    val fullTitle: String get() = when (type) {
        "episode" -> listOfNotNull(
            grandparentTitle.takeIf { it.isNotEmpty() },
            episodeCode,
            title,
        ).joinToString("  ·  ")
        "season" -> if (parentTitle.isNotEmpty()) "$parentTitle  ·  $title" else title
        else -> title
    }

    /**
     * An episode's own name for display: its title, unless that is missing or only the file's name
     * (Plex falls back to it for unmatched files), then "Episode N".
     */
    val episodeName: String get() {
        val t = title.trim()
        val files = media.flatMap { m -> m.parts.map { it.fileName } }
        val looksLikeFile = FILE_NAME.containsMatchIn(t) || files.any { it.isNotEmpty() && (it == t || it.substringBeforeLast('.') == t) }
        return if (t.isNotEmpty() && !looksLikeFile) t else index?.let { "Episode $it" } ?: t.replace(FILE_NAME, "")
    }

    val episodeCode: String? get() = if (type == "episode" && parentIndex != null && index != null) "S${parentIndex}E$index" else null

    /** Poster-shaped artwork: an episode or season shows its show's poster in poster grids. */
    val posterPath: String get() = when (type) {
        "episode" -> grandparentThumb.ifEmpty { parentThumb }.ifEmpty { thumb }
        "season" -> thumb.ifEmpty { parentThumb }
        else -> thumb
    }

    val backdropPath: String get() = art.ifEmpty { grandparentArt }

    private companion object {
        val FILE_NAME = Regex("""\.(mkv|mp4|m4v|avi|ts|m2ts|mov|webm|wmv|mpg|mpeg)$""", RegexOption.IGNORE_CASE)
    }
}

/**
 * A stretch of an episode or film the server detected: [type] is "intro" or "credits"; [final] marks
 * the credits that run to the end (a show can have credits mid-episode too). Times from the file's start.
 */
data class PlexMarker(val type: String, val startMs: Long, val endMs: Long, val final: Boolean)

/** One cast member: [thumb] is usually an absolute URL on Plex's image service, not on the server. */
data class PlexPerson(val name: String, val role: String, val thumb: String)

/**
 * A critics' or audience score as Plex gives it: [source] from the image name
 * (`imdb://image.rating`, `rottentomatoes://image.rating.ripe`...), [value] out of 10.
 */
data class PlexRating(val source: String, val audience: Boolean, val value: Double, val image: String) {
    /** "IMDb 7.4", "Rotten Tomatoes 89%", "Audience 71%" (Rotten Tomatoes' audience score), "TMDB 7.2". */
    val label: String get() = when (source) {
        "imdb" -> "IMDb"
        "rottentomatoes" -> if (audience) "Audience" else "Rotten Tomatoes"
        "themoviedb" -> "TMDB"
        else -> if (audience) "Audience" else "Critics"
    }
    val valueText: String get() = if (source == "rottentomatoes") "%.0f%%".format(value * 10) else "%.1f".format(value)
}

data class PlexPage(val items: List<PlexItem>, val start: Int, val returned: Int, val total: Int?) {
    val hasMore: Boolean get() = if (total != null) start + returned < total else returned > 0
}

data class PlexHub(val title: String, val type: String, val items: List<PlexItem>)

data class PlexPin(val id: Long, val code: String, val expiresInSec: Int, val authToken: String?)

/** The signed-in account. Only the display name is kept: no e-mail or other personal fields. */
data class PlexUser(val username: String, val title: String) {
    val displayName: String get() = title.ifEmpty { username }
}

/** Basic server facts from `/identity` (no sign-in needed) or `/` (signed in). */
data class PlexIdentity(val machineId: String, val version: String, val name: String)

data class PlexConnection(
    val uri: String,
    val local: Boolean,
    val relay: Boolean,
    /** Where this address came from: plex.tv, GDM (LAN discovery), manual. */
    val source: String,
) {
    val isHttps: Boolean get() = uri.startsWith("https", ignoreCase = true)
    val label: String get() = buildString {
        append(if (local) "local" else "remote")
        append(if (isHttps) " HTTPS" else " HTTP")
        if (relay) append(" relay")
        append(" ($source)")
    }

    companion object {
        /** [source] of an address that only LAN discovery gave: unproven, see [PlexTrust]. */
        const val GDM = "GDM"
    }
}

/** A server as known from plex.tv, GDM or a manual address, before connecting. */
data class PlexServerRecord(
    val machineId: String,
    val name: String,
    val version: String,
    /** Null when unknown (found by GDM or address only). */
    val owned: Boolean?,
    /** The server's own token for this account (shared servers use one that differs from the account token). */
    val accessToken: String?,
    val httpsRequired: Boolean,
    val connections: List<PlexConnection>,
    /** plex.tv lists this server for the signed-in account: only then is it sent a token ([PlexTrust]). */
    val inAccount: Boolean = false,
) {
    override fun toString(): String = "PlexServerRecord($name, $machineId, inAccount=$inAccount, owned=$owned, connections=${connections.map { it.label }})"
}

object PlexParser {

    fun container(json: String): JSONObject = JSONObject(json).optJSONObject("MediaContainer") ?: JSONObject()

    fun sections(json: String): List<PlexSection> =
        container(json).arr("Directory").objects().map { d ->
            PlexSection(key = d.str("key"), type = d.str("type"), title = d.str("title"))
        }

    /** Items of a MediaContainer: `Metadata` (films, episodes...) or `Directory` (older servers' seasons). */
    fun items(c: JSONObject): List<PlexItem> =
        (c.arr("Metadata").objects() + c.arr("Directory").objects()).map(::item).filter { it.ratingKey.isNotEmpty() || it.key.isNotEmpty() }

    fun page(json: String, start: Int): PlexPage {
        val c = container(json)
        val items = items(c)
        val total = c.intOrNull("totalSize")
        return PlexPage(items, c.intOrNull("offset") ?: start, items.size, total)
    }

    fun hubs(json: String): List<PlexHub> =
        container(json).arr("Hub").objects().map { h ->
            PlexHub(title = h.str("title"), type = h.str("type"), items = items(h))
        }

    fun item(o: JSONObject): PlexItem = PlexItem(
        ratingKey = o.str("ratingKey"),
        key = o.str("key"),
        type = o.str("type"),
        title = o.str("title"),
        parentTitle = o.str("parentTitle"),
        grandparentTitle = o.str("grandparentTitle"),
        index = o.intOrNull("index"),
        parentIndex = o.intOrNull("parentIndex"),
        year = o.intOrNull("year"),
        summary = o.str("summary"),
        tagline = o.str("tagline"),
        thumb = o.str("thumb"),
        art = o.str("art"),
        parentThumb = o.str("parentThumb"),
        grandparentThumb = o.str("grandparentThumb"),
        grandparentArt = o.str("grandparentArt"),
        durationMs = o.longOrNull("duration"),
        viewOffsetMs = o.longOrNull("viewOffset"),
        viewCount = o.intOrNull("viewCount"),
        leafCount = o.intOrNull("leafCount"),
        viewedLeafCount = o.intOrNull("viewedLeafCount"),
        childCount = o.intOrNull("childCount"),
        contentRating = o.str("contentRating"),
        studio = o.str("studio"),
        originallyAvailableAt = o.str("originallyAvailableAt"),
        genres = o.arr("Genre").objects().map { it.str("tag") }.filter { it.isNotEmpty() },
        directors = o.arr("Director").objects().map { it.str("tag") }.filter { it.isNotEmpty() },
        media = o.arr("Media").objects().map(::media),
        writers = o.arr("Writer").objects().map { it.str("tag") }.filter { it.isNotEmpty() },
        cast = o.arr("Role").objects().mapNotNull { r ->
            r.str("tag").takeIf { it.isNotEmpty() }?.let { PlexPerson(it, r.str("role"), r.str("thumb")) }
        },
        ratings = ratings(o),
        logo = o.arr("Image").objects().firstOrNull { it.str("type") == "clearLogo" }?.str("url").orEmpty(),
        parentRatingKey = o.str("parentRatingKey"),
        grandparentRatingKey = o.str("grandparentRatingKey"),
        markers = o.arr("Marker").objects().mapNotNull { m ->
            val start = m.longOrNull("startTimeOffset") ?: return@mapNotNull null
            PlexMarker(m.str("type"), start, m.longOrNull("endTimeOffset") ?: start, m.optBoolean("final", false))
        },
    )

    /**
     * The `Rating` list of current servers; older ones give only the top-level critic
     * (`rating`, `ratingImage`) and audience (`audienceRating`, `audienceRatingImage`) pair.
     * Scores without a known source image are left out (there would be nothing to name them by).
     */
    fun ratings(o: JSONObject): List<PlexRating> {
        fun one(image: String, value: Double?, audience: Boolean): PlexRating? {
            val v = value?.takeIf { it > 0 && it <= 10 } ?: return null
            val source = image.substringBefore("://", "").ifEmpty { return null }
            return PlexRating(source, audience, v, image)
        }
        val list = o.arr("Rating").objects().mapNotNull { r -> one(r.str("image"), r.doubleOrNull("value"), r.str("type") == "audience") }
        val all = list.ifEmpty {
            listOfNotNull(
                one(o.str("ratingImage"), o.doubleOrNull("rating"), audience = false),
                one(o.str("audienceRatingImage"), o.doubleOrNull("audienceRating"), audience = true),
            )
        }
        // IMDb first, then Rotten Tomatoes critics and audience, then the rest; one of each.
        val order = listOf("imdb", "rottentomatoes", "themoviedb")
        return all.distinctBy { it.source to it.audience }
            .sortedWith(compareBy({ order.indexOf(it.source).let { i -> if (i < 0) order.size else i } }, { it.audience }))
    }

    fun media(o: JSONObject): PlexMedia = PlexMedia(
        id = o.longOrNull("id") ?: 0,
        durationMs = o.longOrNull("duration"),
        bitrateKbps = o.intOrNull("bitrate"),
        width = o.intOrNull("width"),
        height = o.intOrNull("height"),
        videoResolution = o.str("videoResolution"),
        videoCodec = o.str("videoCodec"),
        videoFrameRate = o.str("videoFrameRate"),
        videoProfile = o.str("videoProfile"),
        audioCodec = o.str("audioCodec"),
        audioChannels = o.intOrNull("audioChannels"),
        container = o.str("container"),
        editionTitle = o.str("editionTitle"),
        parts = o.arr("Part").objects().map(::part),
    )

    fun part(o: JSONObject): PlexPart = PlexPart(
        id = o.longOrNull("id") ?: 0,
        key = o.str("key"),
        file = o.str("file"),
        size = o.longOrNull("size"),
        container = o.str("container"),
        durationMs = o.longOrNull("duration"),
        streams = o.arr("Stream").objects().map(::stream),
    )

    fun stream(o: JSONObject): PlexStream = PlexStream(
        id = o.longOrNull("id") ?: 0,
        streamType = o.intOrNull("streamType") ?: 0,
        index = o.intOrNull("index"),
        codec = o.str("codec"),
        displayTitle = o.str("displayTitle"),
        extendedDisplayTitle = o.str("extendedDisplayTitle"),
        language = o.str("language"),
        languageCode = o.str("languageCode"),
        title = o.str("title"),
        channels = o.intOrNull("channels"),
        audioChannelLayout = o.str("audioChannelLayout").substringBefore('('),
        bitrateKbps = o.intOrNull("bitrate"),
        samplingRate = o.intOrNull("samplingRate"),
        profile = o.str("profile"),
        selected = o.bool("selected") ?: false,
        default = o.bool("default") ?: false,
        forced = o.bool("forced") ?: false,
        doviProfile = o.intOrNull("DOVIProfile")?.takeIf { o.bool("DOVIPresent") != false },
        doviLevel = o.intOrNull("DOVILevel"),
        doviBlPresent = o.bool("DOVIBLPresent"),
        doviElPresent = o.bool("DOVIELPresent"),
        colorTrc = o.str("colorTrc"),
        bitDepth = o.intOrNull("bitDepth"),
        width = o.intOrNull("width"),
        height = o.intOrNull("height"),
        frameRate = o.doubleOrNull("frameRate"),
        key = o.str("key"),
    )

    fun pin(json: String): PlexPin {
        val o = JSONObject(json)
        return PlexPin(
            id = o.longOrNull("id") ?: throw IllegalArgumentException("plex.tv returned a PIN without an id"),
            code = o.str("code"),
            expiresInSec = o.intOrNull("expiresIn") ?: 900,
            authToken = o.str("authToken").ifEmpty { null },
        )
    }

    fun user(json: String): PlexUser {
        val o = JSONObject(json)
        return PlexUser(username = o.str("username"), title = o.str("title"))
    }

    /** `/identity` or `/`: both carry machineIdentifier in the MediaContainer. */
    fun identity(json: String): PlexIdentity {
        val c = container(json)
        val id = c.str("machineIdentifier")
        if (id.isEmpty()) throw IllegalArgumentException("Not a Plex Media Server response (no machineIdentifier)")
        return PlexIdentity(machineId = id, version = c.str("version"), name = c.str("friendlyName"))
    }

    /** plex.tv `/api/v2/resources`: only devices that provide "server". */
    fun resources(json: String): List<PlexServerRecord> {
        val a = JSONArray(json)
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
            .filter { r -> r.str("provides").split(',').any { it.trim() == "server" } }
            .map { r ->
                PlexServerRecord(
                    machineId = r.str("clientIdentifier"),
                    name = r.str("name"),
                    version = r.str("productVersion"),
                    owned = r.bool("owned"),
                    accessToken = r.str("accessToken").ifEmpty { null },
                    httpsRequired = r.bool("httpsRequired") ?: false,
                    connections = r.arr("connections").objects().mapNotNull { c ->
                        val uri = c.str("uri").ifEmpty { return@mapNotNull null }
                        PlexConnection(uri.trimEnd('/'), local = c.bool("local") ?: false, relay = c.bool("relay") ?: false, source = "plex.tv")
                    } + r.arr("connections").objects().mapNotNull { c ->
                        // The plain-HTTP form of a local address, for networks whose DNS blocks *.plex.direct
                        // (DNS rebinding protection). Only offered when the server allows insecure connections.
                        val address = c.str("address")
                        val port = c.intOrNull("port") ?: 32400
                        if ((c.bool("local") ?: false) && !(c.bool("relay") ?: false) && address.isNotEmpty() && !address.contains(':') && !(r.bool("httpsRequired") ?: false)) {
                            PlexConnection("http://$address:$port", local = true, relay = false, source = "plex.tv")
                        } else null
                    },
                    inAccount = true,
                )
            }
            .filter { it.machineId.isNotEmpty() }
    }

    // ---------------------------------------------------------------- tolerant JSON helpers

    private fun JSONObject.str(k: String): String = if (has(k) && !isNull(k)) optString(k, "") else ""

    private fun JSONObject.arr(k: String): JSONArray = optJSONArray(k) ?: JSONArray()

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.longOrNull(k: String): Long? = when (val v = if (has(k) && !isNull(k)) opt(k) else null) {
        is Number -> v.toLong()
        is String -> v.trim().toLongOrNull() ?: v.trim().toDoubleOrNull()?.toLong()
        else -> null
    }

    private fun JSONObject.intOrNull(k: String): Int? = longOrNull(k)?.toInt()

    private fun JSONObject.doubleOrNull(k: String): Double? = when (val v = if (has(k) && !isNull(k)) opt(k) else null) {
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull()
        else -> null
    }

    private fun JSONObject.bool(k: String): Boolean? = when (val v = if (has(k) && !isNull(k)) opt(k) else null) {
        is Boolean -> v
        is Number -> v.toInt() != 0
        is String -> when (v.trim().lowercase()) {
            "1", "true" -> true
            "0", "false" -> false
            else -> null
        }
        else -> null
    }
}

fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.0f MB".format(bytes / (1L shl 20).toDouble())
    else -> "${bytes / 1024} KB"
}
