package dev.cinemaengine

import dev.cinemaengine.provider.plex.PlexImageResize
import dev.cinemaengine.provider.plex.PlexPartUrl
import dev.cinemaengine.provider.plex.PlexSubtitleUrl
import dev.cinemaengine.ui.ArtworkDiskCache
import dev.cinemaengine.ui.TALL
import dev.cinemaengine.ui.WIDE
import dev.cinemaengine.ui.artworkWidthPx
import dev.cinemaengine.ui.focusRoomPx
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URLDecoder
import java.nio.file.Files

class ArtworkTest {
    @Test fun artworkIsAskedForAtTheSizeItIsDrawn() {
        // A 2:3 poster in a 2:3 box: the box width, rounded up to 64 px.
        assertEquals(384, artworkWidthPx(360, 540, TALL))
        assertEquals(384, artworkWidthPx(384, 576, TALL))
        // A 16:9 still in a squarer box needs a wider picture to cover it.
        assertEquals(576, artworkWidthPx(400, 320, WIDE))
        // Full-screen backdrop, and the 1920 px cap.
        assertEquals(1920, artworkWidthPx(1920, 1080, WIDE))
        assertEquals(1920, artworkWidthPx(3840, 2160, WIDE))
        // No size yet: nothing is asked for.
        assertEquals(0, artworkWidthPx(0, 0, TALL))
    }

    @Test fun cardsLeaveRoomForTheirFocusZoom() {
        // A 700 px card growing 6% about its centre needs 21 px above and below, plus the outline.
        assertEquals(25, focusRoomPx(700, 1.06f, 4))
        // Rounded up, never short by a pixel.
        assertEquals(11, focusRoomPx(331, 1.06f, 1))
        // Not laid out yet, or no zoom: just the outline.
        assertEquals(4, focusRoomPx(0, 1.06f, 4))
        assertEquals(4, focusRoomPx(500, 1f, 4))
    }

    @Test fun shrinkerIsAskedOnlyForServerArtwork() {
        val r = PlexImageResize.request("/library/metadata/42/thumb/1700000000", 300)!!
        assertTrue(r.startsWith("/photo/:/transcode?"))
        val q = r.substringAfter('?').split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        assertEquals("300", q["width"])
        assertEquals("0", q["upscale"])
        assertEquals("/library/metadata/42/thumb/1700000000", q["url"])
        assertNotNull(PlexImageResize.request("/library/metadata/42/art/1700000000", 1920))
        assertNotNull(PlexImageResize.request("/library/collections/500/thumb/1700000000", 300))

        // Anything but the server's own artwork gets no shrinker request.
        assertNull(PlexImageResize.request("/library/parts/9001/1700000000/file.mkv", 300))
        assertNull(PlexImageResize.request("/library/streams/77", 300))
        assertNull(PlexImageResize.request("/video/:/transcode/universal/start.m3u8", 300))
        assertNull(PlexImageResize.request("/library/collections/500/composite/1?width=400", 300))
        assertNull(PlexImageResize.request("https://image.tmdb.org/t/p/original/x.jpg", 300))
        assertNull(PlexImageResize.request("/library/metadata/42/thumb/1", 0))
    }

    @Test fun filmAndSubtitleGuardsStillRefuseTheShrinker() {
        val r = PlexImageResize.request("/library/metadata/42/thumb/1", 300)!!
        assertNotNull(PlexPartUrl.problem(r))
        assertNotNull(PlexSubtitleUrl.problem(r))
    }

    @Test fun diskCacheStoresAndEvictsLeastRecentlyUsed() {
        val dir = Files.createTempDirectory("artwork").toFile()
        try {
            val cache = ArtworkDiskCache(dir, maxBytes = 10_000)
            assertNull(cache.get("a"))
            cache.put("a", ByteArray(3_000) { 1 })
            cache.put("b", ByteArray(3_000) { 2 })
            cache.put("c", ByteArray(3_000) { 3 })
            assertArrayEquals(ByteArray(3_000) { 1 }, cache.get("a"))

            // Shown longest ago first: b, then c; a and d recently. Four files (12 KB) pass the
            // 10 KB cap, so the two least recently shown go, bringing it to 80% (8 KB) or under.
            val now = System.currentTimeMillis()
            for ((k, ago) in listOf("b" to 40_000L, "c" to 30_000L, "a" to 20_000L)) {
                dir.listFiles()!!.single { it.name.startsWith(sha1(k)) }.setLastModified(now - ago)
            }
            cache.put("d", ByteArray(3_000) { 4 })
            assertEquals(2, cache.trim())

            assertNull(cache.get("b"))
            assertNull(cache.get("c"))
            assertNotNull(cache.get("a"))
            assertNotNull(cache.get("d"))
            assertTrue(cache.sizeBytes() <= 8_000)
            assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun diskCacheDeletesPicturesNotShownFor30Days() {
        val dir = Files.createTempDirectory("artwork").toFile()
        try {
            val day = 24L * 60 * 60 * 1000
            var clock = 1_000 * day
            val cache = ArtworkDiskCache(dir, now = { clock })
            cache.put("deleted film", byteArrayOf(1))
            cache.put("still browsed", byteArrayOf(2))
            cache.put("drawn from memory", byteArrayOf(3))
            dir.listFiles()!!.forEach { it.setLastModified(clock) }

            clock += 20 * day
            cache.get("still browsed")      // read from storage: restarts its 30 days
            cache.touch("drawn from memory") // shown from the memory cache: the same
            clock += 15 * day                // 35 days since "deleted film" was last shown

            assertEquals(1, cache.trim())
            assertNull(cache.get("deleted film"))
            assertArrayEquals(byteArrayOf(2), cache.get("still browsed"))
            assertArrayEquals(byteArrayOf(3), cache.get("drawn from memory"))
            cache.touch("never stored")      // no file: nothing happens
            assertEquals(2, dir.listFiles()!!.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun sha1(s: String) =
        java.security.MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    @Test fun diskCacheSurvivesAMissingFolder() {
        val dir = File(Files.createTempDirectory("artwork").toFile(), "not-yet")
        try {
            val cache = ArtworkDiskCache(dir)
            assertNull(cache.get("x"))
            cache.trim()
            cache.put("x", byteArrayOf(9))
            assertArrayEquals(byteArrayOf(9), cache.get("x"))
        } finally {
            dir.parentFile!!.deleteRecursively()
        }
    }
}
