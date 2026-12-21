package dev.cinemaengine.engine.audio

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodecList
import android.os.Build
import android.provider.Settings

/**
 * Reports what Fire OS *advertises*. None of this proves what reaches the HDMI output;
 * that is only established by the receiver's signal display (see ValidationStore).
 */
object AudioCapabilityProbe {

    data class DeviceEntry(
        val id: Int,
        val type: String,
        val name: String,
        val encodings: List<String>,
        val channelCounts: List<Int>,
        val sampleRates: List<Int>,
    )

    data class DirectEntry(
        val label: String,
        val encoding: Int,
        val sampleRate: Int,
        val channelMask: Int,
        val directSupported: Boolean?,
        val minBufferSize: Int,
    )

    data class Report(
        val device: Map<String, String>,
        val outputs: List<DeviceEntry>,
        val hdmiPlugEncodings: List<String>?,
        val hdmiPlugMaxChannels: Int?,
        val globalSettings: Map<String, String?>,
        val audioManagerProps: Map<String, String?>,
        val direct: List<DirectEntry>,
        val audioDecoders: List<String>,
    )

    val movieAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
        .build()

    private val probeMatrix: List<Triple<String, Int, Pair<Int, Int>>> = listOf(
        Triple("AC3 48k 5.1", AudioFormat.ENCODING_AC3, 48_000 to AudioFormat.CHANNEL_OUT_5POINT1),
        Triple("AC3 48k 2.0", AudioFormat.ENCODING_AC3, 48_000 to AudioFormat.CHANNEL_OUT_STEREO),
        Triple("E-AC3 48k 5.1", AudioFormat.ENCODING_E_AC3, 48_000 to AudioFormat.CHANNEL_OUT_5POINT1),
        Triple("E-AC3 48k 7.1", AudioFormat.ENCODING_E_AC3, 48_000 to AudioFormat.CHANNEL_OUT_7POINT1_SURROUND),
        Triple("E-AC3 JOC 48k 5.1", AudioFormat.ENCODING_E_AC3_JOC, 48_000 to AudioFormat.CHANNEL_OUT_5POINT1),
        Triple("TrueHD 48k 7.1", AudioFormat.ENCODING_DOLBY_TRUEHD, 48_000 to AudioFormat.CHANNEL_OUT_7POINT1_SURROUND),
        Triple("TrueHD 48k 5.1", AudioFormat.ENCODING_DOLBY_TRUEHD, 48_000 to AudioFormat.CHANNEL_OUT_5POINT1),
        Triple("Dolby MAT 48k 7.1", AudioFormat.ENCODING_DOLBY_MAT, 48_000 to AudioFormat.CHANNEL_OUT_7POINT1_SURROUND),
        Triple("DTS 48k 5.1", AudioFormat.ENCODING_DTS, 48_000 to AudioFormat.CHANNEL_OUT_5POINT1),
        Triple("DTS 48k 2.0", AudioFormat.ENCODING_DTS, 48_000 to AudioFormat.CHANNEL_OUT_STEREO),
        Triple("DTS-HD 48k 7.1", AudioFormat.ENCODING_DTS_HD, 48_000 to AudioFormat.CHANNEL_OUT_7POINT1_SURROUND),
        Triple("DTS-HD 48k 5.1", AudioFormat.ENCODING_DTS_HD, 48_000 to AudioFormat.CHANNEL_OUT_5POINT1),
        Triple("IEC61937 48k 2.0 (AC3/DTS)", AudioFormat.ENCODING_IEC61937, 48_000 to AudioFormat.CHANNEL_OUT_STEREO),
        Triple("IEC61937 192k 2.0 (E-AC3)", AudioFormat.ENCODING_IEC61937, 192_000 to AudioFormat.CHANNEL_OUT_STEREO),
        Triple("IEC61937 192k 7.1 (HBR: TrueHD/DTS-HD)", AudioFormat.ENCODING_IEC61937, 192_000 to AudioFormat.CHANNEL_OUT_7POINT1_SURROUND),
        Triple("PCM16 48k 2.0", AudioFormat.ENCODING_PCM_16BIT, 48_000 to AudioFormat.CHANNEL_OUT_STEREO),
        Triple("PCM16 48k 5.1", AudioFormat.ENCODING_PCM_16BIT, 48_000 to AudioFormat.CHANNEL_OUT_5POINT1),
        Triple("PCM16 48k 7.1", AudioFormat.ENCODING_PCM_16BIT, 48_000 to AudioFormat.CHANNEL_OUT_7POINT1_SURROUND),
    )

    // Deprecated in API 33 in favour of AudioManager.getDirectPlaybackSupport, which does not
    // exist on Android 11 (the target), so this is the correct API here.
    @Suppress("DEPRECATION")
    fun isDirectSupported(encoding: Int, sampleRate: Int, channelMask: Int): Boolean? = runCatching {
        AudioTrack.isDirectPlaybackSupported(format(encoding, sampleRate, channelMask), movieAttributes)
    }.getOrNull()

    fun format(encoding: Int, sampleRate: Int, channelMask: Int): AudioFormat = AudioFormat.Builder()
        .setEncoding(encoding)
        .setSampleRate(sampleRate)
        .setChannelMask(channelMask)
        .build()

    fun deviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI_ARC"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "LINE_DIGITAL"
        AudioDeviceInfo.TYPE_TELEPHONY -> "TELEPHONY"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        AudioDeviceInfo.TYPE_IP -> "IP"
        AudioDeviceInfo.TYPE_BUS -> "BUS"
        else -> "TYPE_$type"
    }

    fun describeDevice(d: AudioDeviceInfo?): String =
        if (d == null) "none reported" else "${deviceTypeName(d.type)} \"${d.productName}\" (id ${d.id})"

    fun probe(context: Context): Report {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { d ->
            DeviceEntry(
                id = d.id,
                type = deviceTypeName(d.type),
                name = d.productName?.toString() ?: "",
                encodings = d.encodings.map { AudioEncodings.name(it) },
                channelCounts = d.channelCounts.toList(),
                sampleRates = d.sampleRates.toList(),
            )
        }

        // Sticky broadcast with what the HDMI sink (the Denon) reported over EDID.
        val plug: Intent? = context.registerReceiver(null, IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG))
        val plugEncodings = plug?.getIntArrayExtra(AudioManager.EXTRA_ENCODINGS)?.map { AudioEncodings.name(it) }
        val plugMaxCh = plug?.getIntExtra(AudioManager.EXTRA_MAX_CHANNEL_COUNT, -1)?.takeIf { it >= 0 }

        val cr = context.contentResolver
        val globalKeys = listOf(
            "external_surround_sound_enabled", // Amazon Fire OS (used by ExoPlayer's AudioCapabilities)
            "encoded_surround_output",          // AOSP Settings.Global.ENCODED_SURROUND_OUTPUT
            "encoded_surround_output_enabled_formats",
            "hdmi_control_enabled",
        )
        val globals = globalKeys.associateWith { k -> runCatching { Settings.Global.getString(cr, k) }.getOrNull() }

        val props = mapOf(
            "PROPERTY_OUTPUT_SAMPLE_RATE" to am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE),
            "PROPERTY_OUTPUT_FRAMES_PER_BUFFER" to am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER),
        )

        val direct = probeMatrix.map { (label, enc, rm) ->
            DirectEntry(
                label = label,
                encoding = enc,
                sampleRate = rm.first,
                channelMask = rm.second,
                directSupported = isDirectSupported(enc, rm.first, rm.second),
                minBufferSize = runCatching { AudioTrack.getMinBufferSize(rm.first, rm.second, enc) }.getOrDefault(-99),
            )
        }

        val decoders = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { !it.isEncoder && it.supportedTypes.any { t -> t.startsWith("audio/") } }
            .map { "${it.name}: ${it.supportedTypes.joinToString()}" }

        val device = linkedMapOf(
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "device" to Build.DEVICE,
            "sdk" to Build.VERSION.SDK_INT.toString(),
            "release" to Build.VERSION.RELEASE,
            "build" to Build.DISPLAY,
            "incremental" to Build.VERSION.INCREMENTAL,
            "supportedAbis" to Build.SUPPORTED_ABIS.joinToString(),
        )

        return Report(device, outputs, plugEncodings, plugMaxCh, globals, props, direct, decoders)
    }
}
