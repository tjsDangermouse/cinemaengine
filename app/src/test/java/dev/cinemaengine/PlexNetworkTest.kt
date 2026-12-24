package dev.cinemaengine

import dev.cinemaengine.provider.plex.PlexNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

/** Plain HTTP only inside the home network or a private VPN. */
class PlexNetworkTest {

    private fun names(vararg ips: String): (String) -> List<InetAddress> = { ips.map { ip -> InetAddress.getByName(ip) } }

    @Test fun `http is allowed at home and on a VPN`() {
        for (host in listOf(
            "192.168.1.10", "10.0.2.2", "172.16.0.5", "172.31.255.1", "127.0.0.1", "169.254.3.4",
            "100.64.0.1", "100.127.255.254", "[fd12:3456::1]", "[fe80::1]", "[::1]",
        )) assertNull(host, PlexNetwork.problem("http://$host:32400"))
    }

    @Test fun `http across the internet is refused`() {
        for (host in listOf(
            "81.2.3.4", "8.8.8.8", "172.15.0.1", "172.32.0.1", "192.169.1.1", "100.63.255.255", "100.128.0.1",
            "[2001:4860:4860::8888]", "[::ffff:81.2.3.4]",
        )) assertEquals(host, PlexNetwork.REFUSED, PlexNetwork.problem("http://$host:32400"))
        assertEquals(PlexNetwork.REFUSED, PlexNetwork.problem("HTTP://81.2.3.4:32400"))
    }

    @Test fun `https is allowed anywhere`() {
        assertNull(PlexNetwork.problem("https://81-2-3-4.h.plex.direct:32400") { error("no lookup needed") })
    }

    @Test fun `a name is judged by every address behind it`() {
        assertNull(PlexNetwork.problem("http://tower:32400", names("192.168.1.10")))
        assertEquals(PlexNetwork.REFUSED, PlexNetwork.problem("http://plex.example.com:32400", names("81.2.3.4")))
        assertEquals(PlexNetwork.REFUSED, PlexNetwork.problem("http://plex.example.com:32400", names("192.168.1.10", "81.2.3.4")))
    }

    @Test fun `a name that can't be found is refused, but not called unsafe`() {
        val p = PlexNetwork.problem("http://nowhere:32400") { throw UnknownHostException(it) }
        assertNotNull(p)
        assert(p != PlexNetwork.REFUSED)
    }
}
