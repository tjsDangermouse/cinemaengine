package dev.cinemaengine.provider.plex

import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL

/**
 * Where plain HTTP is acceptable. Plex requests carry the user's token, which anyone along an
 * unencrypted internet connection could read, so HTTP is only used inside the home network or a
 * private VPN; everything else needs HTTPS. Judged by the address itself, not by what Plex or the
 * user calls "local".
 */
object PlexNetwork {
    const val REFUSED = "An unencrypted internet connection: not used, to protect your Plex sign-in"

    /** This device, a home network, or a VPN such as Tailscale (100.64.0.0/10, encrypted by the VPN). */
    fun isPrivate(a: InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isLinkLocalAddress) return true
        val b = a.address
        // 10.x, 172.16-31.x and 192.168.x; IPv6 unique local addresses (fc00::/7).
        return if (a is Inet4Address) a.isSiteLocalAddress || (b[0].toInt() and 0xff == 100 && b[1].toInt() and 0xc0 == 64)
        else b[0].toInt() and 0xfe == 0xfc
    }

    /**
     * Why [uri] must not be used, or null when it is encrypted or every address behind its host is
     * private. Looks the host's name up, so call it off the main thread.
     */
    fun problem(uri: String, lookup: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }): String? {
        if (uri.startsWith("https://", ignoreCase = true)) return null
        val addresses = runCatching { lookup(URL(uri).host.removeSurrounding("[", "]")) }.getOrDefault(emptyList())
        return when {
            addresses.isEmpty() -> "The address could not be found on the network"
            addresses.all { isPrivate(it) } -> null
            else -> REFUSED
        }
    }

    /** For an address the user typed: whether it is at home (or on the VPN) rather than across the internet. */
    fun isHome(uri: String): Boolean =
        runCatching { InetAddress.getAllByName(URL(uri).host.removeSurrounding("[", "]")).all { isPrivate(it) } }.getOrDefault(false)
}
