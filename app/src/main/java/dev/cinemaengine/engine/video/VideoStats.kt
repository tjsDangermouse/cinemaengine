package dev.cinemaengine.engine.video

import android.media.MediaCodecList
import android.os.Build
import dev.cinemaengine.engine.diagnostics.PlaybackFailure

/** The picture's counters on the Player (Info panel, health log), filled from ExoPlayer's decoder counters. */
data class VideoStats(
    val decoder: String = "",
    val outputLabel: String = "",
    val outputFormat: String = "",
    val packetsIn: Long = 0,
    val framesRendered: Long = 0,
    val framesDropped: Long = 0,
    /** Frames decoded after a seek but before its target, not shown (not counted as dropped). */
    val prerollFrames: Long = 0,
    /** How long the video stream has been waiting for data from the network, ms; 0 = not waiting. */
    val waitingForDataMs: Long = 0,
    val ended: Boolean = false,
    val failure: PlaybackFailure? = null,
)

/** The device's video decoders, for [VideoPlanner]. */
object VideoDecoders {
    /** The Android emulator (goldfish/ranchu), never a Fire TV. Gates the debug-only software decoder. */
    fun isEmulator(): Boolean =
        Build.HARDWARE in setOf("goldfish", "ranchu") || Build.PRODUCT.startsWith("sdk_gphone") ||
            Build.FINGERPRINT.startsWith("generic")

    fun candidates(): List<DecoderCandidate> =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }.flatMap { info ->
            info.supportedTypes.map { t ->
                val caps = runCatching { info.getCapabilitiesForType(t) }.getOrNull()
                DecoderCandidate(
                    name = info.name,
                    mime = t.lowercase(),
                    hardware = if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else !info.name.startsWith("c2.android") && !info.name.startsWith("OMX.google"),
                    secure = info.name.endsWith(".secure"),
                    profiles = caps?.profileLevels?.map { it.profile }?.toSet() ?: emptySet(),
                )
            }
        }
}
