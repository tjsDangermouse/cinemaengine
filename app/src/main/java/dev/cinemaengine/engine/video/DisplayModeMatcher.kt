package dev.cinemaengine.engine.video

import kotlin.math.abs

/** A display mode as Display.Mode reports it. */
data class DisplayModeInfo(val id: Int, val width: Int, val height: Int, val refreshHz: Float) {
    override fun toString(): String = "${width}x$height @ ${"%.3f".format(refreshHz)} Hz"
}

/**
 * Chooses the HDMI output mode for a film.
 *
 * Resolution ([matchResolution]): the film's own size class (4K, 1080p, 720p, SD, by width so a
 * 2.39:1 crop such as 1920×800 counts as 1080p), so a 1080p film goes out as 1080p and the TV
 * does the upscaling. Never a smaller class than the film: if the film's class has no mode at the
 * right rate, the next larger class is tried, and finally the current size. With it off, the
 * current size is kept (the Fire TV scales).
 *
 * Refresh rate ([matchRate]): the film's frame rate, or failing that its smallest exact multiple
 * (25 -> 50, 29.97 -> 59.94). 23.976 at 59.94 Hz is 3:2 pulldown, not a multiple, so it only
 * happens when there is no 23.976 mode at all, and then the current rate is kept. With it off,
 * the current refresh rate is kept.
 */
object DisplayModeMatcher {
    sealed interface Result {
        data class Switch(val mode: DisplayModeInfo, val reason: String) : Result
        data class Keep(val reason: String) : Result
    }

    private const val TOLERANCE_HZ = 0.01

    /** 4 = 4K, 3 = 1080p, 2 = 720p, 1 = SD, 0 = unknown. By width, as Plex labels films. */
    fun sizeClass(width: Int, height: Int): Int = when {
        width <= 0 || height <= 0 -> 0
        width >= 3200 || height >= 1800 -> 4
        width >= 1700 || height >= 900 -> 3
        width >= 1200 || height >= 650 -> 2
        else -> 1
    }

    private fun className(c: Int) = when (c) { 4 -> "4K"; 3 -> "1080p"; 2 -> "720p"; 1 -> "SD"; else -> "unknown size" }

    fun choose(
        current: DisplayModeInfo,
        modes: List<DisplayModeInfo>,
        filmFps: Double,
        filmWidth: Int = 0,
        filmHeight: Int = 0,
        matchRate: Boolean = true,
        matchResolution: Boolean = true,
    ): Result {
        val rateWanted = matchRate && filmFps > 0
        val filmClass = sizeClass(filmWidth, filmHeight)
        val sizeWanted = matchResolution && filmClass > 0
        if (!rateWanted && !sizeWanted) {
            return Result.Keep(if (matchRate || matchResolution) "film's frame rate and size unknown" else "matching off")
        }

        // The sizes to try, best first: the film's class, then larger ones, then the current size.
        val sizes = buildList {
            if (sizeWanted) {
                for (c in filmClass..4) {
                    modes.filter { sizeClass(it.width, it.height) == c }
                        .map { it.width to it.height }.distinct()
                        .sortedByDescending { it.first * it.second }   // e.g. 3840x2160 before 3200x1800
                        .forEach { add(it) }
                }
            }
            add(current.width to current.height)
        }.distinct()

        // The refresh rates to try, best first, with what each means for the log.
        val rates: List<Pair<Double, String>> =
            if (rateWanted) (1..4).map { k -> filmFps * k to (if (k == 1) "film rate" else "${k}x film rate") }
            else listOf(current.refreshHz.toDouble() to "current rate")

        for ((w, h) in sizes) {
            val sameSize = modes.filter { it.width == w && it.height == h }
            for ((k, rate) in rates.withIndex()) {
                val (target, what) = rate
                val tol = TOLERANCE_HZ * (k + 1)
                val m = sameSize.filter { abs(it.refreshHz - target) < tol }.minByOrNull { abs(it.refreshHz - target) } ?: continue
                val sizeNote = when {
                    !sizeWanted -> ""
                    sizeClass(w, h) == filmClass -> ", ${className(filmClass)} for a ${className(filmClass)} film"
                    else -> ", ${w}x$h (no ${className(filmClass)} mode at this rate)"
                }
                val rateNote = if (rateWanted) "$what ${"%.3f".format(filmFps)} fps" else "current rate"
                return if (m.id == current.id || (m.width == current.width && m.height == current.height && abs(current.refreshHz - m.refreshHz) < TOLERANCE_HZ)) {
                    Result.Keep("already at $rateNote$sizeNote")
                } else {
                    Result.Switch(m, "$rateNote$sizeNote")
                }
            }
        }
        return Result.Keep("no mode at ${"%.3f".format(filmFps)} Hz or an exact multiple")
    }
}
