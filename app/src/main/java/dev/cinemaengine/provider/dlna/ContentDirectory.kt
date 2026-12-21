package dev.cinemaengine.provider.dlna

import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.source.HttpMediaSource
import dev.cinemaengine.provider.MediaEntry
import dev.cinemaengine.provider.MediaResource
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class BrowseResult(val entries: List<MediaEntry>, val returned: Int, val total: Int, val updateId: String?)

/** UPnP ContentDirectory client: SOAP Browse (BrowseDirectChildren) + DIDL-Lite parsing. */
class ContentDirectory(
    private val controlUrl: String,
    private val serviceType: String = "urn:schemas-upnp-org:service:ContentDirectory:1",
    private val timeoutMs: Int = 10_000,
) {
    fun browse(objectId: String, start: Int, count: Int): BrowseResult {
        val body = browseRequest(serviceType, objectId, start, count)
        val t0 = System.nanoTime()
        val conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            setRequestProperty("SOAPACTION", "\"$serviceType#Browse\"")
            setRequestProperty("User-Agent", HttpMediaSource.USER_AGENT)
        }
        try {
            val bytes = body.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val response = stream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (code !in 200..299) {
                val fault = parseFault(response)
                DiagnosticsLog.e("dlna", "Browse failed", mapOf("objectId" to objectId, "status" to code, "fault" to fault, "ms" to ms))
                throw IOException("ContentDirectory Browse failed: HTTP $code${fault?.let { " ($it)" } ?: ""}")
            }
            val result = parseBrowseResponse(response)
            DiagnosticsLog.i(
                "dlna", "Browse",
                mapOf(
                    "objectId" to objectId, "start" to start, "requested" to count, "status" to code,
                    "returned" to result.returned, "total" to result.total, "bytes" to response.length, "ms" to ms,
                ),
            )
            return result
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        fun browseRequest(serviceType: String, objectId: String, start: Int, count: Int): String =
            """<?xml version="1.0" encoding="utf-8"?>""" +
                """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""" +
                """<s:Body><u:Browse xmlns:u="$serviceType">""" +
                "<ObjectID>${Xml.escape(objectId)}</ObjectID>" +
                "<BrowseFlag>BrowseDirectChildren</BrowseFlag>" +
                "<Filter>*</Filter>" +
                "<StartingIndex>$start</StartingIndex>" +
                "<RequestedCount>$count</RequestedCount>" +
                "<SortCriteria></SortCriteria>" +
                "</u:Browse></s:Body></s:Envelope>"

        fun parseBrowseResponse(xml: String): BrowseResult {
            val root = Xml.parse(xml).documentElement
            val resp = Xml.descendants(root, "BrowseResponse").firstOrNull()
                ?: throw IOException("Not a BrowseResponse")
            val didl = Xml.text(resp, "Result") ?: ""
            val entries = if (didl.isBlank()) emptyList() else parseDidl(didl)
            return BrowseResult(
                entries = entries,
                returned = Xml.text(resp, "NumberReturned")?.toIntOrNull() ?: entries.size,
                total = Xml.text(resp, "TotalMatches")?.toIntOrNull() ?: 0,
                updateId = Xml.text(resp, "UpdateID"),
            )
        }

        fun parseFault(xml: String): String? = runCatching {
            val root = Xml.parse(xml).documentElement
            val err = Xml.descendants(root, "UPnPError").firstOrNull() ?: return null
            "UPnP error ${Xml.text(err, "errorCode")}: ${Xml.text(err, "errorDescription") ?: ""}"
        }.getOrNull()

        /** Parses DIDL-Lite into containers and items, keeping every <res>. */
        fun parseDidl(didl: String): List<MediaEntry> {
            val root = Xml.parse(didl).documentElement
            val out = mutableListOf<MediaEntry>()
            for (e in Xml.children(root)) {
                val id = e.getAttribute("id")
                val title = Xml.text(e, "title") ?: "(untitled)"
                val cls = Xml.text(e, "class") ?: ""
                when (Xml.localName(e)) {
                    "container" -> out += MediaEntry.Container(id, title, e.getAttribute("childCount").toIntOrNull(), cls)
                    "item" -> out += MediaEntry.Item(
                        id, title, cls,
                        Xml.children(e, "res").map { r ->
                            MediaResource(
                                url = r.textContent.trim(),
                                protocolInfo = r.getAttribute("protocolInfo"),
                                size = r.getAttribute("size").toLongOrNull(),
                                duration = r.getAttribute("duration").ifBlank { null },
                                bitrate = r.getAttribute("bitrate").toLongOrNull(),
                                resolution = r.getAttribute("resolution").ifBlank { null },
                                audioChannels = r.getAttribute("nrAudioChannels").toIntOrNull(),
                                sampleFrequency = r.getAttribute("sampleFrequency").toIntOrNull(),
                            )
                        }.filter { it.url.isNotEmpty() },
                    )
                }
            }
            return out
        }
    }
}
