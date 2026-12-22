package dev.cinemaengine

import dev.cinemaengine.engine.video.DecoderCandidate
import dev.cinemaengine.engine.video.VideoConfig
import dev.cinemaengine.engine.video.VideoPlanner
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlannerTest {
    // The Fire TV Stick 4K Plus decoders as VideoCapabilityProbe reported them (non-secure ones).
    private val fireTv = listOf(
        DecoderCandidate("OMX.MTK.VIDEO.DECODER.AVC", "video/avc", true, false, setOf(8)),
        DecoderCandidate("OMX.MTK.VIDEO.DECODER.HEVC", "video/hevc", true, false, setOf(1, 2, 4096)),
        DecoderCandidate("OMX.MTK.VIDEO.DECODER.HEVC.secure", "video/hevc", true, true, setOf(1, 2)),
        DecoderCandidate("OMX.MTK.VIDEO.DECODER.DVHE.STN", "video/dolby-vision", true, false, setOf(VideoPlanner.DV_PROFILE_DVHE_STN)),
        DecoderCandidate("OMX.MTK.VIDEO.DECODER.DVHE.STH", "video/dolby-vision", true, false, setOf(VideoPlanner.DV_PROFILE_DVHE_ST)),
        DecoderCandidate("c2.android.hevc.decoder", "video/hevc", false, false, setOf(1)),
    )

    private fun cfg(
        mime: String = "video/hevc", dv: Int? = null, compat: Int = 1, trc: Int = VideoConfig.AVCOL_TRC_SMPTE2084,
        mastering: VideoConfig.Mastering? = VideoConfig.Mastering(0.708, 0.292, 0.170, 0.797, 0.131, 0.046, 0.3127, 0.329, 1000.0, 0.0001),
    ) = VideoConfig(
        stream = 0, mime = mime, codec = if (mime == "video/avc") "h264" else "hevc", width = 3840, height = 2160, frameRate = 23.976,
        csd = ByteArray(0), colorPrimaries = VideoConfig.AVCOL_PRI_BT2020, colorTransfer = trc, colorRange = 1,
        mastering = mastering, maxCll = 1000, maxFall = 400, dvProfile = dv, dvLevel = 6, dvElPresent = dv == 7, dvBlCompatibilityId = compat,
    )

    private fun ok(r: VideoPlanner.Result) = (r as VideoPlanner.Result.Ok).plan

    @Test fun dolbyVisionProfile8UsesTheDolbyVisionDecoder() {
        val p = ok(VideoPlanner.plan(cfg(dv = 8), fireTv))
        assertEquals("OMX.MTK.VIDEO.DECODER.DVHE.STH", p.decoderName)
        assertEquals("video/dolby-vision", p.mime)
        assertEquals(VideoPlanner.DV_PROFILE_DVHE_ST, p.dvProfileConstant)
        assertEquals(0x20, p.dvLevelConstant)  // level 6 = DolbyVisionLevelUhd24
        assertEquals("Dolby Vision P8", p.outputLabel)
    }

    @Test fun dolbyVisionProfile5UsesTheStnDecoder() {
        val p = ok(VideoPlanner.plan(cfg(dv = 5, compat = 0), fireTv))
        assertEquals("OMX.MTK.VIDEO.DECODER.DVHE.STN", p.decoderName)
    }

    @Test fun profile7PlaysTheHdr10BaseLayerAndSaysSo() {
        val p = ok(VideoPlanner.plan(cfg(dv = 7, compat = 6), fireTv))
        assertEquals("OMX.MTK.VIDEO.DECODER.HEVC", p.decoderName)
        assertEquals("video/hevc", p.mime)
        assertNull(p.dvProfileConstant)
        assertTrue(p.outputLabel.contains("HDR10 (full EL)"))
        assertTrue(p.notes.single().contains("P7"))
    }

    @Test fun profile7OnTheHevcDecoderIsCheckedPerRpuWhileDolbyVisionDecodersGetEverything() {
        assertEquals(VideoPlanner.DV_P7_AUTO, ok(VideoPlanner.plan(cfg(dv = 7, compat = 6), fireTv)).dvMode)
        assertNull(ok(VideoPlanner.plan(cfg(dv = 8), fireTv)).dvMode)
        assertNull(ok(VideoPlanner.plan(cfg(), fireTv)).dvMode)
        // Profile 8 without a Dolby Vision decoder: base layer only.
        val noDv = fireTv.filter { it.mime != "video/dolby-vision" }
        assertEquals(VideoPlanner.DV_STRIP, ok(VideoPlanner.plan(cfg(dv = 8), noDv)).dvMode)
    }

    @Test fun profile7WithFullEnhancementLayerIsConvertedTo81OnTheProfile8Decoder() {
        val fel = ok(VideoPlanner.plan(cfg(dv = 7, compat = 6).copy(dvP7El = "fel"), fireTv))
        assertEquals("OMX.MTK.VIDEO.DECODER.DVHE.STH", fel.decoderName)
        assertEquals("video/dolby-vision", fel.mime)
        assertEquals(VideoPlanner.DV_PROFILE_DVHE_ST, fel.dvProfileConstant)
        assertEquals(VideoPlanner.DV_TO_P81, fel.dvMode)
        // Minimal EL, unknown, or not seen: the HEVC decoder with the per-RPU check, as before.
        for (el in listOf("mel", "unknown: RPU CRC mismatch", null)) {
            val p = ok(VideoPlanner.plan(cfg(dv = 7, compat = 6).copy(dvP7El = el), fireTv))
            assertEquals("OMX.MTK.VIDEO.DECODER.HEVC", p.decoderName)
            assertEquals(VideoPlanner.DV_P7_AUTO, p.dvMode)
        }
        assertEquals("Dolby Vision P7 (minimal enhancement layer)", ok(VideoPlanner.plan(cfg(dv = 7, compat = 6).copy(dvP7El = "mel"), fireTv)).outputLabel)
        // No Profile 8 decoder: no conversion.
        val noP8 = fireTv.filter { !it.name.endsWith("DVHE.STH") }
        assertEquals(VideoPlanner.DV_P7_AUTO, ok(VideoPlanner.plan(cfg(dv = 7, compat = 6).copy(dvP7El = "fel"), noP8)).dvMode)
    }

    @Test fun hdr10TestPathPlaysTheBaseLayerForAnyDolbyVisionProfileExceptIpt() {
        for (dv in listOf(7, 8)) {
            val p = ok(VideoPlanner.plan(cfg(dv = dv, compat = if (dv == 7) 6 else 1), fireTv, hdr10Only = true))
            assertEquals("OMX.MTK.VIDEO.DECODER.HEVC", p.decoderName)
            assertEquals(VideoPlanner.DV_STRIP, p.dvMode)
        }
        // Profile 5 (IPT-PQ base layer) has no HDR10 picture: the Dolby Vision decoder still plays it.
        assertEquals("video/dolby-vision", ok(VideoPlanner.plan(cfg(dv = 5, compat = 0), fireTv, hdr10Only = true)).mime)
    }

    @Test fun untaggedDolbyVisionBaseLayerTakesItsColourFromTheCompatibilityId() {
        val untagged = cfg(dv = 7, compat = 6, trc = VideoConfig.AVCOL_TRC_UNSPECIFIED, mastering = null)
            .copy(colorPrimaries = VideoConfig.AVCOL_PRI_UNSPECIFIED)
        val c = untagged.withBaseLayerColour()
        assertTrue(c.isPq)
        assertEquals(VideoConfig.AVCOL_PRI_BT2020, c.colorPrimaries)
        assertTrue(ok(VideoPlanner.plan(c, fireTv)).outputLabel.contains("or HDR"))
        // HLG base layer; and tags in the container are never overridden.
        assertTrue(cfg(dv = 8, compat = 4, trc = VideoConfig.AVCOL_TRC_UNSPECIFIED).withBaseLayerColour().isHlg)
        assertEquals(1, cfg(dv = 8, compat = 4, trc = 1).withBaseLayerColour().colorTransfer)
        // No Dolby Vision: unchanged.
        assertEquals(VideoConfig.AVCOL_TRC_UNSPECIFIED, cfg(trc = VideoConfig.AVCOL_TRC_UNSPECIFIED).withBaseLayerColour().colorTransfer)
    }

    @Test fun profile5WithoutDecoderIsRefusedNotShownInWrongColours() {
        val noDv = fireTv.filter { it.mime != "video/dolby-vision" }
        assertTrue(VideoPlanner.plan(cfg(dv = 5, compat = 0), noDv) is VideoPlanner.Result.Error)
    }

    @Test fun neverUsesSoftwareOrSecureDecoders() {
        val p = ok(VideoPlanner.plan(cfg(), fireTv))
        assertEquals("OMX.MTK.VIDEO.DECODER.HEVC", p.decoderName)
        assertTrue(VideoPlanner.plan(cfg(), fireTv.filter { !it.hardware || it.secure }) is VideoPlanner.Result.Error)
    }

    @Test fun labels() {
        assertEquals("HDR10", ok(VideoPlanner.plan(cfg(), fireTv)).outputLabel)
        assertEquals("SDR", ok(VideoPlanner.plan(cfg(mime = "video/avc", trc = 1, mastering = null), fireTv)).outputLabel)
    }

    @Test fun hdrStaticInfoLayout() {
        val b = VideoPlanner.hdrStaticInfo(cfg())!!
        assertEquals(25, b.size)
        fun u16(i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
        assertEquals(0, b[0].toInt())
        assertEquals(35400, u16(1))   // R x 0.708
        assertEquals(15635, u16(13))  // white x 0.3127
        assertEquals(1000, u16(17))   // max luminance cd/m2
        assertEquals(1, u16(19))      // min luminance 0.0001 cd/m2
        assertEquals(1000, u16(21))   // MaxCLL
        assertEquals(400, u16(23))    // MaxFALL
    }

    @Test fun avcCsdIsSplitIntoSpsAndPps() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 3)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 4, 5)
        val parts = VideoPlanner.splitCsd("video/avc", sps + pps)
        assertEquals(2, parts.size)
        assertArrayEquals(sps, parts[0])
        assertArrayEquals(pps, parts[1])
        assertEquals(1, VideoPlanner.splitCsd("video/hevc", sps + pps).size)
    }

    // Debug builds on an emulator may use a software decoder so the player screen can be tested.
    private val emulator = listOf(DecoderCandidate("c2.android.avc.decoder", "video/avc", false, false, setOf(8)))

    @Test fun softwareDecoderIsRefusedByDefault() {
        assertTrue(VideoPlanner.plan(cfg(mime = "video/avc", trc = 1), emulator) is VideoPlanner.Result.Error)
    }

    @Test fun softwareDecoderAllowedOnlyWhenAskedAndLabelled() {
        val p = ok(VideoPlanner.plan(cfg(mime = "video/avc", trc = 1), emulator, allowSoftware = true))
        assertEquals("c2.android.avc.decoder", p.decoderName)
        assertTrue(p.outputLabel.contains("SOFTWARE DECODER"))
    }

    @Test fun hardwareDecoderStillPreferredWhenSoftwareAllowed() {
        val p = ok(VideoPlanner.plan(cfg(), fireTv, allowSoftware = true))
        assertEquals("OMX.MTK.VIDEO.DECODER.HEVC", p.decoderName)
        assertTrue(!p.outputLabel.contains("SOFTWARE"))
    }
}
