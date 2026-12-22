package dev.cinemaengine.engine.video

import org.json.JSONObject

/** What the native side reports for the selected video stream (AudioSession::selectVideo). */
data class VideoConfig(
    val stream: Int,
    val mime: String,
    val codec: String,
    val width: Int,
    val height: Int,
    val frameRate: Double,
    /** Parameter sets in Annex-B form (after h264/hevc_mp4toannexb). */
    val csd: ByteArray,
    val colorPrimaries: Int,
    val colorTransfer: Int,
    val colorRange: Int,
    val mastering: Mastering?,
    val maxCll: Int,
    val maxFall: Int,
    val dvProfile: Int?,
    val dvLevel: Int,
    val dvElPresent: Boolean,
    val dvBlCompatibilityId: Int,
    /** Profile 7: what the first RPU said at open: "mel", "fel", "none", "unknown: ..."; null = not seen. */
    val dvP7El: String? = null,
) {
    /** SMPTE ST 2086 values in natural units (chromaticity 0..1, luminance in cd/m²). */
    data class Mastering(
        val rx: Double, val ry: Double, val gx: Double, val gy: Double, val bx: Double, val by: Double,
        val wx: Double, val wy: Double, val maxLum: Double, val minLum: Double,
    )

    /**
     * Without colour tags in the container (FFmpeg on the device has no decoders to read the VUI),
     * a Dolby Vision stream's base-layer compatibility id still says what the base layer is:
     * 1 and 6 = HDR10 (BT.2020 PQ), 4 = HLG (BT.2020). Container tags, when present, win.
     */
    fun withBaseLayerColour(): VideoConfig {
        if (dvProfile == null || colorTransfer != AVCOL_TRC_UNSPECIFIED) return this
        val trc = when (dvBlCompatibilityId) {
            1, 6 -> AVCOL_TRC_SMPTE2084
            4 -> AVCOL_TRC_ARIB_STD_B67
            else -> return this
        }
        return copy(
            colorTransfer = trc,
            colorPrimaries = if (colorPrimaries == AVCOL_PRI_UNSPECIFIED) AVCOL_PRI_BT2020 else colorPrimaries,
        )
    }

    val isPq: Boolean get() = colorTransfer == AVCOL_TRC_SMPTE2084
    val isHlg: Boolean get() = colorTransfer == AVCOL_TRC_ARIB_STD_B67

    companion object {
        // FFmpeg AVColor* values used here.
        const val AVCOL_PRI_BT709 = 1
        const val AVCOL_PRI_UNSPECIFIED = 2
        const val AVCOL_TRC_UNSPECIFIED = 2
        const val AVCOL_PRI_BT2020 = 9
        const val AVCOL_TRC_SMPTE2084 = 16
        const val AVCOL_TRC_ARIB_STD_B67 = 18
        const val AVCOL_RANGE_JPEG = 2

        fun parse(json: String): VideoConfig {
            val o = JSONObject(json)
            val hex = o.optString("csdHex")
            val csd = ByteArray(hex.length / 2) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
            val m = o.optJSONObject("mastering")
            val dv = o.optJSONObject("dolbyVision")
            return VideoConfig(
                stream = o.optInt("stream"),
                mime = o.optString("mime"),
                codec = o.optString("codec"),
                width = o.optInt("width"),
                height = o.optInt("height"),
                frameRate = o.optDouble("frameRate", 0.0),
                csd = csd,
                colorPrimaries = o.optInt("colorPrimaries"),
                colorTransfer = o.optInt("colorTransfer"),
                colorRange = o.optInt("colorRange"),
                mastering = m?.let {
                    Mastering(
                        it.optDouble("rx"), it.optDouble("ry"), it.optDouble("gx"), it.optDouble("gy"),
                        it.optDouble("bx"), it.optDouble("by"), it.optDouble("wx"), it.optDouble("wy"),
                        it.optDouble("maxLum"), it.optDouble("minLum"),
                    )
                },
                maxCll = o.optInt("maxCll"),
                maxFall = o.optInt("maxFall"),
                dvProfile = dv?.optInt("profile"),
                dvLevel = dv?.optInt("level") ?: 0,
                dvElPresent = dv?.optBoolean("elPresent") ?: false,
                dvBlCompatibilityId = dv?.optInt("blCompatibilityId") ?: -1,
                dvP7El = dv?.optString("p7EnhancementLayer")?.takeIf { it.isNotEmpty() },
            ).withBaseLayerColour()
        }
    }
}

/** A decoder that [VideoPlanner] may choose, as reported by MediaCodecList. */
data class DecoderCandidate(
    val name: String,
    val mime: String,
    val hardware: Boolean,
    val secure: Boolean,
    /** MediaCodecInfo.CodecProfileLevel profile constants. */
    val profiles: Set<Int>,
)

/** How a video stream will be decoded, and what the screen should say about it. */
data class VideoPlan(
    val decoderName: String,
    val mime: String,
    val dvProfileConstant: Int?,
    val dvLevelConstant: Int?,
    /** What the TV should receive, e.g. "Dolby Vision P8", "HDR10", "SDR". */
    val outputLabel: String,
    val notes: List<String>,
    /**
     * Dolby Vision played on a plain HEVC decoder: what to do with the stream's RPU and EL units
     * (NativeBridge.DV_*). Profile 7: DV_P7_AUTO. The MTK HEVC decoder renders a minimal-EL stream's
     * RPU as Dolby Vision by itself (The Batman, Project Hail Mary), but turns a full-EL one black,
     * UI included (Hunger Games), so the native side drops RPU and EL once it sees a full-EL RPU.
     * Other profiles on the base layer: DV_STRIP. null = a Dolby Vision decoder gets everything.
     */
    val dvMode: Int? = null,
)

object VideoPlanner {
    // android.media.MediaCodecInfo.CodecProfileLevel values (kept as literals so this is JVM-testable).
    const val DV_PROFILE_DVHE_STN = 0x20  // profile 5
    const val DV_PROFILE_DVHE_DTB = 0x80  // profile 7
    const val DV_PROFILE_DVHE_ST = 0x100  // profile 8

    sealed interface Result {
        data class Ok(val plan: VideoPlan) : Result
        data class Error(val message: String) : Result
    }

    /** Dolby Vision level n (1-13) -> DolbyVisionLevel* constant (1 shl (n-1)), capped at Uhd60. */
    fun dvLevelConstant(level: Int): Int = 1 shl (level.coerceIn(1, 9) - 1)

    private fun hdrLabel(c: VideoConfig): String = when {
        c.isPq -> if (c.mastering != null) "HDR10" else "HDR (PQ, no mastering metadata)"
        c.isHlg -> "HLG"
        else -> "SDR"
    }

    // NativeBridge.DV_* values, repeated so this stays JVM-testable without loading the library.
    const val DV_STRIP = 1
    const val DV_P7_AUTO = 2
    const val DV_TO_P81 = 3

    /**
     * [hdr10Only]: a test path for Dolby Vision films (e.g. to see whether a black-level flicker comes
     * from Dolby Vision processing): the HDR10 base layer on the HEVC decoder, RPU and EL dropped.
     */
    fun plan(
        c: VideoConfig,
        decoders: List<DecoderCandidate>,
        hdr10Only: Boolean = false,
        allowSoftware: Boolean = false,
    ): Result {
        val r = planWith(c, decoders, hdr10Only, allowSoftware)
        if (r !is Result.Ok || decoders.none { it.name == r.plan.decoderName && !it.hardware }) return r
        return Result.Ok(
            r.plan.copy(
                outputLabel = "${r.plan.outputLabel} · SOFTWARE DECODER (emulator debug build)",
                notes = r.plan.notes + "No hardware decoder: software decoder ${r.plan.decoderName} used " +
                    "because this is a debug build on an emulator. Never done on the Fire TV or in release builds.",
            ),
        )
    }

    /**
     * [allowSoftware]: emulator debug builds only (see BuildConfig.DEBUG and [isEmulator]), so the
     * player screen can be tested without hardware. Hardware decoders are still preferred.
     */
    private fun planWith(c: VideoConfig, decoders: List<DecoderCandidate>, hdr10Only: Boolean, allowSoftware: Boolean): Result {
        // Only hardware, non-secure decoders: software decoding is never a fallback for video
        // (except on an emulator in a debug build, labelled as such by plan()).
        val usable = decoders.filter { it.hardware && !it.secure }
        val software = if (allowSoftware) decoders.filter { !it.hardware && !it.secure } else emptyList()
        fun firstFor(mime: String, profile: Int? = null) =
            (usable + software).firstOrNull { it.mime == mime && (profile == null || profile in it.profiles) }

        val notes = mutableListOf<String>()
        val dv = c.dvProfile
        if (dv != null && c.mime == "video/hevc" && hdr10Only && c.dvBlCompatibilityId != 0) {
            val base = firstFor("video/hevc") ?: return Result.Error("No hardware HEVC decoder")
            notes += "Test: Dolby Vision P$dv played as its HDR10 base layer (Dolby Vision metadata dropped)."
            return Result.Ok(VideoPlan(base.name, "video/hevc", null, null, "${hdrLabel(c)} (Dolby Vision off, test)", notes, dvMode = DV_STRIP))
        }
        if (dv != null && c.mime == "video/hevc") {
            val dvConst = when (dv) {
                5 -> DV_PROFILE_DVHE_STN
                7 -> DV_PROFILE_DVHE_DTB
                8 -> DV_PROFILE_DVHE_ST
                else -> null
            }
            val dvDecoder = dvConst?.let { firstFor("video/dolby-vision", it) }
            if (dvDecoder != null) {
                return Result.Ok(
                    VideoPlan(
                        dvDecoder.name, "video/dolby-vision", dvConst, dvLevelConstant(c.dvLevel),
                        "Dolby Vision P$dv", notes,
                    ),
                )
            }
            // No Dolby Vision decoder for this profile. The HEVC decoder can show the base layer only
            // when it is a standalone HDR10/SDR/HLG picture (compatibility id 1, 2, 4, 6); profile 5
            // (id 0) is IPT-PQ and would show wrong colours, so it is refused.
            if (c.dvBlCompatibilityId == 0) {
                return Result.Error("Dolby Vision profile $dv needs a Dolby Vision decoder for this profile, and the device has none")
            }
            val base = firstFor("video/hevc") ?: return Result.Error("No hardware HEVC decoder")
            // Profile 7 with a full enhancement layer: the HEVC decoder can't show it as Dolby Vision
            // (black screen), so rewrite the RPUs for Profile 8.1 (scene-by-scene metadata kept, the
            // enhancement layer's extra detail lost) and use the Profile 8 decoder.
            val p8 = firstFor("video/dolby-vision", DV_PROFILE_DVHE_ST)
            if (dv == 7 && c.dvP7El == "fel" && p8 != null) {
                notes += "Dolby Vision P7 with a full enhancement layer, converted to Profile 8.1: scene-by-scene " +
                    "Dolby Vision metadata kept; the enhancement layer can't be used on this device."
                return Result.Ok(
                    VideoPlan(
                        p8.name, "video/dolby-vision", DV_PROFILE_DVHE_ST, dvLevelConstant(c.dvLevel),
                        "Dolby Vision P8.1 (converted from P7 FEL)", notes, dvMode = DV_TO_P81,
                    ),
                )
            }
            if (dv == 7) {
                notes += "Dolby Vision P7 on the HEVC decoder: a minimal enhancement layer is passed on with its RPU " +
                    "(the decoder shows it as Dolby Vision); a full one is dropped and the HDR10 base layer plays."
                // Known at open for most films; otherwise the per-RPU check decides during playback.
                val label = when (c.dvP7El) {
                    "mel" -> "Dolby Vision P7 (minimal enhancement layer)"
                    "fel" -> "${hdrLabel(c)} (Dolby Vision P7 base layer; full enhancement layer)"
                    else -> "Dolby Vision P7 (minimal EL) or ${hdrLabel(c)} (full EL)"
                }
                return Result.Ok(VideoPlan(base.name, "video/hevc", null, null, label, notes, dvMode = DV_P7_AUTO))
            }
            notes += "Dolby Vision P$dv: no decoder for this profile. Playing the base layer without Dolby Vision."
            return Result.Ok(VideoPlan(base.name, "video/hevc", null, null, "${hdrLabel(c)} (Dolby Vision base layer)", notes, dvMode = DV_STRIP))
        }
        val d = firstFor(c.mime) ?: return Result.Error("No hardware decoder for ${c.mime}")
        return Result.Ok(VideoPlan(d.name, c.mime, null, null, hdrLabel(c), notes))
    }

    /**
     * CTA-861.3 static metadata type 1 as MediaFormat.KEY_HDR_STATIC_INFO expects it: 25 bytes,
     * little-endian, primaries R, G, B and white point in 0.00002 units, max luminance in cd/m²,
     * min luminance in 0.0001 cd/m², then MaxCLL and MaxFALL.
     */
    fun hdrStaticInfo(c: VideoConfig): ByteArray? {
        val m = c.mastering ?: return null
        val out = java.nio.ByteBuffer.allocate(25).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        out.put(0)
        fun chroma(v: Double) = out.putShort((v * 50_000 + 0.5).toInt().coerceIn(0, 50_000).toShort())
        chroma(m.rx); chroma(m.ry); chroma(m.gx); chroma(m.gy); chroma(m.bx); chroma(m.by); chroma(m.wx); chroma(m.wy)
        out.putShort((m.maxLum + 0.5).toInt().coerceIn(0, 65_535).toShort())
        out.putShort((m.minLum * 10_000 + 0.5).toInt().coerceIn(0, 65_535).toShort())
        out.putShort(c.maxCll.coerceIn(0, 65_535).toShort())
        out.putShort(c.maxFall.coerceIn(0, 65_535).toShort())
        return out.array()
    }

    /** Splits Annex-B parameter sets: H.264 wants SPS in csd-0 and PPS in csd-1; HEVC takes all in csd-0. */
    fun splitCsd(mime: String, csd: ByteArray): List<ByteArray> {
        if (mime != "video/avc" || csd.isEmpty()) return listOf(csd)
        val nals = mutableListOf<IntRange>()
        var i = 0
        val starts = mutableListOf<Int>()
        while (i + 3 <= csd.size) {
            if (csd[i] == 0.toByte() && csd[i + 1] == 0.toByte() && csd[i + 2] == 1.toByte()) {
                starts += if (i > 0 && csd[i - 1] == 0.toByte()) i - 1 else i
                i += 3
            } else i++
        }
        for (k in starts.indices) nals += starts[k] until (if (k + 1 < starts.size) starts[k + 1] else csd.size)
        fun nalType(r: IntRange): Int {
            var p = r.first
            while (csd[p] == 0.toByte()) p++
            return csd[p + 1].toInt() and 0x1F
        }
        val sps = nals.filter { nalType(it) == 7 }.flatMap { r -> r.map { csd[it] } }.toByteArray()
        val pps = nals.filter { nalType(it) == 8 }.flatMap { r -> r.map { csd[it] } }.toByteArray()
        return if (sps.isEmpty() || pps.isEmpty()) listOf(csd) else listOf(sps, pps)
    }
}
