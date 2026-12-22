package dev.cinemaengine.provider.plex

/**
 * Picks the best-quality version of a film that Plex lists more than once (several files for the
 * same title). Picture comes first: resolution, then HDR (Dolby Vision over HDR10 over HLG over
 * SDR). Then sound: lossless with Atmos or DTS:X, lossless, lossy with Atmos, and so on, then the
 * channel count. Then the colour bit depth and, last, the bit rate. Sound is judged on the track
 * that would play (Plex's selected track, else the default, else the first), as that is what is heard.
 * Needs full metadata: list entries carry no streams, so only resolution and bit rate count there.
 */
object PlexVersions {

    /** Index of the best version in [media]; 0 for an empty or single list. */
    fun best(media: List<PlexMedia>): Int =
        media.indices.maxWithOrNull(compareBy<Int> { score(media[it]) }.thenByDescending { it }) ?: 0

    /** Comparable quality of one version: larger is better. */
    fun score(m: PlexMedia): Score {
        val part = m.parts.firstOrNull()
        val video = part?.video
        val audio = part?.audio?.let { a -> a.firstOrNull { it.selected } ?: a.firstOrNull { it.default } ?: a.firstOrNull() }
        return Score(
            resolution = resolutionTier(video?.width ?: m.width, video?.height ?: m.height, m.videoResolution),
            hdr = video?.let { hdrTier(it) } ?: 0,
            sound = audio?.let { soundTier(it) } ?: soundTier(m.audioCodec, ""),
            channels = audio?.channels ?: m.audioChannels ?: 0,
            bitDepth = video?.bitDepth ?: 0,
            bitrateKbps = m.bitrateKbps ?: 0,
        )
    }

    data class Score(
        val resolution: Int,
        val hdr: Int,
        val sound: Int,
        val channels: Int,
        val bitDepth: Int,
        val bitrateKbps: Int,
    ) : Comparable<Score> {
        override fun compareTo(other: Score): Int = compareValuesBy(
            this, other, Score::resolution, Score::hdr, Score::sound, Score::channels, Score::bitDepth, Score::bitrateKbps,
        )
    }

    /** 4 = 4K, 3 = 1080p, 2 = 720p, 1 = SD, 0 = unknown. By width, so a 2.39:1 crop (3840×1600) still counts as 4K. */
    fun resolutionTier(width: Int?, height: Int?, label: String): Int {
        if (width != null && width > 0) return when {
            width >= 3200 -> 4
            width >= 1700 -> 3
            width >= 1200 -> 2
            else -> 1
        }
        if (height != null && height > 0) return when {
            height >= 1800 -> 4
            height >= 900 -> 3
            height >= 650 -> 2
            else -> 1
        }
        return when (label.lowercase()) {
            "4k", "2160" -> 4
            "1080" -> 3
            "720" -> 2
            "" -> 0
            else -> 1
        }
    }

    /** 3 = Dolby Vision, 2 = HDR10, 1 = HLG, 0 = SDR. */
    fun hdrTier(v: PlexStream): Int = when {
        v.doviProfile != null -> 3
        v.colorTrc == "smpte2084" -> 2
        v.colorTrc == "arib-std-b67" -> 1
        else -> 0
    }

    private fun soundTier(a: PlexStream): Int =
        soundTier(a.codec, a.profile, objectAudio = a.mentionsAtmos || a.mentionsDtsX || a.profile.lowercase() == "x")

    /**
     * 7 = lossless with Atmos/DTS:X, 6 = lossless, 5 = lossy with Atmos/DTS:X, 4 = DTS-HD HRA,
     * 3 = Dolby Digital Plus, 2 = DTS or Dolby Digital, 1 = anything else (AAC, MP3...), 0 = none.
     */
    fun soundTier(codec: String, profile: String, objectAudio: Boolean = false): Int {
        val fam = PlexStreamMap.family(codec)
        val p = profile.lowercase()
        val lossless = fam == "truehd" || fam == "pcm" || fam == "flac" || (fam == "dts" && (p == "ma" || p == "x"))
        return when {
            codec.isEmpty() -> 0
            lossless && objectAudio -> 7
            lossless -> 6
            objectAudio -> 5
            fam == "dts" && p == "hra" -> 4
            fam == "eac3" -> 3
            fam == "dts" || fam == "ac3" -> 2
            else -> 1
        }
    }
}
