package dev.cinemaengine

import dev.cinemaengine.provider.plex.PlexMedia
import dev.cinemaengine.provider.plex.PlexParser
import dev.cinemaengine.provider.plex.PlexVersions
import org.junit.Assert.assertEquals
import org.junit.Test

class PlexVersionsTest {

    /** One version as Plex describes it: a file with one video and one audio stream. */
    private fun version(
        id: Int, width: Int, height: Int, res: String, bitrate: Int,
        trc: String = "", dovi: Int? = null, bitDepth: Int = 8,
        audioCodec: String, channels: Int, audioProfile: String = "", audioTitle: String = "",
    ) = """
        {"id":$id,"bitrate":$bitrate,"width":$width,"height":$height,"videoResolution":"$res","videoCodec":"hevc",
         "audioCodec":"$audioCodec","audioChannels":$channels,"container":"mkv",
         "Part":[{"id":${id * 10},"key":"/library/parts/${id * 10}/1/file.mkv","file":"/films/v$id.mkv","container":"mkv",
           "Stream":[
             {"id":${id * 100 + 1},"streamType":1,"index":0,"codec":"hevc","width":$width,"height":$height,"bitDepth":$bitDepth,
              "colorTrc":"$trc"${dovi?.let { ",\"DOVIPresent\":true,\"DOVIProfile\":$it" } ?: ""}},
             {"id":${id * 100 + 2},"streamType":2,"index":1,"codec":"$audioCodec","channels":$channels,"profile":"$audioProfile",
              "displayTitle":"$audioTitle","extendedDisplayTitle":"$audioTitle","selected":true}
           ]}]}"""

    private fun versions(vararg media: String): List<PlexMedia> = PlexParser.items(PlexParser.container(
        """{"MediaContainer":{"size":1,"Metadata":[{"ratingKey":"1","key":"/library/metadata/1","type":"movie","title":"Film",
           "Media":[${media.joinToString(",")}]}]}}""",
    )).single().media

    @Test fun fourKBeatsBetterSoundAt1080p() {
        val v = versions(
            version(1, 1920, 1080, "1080", 30000, audioCodec = "truehd", channels = 8, audioTitle = "TrueHD Atmos 7.1"),
            version(2, 3840, 2160, "4k", 20000, audioCodec = "ac3", channels = 6),
        )
        assertEquals(1, PlexVersions.best(v))
    }

    @Test fun croppedScopeFilmStillCountsAs4K() {
        val v = versions(
            version(1, 1920, 1080, "1080", 40000, audioCodec = "ac3", channels = 6),
            version(2, 3840, 1600, "4k", 30000, audioCodec = "ac3", channels = 6),
        )
        assertEquals(1, PlexVersions.best(v))
    }

    @Test fun dolbyVisionBeatsHdr10BeatsSdrAtTheSameResolution() {
        val v = versions(
            version(1, 3840, 2160, "4k", 60000, audioCodec = "ac3", channels = 6),
            version(2, 3840, 2160, "4k", 50000, trc = "smpte2084", bitDepth = 10, audioCodec = "ac3", channels = 6),
            version(3, 3840, 2160, "4k", 40000, trc = "smpte2084", dovi = 8, bitDepth = 10, audioCodec = "ac3", channels = 6),
        )
        assertEquals(2, PlexVersions.best(v))
        assertEquals(1, PlexVersions.best(v.take(2)))
    }

    @Test fun samePictureThenTheBetterSoundWins() {
        val hdr = { id: Int, codec: String, ch: Int, profile: String, title: String ->
            version(id, 3840, 2160, "4k", 50000, trc = "smpte2084", bitDepth = 10, audioCodec = codec, channels = ch, audioProfile = profile, audioTitle = title)
        }
        // Lossy Atmos (E-AC3) below lossless TrueHD; lossless with Atmos above both; DTS-HD MA lossless too.
        val v = versions(
            hdr(1, "eac3", 6, "", "Dolby Digital Plus Atmos 5.1"),
            hdr(2, "truehd", 8, "", "TrueHD 7.1"),
            hdr(3, "truehd", 8, "", "Dolby TrueHD Atmos 7.1"),
        )
        assertEquals(2, PlexVersions.best(v))
        assertEquals(1, PlexVersions.best(v.take(2)))
        val dts = versions(hdr(1, "dca", 6, "", "DTS 5.1"), hdr(2, "dca", 8, "ma", "DTS-HD MA 7.1"), hdr(3, "eac3", 6, "", "DD+ 5.1"))
        assertEquals(1, PlexVersions.best(dts))
    }

    @Test fun moreChannelsThenHigherBitrateBreakTies() {
        val v = versions(
            version(1, 1920, 1080, "1080", 20000, audioCodec = "truehd", channels = 6),
            version(2, 1920, 1080, "1080", 10000, audioCodec = "truehd", channels = 8),
        )
        assertEquals(1, PlexVersions.best(v))
        val same = versions(
            version(1, 1920, 1080, "1080", 10000, audioCodec = "ac3", channels = 6),
            version(2, 1920, 1080, "1080", 25000, audioCodec = "ac3", channels = 6),
        )
        assertEquals(1, PlexVersions.best(same))
    }

    @Test fun exactTieKeepsPlexsOrderAndEmptyListsAreSafe() {
        val v = versions(
            version(1, 1920, 1080, "1080", 10000, audioCodec = "ac3", channels = 6),
            version(2, 1920, 1080, "1080", 10000, audioCodec = "ac3", channels = 6),
        )
        assertEquals(0, PlexVersions.best(v))
        assertEquals(0, PlexVersions.best(emptyList()))
    }

    @Test
    fun resolutionComesFromThePictureSizeNotTheLabel() {
        // A 1080p file that Plex (or a stale scan) labels "4k" is still 1080p.
        val v = versions(version(1, 1920, 1080, "4k", 20_000, audioCodec = "ac3", channels = 6)).single()
        assertEquals("1080p", v.resolution)
        assertEquals("4K", PlexMedia.resolutionName(3840, 1600, ""))
        assertEquals("1080p", PlexMedia.resolutionName(1920, 800, "4k"))
        assertEquals("720p", PlexMedia.resolutionName(1280, 534, ""))
        assertEquals("576p", PlexMedia.resolutionName(720, 576, "sd"))
        assertEquals("480p", PlexMedia.resolutionName(720, 405, "sd"))
        // No size known: Plex's label is all there is.
        assertEquals("4K", PlexMedia.resolutionName(null, null, "4k"))
        assertEquals("480p", PlexMedia.resolutionName(null, null, "480"))
        assertEquals("SD", PlexMedia.resolutionName(null, null, "sd"))
        assertEquals("", PlexMedia.resolutionName(null, null, ""))
    }
}
