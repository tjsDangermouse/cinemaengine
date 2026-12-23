package dev.cinemaengine.engine.audio

import java.util.Locale

/**
 * The short name an audio track gets in the audio menus: language, format and channels, e.g.
 * "Eng AC3 5.1", "Eng Dolby TrueHD 7.1", "Eng TrueHD Atmos", "Fre AAC Stereo". Object audio
 * (Atmos, DTS:X) has no fixed channel count, so none is given. Parts that aren't known are left out.
 * Diagnostics keep the full technical labels; this is only for choosing a track.
 */
object AudioTrackName {
    fun of(language: String, key: AudioCodecKey, codec: String, channels: Int?, layout: String): String =
        listOfNotNull(
            language(language),
            format(key, codec),
            channels(channels, layout).takeIf { key != AudioCodecKey.TRUEHD_ATMOS && key != AudioCodecKey.EAC3_JOC && key != AudioCodecKey.DTS_X },
        ).joinToString(" ")

    fun format(key: AudioCodecKey, codec: String): String = when (key) {
        AudioCodecKey.AC3 -> "AC3"
        AudioCodecKey.EAC3 -> "E-AC3"
        AudioCodecKey.EAC3_JOC -> "DD+ Atmos"
        AudioCodecKey.TRUEHD -> "Dolby TrueHD"
        AudioCodecKey.TRUEHD_ATMOS -> "TrueHD Atmos"
        AudioCodecKey.DTS -> "DTS"
        AudioCodecKey.DTS_HD_HRA -> "DTS-HD HRA"
        AudioCodecKey.DTS_HD_MA -> "DTS-HD MA"
        AudioCodecKey.DTS_X -> "DTS:X"
        AudioCodecKey.AAC -> "AAC"
        AudioCodecKey.LPCM -> "PCM"
        AudioCodecKey.OTHER -> when (val c = codec.lowercase()) {
            "flac" -> "FLAC"
            "alac" -> "ALAC"
            "opus" -> "Opus"
            "vorbis" -> "Vorbis"
            "mp3", "mp2" -> c.uppercase()
            "" -> "Audio"
            else -> c.uppercase()
        }
    }

    /** "Mono", "Stereo", "5.1", "7.1"; from the layout when it names one, else from the count. */
    fun channels(count: Int?, layout: String): String? {
        val l = layout.substringBefore('(').trim().lowercase()
        val n = count ?: 0
        return when {
            l == "mono" || (l.isEmpty() && n == 1) -> "Mono"
            l == "stereo" || l == "2.0" || (l.isEmpty() && n == 2) -> "Stereo"
            l.matches(Regex("\\d\\.\\d")) -> l
            l == "quad" -> "4.0"
            n == 6 -> "5.1"
            n == 7 -> "6.1"
            n == 8 -> "7.1"
            n > 0 -> "${n}ch"
            else -> null
        }
    }

    /**
     * A track's own title when it says more than its menu name (e.g. "Director's commentary"), so
     * two tracks of the same format can be told apart; null when it only repeats the format
     * ("Surround 5.1", "English Dolby TrueHD 7.1 Atmos").
     */
    fun extraTitle(title: String, menuName: String): String? {
        val t = title.trim()
        if (t.isEmpty()) return null
        val known = menuName.lowercase().split(' ', '-', ':', '+').toSet() + FORMAT_WORDS
        val words = t.lowercase().split(Regex("[^\\p{L}\\p{N}.]+")).filter { it.isNotEmpty() }
        return t.takeIf { words.any { w -> w !in known && !w.matches(Regex("[\\d.]+(ch)?")) } }
    }

    private val FORMAT_WORDS = setOf(
        "surround", "stereo", "mono", "audio", "dolby", "digital", "plus", "dd", "ddp", "truehd", "true", "hd", "atmos",
        "dts", "ma", "hra", "x", "master", "high", "resolution", "lossless", "ac3", "eac3", "e", "aac", "lc", "pcm", "lpcm",
        "flac", "opus", "channel", "channels", "ch", "kbps", "kb", "s", "khz", "bit", "default", "original",
        "english", "french", "german", "spanish", "italian", "japanese",
    )

    /** "eng", "en" or "English" → "Eng"; none for an undetermined or missing language. */
    fun language(code: String): String? {
        val c = code.trim().lowercase()
        if (c.isEmpty() || c in setOf("und", "zxx", "mul", "mis", "unknown")) return null
        val three = when (c.length) {
            2 -> runCatching { Locale(c).isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() } ?: c
            else -> c.take(3)
        }
        return three.replaceFirstChar { it.titlecase(Locale.ROOT) }
    }
}
