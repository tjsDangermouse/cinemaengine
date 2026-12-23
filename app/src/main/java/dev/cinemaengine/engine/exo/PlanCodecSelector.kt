package dev.cinemaengine.engine.exo

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import dev.cinemaengine.engine.video.VideoPlan

/**
 * Offers ExoPlayer only the decoder VideoPlanner chose ([VideoPlan.decoderName] for
 * [VideoPlan.mime]), so the Dolby Vision decisions (P5/P8 decoder, P7 FEL converted to 8.1,
 * HDR10-only test), the hardware-only rule and its emulator exception stay CinemaEngine's.
 * Any other MIME type (ExoPlayer's Dolby Vision fallback queries) gets none.
 */
@UnstableApi
class PlanCodecSelector(private val plan: VideoPlan) : MediaCodecSelector {
    override fun getDecoderInfos(mimeType: String, requiresSecureDecoder: Boolean, requiresTunnelingDecoder: Boolean): List<MediaCodecInfo> {
        if (mimeType != plan.mime || requiresSecureDecoder || requiresTunnelingDecoder) return emptyList()
        return MediaCodecUtil.getDecoderInfos(mimeType, false, false).filter { it.name == plan.decoderName }
    }
}
