package dev.cinemaengine.engine.audio

import android.media.AudioFormat
import dev.cinemaengine.engine.demux.AudioStreamInfo
import dev.cinemaengine.engine.diagnostics.FailureCategory
import dev.cinemaengine.engine.diagnostics.PlaybackFailure
import dev.cinemaengine.engine.nativebridge.NativeBridge
import org.json.JSONObject

/** Output strategies selectable on the dashboard. */
enum class OutputMode(val shortLabel: String, val label: String) {
    A_RAW("A", "A: Native compressed AudioTrack"),
    B_IEC61937("B", "B: IEC 61937 passthrough"),
    C_PCM("C", "C: PCM decode (reference)"),
    D_AUTO("D", "D: Validated automatic"),
}

/** Strategy actually used once Mode D is resolved. */
enum class ConcreteMode(val nativeMode: Int, val label: String) {
    RAW(NativeBridge.MODE_RAW, "Mode A: native compressed AudioTrack"),
    IEC61937(NativeBridge.MODE_IEC61937, "Mode B: IEC 61937"),
    PCM(NativeBridge.MODE_PCM, "Mode C: PCM"),
}

/** Channel mask used for compressed (Mode A) AudioTracks. Devices differ in what they accept. */
enum class RawChannelConfig(val label: String) {
    SOURCE("Source channel count"),
    STEREO("Stereo mask"),
}

/** User-adjustable variants. Each combination is validated separately. */
data class OutputOptions(
    val rawChannelConfig: RawChannelConfig = RawChannelConfig.SOURCE,
    /** Mode A only: send E-AC3 JOC as ENCODING_E_AC3_JOC (true) or ENCODING_E_AC3 (false). */
    val useJocEncoding: Boolean = true,
    /** Explicit user choice to send DTS core only. Never applied automatically. */
    val dtsCoreOnly: Boolean = false,
    /** Mode A TrueHD: access units per AudioTrack write (ExoPlayer uses 16). */
    val truehdChunk: Int = 16,
    /** PCM output as 32-bit float (exact for 24-bit sources) or 16-bit integer. */
    val pcmFloat: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("rawChannelConfig", rawChannelConfig.name)
        .put("useJocEncoding", useJocEncoding)
        .put("dtsCoreOnly", dtsCoreOnly)
        .put("truehdChunk", truehdChunk)
        .put("pcmFloat", pcmFloat)

    fun summary(mode: ConcreteMode, key: AudioCodecKey): String = buildList {
        if (mode == ConcreteMode.RAW) {
            add(rawChannelConfig.label)
            if (key == AudioCodecKey.EAC3_JOC) add(if (useJocEncoding) "E_AC3_JOC encoding" else "E_AC3 encoding")
            if (key.isTrueHd) add("TrueHD x$truehdChunk")
        }
        if (mode == ConcreteMode.IEC61937 && (key.isTrueHd || key.isDtsHd) && !dtsCoreOnly) add("HBR 8ch @ 192 kHz")
        if (dtsCoreOnly && key.isDtsHd) add("DTS core only (explicit)")
        if (mode == ConcreteMode.PCM) add(if (pcmFloat) "PCM float32" else "PCM 16-bit")
    }.joinToString(", ").ifEmpty { "default" }

    companion object {
        fun fromJson(o: JSONObject?): OutputOptions {
            if (o == null) return OutputOptions()
            return OutputOptions(
                rawChannelConfig = runCatching { RawChannelConfig.valueOf(o.optString("rawChannelConfig")) }
                    .getOrDefault(RawChannelConfig.SOURCE),
                useJocEncoding = o.optBoolean("useJocEncoding", true),
                dtsCoreOnly = o.optBoolean("dtsCoreOnly", false),
                truehdChunk = o.optInt("truehdChunk", 16),
                pcmFloat = o.optBoolean("pcmFloat", true),
            )
        }
    }
}

/** Everything needed to configure the native packetizer and create the AudioTrack. */
data class OutputPlan(
    val requested: OutputMode,
    val mode: ConcreteMode,
    val codecKey: AudioCodecKey,
    val options: OutputOptions,
    val encoding: Int,
    val sampleRate: Int,
    val channelMask: Int,
    val channelCount: Int,
    /** Upper bound of the stream's byte rate, used for AudioTrack buffer sizing. */
    val maxBytesPerSecond: Int,
    val dtshdRate: Int,
    val notes: List<String>,
) {
    val encodingName: String get() = AudioEncodings.name(encoding)
}

object AudioEncodings {
    fun name(encoding: Int): String = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> "ENCODING_PCM_16BIT"
        AudioFormat.ENCODING_PCM_FLOAT -> "ENCODING_PCM_FLOAT"
        AudioFormat.ENCODING_AC3 -> "ENCODING_AC3"
        AudioFormat.ENCODING_E_AC3 -> "ENCODING_E_AC3"
        AudioFormat.ENCODING_E_AC3_JOC -> "ENCODING_E_AC3_JOC"
        AudioFormat.ENCODING_DOLBY_TRUEHD -> "ENCODING_DOLBY_TRUEHD"
        AudioFormat.ENCODING_DOLBY_MAT -> "ENCODING_DOLBY_MAT"
        AudioFormat.ENCODING_DTS -> "ENCODING_DTS"
        AudioFormat.ENCODING_DTS_HD -> "ENCODING_DTS_HD"
        AudioFormat.ENCODING_IEC61937 -> "ENCODING_IEC61937"
        AudioFormat.ENCODING_AAC_LC -> "ENCODING_AAC_LC"
        else -> "ENCODING_$encoding"
    }

    fun channelMaskFor(count: Int): Int = when (count) {
        1 -> AudioFormat.CHANNEL_OUT_MONO
        2 -> AudioFormat.CHANNEL_OUT_STEREO
        3 -> AudioFormat.CHANNEL_OUT_STEREO or AudioFormat.CHANNEL_OUT_FRONT_CENTER
        4 -> AudioFormat.CHANNEL_OUT_QUAD
        5 -> AudioFormat.CHANNEL_OUT_QUAD or AudioFormat.CHANNEL_OUT_FRONT_CENTER
        6 -> AudioFormat.CHANNEL_OUT_5POINT1
        7 -> AudioFormat.CHANNEL_OUT_5POINT1 or AudioFormat.CHANNEL_OUT_BACK_CENTER
        else -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
    }

    fun channelMaskName(mask: Int): String = when (mask) {
        AudioFormat.CHANNEL_OUT_MONO -> "MONO"
        AudioFormat.CHANNEL_OUT_STEREO -> "STEREO"
        AudioFormat.CHANNEL_OUT_QUAD -> "QUAD"
        AudioFormat.CHANNEL_OUT_5POINT1 -> "5POINT1"
        AudioFormat.CHANNEL_OUT_7POINT1_SURROUND -> "7POINT1_SURROUND"
        else -> "0x" + Integer.toHexString(mask)
    }
}

/**
 * Decides encoding, carrier rate and channel mask for each mode and codec.
 *
 * IEC 61937 carrier parameters (IEC 61937-2/-3/-5, as produced by FFmpeg's spdif muxer):
 *   AC3            2ch @ source rate (48 kHz)        6144-byte bursts
 *   E-AC3          2ch @ 4x source rate (192 kHz)    24576-byte bursts
 *   DTS core       2ch @ source rate                 type I/II/III
 *   DTS-HD (MA/X)  8ch @ 192 kHz (HBR, 768 kHz eq.)  type IV, dtshd_rate=768000
 *   TrueHD         8ch @ 192 kHz (HBR)               MAT frames, 61440-byte bursts
 */
object OutputPlanner {
    sealed interface Result {
        data class Ok(val plan: OutputPlan) : Result
        data class Error(val failure: PlaybackFailure) : Result
    }

    fun plan(stream: AudioStreamInfo, requested: OutputMode, options: OutputOptions, validated: ValidatedMethod?): Result {
        val key = stream.codecKey
        return when (requested) {
            OutputMode.A_RAW -> planRaw(stream, key, options, requested)
            OutputMode.B_IEC61937 -> planIec(stream, key, options, requested)
            OutputMode.C_PCM -> planPcm(stream, key, options, requested, diagnostic = key.bitstream)
            OutputMode.D_AUTO -> when {
                !key.bitstream -> planPcm(stream, key, options, requested, diagnostic = false)
                validated == null -> Result.Error(
                    PlaybackFailure(
                        FailureCategory.NO_VALIDATED_METHOD,
                        "No validated bitstream method for ${key.label}. Run Mode A or B, confirm the Denon shows " +
                            "${key.expected.joinToString(" / ") { it.label }}, and save the result. " +
                            "PCM is not used as a substitute.",
                    ),
                )
                else -> when (validated.mode) {
                    ConcreteMode.RAW -> planRaw(stream, key, validated.options, requested)
                    ConcreteMode.IEC61937 -> planIec(stream, key, validated.options, requested)
                    ConcreteMode.PCM -> Result.Error(
                        PlaybackFailure(FailureCategory.INTERNAL, "Validated method for ${key.label} is PCM; refusing"),
                    )
                }
            }
        }
    }

    private fun unsupported(msg: String) = Result.Error(PlaybackFailure(FailureCategory.UNSUPPORTED_MEDIA, msg))

    private fun maxRate(key: AudioCodecKey, coreOnly: Boolean): Int = when {
        key == AudioCodecKey.AC3 -> 640_000 / 8
        key.isEac3 -> 6_144_000 / 8
        key.isTrueHd -> 24_500_000 / 8
        key.isDtsHd && !coreOnly -> 18_000_000 / 8
        key.isDts -> 1_536_000 / 8
        else -> 1_000_000
    }

    private fun planRaw(s: AudioStreamInfo, key: AudioCodecKey, o: OutputOptions, req: OutputMode): Result {
        if (!key.bitstream) return unsupported("${key.label} has no compressed passthrough path by design; it is decoded to PCM")
        val notes = mutableListOf<String>()
        val encoding = when {
            key == AudioCodecKey.AC3 -> AudioFormat.ENCODING_AC3
            key == AudioCodecKey.EAC3_JOC && o.useJocEncoding -> AudioFormat.ENCODING_E_AC3_JOC
            key.isEac3 -> AudioFormat.ENCODING_E_AC3
            key.isTrueHd -> AudioFormat.ENCODING_DOLBY_TRUEHD
            key.isDtsHd && !o.dtsCoreOnly -> AudioFormat.ENCODING_DTS_HD
            key.isDts -> AudioFormat.ENCODING_DTS
            else -> return unsupported("no AudioTrack encoding for ${key.label}")
        }
        if (key.isDtsHd && o.dtsCoreOnly) notes += "DTS core only was explicitly selected; HD extensions are removed"
        if (key == AudioCodecKey.EAC3_JOC && !o.useJocEncoding) notes += "JOC stream sent as plain E_AC3 encoding (Atmos metadata is still inside the bitstream)"
        val channels = if (o.rawChannelConfig == RawChannelConfig.STEREO) 2 else s.channels.coerceIn(1, 8)
        return Result.Ok(
            OutputPlan(
                requested = req, mode = ConcreteMode.RAW, codecKey = key, options = o,
                encoding = encoding,
                sampleRate = s.sampleRate,
                channelMask = AudioEncodings.channelMaskFor(channels),
                channelCount = channels,
                maxBytesPerSecond = maxRate(key, o.dtsCoreOnly),
                dtshdRate = 0,
                notes = notes,
            ),
        )
    }

    private fun planIec(s: AudioStreamInfo, key: AudioCodecKey, o: OutputOptions, req: OutputMode): Result {
        if (!key.bitstream) return unsupported("${key.label} is not sent as IEC 61937 by design; it is decoded to PCM")
        val notes = mutableListOf<String>()
        val hbr = key.isTrueHd || (key.isDtsHd && !o.dtsCoreOnly)
        val (rate, channels) = when {
            key == AudioCodecKey.AC3 -> s.sampleRate to 2
            key.isEac3 -> s.sampleRate * 4 to 2
            hbr -> 192_000 to 8
            key.isDts -> s.sampleRate to 2
            else -> return unsupported("no IEC 61937 mapping for ${key.label}")
        }
        if (key.isDtsHd && o.dtsCoreOnly) notes += "DTS core only was explicitly selected; HD extensions are removed"
        return Result.Ok(
            OutputPlan(
                requested = req, mode = ConcreteMode.IEC61937, codecKey = key, options = o,
                encoding = AudioFormat.ENCODING_IEC61937,
                sampleRate = rate,
                channelMask = AudioEncodings.channelMaskFor(channels),
                channelCount = channels,
                maxBytesPerSecond = rate * channels * 2,
                dtshdRate = if (key.isDtsHd && !o.dtsCoreOnly) 768_000 else 0,
                notes = notes,
            ),
        )
    }

    private fun planPcm(s: AudioStreamInfo, key: AudioCodecKey, o: OutputOptions, req: OutputMode, diagnostic: Boolean): Result {
        val decoded = if (s.decodedChannels > 0) s.decodedChannels else s.channels
        val channels = when {
            decoded <= 1 -> 1
            decoded == 2 -> 2
            decoded <= 6 -> 6
            else -> 8
        }
        val notes = mutableListOf<String>()
        if (diagnostic) notes += "PCM reference mode: ${key.label} is being DECODED, not passed through. Diagnostic only."
        if (key.isTrueHd || key == AudioCodecKey.EAC3_JOC || key == AudioCodecKey.DTS_X) notes += "Object metadata (Atmos/DTS:X) is lost when decoding"
        if (decoded != channels) notes += "Decoded $decoded channels mapped to $channels-channel output"
        if (!o.pcmFloat && (s.bitsPerRawSample > 16 || key.isTrueHd || key.isDtsHd)) notes += "16-bit output truncates this source's precision"
        return Result.Ok(
            OutputPlan(
                requested = req, mode = ConcreteMode.PCM, codecKey = key, options = o,
                encoding = if (o.pcmFloat) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT,
                sampleRate = s.sampleRate,
                channelMask = AudioEncodings.channelMaskFor(channels),
                channelCount = channels,
                maxBytesPerSecond = s.sampleRate * channels * (if (o.pcmFloat) 4 else 2),
                dtshdRate = 0,
                notes = notes,
            ),
        )
    }
}

/** A method confirmed on the receiver, used by Mode D. */
data class ValidatedMethod(val mode: ConcreteMode, val options: OutputOptions, val validatedAtMs: Long)
