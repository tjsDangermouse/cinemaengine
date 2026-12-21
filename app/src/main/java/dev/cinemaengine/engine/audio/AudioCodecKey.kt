package dev.cinemaengine.engine.audio

/**
 * The unit that validation results are stored against. A codec key combines the codec
 * with the extension that matters for HDMI output (Atmos, DTS-HD MA, DTS:X).
 */
enum class AudioCodecKey(val label: String, val bitstream: Boolean, val expected: Set<ReceiverFormat>) {
    AC3("Dolby Digital (AC3)", true, setOf(ReceiverFormat.DOLBY_DIGITAL)),
    EAC3("Dolby Digital Plus (E-AC3)", true, setOf(ReceiverFormat.DOLBY_DIGITAL_PLUS)),
    EAC3_JOC("DD+ Atmos (E-AC3 JOC)", true, setOf(ReceiverFormat.DOLBY_ATMOS_DDP)),
    TRUEHD("Dolby TrueHD", true, setOf(ReceiverFormat.DOLBY_TRUEHD)),
    TRUEHD_ATMOS("TrueHD Atmos", true, setOf(ReceiverFormat.DOLBY_ATMOS_TRUEHD)),
    DTS("DTS", true, setOf(ReceiverFormat.DTS)),
    DTS_HD_HRA("DTS-HD High Resolution", true, setOf(ReceiverFormat.DTS_HD_HRA)),
    DTS_HD_MA("DTS-HD Master Audio", true, setOf(ReceiverFormat.DTS_HD_MA)),
    DTS_X("DTS:X", true, setOf(ReceiverFormat.DTS_X)),
    AAC("AAC", false, setOf(ReceiverFormat.MULTICHANNEL_PCM, ReceiverFormat.PCM_STEREO)),
    LPCM("LPCM", false, setOf(ReceiverFormat.MULTICHANNEL_PCM, ReceiverFormat.PCM_STEREO)),
    OTHER("Other (decoded)", false, setOf(ReceiverFormat.MULTICHANNEL_PCM, ReceiverFormat.PCM_STEREO));

    val isDts: Boolean get() = this == DTS || this == DTS_HD_HRA || this == DTS_HD_MA || this == DTS_X
    val isDtsHd: Boolean get() = this == DTS_HD_HRA || this == DTS_HD_MA || this == DTS_X
    val isTrueHd: Boolean get() = this == TRUEHD || this == TRUEHD_ATMOS
    val isEac3: Boolean get() = this == EAC3 || this == EAC3_JOC

    companion object {
        // FFmpeg AV_PROFILE_* values (libavcodec/defs.h, FFmpeg 7.1).
        const val PROFILE_DTS_HD_HRA = 50
        const val PROFILE_DTS_HD_MA = 60
        const val PROFILE_DTS_HD_MA_X = 61
        const val PROFILE_DTS_HD_MA_X_IMAX = 62
        const val PROFILE_DTS_EXPRESS = 70

        fun classify(codec: String, profile: Int, atmos: Boolean, dtsX: Boolean): AudioCodecKey = when {
            codec == "ac3" -> AC3
            codec == "eac3" -> if (atmos) EAC3_JOC else EAC3
            codec == "truehd" || codec == "mlp" -> if (atmos) TRUEHD_ATMOS else TRUEHD
            codec == "dts" -> when {
                dtsX || profile == PROFILE_DTS_HD_MA_X || profile == PROFILE_DTS_HD_MA_X_IMAX -> DTS_X
                profile == PROFILE_DTS_HD_MA -> DTS_HD_MA
                profile == PROFILE_DTS_HD_HRA -> DTS_HD_HRA
                else -> DTS
            }
            codec.startsWith("aac") -> AAC
            codec.startsWith("pcm_") -> LPCM
            else -> OTHER
        }
    }
}

/** What the Denon's input signal information shows. Always entered manually by the user. */
enum class ReceiverFormat(val label: String) {
    DOLBY_DIGITAL("Dolby Digital"),
    DOLBY_DIGITAL_PLUS("Dolby Digital Plus"),
    DOLBY_TRUEHD("Dolby TrueHD"),
    DOLBY_ATMOS_TRUEHD("Dolby Atmos / TrueHD"),
    DOLBY_ATMOS_DDP("Dolby Atmos / DD+"),
    DTS("DTS"),
    DTS_HD_HRA("DTS-HD High Res"),
    DTS_HD_MA("DTS-HD Master Audio"),
    DTS_X("DTS:X"),
    MULTICHANNEL_PCM("Multichannel PCM"),
    PCM_STEREO("PCM 2.0"),
    NO_AUDIO("No audio"),
    PLAYBACK_FAILURE("Playback failure"),
}

enum class Verdict(val label: String) {
    PASS("Pass: receiver shows the expected format"),
    DEGRADED("Degraded: audio plays, but not the original format"),
    FAIL("Fail: no audio or playback failure"),
    ;

    companion object {
        fun of(key: AudioCodecKey, received: ReceiverFormat): Verdict = when {
            received == ReceiverFormat.NO_AUDIO || received == ReceiverFormat.PLAYBACK_FAILURE -> FAIL
            received in key.expected -> PASS
            else -> DEGRADED
        }
    }
}
