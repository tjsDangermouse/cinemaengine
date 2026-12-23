package dev.cinemaengine.engine.demux

import dev.cinemaengine.engine.audio.AudioCodecKey
import dev.cinemaengine.engine.audio.AudioTrackName
import dev.cinemaengine.engine.player.Chapter
import org.json.JSONObject

/** Parsed form of the JSON produced by DemuxEngine::mediaInfoJson (native). */
data class MediaInfo(
    val container: String,
    val containerLongName: String,
    val durationUs: Long,
    val bitRate: Long,
    val chapterCount: Int,
    /** The container's start time: packet times are on this clock; seek positions are relative to it. */
    val startTimeUs: Long,
    val chapters: List<Chapter>,
    val audio: List<AudioStreamInfo>,
    val video: List<VideoStreamInfo>,
    val subtitleCount: Int,
    val subtitles: List<SubtitleStreamInfo> = emptyList(),
    val attachmentCount: Int,
    val rawJson: String,
) {
    companion object {
        fun parse(json: String): MediaInfo {
            val o = JSONObject(json)
            val streams = o.optJSONArray("streams")
            val audio = mutableListOf<AudioStreamInfo>()
            val video = mutableListOf<VideoStreamInfo>()
            var subs = 0
            val subtitles = mutableListOf<SubtitleStreamInfo>()
            var attachments = 0
            if (streams != null) {
                for (i in 0 until streams.length()) {
                    val s = streams.getJSONObject(i)
                    when (s.optString("type")) {
                        "audio" -> audio += AudioStreamInfo.from(s)
                        "video" -> if (!s.optBoolean("attachedPicture")) video += VideoStreamInfo.from(s) else attachments++
                        "subtitle" -> { subs++; subtitles += SubtitleStreamInfo.from(s) }
                        "attachment" -> attachments++
                    }
                }
            }
            return MediaInfo(
                container = o.optString("container"),
                containerLongName = o.optString("containerLongName"),
                durationUs = o.optLong("durationUs", -1),
                bitRate = o.optLong("bitRate"),
                chapterCount = o.optInt("chapterCount"),
                startTimeUs = o.optLong("startTimeUs", 0),
                chapters = o.optJSONArray("chapters")?.let { a ->
                    (0 until a.length()).map { i -> a.getJSONObject(i).let { c -> Chapter(c.optLong("startUs"), c.optString("title")) } }
                }?.sortedBy { it.startUs } ?: emptyList(),
                audio = audio,
                video = video,
                subtitleCount = subs,
                subtitles = subtitles,
                attachmentCount = attachments,
                rawJson = json,
            )
        }
    }
}

data class AudioStreamInfo(
    val index: Int,
    val codec: String,
    val codecLongName: String,
    val profile: Int,
    val profileName: String,
    val channels: Int,
    val channelLayout: String,
    val sampleRate: Int,
    val bitsPerRawSample: Int,
    val bitRate: Long,
    val bpsTag: Long,
    val approxKbps: Double,
    val language: String,
    val title: String,
    val isDefault: Boolean,
    val atmos: Boolean,
    val dtsX: Boolean,
    val titleMentionsAtmos: Boolean,
    val titleMentionsDtsX: Boolean,
    val probeDecoded: Boolean,
    val decodedChannels: Int,
    val decodedLayout: String,
    val decodedSampleFormat: String,
    val probeError: String,
) {
    val codecKey: AudioCodecKey get() = AudioCodecKey.classify(codec, profile, atmos, dtsX)

    /** Best available bitrate: container value, mkvmerge BPS tag, or measured over the probe window. */
    val bitrateBps: Long get() = when {
        bitRate > 0 -> bitRate
        bpsTag > 0 -> bpsTag
        approxKbps > 0 -> (approxKbps * 1000).toLong()
        else -> 0
    }
    val bitrateSource: String get() = when {
        bitRate > 0 -> "container"
        bpsTag > 0 -> "BPS tag"
        approxKbps > 0 -> "measured (first seconds)"
        else -> "unknown"
    }

    /** How object audio was identified: from the bitstream (decoder) or only from the track title. */
    val objectAudioEvidence: String get() = when {
        atmos -> "Dolby Atmos (bitstream)"
        dtsX -> "DTS:X (bitstream)"
        titleMentionsAtmos -> "Title says Atmos; not confirmed in bitstream"
        titleMentionsDtsX -> "Title says DTS:X; not confirmed in bitstream"
        else -> "None identified"
    }

    /** The name in the audio menus, e.g. "Eng Dolby TrueHD 7.1" ([AudioTrackName]); [label] is the technical one. */
    val menuName: String get() = AudioTrackName.of(language, codecKey, codec, channels, channelLayout)

    val label: String get() = buildString {
        append("#$index ${codecKey.label}")
        if (channelLayout.isNotEmpty()) append("  $channelLayout") else append("  ${channels}ch")
        if (sampleRate > 0) append("  ${sampleRate / 1000.0} kHz")
        if (language.isNotEmpty() && language != "und") append("  [$language]")
        if (title.isNotEmpty()) append("  \"$title\"")
        if (isDefault) append("  (default)")
    }

    companion object {
        fun from(s: JSONObject): AudioStreamInfo {
            val p = s.optJSONObject("probe")
            return AudioStreamInfo(
                index = s.optInt("index"),
                codec = s.optString("codec"),
                codecLongName = s.optString("codecLongName"),
                profile = s.optInt("profile", -99),
                profileName = s.optString("profileName"),
                channels = s.optInt("channels"),
                channelLayout = s.optString("channelLayout"),
                sampleRate = s.optInt("sampleRate"),
                bitsPerRawSample = s.optInt("bitsPerRawSample"),
                bitRate = s.optLong("bitRate"),
                bpsTag = s.optLong("bpsTag"),
                approxKbps = p?.optDouble("approxKbps") ?: 0.0,
                language = s.optString("language"),
                title = s.optString("title"),
                isDefault = s.optBoolean("default"),
                atmos = s.optBoolean("atmos"),
                dtsX = s.optBoolean("dtsX"),
                titleMentionsAtmos = s.optBoolean("titleMentionsAtmos"),
                titleMentionsDtsX = s.optBoolean("titleMentionsDtsX"),
                probeDecoded = p?.optBoolean("decodedFrame") ?: false,
                decodedChannels = p?.optInt("decodedChannels") ?: 0,
                decodedLayout = p?.optString("decodedLayout") ?: "",
                decodedSampleFormat = p?.optString("decodedSampleFormat") ?: "",
                probeError = p?.optString("error") ?: "",
            )
        }
    }
}

data class VideoStreamInfo(
    val index: Int,
    val codec: String,
    val profileName: String,
    val width: Int,
    val height: Int,
    val frameRate: Double,
    val pixelFormat: String,
    val colorTransfer: String,
    val dolbyVisionProfile: Int?,
    val dolbyVisionElPresent: Boolean,
    val hdr10Metadata: Boolean,
) {
    val hdrLabel: String get() = when {
        dolbyVisionProfile != null -> "Dolby Vision P$dolbyVisionProfile${if (dolbyVisionElPresent) " (EL present)" else ""}"
        colorTransfer == "smpte2084" -> if (hdr10Metadata) "HDR10" else "PQ (no static metadata)"
        colorTransfer == "arib-std-b67" -> "HLG"
        else -> "SDR"
    }

    companion object {
        fun from(s: JSONObject): VideoStreamInfo {
            val dv = s.optJSONObject("dolbyVision")
            return VideoStreamInfo(
                index = s.optInt("index"),
                codec = s.optString("codec"),
                profileName = s.optString("profileName"),
                width = s.optInt("width"),
                height = s.optInt("height"),
                frameRate = s.optDouble("frameRate", 0.0),
                pixelFormat = s.optString("pixelFormat"),
                colorTransfer = s.optString("colorTransfer"),
                dolbyVisionProfile = dv?.optInt("profile"),
                dolbyVisionElPresent = dv?.optBoolean("elPresent") ?: false,
                hdr10Metadata = s.optBoolean("masteringDisplayMetadata"),
            )
        }
    }
}

/** A subtitle stream in the file, as FFmpeg reports it. */
data class SubtitleStreamInfo(
    val index: Int,
    val codec: String,
    val language: String,
    val title: String,
    val isDefault: Boolean,
    val forced: Boolean,
) {
    /** Blu-ray, DVD and DVB subtitles are pictures; the rest are text. */
    val isPicture: Boolean get() = codec in setOf("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "xsub")

    val formatName: String get() = when (codec) {
        "subrip", "srt" -> "SRT"
        "ass", "ssa" -> "ASS"
        "mov_text" -> "MP4 text"
        "webvtt" -> "WebVTT"
        "hdmv_pgs_subtitle" -> "PGS"
        "dvd_subtitle" -> "VobSub"
        "dvb_subtitle" -> "DVB"
        else -> codec.uppercase()
    }

    val label: String get() = buildString {
        append(title.ifEmpty { language.takeIf { it.isNotEmpty() && it != "und" } ?: "Track #$index" })
        if (title.isNotEmpty() && language.isNotEmpty() && language != "und") append(" [$language]")
        if (forced) append(" (forced)")
    }

    companion object {
        fun from(o: JSONObject) = SubtitleStreamInfo(
            index = o.optInt("index"),
            codec = o.optString("codec"),
            language = o.optString("language"),
            title = o.optString("title"),
            isDefault = o.optBoolean("default"),
            forced = o.optBoolean("forced"),
        )
    }
}
