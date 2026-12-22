package dev.cinemaengine.engine.subtitle

/**
 * One subtitle event on the stream's clock (packet times, like the audio clock).
 * [endUs] -1 = shown until the next cue (Blu-ray and DVD pictures work that way); a cue with
 * neither text nor pictures only ends the one before it.
 */
data class SubtitleCue(
    val startUs: Long,
    val endUs: Long,
    /** Text events as ASS event text: styling in `{\...}` tags, `\N` for a line break. */
    val text: List<String> = emptyList(),
    val pictures: List<SubtitlePicture> = emptyList(),
    /** The pictures' coordinate space (the video frame, usually); 0 = unknown, use the video size. */
    val canvasW: Int = 0,
    val canvasH: Int = 0,
) {
    val isClear: Boolean get() = text.isEmpty() && pictures.isEmpty()
}

/** A subtitle picture placed on the canvas. [image] is an android.graphics.Bitmap (Any keeps this testable). */
data class SubtitlePicture(val x: Int, val y: Int, val w: Int, val h: Int, val image: Any)

/**
 * The cues of the subtitle track playing, and which of them show at a given time. Thread-safe:
 * the reading thread adds, the screen asks.
 */
class SubtitleTimeline {
    companion object {
        /** A cue with no end and no next cue is taken down after this long, so nothing sticks. */
        const val OPEN_CUE_LIMIT_US = 30_000_000L
        /** Cues that ended this long before the newest one are let go (embedded tracks). */
        const val KEEP_BEHIND_US = 60_000_000L
    }

    private val cues = ArrayList<SubtitleCue>()

    @Synchronized fun clear() = cues.clear()

    @Synchronized fun setAll(list: List<SubtitleCue>) {
        cues.clear()
        cues.addAll(list.sortedBy { it.startUs })
    }

    /** Adds a cue read from the file; drops ones far behind it so memory stays small. */
    @Synchronized fun add(cue: SubtitleCue) {
        // Same start twice (a repeated packet after a reposition): the newer one wins.
        cues.removeAll { it.startUs == cue.startUs }
        val i = cues.indexOfFirst { it.startUs > cue.startUs }.let { if (it < 0) cues.size else it }
        cues.add(i, cue)
        val horizon = cue.startUs - KEEP_BEHIND_US
        cues.removeAll { endOf(it) < horizon }
    }

    @Synchronized fun size(): Int = cues.size

    private fun endOf(c: SubtitleCue): Long {
        if (c.endUs >= 0) return c.endUs
        val next = cues.firstOrNull { it.startUs > c.startUs }
        return minOf(next?.startUs ?: Long.MAX_VALUE, c.startUs + OPEN_CUE_LIMIT_US)
    }

    /** The cues to show at [us], oldest first. A picture cue replaces the pictures before it. */
    @Synchronized fun at(us: Long): List<SubtitleCue> {
        if (us < 0) return emptyList()
        val out = cues.filter { !it.isClear && it.startUs <= us && us < endOf(it) }
        val lastPicture = out.lastOrNull { it.pictures.isNotEmpty() }
        return if (lastPicture == null) out else out.filter { it.pictures.isEmpty() || it === lastPicture }
    }
}
