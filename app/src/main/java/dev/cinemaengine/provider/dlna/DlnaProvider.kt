package dev.cinemaengine.provider.dlna

import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.provider.BrowsePage
import dev.cinemaengine.provider.MediaEntry
import dev.cinemaengine.provider.MediaProvider
import dev.cinemaengine.provider.ResolvedMedia
import dev.cinemaengine.provider.Resolution
import dev.cinemaengine.provider.ResourceSelector

/** [MediaProvider] backed by a UPnP/DLNA MediaServer (e.g. Plex Media Server's DLNA server). */
class DlnaProvider(val device: DlnaDevice) : MediaProvider {
    private val cds = ContentDirectory(device.contentDirectoryControlUrl, device.contentDirectoryType)

    override val id: String get() = device.udn
    override val displayName: String get() = device.friendlyName
    override val detail: String get() = listOf(device.modelName, device.host).filter { it.isNotBlank() }.joinToString(" · ")
    override val rootId: String = "0"

    override fun browse(containerId: String, start: Int, count: Int): BrowsePage {
        val r = cds.browse(containerId, start, count)
        return BrowsePage(containerId, r.entries, start, r.returned, r.total)
    }

    override fun resolve(item: MediaEntry.Item): Resolution {
        val candidates = ResourceSelector.evaluate(item.resources)
        candidates.forEach { c ->
            DiagnosticsLog.i(
                "dlna", "Resource candidate",
                mapOf(
                    "item" to item.title, "accepted" to c.accepted, "reason" to c.reason, "url" to c.resource.url,
                    "protocolInfo" to c.resource.protocolInfo, "size" to c.resource.size,
                ),
            )
        }
        val chosen = ResourceSelector.choose(candidates)
            ?: return Resolution.Rejected(
                item.title,
                if (item.resources.isEmpty()) "The server lists no streamable resource for this item."
                else "Every resource for this item is transcoded or unusable; the original file is not offered.",
                candidates,
            )
        val evidence = ResourceSelector.evidenceFor(chosen)
        DiagnosticsLog.i(
            "dlna", "Selected resource",
            mapOf("item" to item.title, "url" to chosen.resource.url, "evidence" to evidence.name, "reason" to chosen.reason),
        )
        return Resolution.Ok(
            ResolvedMedia(
                title = item.title,
                url = chosen.resource.url,
                // DLNA streaming mode; servers that care use it to pick unthrottled delivery.
                requestHeaders = mapOf("transferMode.dlna.org" to "Streaming"),
                providerName = device.friendlyName,
                resource = chosen.resource,
                evidence = evidence,
                candidates = candidates,
            ),
        )
    }
}
