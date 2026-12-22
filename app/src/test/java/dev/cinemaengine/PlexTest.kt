package dev.cinemaengine

import dev.cinemaengine.engine.demux.MediaInfo
import dev.cinemaengine.engine.diagnostics.Redact
import dev.cinemaengine.engine.source.SourceStats
import dev.cinemaengine.provider.DeliveryCheck
import dev.cinemaengine.provider.OriginalEvidence
import dev.cinemaengine.provider.Resolution
import dev.cinemaengine.provider.plex.PlexClientIdentity
import dev.cinemaengine.provider.plex.PlexConnection
import dev.cinemaengine.provider.plex.PlexConnections
import dev.cinemaengine.provider.plex.PlexGdm
import dev.cinemaengine.provider.plex.PlexHttp
import dev.cinemaengine.provider.plex.PlexParser
import dev.cinemaengine.provider.plex.PlexPartUrl
import dev.cinemaengine.provider.plex.PlexServer
import dev.cinemaengine.provider.plex.PlexServerRecord
import dev.cinemaengine.provider.plex.PlexStreamMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.concurrent.thread

class PlexTest {

    private val identity = PlexClientIdentity("test-client", "0.6.0", "11", "AFTKA", "CinemaEngine (test)")

    /** Shaped like a real `/library/metadata/<id>` answer: ids as strings and numbers, two versions. */
    private val metadata = """
        {"MediaContainer":{"size":1,"Metadata":[{
          "ratingKey":"4242","key":"/library/metadata/4242","type":"movie","title":"Blade Runner 2049",
          "year":2017,"duration":"9822000","viewOffset":3723000,"viewCount":0,"summary":"Thirty years later.",
          "thumb":"/library/metadata/4242/thumb/1700000000","art":"/library/metadata/4242/art/1700000000",
          "Genre":[{"tag":"Science Fiction"}],"Director":[{"tag":"Denis Villeneuve"}],
          "Media":[
            {"id":101,"duration":9822000,"bitrate":62100,"width":3840,"height":2160,"videoResolution":"4k","videoCodec":"hevc",
             "audioCodec":"truehd","audioChannels":8,"container":"mkv","videoFrameRate":"24p",
             "Part":[{"id":"9001","key":"/library/parts/9001/1700000000/file.mkv","file":"/media/films/Blade Runner 2049 (2017)/BR2049.mkv",
                      "size":62480001234,"container":"mkv","duration":9822000,
                      "Stream":[
                        {"id":1,"streamType":1,"index":0,"codec":"hevc","profile":"main 10","bitDepth":10,"width":3840,"height":2160,
                         "frameRate":23.976,"colorTrc":"smpte2084","DOVIPresent":true,"DOVIProfile":7,"DOVILevel":6,"DOVIELPresent":"1","DOVIBLPresent":true},
                        {"id":2,"streamType":2,"index":1,"codec":"truehd","channels":8,"audioChannelLayout":"7.1(side)","language":"English","languageCode":"eng",
                         "displayTitle":"English (TRUEHD 7.1)","extendedDisplayTitle":"English (Dolby TrueHD Atmos 7.1)","selected":true,"default":true,"samplingRate":48000},
                        {"id":3,"streamType":2,"index":2,"codec":"ac3","channels":6,"languageCode":"eng","displayTitle":"English (AC3 5.1)"},
                        {"id":4,"streamType":2,"index":3,"codec":"dca","profile":"ma","channels":8,"languageCode":"fra","displayTitle":"Français (DTS-HD MA 7.1)","title":"DTS:X"},
                        {"id":5,"streamType":3,"index":4,"codec":"pgs","languageCode":"eng","displayTitle":"English (PGS)","forced":"0"}
                      ]}]},
            {"id":102,"bitrate":10000,"videoResolution":"1080","videoCodec":"h264","audioCodec":"ac3","audioChannels":6,"container":"mp4",
             "Part":[{"id":9002,"key":"/library/parts/9002/1700000001/file.mp4","size":8000000000,"container":"mp4"}]}
          ]}]}}"""

    @Test fun parsesMetadataWithVersionsPartsAndStreams() {
        val item = PlexParser.items(PlexParser.container(metadata)).single()
        assertEquals("4242", item.ratingKey)
        assertTrue(item.isPlayable)
        assertEquals(9_822_000L, item.durationMs)
        assertEquals(3_723_000L, item.viewOffsetMs)
        assertEquals(listOf("Denis Villeneuve"), item.directors)
        assertEquals(2, item.media.size)
        val uhd = item.media[0]
        assertTrue(uhd.label, uhd.label.startsWith("4K  ·  HEVC  ·  TRUEHD 7.1  ·  MKV"))
        val part = uhd.parts.single()
        assertEquals(9001L, part.id)
        assertEquals("BR2049.mkv", part.fileName)
        assertEquals(62_480_001_234L, part.size)
        val video = part.video!!
        assertEquals(7, video.doviProfile)
        assertEquals(true, video.doviElPresent)
        assertEquals("Dolby Vision P7 (with enhancement layer)", video.hdrLabel)
        assertEquals(3, part.audio.size)
        assertTrue(part.audio[0].selected)
        assertTrue(part.audio[0].mentionsAtmos)
        assertEquals("TrueHD 7.1", part.audio[0].audioFormat)
        assertEquals("DTS-HD MA 7.1", part.audio[2].audioFormat)
        assertTrue(part.audio[2].mentionsDtsX)
        assertFalse(part.subtitles.single().forced)
        assertEquals("1080p  ·  H264  ·  AC3 5.1  ·  MP4  ·  7.5 GB  ·  10.0 Mb/s", item.media[1].label)
    }

    @Test fun parsesPagesSectionsAndHubs() {
        val page = PlexParser.page("""{"MediaContainer":{"size":2,"totalSize":250,"offset":60,"Metadata":[
            {"ratingKey":"1","key":"/library/metadata/1/children","type":"show","title":"Show","childCount":3,"leafCount":30,"viewedLeafCount":30},
            {"ratingKey":"2","key":"/library/metadata/2","type":"episode","title":"Pilot","grandparentTitle":"Show","parentIndex":1,"index":1,
             "grandparentThumb":"/library/metadata/1/thumb/5","thumb":"/library/metadata/2/thumb/6"}]}}""", 60)
        assertEquals(60, page.start)
        assertEquals(250, page.total)
        assertTrue(page.hasMore)
        assertTrue(page.items[0].watched)
        assertFalse(page.items[0].isPlayable)
        assertEquals("Show  ·  S1E1  ·  Pilot", page.items[1].fullTitle)
        assertEquals("/library/metadata/1/thumb/5", page.items[1].posterPath)
        assertFalse(PlexParser.page("""{"MediaContainer":{"size":0,"totalSize":250,"offset":250}}""", 250).hasMore)

        val sections = PlexParser.sections("""{"MediaContainer":{"Directory":[
            {"key":"1","type":"movie","title":"Films"},{"key":"2","type":"show","title":"TV"},{"key":"3","type":"artist","title":"Music"}]}}""")
        assertEquals(listOf(true, true, false), sections.map { it.supported })

        val hubs = PlexParser.hubs("""{"MediaContainer":{"Hub":[{"title":"Movies","type":"movie","Metadata":[{"ratingKey":"9","type":"movie","title":"Heat"}]},
            {"title":"Actors","type":"actor","Directory":[]}]}}""")
        assertEquals(2, hubs.size)
        assertEquals("Heat", hubs[0].items.single().title)
    }

    @Test fun parsesCastWritersRatingsAndLogo() {
        val item = PlexParser.items(PlexParser.container("""{"MediaContainer":{"Metadata":[{
            "ratingKey":"7","type":"movie","title":"Heat",
            "Writer":[{"tag":"Michael Mann"}],
            "Role":[{"tag":"Al Pacino","role":"Vincent Hanna","thumb":"https://metadata-static.plex.tv/a.jpg"},{"tag":"Robert De Niro"},{"tag":""}],
            "Rating":[{"image":"themoviedb://image.rating","value":7.9,"type":"audience"},
                      {"image":"rottentomatoes://image.rating.upright","value":"9.4","type":"audience"},
                      {"image":"imdb://image.rating","value":8.3,"type":"audience"},
                      {"image":"rottentomatoes://image.rating.ripe","value":8.8,"type":"critic"},
                      {"image":"","value":5,"type":"critic"}],
            "Image":[{"type":"coverPoster","url":"/library/metadata/7/thumb/1"},{"type":"clearLogo","url":"/library/metadata/7/clearLogo/2"}]
        }]}}""")).single()
        assertEquals(listOf("Michael Mann"), item.writers)
        assertEquals(listOf("Al Pacino", "Robert De Niro"), item.cast.map { it.name })
        assertEquals("Vincent Hanna", item.cast[0].role)
        assertEquals("", item.cast[1].thumb)
        // IMDb, then Rotten Tomatoes critics before audience, then TMDB; the unnamed score is dropped.
        assertEquals(listOf("IMDb 8.3", "Rotten Tomatoes 88%", "Audience 94%", "TMDB 7.9"), item.ratings.map { "${it.label} ${it.valueText}" })
        assertEquals("/library/metadata/7/clearLogo/2", item.logo)

        // Older servers: only the top-level pair.
        val old = PlexParser.items(PlexParser.container("""{"MediaContainer":{"Metadata":[{"ratingKey":"8","type":"movie","title":"Old",
            "rating":8.1,"ratingImage":"rottentomatoes://image.rating.ripe","audienceRating":7.6,"audienceRatingImage":"rottentomatoes://image.rating.upright"}]}}""")).single()
        assertEquals(listOf("Rotten Tomatoes 81%", "Audience 76%"), old.ratings.map { "${it.label} ${it.valueText}" })
        assertTrue(PlexParser.items(PlexParser.container("""{"MediaContainer":{"Metadata":[{"ratingKey":"9","type":"movie","title":"Bare"}]}}""")).single().let {
            it.cast.isEmpty() && it.writers.isEmpty() && it.ratings.isEmpty() && it.logo.isEmpty()
        })
    }

    @Test fun parsesPinUserIdentityAndResources() {
        val pin = PlexParser.pin("""{"id":123456,"code":"ABCD","expiresIn":900,"authToken":null}""")
        assertEquals("ABCD", pin.code)
        assertNull(pin.authToken)
        assertEquals("tok", PlexParser.pin("""{"id":1,"code":"X","authToken":"tok"}""").authToken)
        assertEquals("Sam", PlexParser.user("""{"username":"sam","title":"Sam","email":"never-kept@example.com"}""").displayName)
        assertEquals("abc", PlexParser.identity("""{"MediaContainer":{"machineIdentifier":"abc","version":"1.41.3"}}""").machineId)

        val servers = PlexParser.resources("""[
          {"name":"tower","product":"Plex Media Server","productVersion":"1.41","clientIdentifier":"abc","provides":"server","owned":true,
           "accessToken":"srvtok","httpsRequired":false,"connections":[
             {"protocol":"https","address":"192.168.1.10","port":32400,"uri":"https://192-168-1-10.h.plex.direct:32400","local":true,"relay":false},
             {"protocol":"https","address":"81.2.3.4","port":32400,"uri":"https://81-2-3-4.h.plex.direct:32400","local":false,"relay":false},
             {"protocol":"https","address":"1.1.1.1","port":443,"uri":"https://1-1-1-1.relay.plex.direct:443","local":false,"relay":true}]},
          {"name":"Living room TV","provides":"client,player","clientIdentifier":"tv1","connections":[]}]""")
        val s = servers.single()
        assertEquals("srvtok", s.accessToken)
        assertFalse(s.toString().contains("srvtok"))
        // The plain-HTTP local address is added for routers that block *.plex.direct.
        assertTrue(s.connections.any { it.uri == "http://192.168.1.10:32400" && it.local })

        val ranked = PlexConnections.candidates(s)
        assertEquals("https://192-168-1-10.h.plex.direct:32400", ranked[0].connection.uri)
        assertEquals("http://192.168.1.10:32400", ranked[1].connection.uri)
        assertEquals("https://81-2-3-4.h.plex.direct:32400", ranked[2].connection.uri)
        val relay = ranked.last()
        assertTrue(relay.connection.relay)
        assertNotNull(relay.rejected)

        val secure = PlexConnections.candidates(s.copy(httpsRequired = true))
        assertNotNull(secure.first { !it.connection.isHttps }.rejected)
    }

    @Test fun normalisesTypedAddresses() {
        assertEquals("http://192.168.1.10:32400", PlexConnections.manualUri("192.168.1.10"))
        assertEquals("http://192.168.1.10:32401", PlexConnections.manualUri(" 192.168.1.10:32401/ "))
        assertEquals("https://a.plex.direct:32400", PlexConnections.manualUri("https://a.plex.direct:32400"))
        assertNull(PlexConnections.manualUri("  "))
    }

    @Test fun onlyPlainPartFilesAreStreamed() {
        assertNull(PlexPartUrl.problem("/library/parts/9001/1700000000/file.mkv"))
        assertNotNull(PlexPartUrl.problem("/video/:/transcode/universal/start.m3u8?path=/library/metadata/1"))
        assertNotNull(PlexPartUrl.problem("/library/parts/9001/1700000000/file.mkv?transcode=1"))
        assertNotNull(PlexPartUrl.problem("/library/metadata/4242"))
        assertNotNull(PlexPartUrl.problem(""))
    }

    @Test fun resolveSendsTokenAsHeaderAndUsesPartUrl() {
        val item = PlexParser.items(PlexParser.container(metadata)).single()
        val conn = PlexConnection("http://192.168.1.10:32400", local = true, relay = false, source = "GDM")
        val server = PlexServer("abc", "tower", "1.41", conn.uri, "secret-token", identity, conn)
        val r = server.resolve(item, item.media[0], item.media[0].parts[0]) as Resolution.Ok
        assertEquals("http://192.168.1.10:32400/library/parts/9001/1700000000/file.mkv", r.media.url)
        assertFalse(r.media.url.contains("token", ignoreCase = true))
        assertEquals("secret-token", r.media.requestHeaders["X-Plex-Token"])
        assertNull(r.media.requestHeaders["Accept"])
        assertEquals(OriginalEvidence.PLEX_PART, r.media.evidence)
        assertFalse(r.media.toString().contains("secret-token"))
        assertEquals(2, r.media.candidates.size)

        val bad = item.media[0].parts[0].copy(key = "/video/:/transcode/universal/start")
        assertTrue(server.resolve(item, item.media[0], bad) is Resolution.Rejected)
    }

    @Test fun progressAndSelectionUrlsCarryNoToken() {
        val q = PlexHttp.withQuery("http://h:32400/:/timeline", mapOf("ratingKey" to "1", "state" to "playing", "time" to 5000, "duration" to null))
        assertEquals("http://h:32400/:/timeline?ratingKey=1&state=playing&time=5000", q)
        assertEquals("http://h/x?a=1&query=blade+runner", PlexHttp.withQuery("http://h/x?a=1", mapOf("query" to "blade runner")))
        assertFalse(identity.headers(null).containsKey("X-Plex-Token"))
        assertEquals("REDACTED", Redact.text("X-Plex-Token: abcdef")!!.substringAfter(": "))
    }

    @Test fun mapsPlexAudioChoiceToFfmpegStream() {
        val part = PlexParser.items(PlexParser.container(metadata)).single().media[0].parts[0]
        val ff = listOf(Triple(1, "truehd", "eng"), Triple(2, "ac3", "eng"), Triple(3, "dts", "fre"))
        assertEquals(1, PlexStreamMap.audioIndex(part.audio[0], part.audio, ff).index)
        assertEquals(3, PlexStreamMap.audioIndex(part.audio[2], part.audio, ff).index)
        // Container indices shifted (e.g. an extra stream counted differently): the position still matches.
        val shifted = listOf(Triple(2, "truehd", "eng"), Triple(3, "ac3", "eng"), Triple(4, "dts", "fre"))
        val m = PlexStreamMap.audioIndex(part.audio[1], part.audio, shifted)
        assertEquals(3, m.index)
        assertTrue(m.how.contains("position"))
        // No stream with that codec: fall back to the file's default rather than play something else.
        assertNull(PlexStreamMap.audioIndex(part.audio[0], part.audio, listOf(Triple(1, "aac", "eng"))).index)
        assertNull(PlexStreamMap.audioIndex(null, part.audio, ff).index)
    }

    @Test fun deliveryCheckMatchesPlexFileRecord() {
        val item = PlexParser.items(PlexParser.container(metadata)).single()
        val conn = PlexConnection("http://h:32400", true, false, "test")
        val server = PlexServer("abc", "tower", "", conn.uri, null, identity, conn)
        val resolved = (server.resolve(item, item.media[0], item.media[0].parts[0]) as Resolution.Ok).media
        val mkv = MediaInfo.parse("""{"container":"matroska,webm","streams":[]}""")
        val http = SourceStats(httpStatus = 206, contentType = "video/x-matroska", contentLength = 62_480_001_234L, rangeSupported = true)
        assertEquals(DeliveryCheck.Status.ORIGINAL_MATCHED, DeliveryCheck.evaluate(resolved, http, mkv).status)
        assertEquals(DeliveryCheck.Status.SUSPECT, DeliveryCheck.evaluate(resolved, http.copy(contentLength = 1_000_000), mkv).status)
        val noSize = resolved.copy(resource = resolved.resource!!.copy(size = null))
        assertEquals(DeliveryCheck.Status.UNVERIFIED, DeliveryCheck.evaluate(noSize, http, mkv).status)
    }

    @Test fun parsesGdmReplies() {
        val reply = "HTTP/1.0 200 OK\r\nContent-Type: plex/media-server\r\nResource-Identifier: abc123\r\nName: tower\r\nPort: 32400\r\nVersion: 1.41.3\r\n"
        val r = PlexGdm.parse(reply, "192.168.1.10")!!
        assertEquals("abc123", r.machineId)
        assertEquals("http://192.168.1.10:32400", r.uri)
        assertNull(PlexGdm.parse("HTTP/1.0 200 OK\r\nContent-Type: plex/media-player\r\nResource-Identifier: x\r\n", "h"))
        assertNull(PlexGdm.parse("M-SEARCH * HTTP/1.1\r\n\r\n", "h"))
    }

    /** Real GDM exchange over loopback UDP: a fake server answers the search. */
    @Test fun gdmSearchRoundTripOnLoopback() {
        val server = DatagramSocket(0, InetAddress.getLoopbackAddress())
        server.soTimeout = 4_000
        val t = thread {
            runCatching {
                val buf = ByteArray(512)
                val p = DatagramPacket(buf, buf.size)
                server.receive(p)
                val req = String(p.data, 0, p.length)
                if (req.startsWith("M-SEARCH")) {
                    val ans = "HTTP/1.0 200 OK\r\nContent-Type: plex/media-server\r\nResource-Identifier: loop-1\r\nName: loopback\r\nPort: 32400\r\n".toByteArray()
                    server.send(DatagramPacket(ans, ans.size, p.socketAddress))
                }
            }
        }
        val found = PlexGdm.search(1_500, listOf(InetSocketAddress("127.0.0.1", server.localPort)))
        t.join(5_000)
        server.close()
        assertEquals("loop-1", found.single().machineId)
        assertEquals("127.0.0.1", found.single().host)
    }

    @Test fun serverRecordMergeKeepsSecretsOutOfLogs() {
        val r = PlexServerRecord("id", "n", "", true, "tok-123", false, emptyList())
        assertFalse(r.toString().contains("tok-123"))
    }
}
