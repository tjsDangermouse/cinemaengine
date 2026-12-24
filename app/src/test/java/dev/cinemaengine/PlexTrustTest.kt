package dev.cinemaengine

import dev.cinemaengine.provider.plex.PlexConnection
import dev.cinemaengine.provider.plex.PlexParser
import dev.cinemaengine.provider.plex.PlexServerRecord
import dev.cinemaengine.provider.plex.PlexTrust
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which servers get the user's sign-in, and which are opened without being asked. */
class PlexTrustTest {

    private fun conn(uri: String, source: String) = PlexConnection(uri, local = true, relay = false, source = source)
    private val home = "http://192.168.1.10:32400"
    private val rogue = "http://192.168.1.66:32400"

    private fun listed(id: String = "mine", owned: Boolean? = true, token: String? = "srvtok") =
        PlexServerRecord(id, "Mine", "1", owned, token, false, listOf(conn(home, "plex.tv")), inAccount = true)

    private fun found(id: String, uri: String, source: String = PlexConnection.GDM) =
        PlexServerRecord(id, "Found", "1", null, null, false, listOf(conn(uri, source)))

    @Test fun `a server found on the network gets no token`() {
        assertNull(PlexTrust.tokenFor(found("other", rogue), "account-token"))
        assertNull(PlexTrust.tokenFor(found("other", rogue, "address"), "account-token"))
    }

    @Test fun `an account server gets its own token`() {
        assertEquals("srvtok", PlexTrust.tokenFor(listed(), "account-token"))
        assertEquals("account-token", PlexTrust.tokenFor(listed(token = null), "account-token"))
        // Someone else's server never gets the main account token.
        assertNull(PlexTrust.tokenFor(listed(owned = false, token = null), "account-token"))
        assertNull("signed out", PlexTrust.tokenFor(listed(), null))
    }

    @Test fun `a device posing as an account server adds no address`() {
        val s = PlexTrust.merge(listOf(listed()), listOf(found("mine", rogue)), lastServer = "mine").single()
        assertTrue(s.inAccount)
        assertEquals(listOf(home), s.connections.map { it.uri })
        // Whatever the order of the lists.
        assertEquals(listOf(home), PlexTrust.merge(listOf(found("mine", rogue)), listOf(listed()), lastServer = null).single().connections.map { it.uri })
        // The real server answering GDM at its listed address keeps that address.
        assertEquals(listOf(home), PlexTrust.merge(listOf(listed()), listOf(found("mine", home)), lastServer = null).single().connections.map { it.uri })
    }

    @Test fun `an address typed by the user is kept`() {
        val typed = "http://192.168.1.20:32400"
        val s = PlexTrust.merge(listOf(listed()), listOf(found("mine", typed, "address")), lastServer = null).single()
        assertEquals(listOf(home, typed), s.connections.map { it.uri })
        assertEquals("srvtok", PlexTrust.tokenFor(s, "account-token"))
    }

    @Test fun `only an account server or the last used one opens by itself`() {
        assertNull(PlexTrust.autoConnect(listOf(found("other", rogue)), lastServer = null))
        assertEquals("mine", PlexTrust.autoConnect(listOf(found("other", rogue), listed()), lastServer = null)?.machineId)
        assertEquals("other", PlexTrust.autoConnect(listOf(listed(), found("other", rogue)), lastServer = "other")?.machineId)
        assertNull(PlexTrust.autoConnect(listOf(listed(), listed("mine2")), lastServer = null))
        assertNull(PlexTrust.autoConnect(listOf(listed()), lastServer = "gone"))
    }

    @Test fun `confirmed servers survive storage and others are not stored`() {
        val a = listed()
        val b = listed("shared", owned = null, token = null)
        assertEquals(listOf(a, b), PlexTrust.fromJson(PlexTrust.toJson(listOf(a, found("other", rogue), b))))
        assertFalse(a.toString().contains("srvtok"))
    }

    @Test fun `servers listed by plex tv are in the account`() {
        assertTrue(PlexParser.resources("""[{"name":"t","clientIdentifier":"abc","provides":"server","owned":true,"connections":[]}]""").single().inAccount)
    }
}
