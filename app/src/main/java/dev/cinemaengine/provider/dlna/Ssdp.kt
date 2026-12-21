package dev.cinemaengine.provider.dlna

import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/** One SSDP answer (M-SEARCH response or NOTIFY ssdp:alive). */
data class SsdpResponse(
    val from: String,
    val location: String,
    val st: String,
    val usn: String,
    val server: String,
)

/**
 * SSDP (UPnP discovery) client. Sends M-SEARCH for MediaServer devices and ContentDirectory
 * services to 239.255.255.250:1900, repeated because UDP is lossy, and collects unicast replies
 * until a fixed deadline. Plain java.net so it can be unit-tested; on Android the caller must
 * hold a Wi-Fi MulticastLock (see DlnaDiscovery).
 */
object Ssdp {
    const val GROUP = "239.255.255.250"
    const val PORT = 1900
    val SEARCH_TARGETS = listOf(
        "urn:schemas-upnp-org:device:MediaServer:1",
        "urn:schemas-upnp-org:service:ContentDirectory:1",
    )

    fun mSearch(st: String, mx: Int): String =
        "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: $GROUP:$PORT\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: $mx\r\n" +
            "ST: $st\r\n" +
            "USER-AGENT: Android/11 UPnP/1.1 CinemaEngine/0.1\r\n" +
            "\r\n"

    /** Parses an SSDP datagram. Returns null for searches, byebyes or anything without a LOCATION. */
    fun parse(text: String, from: String): SsdpResponse? {
        val lines = text.split("\r\n", "\n")
        val start = lines.firstOrNull()?.trim()?.uppercase() ?: return null
        val isResponse = start.startsWith("HTTP/1.") && start.contains(" 200")
        val isNotify = start.startsWith("NOTIFY ")
        if (!isResponse && !isNotify) return null
        val headers = lines.drop(1).mapNotNull { l ->
            val i = l.indexOf(':')
            if (i <= 0) null else l.substring(0, i).trim().uppercase() to l.substring(i + 1).trim()
        }.toMap()
        if (isNotify && headers["NTS"]?.equals("ssdp:alive", ignoreCase = true) != true) return null
        val location = headers["LOCATION"] ?: return null
        return SsdpResponse(
            from = from,
            location = location,
            st = headers["ST"] ?: headers["NT"] ?: "",
            usn = headers["USN"] ?: "",
            server = headers["SERVER"] ?: "",
        )
    }

    /**
     * Blocks for [timeoutMs]. Sends each search target three times (0 s, ~1 s, ~2 s) and returns
     * every distinct response. [onResponse] is called as answers arrive. [iface] pins the
     * interface for multicast (null = system default route).
     */
    fun search(
        timeoutMs: Long = 4_000,
        mx: Int = 2,
        iface: NetworkInterface? = null,
        onResponse: (SsdpResponse) -> Unit = {},
    ): List<SsdpResponse> {
        val results = LinkedHashMap<String, SsdpResponse>()
        MulticastSocket(null as java.net.SocketAddress?).use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(0))
            socket.timeToLive = 4
            if (iface != null) socket.networkInterface = iface
            val group = InetAddress.getByName(GROUP)
            val buf = ByteArray(4096)
            val deadline = System.currentTimeMillis() + timeoutMs
            val sendTimes = listOf(0L, 1_000L, 2_000L).map { System.currentTimeMillis() + it }.toMutableList()
            while (true) {
                val now = System.currentTimeMillis()
                if (now >= deadline) break
                if (sendTimes.isNotEmpty() && now >= sendTimes.first()) {
                    sendTimes.removeAt(0)
                    for (st in SEARCH_TARGETS) {
                        val data = mSearch(st, mx).toByteArray(Charsets.US_ASCII)
                        socket.send(DatagramPacket(data, data.size, group, PORT))
                    }
                }
                val nextWake = (sendTimes.firstOrNull() ?: deadline).coerceAtMost(deadline)
                socket.soTimeout = (nextWake - now).coerceIn(50, 1_000).toInt()
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                val r = parse(text, packet.address.hostAddress ?: "?") ?: continue
                if (results.putIfAbsent(r.location, r) == null) onResponse(r)
            }
        }
        return results.values.toList()
    }
}
