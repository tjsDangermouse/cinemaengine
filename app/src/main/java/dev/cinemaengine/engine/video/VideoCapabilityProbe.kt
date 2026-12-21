package dev.cinemaengine.engine.video

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo.CodecProfileLevel as PL
import android.media.MediaCodecList
import android.os.Build
import android.view.Display
import org.json.JSONArray
import org.json.JSONObject

/**
 * What Fire OS *advertises* for video: decoders with their profiles, and the HDMI display's HDR
 * types and modes. Advertised is not delivered: only the TV's own HDR / Dolby Vision indicator
 * settles what reaches the screen.
 */
object VideoCapabilityProbe {

    val mimes = listOf("video/avc", "video/hevc", "video/dolby-vision")

    data class Decoder(
        val name: String,
        val mime: String,
        val hardware: Boolean?,
        val secure: Boolean,
        val profiles: List<String>,
        val maxSize: String,
        val uhdFrameRates: String,
    )

    data class Report(val decoders: List<Decoder>, val display: JSONObject)

    fun probe(context: Context): Report {
        val decoders = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { !it.isEncoder }
            .flatMap { info ->
                info.supportedTypes.filter { it.lowercase() in mimes }.map { type ->
                    val caps = info.getCapabilitiesForType(type)
                    val v = caps.videoCapabilities
                    val uhd = runCatching { v?.getSupportedFrameRatesFor(3840, 2160) }.getOrNull()
                    Decoder(
                        name = info.name,
                        mime = type.lowercase(),
                        hardware = if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else null,
                        secure = info.name.endsWith(".secure"),
                        // One entry per profile, at the highest level listed (levels are ascending bit flags).
                        profiles = caps.profileLevels.groupBy { it.profile }.map { (p, ls) ->
                            profileName(type.lowercase(), p) + " @ " + levelName(type.lowercase(), ls.maxOf { it.level })
                        },
                        maxSize = if (v == null) "?" else "${v.supportedWidths.upper}x${v.supportedHeights.upper}",
                        uhdFrameRates = uhd?.let { "${it.lower.toInt()}-${it.upper.toInt()} fps" } ?: "not supported",
                    )
                }
            }
        return Report(decoders, displayInfo(context))
    }

    /** Hardware, non-secure decoders that list this Dolby Vision profile constant. */
    fun dolbyVisionDecoders(r: Report, profile: Int): List<Decoder> {
        val label = profileName("video/dolby-vision", profile)
        return r.decoders.filter { it.mime == "video/dolby-vision" && !it.secure && it.profiles.any { p -> p.startsWith("$label @") } }
    }

    private fun displayInfo(context: Context): JSONObject {
        val o = JSONObject()
        val d = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return o
        val hdr = d.hdrCapabilities
        o.put("hdrTypes", JSONArray(hdr?.supportedHdrTypes?.map { hdrTypeName(it) } ?: emptyList<String>()))
        if (hdr != null) {
            o.put("maxLuminance", hdr.desiredMaxLuminance.toDouble())
            o.put("maxAverageLuminance", hdr.desiredMaxAverageLuminance.toDouble())
            o.put("minLuminance", hdr.desiredMinLuminance.toDouble())
        }
        val mode = d.mode
        o.put("currentMode", "${mode.physicalWidth}x${mode.physicalHeight} @ ${"%.3f".format(mode.refreshRate)} Hz (id ${mode.modeId})")
        o.put("modes", JSONArray(d.supportedModes.map { "${it.physicalWidth}x${it.physicalHeight} @ ${"%.3f".format(it.refreshRate)} Hz (id ${it.modeId})" }))
        if (Build.VERSION.SDK_INT >= 30) o.put("minimalPostProcessing", d.isMinimalPostProcessingSupported)
        return o
    }

    fun toJson(r: Report): JSONObject = JSONObject()
        .put("decoders", JSONArray().apply {
            r.decoders.forEach { d ->
                put(JSONObject().put("name", d.name).put("mime", d.mime).put("hardware", d.hardware ?: JSONObject.NULL)
                    .put("secure", d.secure).put("maxSize", d.maxSize).put("uhdFrameRates", d.uhdFrameRates)
                    .put("profiles", JSONArray(d.profiles)))
            }
        })
        .put("display", r.display)

    fun hdrTypeName(t: Int): String = when (t) {
        Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
        Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
        Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
        Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
        else -> "type $t"
    }

    fun profileName(mime: String, p: Int): String = when (mime) {
        "video/avc" -> when (p) {
            PL.AVCProfileBaseline -> "Baseline"; PL.AVCProfileMain -> "Main"; PL.AVCProfileHigh -> "High"
            PL.AVCProfileHigh10 -> "High 10"; PL.AVCProfileConstrainedBaseline -> "Constrained Baseline"
            PL.AVCProfileConstrainedHigh -> "Constrained High"; else -> "profile $p"
        }
        "video/hevc" -> when (p) {
            PL.HEVCProfileMain -> "Main"; PL.HEVCProfileMain10 -> "Main 10"
            PL.HEVCProfileMain10HDR10 -> "Main 10 HDR10"; PL.HEVCProfileMain10HDR10Plus -> "Main 10 HDR10+"
            PL.HEVCProfileMainStill -> "Main Still"; else -> "profile $p"
        }
        "video/dolby-vision" -> when (p) {
            PL.DolbyVisionProfileDvavPer -> "P0 dvav.per"; PL.DolbyVisionProfileDvavPen -> "P1 dvav.pen"
            PL.DolbyVisionProfileDvheDer -> "P2 dvhe.der"; PL.DolbyVisionProfileDvheDen -> "P3 dvhe.den"
            PL.DolbyVisionProfileDvheDtr -> "P4 dvhe.dtr"; PL.DolbyVisionProfileDvheStn -> "P5 dvhe.stn"
            PL.DolbyVisionProfileDvheDth -> "P6 dvhe.dth"; PL.DolbyVisionProfileDvheDtb -> "P7 dvhe.dtb"
            PL.DolbyVisionProfileDvheSt -> "P8 dvhe.st"; PL.DolbyVisionProfileDvavSe -> "P9 dvav.se"
            PL.DolbyVisionProfileDvav110 -> "P10 dav1.10"; else -> "profile $p"
        }
        else -> "profile $p"
    }

    private fun levelName(mime: String, l: Int): String = when (mime) {
        "video/dolby-vision" -> {
            // DolbyVisionLevelHd24 = 1 ... DolbyVisionLevel9 = 0x100: level n is bit (n-1).
            val n = Integer.numberOfTrailingZeros(l) + 1
            if (l > 0 && l and (l - 1) == 0) "level $n" else "0x" + Integer.toHexString(l)
        }
        else -> "0x" + Integer.toHexString(l)
    }
}
