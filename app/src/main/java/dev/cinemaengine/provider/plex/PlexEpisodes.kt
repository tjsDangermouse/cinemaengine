package dev.cinemaengine.provider.plex

/**
 * TV series rules: which episode follows the one playing, which card a season or episode grid
 * starts on (the one to watch next), and when an episode's end credits start (the moment the
 * Player offers the next episode). Pure functions; no network.
 */
object PlexEpisodes {

    /** With no credits marker or chapter, the next episode is offered this long before the end. */
    const val FALLBACK_BEFORE_END_MS = 30_000L

    /** A credits chapter counts only in the second half (a "Credits" chapter at the start is the opening titles). */
    private val CREDITS_CHAPTER = Regex("""\b(end\s+credits|credits|closing\s+credits|outro|end\s+titles)\b""", RegexOption.IGNORE_CASE)

    /** A season's specials (season 0), or an episode in it. */
    private fun isSpecial(item: PlexItem): Boolean = when (item.type) {
        "season" -> item.index == 0
        "episode" -> item.parentIndex == 0
        else -> false
    }

    /**
     * The episode after [current] in [episodes] (the show's episodes in order). Specials are
     * skipped unless [current] is one itself. Null at the end of the show or when [current] isn't listed.
     */
    fun next(episodes: List<PlexItem>, current: PlexItem): PlexItem? {
        val i = episodes.indexOfFirst { it.ratingKey == current.ratingKey }
        if (i < 0) return null
        val special = isSpecial(current)
        return episodes.drop(i + 1).firstOrNull { special || !isSpecial(it) }
    }

    /**
     * Where a grid of seasons or episodes starts: the one in progress, else the one after the
     * last watched (or started), else the first not watched, else the first. Specials count only
     * when everything is a special. Any other list (films, collections, a mix) starts at 0.
     */
    fun focusIndex(items: List<PlexItem>): Int {
        if (items.isEmpty()) return 0
        val type = items.first().type
        if ((type != "episode" && type != "season") || items.any { it.type != type }) return 0
        val candidates = items.indices.filter { !isSpecial(items[it]) }.ifEmpty { items.indices.toList() }
        fun done(i: Int) = items[i].watched
        fun started(i: Int) = items[i].progress != null || (items[i].viewedLeafCount ?: 0) > 0
        val last = candidates.lastOrNull { done(it) || started(it) }
            ?: return candidates.first()
        if (!done(last)) return last
        return candidates.firstOrNull { it > last && !done(it) }
            ?: candidates.firstOrNull { !done(it) }
            ?: candidates.first()
    }

    /** When the next episode is offered, and what decided it (for the log). */
    data class CreditsStart(val ms: Long, val source: String)

    /**
     * When [item]'s end credits start, in ms from the file's start: Plex's final credits marker
     * (the last credits marker if none is marked final), else the last chapter named like credits
     * in the second half, else [FALLBACK_BEFORE_END_MS] before the end. Null when nothing is known
     * (no duration) or the time would be past the end. [chapters]: (start ms from the file's start, title).
     */
    fun creditsStart(item: PlexItem, durationMs: Long?, chapters: List<Pair<Long, String>>): CreditsStart? {
        val dur = durationMs?.takeIf { it > 0 }
        val credits = item.markers.filter { it.type == "credits" }
        val marker = credits.lastOrNull { it.final } ?: credits.maxByOrNull { it.startMs }
        if (marker != null && marker.startMs > 0 && (dur == null || marker.startMs < dur)) {
            return CreditsStart(marker.startMs, "Plex credits marker")
        }
        if (dur == null) return null
        val chapter = chapters.lastOrNull { (start, title) -> start > dur / 2 && start < dur && CREDITS_CHAPTER.containsMatchIn(title) }
        if (chapter != null) return CreditsStart(chapter.first, "chapter \"${chapter.second}\"")
        if (dur <= FALLBACK_BEFORE_END_MS * 4) return null
        return CreditsStart(dur - FALLBACK_BEFORE_END_MS, "${FALLBACK_BEFORE_END_MS / 1000} s before the end")
    }
}
