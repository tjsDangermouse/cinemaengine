package dev.cinemaengine.ui

/**
 * Timeline scrubbing on the player, as Plex's TV apps do it: Left/Right on the timeline move a
 * target marker while the film keeps playing; the steps grow the longer a direction is held or
 * pressed in quick succession; OK (or a short pause) jumps there; Back cancels.
 */
object Scrub {
    /** Presses closer together than this continue a run (key repeats while held always do). */
    const val RUN_GAP_MS = 700L
    /** With no press for this long, the target is jumped to. */
    const val COMMIT_AFTER_MS = 1_500L

    /** Step for the [n]th press of a run (0-based): 10 s, then 30 s, 1 min, 2 min. */
    fun stepUs(n: Int): Long = when {
        n < 4 -> 10_000_000L
        n < 10 -> 30_000_000L
        n < 20 -> 60_000_000L
        else -> 120_000_000L
    }

    /** The next target, kept within the film (stopping 1 s short of the end, like seekTo). */
    fun move(fromUs: Long, forward: Boolean, n: Int, durationUs: Long): Long {
        val next = fromUs + if (forward) stepUs(n) else -stepUs(n)
        val max = if (durationUs > 0) (durationUs - 1_000_000).coerceAtLeast(0) else Long.MAX_VALUE
        return next.coerceIn(0, max)
    }

    /** "+2:30" / "−0:40": how far the target is from where the film is now. */
    fun delta(targetUs: Long, positionUs: Long): String {
        val d = (targetUs - positionUs) / 1_000_000
        val a = kotlin.math.abs(d)
        val text = if (a >= 3600) "%d:%02d:%02d".format(a / 3600, (a / 60) % 60, a % 60) else "%d:%02d".format(a / 60, a % 60)
        return (if (d < 0) "−" else "+") + text
    }
}
