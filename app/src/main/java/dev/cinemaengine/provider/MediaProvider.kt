package dev.cinemaengine.provider

import dev.cinemaengine.engine.source.HttpMediaSource
import dev.cinemaengine.engine.source.MediaSource

/**
 * A browsable source of media (a DLNA server). The native Plex API (`provider/plex`) has its own
 * richer browse model but hands the engine the same [ResolvedMedia] and [MediaSource].
 *
 * Providers only browse and decide *which URL* to stream. Streaming itself goes through
 * [MediaSource], so the playback engine never depends on a provider. All calls block and
 * must run off the main thread; every network call has a finite timeout.
 */
interface MediaProvider {
    val id: String
    val displayName: String
    /** One line for the UI, e.g. "Plex Media Server · 192.168.1.10". */
    val detail: String
    val rootId: String

    fun browse(containerId: String, start: Int, count: Int): BrowsePage

    /** Picks the stream for an item. Never returns a resource known to be transcoded. */
    fun resolve(item: MediaEntry.Item): Resolution

    fun openSource(media: ResolvedMedia): MediaSource = HttpMediaSource(media.url, media.requestHeaders)
}

sealed interface MediaEntry {
    val id: String
    val title: String

    data class Container(
        override val id: String,
        override val title: String,
        val childCount: Int?,
        val upnpClass: String,
    ) : MediaEntry

    data class Item(
        override val id: String,
        override val title: String,
        val upnpClass: String,
        val resources: List<MediaResource>,
    ) : MediaEntry {
        val isPlayable: Boolean get() = upnpClass.startsWith("object.item.videoItem") || upnpClass.startsWith("object.item.audioItem")
        val primaryDuration: String? get() = resources.firstNotNullOfOrNull { it.duration }
    }
}

data class BrowsePage(
    val containerId: String,
    val entries: List<MediaEntry>,
    val start: Int,
    val returned: Int,
    /** Total children reported by the server; 0 when the server does not say. */
    val total: Int,
) {
    val hasMore: Boolean get() = if (total > 0) start + returned < total else returned > 0 && returned >= REQUEST_PAGE_SIZE

    companion object {
        const val REQUEST_PAGE_SIZE = 50
    }
}

/** One `<res>` element of a DLNA item (or the equivalent from another provider). */
data class MediaResource(
    val url: String,
    val protocolInfo: String,
    val size: Long?,
    val duration: String?,
    val bitrate: Long?,
    val resolution: String?,
    val audioChannels: Int?,
    val sampleFrequency: Int?,
) {
    private val parts = protocolInfo.split(':', limit = 4)
    val protocol: String get() = parts.getOrElse(0) { "" }
    val mimeType: String get() = parts.getOrElse(2) { "" }
    val dlna: DlnaFlags get() = DlnaFlags.parse(parts.getOrElse(3) { "" })
}

/** The DLNA fourth field of protocolInfo (also used by the contentFeatures.dlna.org header). */
data class DlnaFlags(
    val profile: String?,
    /** DLNA.ORG_OP: "ab" where a = time-seek, b = byte-range seek. */
    val operations: String?,
    /** DLNA.ORG_CI: 0 = original content, 1 = converted (transcoded) by the server. */
    val conversionIndicator: Int?,
    val flags: String?,
) {
    val byteSeek: Boolean? get() = operations?.takeIf { it.length == 2 }?.let { it[1] == '1' }

    companion object {
        fun parse(field: String): DlnaFlags {
            val map = field.split(';').mapNotNull { p ->
                val i = p.indexOf('=')
                if (i <= 0) null else p.substring(0, i).trim().uppercase() to p.substring(i + 1).trim()
            }.toMap()
            return DlnaFlags(
                profile = map["DLNA.ORG_PN"],
                operations = map["DLNA.ORG_OP"],
                conversionIndicator = map["DLNA.ORG_CI"]?.toIntOrNull(),
                flags = map["DLNA.ORG_FLAGS"],
            )
        }
    }
}

/** How sure we are that the chosen stream is the untouched original file. */
enum class OriginalEvidence(val label: String) {
    DECLARED_ORIGINAL("Server declares this resource unconverted (DLNA.ORG_CI=0)"),
    UNVERIFIED("Server does not state whether this is the original file"),
    DIRECT_URL("Direct URL: the server's delivery cannot be verified in advance"),
    PLEX_PART("Plex part file: the server's original file, served byte for byte (no transcode endpoint)"),
}

data class ResolvedMedia(
    val title: String,
    val url: String,
    val requestHeaders: Map<String, String>,
    val providerName: String,
    val resource: MediaResource?,
    val evidence: OriginalEvidence,
    val candidates: List<ResourceCandidate>,
) {
    /** Headers can carry a Plex token: never print them. */
    override fun toString(): String = "ResolvedMedia($title, $providerName, ${evidence.name}, headers=${requestHeaders.keys})"
}

sealed interface Resolution {
    data class Ok(val media: ResolvedMedia) : Resolution
    data class Rejected(val title: String, val reason: String, val candidates: List<ResourceCandidate>) : Resolution
}

data class ResourceCandidate(val resource: MediaResource, val accepted: Boolean, val reason: String, val score: Int)
