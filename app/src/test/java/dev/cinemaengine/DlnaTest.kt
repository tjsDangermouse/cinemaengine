package dev.cinemaengine

import dev.cinemaengine.engine.demux.MediaInfo
import dev.cinemaengine.engine.source.SourceStats
import dev.cinemaengine.provider.DeliveryCheck
import dev.cinemaengine.provider.DlnaFlags
import dev.cinemaengine.provider.MediaEntry
import dev.cinemaengine.provider.MediaResource
import dev.cinemaengine.provider.OriginalEvidence
import dev.cinemaengine.provider.ResolvedMedia
import dev.cinemaengine.provider.ResourceSelector
import dev.cinemaengine.provider.dlna.ContentDirectory
import dev.cinemaengine.provider.dlna.DeviceDescription
import dev.cinemaengine.provider.dlna.Ssdp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

class DlnaTest {

    @Test fun parsesSsdpResponseAndIgnoresSearches() {
        val resp = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLOCATION: http://192.168.1.10:32469/DeviceDescription.xml\r\n" +
            "SERVER: Linux/5 UPnP/1.0 Plex Media Server\r\nST: urn:schemas-upnp-org:device:MediaServer:1\r\nUSN: uuid:abc::urn:schemas-upnp-org:device:MediaServer:1\r\n\r\n"
        val r = Ssdp.parse(resp, "192.168.1.10")!!
        assertEquals("http://192.168.1.10:32469/DeviceDescription.xml", r.location)
        assertTrue(r.server.contains("Plex"))
        assertNull(Ssdp.parse(Ssdp.mSearch(Ssdp.SEARCH_TARGETS[0], 2), "x"))
        assertNull(Ssdp.parse("NOTIFY * HTTP/1.1\r\nNTS: ssdp:byebye\r\nLOCATION: http://a/b\r\n\r\n", "x"))
        assertNotNull(Ssdp.parse("NOTIFY * HTTP/1.1\r\nNTS: ssdp:alive\r\nNT: upnp:rootdevice\r\nLOCATION: http://a/b\r\n\r\n", "x"))
    }

    private val description = """<?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <specVersion><major>1</major><minor>0</minor></specVersion>
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
            <friendlyName>Plex Media Server: tower</friendlyName>
            <manufacturer>Plex, Inc.</manufacturer>
            <modelName>Plex Media Server</modelName>
            <modelNumber>1.41</modelNumber>
            <UDN>uuid:1234-abcd</UDN>
            <serviceList>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
                <controlURL>/ConnectionManager/control.xml</controlURL>
              </service>
              <service>
                <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
                <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
                <controlURL>/ContentDirectory/1234/control.xml</controlURL>
              </service>
            </serviceList>
          </device>
        </root>"""

    @Test fun parsesDeviceDescription() {
        val d = DeviceDescription.parse(description, "http://192.168.1.10:32469/DeviceDescription.xml")
        assertEquals("Plex Media Server: tower", d.friendlyName)
        assertEquals("http://192.168.1.10:32469/ContentDirectory/1234/control.xml", d.contentDirectoryControlUrl)
        assertEquals("urn:schemas-upnp-org:service:ContentDirectory:1", d.contentDirectoryType)
        assertEquals("192.168.1.10", d.host)
        assertTrue(d.isPlex)
    }

    @Test(expected = java.io.IOException::class)
    fun rejectsDeviceWithoutContentDirectory() {
        DeviceDescription.parse(description.replace("ContentDirectory", "AVTransport"), "http://h/d.xml")
    }

    private fun didl(body: String) = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">$body</DIDL-Lite>"""

    @Test fun parsesSoapBrowseResponseWithEscapedDidl() {
        val inner = didl(
            """<container id="2" parentID="1" childCount="120" restricted="1"><dc:title>Movies</dc:title><upnp:class>object.container.storageFolder</upnp:class></container>""" +
                """<item id="m1" parentID="2" restricted="1"><dc:title>Film &amp; Sound</dc:title><upnp:class>object.item.videoItem.movie</upnp:class>""" +
                """<res protocolInfo="http-get:*:video/mpeg:DLNA.ORG_PN=MPEG_TS_HD_NA;DLNA.ORG_OP=10;DLNA.ORG_CI=1" duration="2:01:00.000">http://h:32469/transcode/m1.ts</res>""" +
                """<res protocolInfo="http-get:*:video/x-matroska:DLNA.ORG_OP=01;DLNA.ORG_CI=0" size="61234567890" duration="2:01:00.000" nrAudioChannels="8">http://h:32469/object/m1/file.mkv</res>""" +
                """</item>""",
        )
        val escaped = inner.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val soap = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>""" +
            """<u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1"><Result>$escaped</Result>""" +
            """<NumberReturned>2</NumberReturned><TotalMatches>2</TotalMatches><UpdateID>7</UpdateID></u:BrowseResponse></s:Body></s:Envelope>"""
        val r = ContentDirectory.parseBrowseResponse(soap)
        assertEquals(2, r.returned)
        assertEquals(2, r.total)
        val c = r.entries[0] as MediaEntry.Container
        assertEquals(120, c.childCount)
        val item = r.entries[1] as MediaEntry.Item
        assertEquals("Film & Sound", item.title)
        assertEquals(2, item.resources.size)
        assertEquals(61234567890L, item.resources[1].size)
        assertEquals(8, item.resources[1].audioChannels)
        assertTrue(item.isPlayable)
    }

    @Test fun browseRequestEscapesObjectId() {
        val body = ContentDirectory.browseRequest("urn:schemas-upnp-org:service:ContentDirectory:1", "a<b&c", 50, 50)
        assertTrue(body.contains("<ObjectID>a&lt;b&amp;c</ObjectID>"))
        assertTrue(body.contains("<StartingIndex>50</StartingIndex>"))
    }

    @Test fun parsesUpnpFault() {
        val f = ContentDirectory.parseFault(
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><s:Fault><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>701</errorCode><errorDescription>No such object</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>""",
        )
        assertEquals("UPnP error 701: No such object", f)
    }

    private fun res(url: String, pi: String, size: Long? = null) = MediaResource(url, pi, size, null, null, null, null, null)

    @Test fun selectorRejectsTranscodesAndPrefersDeclaredOriginal() {
        val c = ResourceSelector.evaluate(
            listOf(
                res("http://h/transcode/a.ts", "http-get:*:video/mpeg:DLNA.ORG_CI=1", 4_000_000_000),
                res("http://h/a.mkv", "http-get:*:video/x-matroska:DLNA.ORG_OP=01;DLNA.ORG_CI=0", 60_000_000_000),
                res("http://h/a.jpg", "http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_TN", 20_000),
                res("http://h/v?quality=720p", "http-get:*:video/mp4:", 2_000_000_000),
            ),
        )
        assertFalse(c[0].accepted)
        assertFalse(c[2].accepted)
        assertFalse(c[3].accepted)
        val chosen = ResourceSelector.choose(c)!!
        assertEquals("http://h/a.mkv", chosen.resource.url)
        assertEquals(OriginalEvidence.DECLARED_ORIGINAL, ResourceSelector.evidenceFor(chosen))
    }

    @Test fun selectorPicksLargestUnflaggedAsUnverifiedAndRejectsAllTranscoded() {
        val c = ResourceSelector.evaluate(
            listOf(
                res("http://h/small.mkv", "http-get:*:video/x-matroska:*", 1_000),
                res("http://h/big.mkv", "http-get:*:video/x-matroska:*", 9_000),
            ),
        )
        val chosen = ResourceSelector.choose(c)!!
        assertEquals("http://h/big.mkv", chosen.resource.url)
        assertEquals(OriginalEvidence.UNVERIFIED, ResourceSelector.evidenceFor(chosen))

        val folderNamedConvert = ResourceSelector.evaluate(listOf(res("http://h/media/Converted%20Films/a.mkv", "http-get:*:video/x-matroska:*", 5)))
        assertTrue(folderNamedConvert.single().accepted)

        val onlyTranscoded = ResourceSelector.evaluate(listOf(res("http://h/x.ts", "http-get:*:video/mpeg:DLNA.ORG_CI=1")))
        assertNull(ResourceSelector.choose(onlyTranscoded))
    }

    @Test fun dlnaFlags() {
        val f = DlnaFlags.parse("DLNA.ORG_PN=AVC_MKV_HP_HD;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000")
        assertEquals(0, f.conversionIndicator)
        assertEquals(true, f.byteSeek)
        assertEquals("AVC_MKV_HP_HD", f.profile)
    }

    private val mkvInfo = MediaInfo.parse(
        """{"container":"matroska,webm","durationUs":7260000000,"bitRate":60000000,"streams":[{"index":1,"type":"audio","codec":"truehd","channels":8}]}""",
    )

    private fun resolved(r: MediaResource?) = ResolvedMedia("Film", r?.url ?: "http://h/x", emptyMap(), "Test", r,
        if (r == null) OriginalEvidence.DIRECT_URL else ResourceSelector.evidenceFor(ResourceSelector.choose(ResourceSelector.evaluate(listOf(r)))!!), emptyList())

    @Test fun deliveryCheckOutcomes() {
        val orig = res("http://h/a.mkv", "http-get:*:video/x-matroska:DLNA.ORG_CI=0", 1000)
        val okHttp = SourceStats(httpStatus = 206, contentType = "video/x-matroska", contentLength = 1000, rangeSupported = true)
        assertEquals(DeliveryCheck.Status.ORIGINAL_DECLARED, DeliveryCheck.evaluate(resolved(orig), okHttp, mkvInfo).status)

        val sizeMismatch = okHttp.copy(contentLength = 900)
        assertEquals(DeliveryCheck.Status.SUSPECT, DeliveryCheck.evaluate(resolved(orig), sizeMismatch, mkvInfo).status)

        val tsInfo = MediaInfo.parse("""{"container":"mpegts","streams":[]}""")
        assertEquals(DeliveryCheck.Status.SUSPECT, DeliveryCheck.evaluate(resolved(orig), okHttp, tsInfo).status)

        val headerTranscoded = okHttp.copy(dlnaContentFeatures = "DLNA.ORG_PN=MPEG_TS;DLNA.ORG_CI=1")
        val rep = DeliveryCheck.evaluate(resolved(orig), headerTranscoded, mkvInfo)
        assertEquals(DeliveryCheck.Status.TRANSCODED, rep.status)
        assertTrue(rep.blocksPlayback)

        val chunked = okHttp.copy(contentLength = -1)
        assertEquals(DeliveryCheck.Status.SUSPECT, DeliveryCheck.evaluate(resolved(null), chunked, mkvInfo).status)

        val unflagged = res("http://h/a.mkv", "http-get:*:video/x-matroska:*", 1000)
        assertEquals(DeliveryCheck.Status.UNVERIFIED, DeliveryCheck.evaluate(resolved(unflagged), okHttp, mkvInfo).status)
    }

    /** Real SSDP round trip over the loopback interface (skipped if the host cannot do loopback multicast). */
    @Test fun ssdpSearchRoundTripOnLoopback() {
        val lo = NetworkInterface.getNetworkInterfaces().toList().firstOrNull { it.isLoopback && it.supportsMulticast() }
        Assume.assumeTrue("no multicast-capable loopback interface", lo != null)
        val responder = runCatching {
            MulticastSocket(Ssdp.PORT).apply {
                reuseAddress = true
                soTimeout = 6_000
                joinGroup(java.net.InetSocketAddress(InetAddress.getByName(Ssdp.GROUP), 0), lo)
            }
        }.getOrNull()
        Assume.assumeTrue("cannot bind SSDP port 1900 on this host", responder != null)
        val t = Thread {
            responder!!.use { sock ->
                val buf = ByteArray(2048)
                runCatching {
                    while (true) {
                        val p = DatagramPacket(buf, buf.size)
                        sock.receive(p)
                        val req = String(p.data, 0, p.length)
                        if (!req.startsWith("M-SEARCH")) continue
                        val reply = "HTTP/1.1 200 OK\r\nLOCATION: http://127.0.0.1:32469/DeviceDescription.xml\r\n" +
                            "ST: urn:schemas-upnp-org:device:MediaServer:1\r\nUSN: uuid:test\r\nSERVER: test\r\n\r\n"
                        val out = reply.toByteArray()
                        sock.send(DatagramPacket(out, out.size, p.address, p.port))
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val found = Ssdp.search(timeoutMs = 2_500, iface = lo)
        t.interrupt()
        Assume.assumeTrue("loopback multicast not delivered on this host", found.isNotEmpty())
        assertEquals("http://127.0.0.1:32469/DeviceDescription.xml", found.single().location)
    }
}
