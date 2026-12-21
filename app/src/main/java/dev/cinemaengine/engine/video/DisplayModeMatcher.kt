package dev.cinemaengine.engine.video

import kotlin.math.abs

/** A display mode as Display.Mode reports it. */
data class DisplayModeInfo(val id: Int, val width: Int, val height: Int, val refreshHz: Float) {
    override fun toString(): String = "${width}x$height @ ${"%.3f".format(refreshHz)} Hz"
}

/**
 * Chooses the HDMI output mode for a film: the same resolution as now (the Fire TV keeps scaling;
 * only the refresh rate changes), at the film's frame rate, or failing that its smallest exact
 * multiple (25 -> 50, 29.97 -> 59.94). 23.976 at 59.94 Hz is 3:2 pulldown, not a multiple, so it
 * only happens when there is no 23.976 mode at all, and then the current mode is simply kept.
 */
object DisplayModeMatcher {
    sealed interface Result {
        data class Switch(val mode: DisplayModeInfo, val reason: String) : Result
        data class Keep(val reason: String) : Result
    }

    private const val TOLERANCE_HZ = 0.01

    fun choose(current: DisplayModeInfo, modes: List<DisplayModeInfo>, filmFps: Double): Result {
        if (filmFps <= 0) return Result.Keep("frame rate unknown")
        val sameSize = modes.filter { it.width == current.width && it.height == current.height }
        for (k in 1..4) {
            val target = filmFps * k
            val m = sameSize.filter { abs(it.refreshHz - target) < TOLERANCE_HZ * k }
                .minByOrNull { abs(it.refreshHz - target) } ?: continue
            val what = if (k == 1) "film rate" else "${k}x film rate"
            return if (m.id == current.id || abs(current.refreshHz - m.refreshHz) < TOLERANCE_HZ) {
                Result.Keep("already at $what (${"%.3f".format(current.refreshHz)} Hz)")
            } else {
                Result.Switch(m, "$what ${"%.3f".format(filmFps)} fps")
            }
        }
        return Result.Keep("no ${current.width}x${current.height} mode at ${"%.3f".format(filmFps)} Hz or an exact multiple")
    }
}
