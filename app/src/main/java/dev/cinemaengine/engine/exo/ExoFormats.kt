package dev.cinemaengine.engine.exo

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import dev.cinemaengine.engine.demux.AudioStreamInfo
import dev.cinemaengine.engine.video.VideoConfig
import dev.cinemaengine.engine.video.VideoPlan
import dev.cinemaengine.engine.video.VideoPlanner

/**
 * ExoPlayer [Format]s for the streams CinemaEngine demuxes. The video format carries what our own
 * decoder setup used (the removed VideoEngine.buildFormat): the planned decoder's MIME type (Dolby Vision
 * decisions stay ours), Annex-B parameter sets, frame rate, colour and HDR static metadata.
 */
@UnstableApi
object ExoFormats {
    /** MediaCodec profile constants (VideoPlanner.DV_PROFILE_*) -> the profile number in a "dvhe.PP.LL" codecs string. */
    fun dvCodecs(profileConstant: Int, level: Int): String? {
        val profile = when (profileConstant) {
            VideoPlanner.DV_PROFILE_DVHE_STN -> 5
            VideoPlanner.DV_PROFILE_DVHE_DTB -> 7
            VideoPlanner.DV_PROFILE_DVHE_ST -> 8
            else -> return null
        }
        return "dvhe.%02d.%02d".format(profile, level.coerceIn(1, 13))
    }

    fun colorInfo(c: VideoConfig): ColorInfo = ColorInfo.Builder()
        .setColorSpace(
            when (c.colorPrimaries) {
                VideoConfig.AVCOL_PRI_BT2020 -> C.COLOR_SPACE_BT2020
                VideoConfig.AVCOL_PRI_BT709 -> C.COLOR_SPACE_BT709
                else -> Format.NO_VALUE
            },
        )
        .setColorTransfer(
            when {
                c.isPq -> C.COLOR_TRANSFER_ST2084
                c.isHlg -> C.COLOR_TRANSFER_HLG
                else -> C.COLOR_TRANSFER_SDR
            },
        )
        .setColorRange(if (c.colorRange == VideoConfig.AVCOL_RANGE_JPEG) C.COLOR_RANGE_FULL else C.COLOR_RANGE_LIMITED)
        .setHdrStaticInfo(VideoPlanner.hdrStaticInfo(c))
        .build()

    fun video(c: VideoConfig, p: VideoPlan): Format = Format.Builder()
        .setId("video")
        .setSampleMimeType(p.mime)
        .setCodecs(p.dvProfileConstant?.let { dvCodecs(it, c.dvLevel) })
        .setWidth(c.width)
        .setHeight(c.height)
        .setFrameRate(if (c.frameRate > 0) c.frameRate.toFloat() else Format.NO_VALUE.toFloat())
        .setInitializationData(VideoPlanner.splitCsd(c.mime, c.csd))
        .setColorInfo(colorInfo(c))
        // UHD Blu-ray I-frames can be several MB; decoders default to much smaller input buffers.
        .setMaxInputSize(if (c.width > 1920) 8 * 1024 * 1024 else 3 * 1024 * 1024)
        .build()

    /**
     * The audio track as ExoPlayer sees it: only so that our audio renderer is enabled. The audio
     * itself never passes through ExoPlayer (IEC 61937 / PCM by AudioEngine).
     */
    fun audio(a: AudioStreamInfo): Format = Format.Builder()
        .setId("audio")
        .setSampleMimeType("audio/x-cinemaengine")
        .setCodecs(a.codec)
        .setChannelCount(a.channels.takeIf { it > 0 } ?: Format.NO_VALUE)
        .setSampleRate(a.sampleRate.takeIf { it > 0 } ?: Format.NO_VALUE)
        .build()
}
