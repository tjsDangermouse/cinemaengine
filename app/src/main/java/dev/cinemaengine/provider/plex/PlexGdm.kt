package dev.cinemaengine.provider.plex

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * GDM ("G'Day Mate"), Plex's own LAN discovery: a UDP `M-SEARCH` to 239.0.0.250:32414 (and the
 * broadcast address), answered by every Plex Media Server on the network with its machine id,
 * name and port. Works without plex.tv, so it finds the server even when signed out or offline.
 */
object PlexGdm {
    const val PORT = 32414
    val DEFAULT_TARGETS: List<InetSocketAddress> = listOf(
        InetSocketAddress("239.0.0.250", PORT),
        InetSocketAddress("255.255.255.255", PORT),
    )
    private const val SEARCH = "M-SEARCH * HTTP/1.1\r\n\r\n"

    data class Reply(val host: String, val port: Int, val machineId: String, val name: String, val version: String) {
        val uri: String get() = "http://$host:$port"
    }

    fun parse(text: String, host: String): Reply? {
        val lines = text.split("\r\n", "\n")
        if (lines.firstOrNull()?.contains("200") != true) return null
        val headers = lines.drop(1).mapNotNull { l ->
            val i = l.indexOf(':')
            if (i <= 0) null else l.substring(0, i).trim().lowercase() to l.substring(i + 1).trim()
        }.toMap()
        if (headers["content-type"]?.contains("plex/media-server") != true) return null
        val id = headers["resource-identifier"].orEmpty()
        if (id.isEmpty()) return null
        return Reply(
            host = host,
            port = headers["port"]?.toIntOrNull() ?: 32400,
            machineId = id,
            name = headers["name"].orEmpty(),
            version = headers["version"].orEmpty(),
        )
    }

    /** Sends the search three times over [timeoutMs] and collects distinct replies. Blocking, bounded. */
    fun search(
        timeoutMs: Long = 3_000,
        targets: List<InetSocketAddress> = DEFAULT_TARGETS,
        onReply: (Reply) -> Unit = {},
    ): List<Reply> {
        val found = LinkedHashMap<String, Reply>()
        DatagramSocket(null as java.net.SocketAddress?).use { socket ->
            socket.reuseAddress = true
            socket.broadcast = true
            socket.bind(InetSocketAddress(0))
            val payload = SEARCH.toByteArray()
            val deadline = System.currentTimeMillis() + timeoutMs
            val sendTimes = listOf(0L, timeoutMs / 3, 2 * timeoutMs / 3)
            var sent = 0
            val start = System.currentTimeMillis()
            val buf = ByteArray(4096)
            while (true) {
                val now = System.currentTimeMillis()
                if (now >= deadline) break
                while (sent < sendTimes.size && now - start >= sendTimes[sent]) {
                    targets.forEach { t ->
                        runCatching { socket.send(DatagramPacket(payload, payload.size, InetAddress.getByName(t.hostString), t.port)) }
                    }
                    sent++
                }
                val nextSend = if (sent < sendTimes.size) start + sendTimes[sent] else deadline
                socket.soTimeout = (minOf(deadline, nextSend) - now).coerceIn(1, 1_000).toInt()
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val host = packet.address?.hostAddress ?: continue
                val reply = parse(String(packet.data, 0, packet.length, Charsets.UTF_8), host) ?: continue
                if (found.put(reply.machineId, reply) == null) onReply(reply)
            }
        }
        return found.values.toList()
    }
}
