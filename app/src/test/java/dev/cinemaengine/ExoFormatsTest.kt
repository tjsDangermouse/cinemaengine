package dev.cinemaengine

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import dev.cinemaengine.engine.exo.ExoFormats
import dev.cinemaengine.engine.video.DecoderCandidate
import dev.cinemaengine.engine.video.VideoConfig
import dev.cinemaengine.engine.video.VideoPlanner
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What ExoPlayer is told about the video: the same decoder setup the removed VideoEngine.buildFormat used. */
@UnstableApi
class ExoFormatsTest {
    private val fireTv = listOf(
        DecoderCandidate("OMX.MTK.VIDEO.DECODER.AVC", "video/avc", true, false, setOf(8)),
        DecoderCandidate("OMX.MTK.VIDEO.DECODER.HEVC", "video/hevc", true, false, setOf(1, 2, 4096)),
        DecoderCandidate("OMX.MTK.VIDEO.DECODER.DVHE.STN", "video/dolby-vision", true, false, setOf(VideoPlanner.DV_PROFILE_DVHE_STN)),
        DecoderCandidate("OMX.MTK.VIDEO.DECODER.DVHE.STH", "video/dolby-vision", true, false, setOf(VideoPlanner.DV_PROFILE_DVHE_ST)),
    )

    private val sps = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2)
    private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 3)

    private fun cfg(
        mime: String = "video/hevc", dv: Int? = null, p7El: String? = null, trc: Int = VideoConfig.AVCOL_TRC_SMPTE2084,
        primaries: Int = VideoConfig.AVCOL_PRI_BT2020, width: Int = 3840, csd: ByteArray = byteArrayOf(0, 0, 0, 1, 0x40, 1),
        mastering: VideoConfig.Mastering? = VideoConfig.Mastering(0.708, 0.292, 0.170, 0.797, 0.131, 0.046, 0.3127, 0.329, 1000.0, 0.0001),
    ) = VideoConfig(
        stream = 0, mime = mime, codec = if (mime == "video/avc") "h264" else "hevc", width = width, height = width * 9 / 16, frameRate = 23.976,
        csd = csd, colorPrimaries = primaries, colorTransfer = trc, colorRange = 1,
        mastering = mastering, maxCll = 1000, maxFall = 400, dvProfile = dv, dvLevel = 6, dvElPresent = dv == 7, dvBlCompatibilityId = 6, dvP7El = p7El,
    )

    private fun plan(c: VideoConfig) = (VideoPlanner.plan(c, fireTv) as VideoPlanner.Result.Ok).plan

    @Test fun h264SdrGetsSpsAndPpsSeparatelyAndBt709() {
        val c = cfg(mime = "video/avc", trc = 1, primaries = VideoConfig.AVCOL_PRI_BT709, width = 1920, csd = sps + pps, mastering = null)
        val f = ExoFormats.video(c, plan(c))
        assertEquals("video/avc", f.sampleMimeType)
        assertNull(f.codecs)
        assertEquals(2, f.initializationData.size)
        assertArrayEquals(sps, f.initializationData[0])
        assertArrayEquals(pps, f.initializationData[1])
        assertEquals(C.COLOR_SPACE_BT709, f.colorInfo!!.colorSpace)
        assertEquals(C.COLOR_TRANSFER_SDR, f.colorInfo!!.colorTransfer)
        assertEquals(C.COLOR_RANGE_LIMITED, f.colorInfo!!.colorRange)
        assertNull(f.colorInfo!!.hdrStaticInfo)
        assertEquals(23.976f, f.frameRate, 0.0001f)
        assertEquals(3 * 1024 * 1024, f.maxInputSize)
    }

    @Test fun hevcHdr10CarriesPqAndTheStaticMetadata() {
        val c = cfg()
        val f = ExoFormats.video(c, plan(c))
        assertEquals("video/hevc", f.sampleMimeType)
        assertEquals(C.COLOR_SPACE_BT2020, f.colorInfo!!.colorSpace)
        assertEquals(C.COLOR_TRANSFER_ST2084, f.colorInfo!!.colorTransfer)
        assertArrayEquals(VideoPlanner.hdrStaticInfo(c), f.colorInfo!!.hdrStaticInfo)
        assertEquals(8 * 1024 * 1024, f.maxInputSize)
    }

    @Test fun dolbyVisionProfile8GoesToTheDolbyVisionDecoderAsDvhe08() {
        val c = cfg(dv = 8)
        val f = ExoFormats.video(c, plan(c))
        assertEquals("video/dolby-vision", f.sampleMimeType)
        assertEquals("dvhe.08.06", f.codecs)
    }

    @Test fun profile7FelConvertedToProfile81IsDeclaredAsProfile8() {
        val c = cfg(dv = 7, p7El = "fel")
        val p = plan(c)
        assertEquals(VideoPlanner.DV_TO_P81, p.dvMode)
        assertEquals("dvhe.08.06", ExoFormats.video(c, p).codecs)
    }

    @Test fun profile7OnTheHevcDecoderIsPlainHevc() {
        val c = cfg(dv = 7, p7El = "mel")
        val f = ExoFormats.video(c, plan(c))
        assertEquals("video/hevc", f.sampleMimeType)
        assertNull(f.codecs)
    }

    @Test fun profile5Codecs() {
        assertEquals("dvhe.05.09", ExoFormats.dvCodecs(VideoPlanner.DV_PROFILE_DVHE_STN, 9))
        assertNull(ExoFormats.dvCodecs(0x4000, 6))
    }
}
