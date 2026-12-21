package dev.cinemaengine.provider.dlna

import dev.cinemaengine.engine.source.HttpMediaSource
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A UPnP MediaServer with a ContentDirectory service. */
data class DlnaDevice(
    val location: String,
    val udn: String,
    val friendlyName: String,
    val manufacturer: String,
    val modelName: String,
    val modelNumber: String,
    val deviceType: String,
    val contentDirectoryType: String,
    val contentDirectoryControlUrl: String,
    val server: String = "",
) {
    val host: String get() = runCatching { URL(location).host }.getOrDefault("?")
    val isPlex: Boolean get() = manufacturer.contains("Plex", true) || modelName.contains("Plex", true) || friendlyName.contains("Plex", true)
}

object DeviceDescription {
    const val CONTENT_DIRECTORY = "urn:schemas-upnp-org:service:ContentDirectory"

    /**
     * Parses a UPnP device description. Searches the root device and embedded devices for a
     * ContentDirectory service. Relative URLs resolve against <URLBase> or the description URL.
     * Throws [IOException] if there is no ContentDirectory (not a media server).
     */
    fun parse(xml: String, location: String): DlnaDevice {
        val doc = Xml.parse(xml)
        val root = doc.documentElement
        val base = Xml.text(root, "URLBase")?.takeIf { it.isNotBlank() } ?: location
        val devices = Xml.descendants(root, "device")
        for (d in devices) {
            val serviceList = Xml.child(d, "serviceList") ?: continue
            for (s in Xml.children(serviceList, "service")) {
                val type = Xml.text(s, "serviceType") ?: continue
                if (!type.startsWith(CONTENT_DIRECTORY)) continue
                val control = Xml.text(s, "controlURL") ?: continue
                return DlnaDevice(
                    location = location,
                    udn = Xml.text(d, "UDN") ?: location,
                    friendlyName = Xml.text(d, "friendlyName") ?: "Unnamed media server",
                    manufacturer = Xml.text(d, "manufacturer") ?: "",
                    modelName = Xml.text(d, "modelName") ?: "",
                    modelNumber = Xml.text(d, "modelNumber") ?: "",
                    deviceType = Xml.text(d, "deviceType") ?: "",
                    contentDirectoryType = type,
                    contentDirectoryControlUrl = URL(URL(base), control).toString(),
                )
            }
        }
        throw IOException("No ContentDirectory service in device description (not a UPnP media server)")
    }

    /** Fetches and parses the description at [location] with finite timeouts. */
    fun fetch(location: String, timeoutMs: Int = 4_000): DlnaDevice {
        val conn = (URL(location).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", HttpMediaSource.USER_AGENT)
        }
        try {
            val code = conn.responseCode
            if (code != 200) throw IOException("HTTP $code for device description")
            val body = conn.inputStream.use { it.readBytes() }
            return parse(String(body, Charsets.UTF_8), location).copy(server = conn.getHeaderField("Server") ?: "")
        } finally {
            conn.disconnect()
        }
    }
}
