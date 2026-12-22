package dev.cinemaengine

import dev.cinemaengine.engine.clock.PauseSpan
import dev.cinemaengine.engine.clock.pauseFramesPlayed
import dev.cinemaengine.engine.video.DisplayModeInfo
import dev.cinemaengine.engine.video.DisplayModeMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayAndClockTest {
    // The Fire TV Stick 4K Plus mode list from VideoCapabilityProbe.
    private val modes = listOf(
        1 to "1920x1080@60.000", 2 to "1920x1080@59.940", 3 to "3840x2160@59.940", 4 to "1280x720@59.940",
        5 to "3840x2160@50.000", 6 to "3840x2160@60.000", 7 to "3840x2160@30.000", 8 to "3840x2160@29.970",
        9 to "3840x2160@25.000", 10 to "3840x2160@24.000", 11 to "3840x2160@23.976", 12 to "1920x1080@50.000",
        13 to "1920x1080@29.970", 14 to "1920x1080@23.976", 15 to "1920x1080@24.000",
    ).map { (id, s) ->
        val (wh, hz) = s.split("@"); val (w, h) = wh.split("x")
        DisplayModeInfo(id, w.toInt(), h.toInt(), hz.toFloat())
    }
    private val uhd5994 = modes.first { it.id == 3 }

    private fun switchTo(fps: Double, current: DisplayModeInfo = uhd5994) =
        (DisplayModeMatcher.choose(current, modes, fps) as DisplayModeMatcher.Result.Switch).mode.id

    @Test fun filmRatesMatchAtTheSameResolution() {
        assertEquals(11, switchTo(24000.0 / 1001))  // 23.976
        assertEquals(10, switchTo(24.0))
        assertEquals(9, switchTo(25.0))
        assertEquals(8, switchTo(30000.0 / 1001))   // 29.97
        assertEquals(14, switchTo(24000.0 / 1001, modes.first { it.id == 2 }))  // 1080p stays 1080p
    }

    private fun chosen(fps: Double, w: Int, h: Int, current: DisplayModeInfo = uhd5994, rate: Boolean = true) =
        DisplayModeMatcher.choose(current, modes, fps, w, h, matchRate = rate)

    @Test fun filmResolutionIsMatched() {
        val f23 = 24000.0 / 1001
        assertEquals(14, (chosen(f23, 1920, 1080) as DisplayModeMatcher.Result.Switch).mode.id)   // 1080p film -> 1080p23.976
        assertEquals(14, (chosen(f23, 1920, 800) as DisplayModeMatcher.Result.Switch).mode.id)    // scope 1080p is still 1080p
        assertEquals(11, (chosen(f23, 3840, 1600) as DisplayModeMatcher.Result.Switch).mode.id)   // 4K stays 4K
        // 720p has only 59.94 Hz on the Fire TV: a 23.976 film goes up to 1080p, never down.
        assertEquals(14, (chosen(f23, 1280, 720) as DisplayModeMatcher.Result.Switch).mode.id)
        assertEquals(4, (chosen(60000.0 / 1001, 1280, 720) as DisplayModeMatcher.Result.Switch).mode.id)
        // SD has no modes: the next size up.
        assertEquals(14, (chosen(f23, 720, 405) as DisplayModeMatcher.Result.Switch).mode.id)
        assertEquals(12, (chosen(25.0, 720, 576) as DisplayModeMatcher.Result.Switch).mode.id)  // 25 -> 1080p50
        // Frame-rate matching off: the film's size at the current rate.
        assertEquals(2, (chosen(f23, 1920, 1080, rate = false) as DisplayModeMatcher.Result.Switch).mode.id)
        // Already right.
        assertTrue(chosen(f23, 1920, 1080, current = modes.first { it.id == 14 }) is DisplayModeMatcher.Result.Keep)
        // Resolution matching off: the current size, as before.
        assertEquals(11, (DisplayModeMatcher.choose(uhd5994, modes, f23, 1920, 1080, matchResolution = false) as DisplayModeMatcher.Result.Switch).mode.id)
    }

    @Test fun keepsTheModeWhenAlreadyRightOrNoMatch() {
        assertTrue(DisplayModeMatcher.choose(uhd5994, modes, 60000.0 / 1001) is DisplayModeMatcher.Result.Keep)
        assertTrue(DisplayModeMatcher.choose(modes.first { it.id == 4 }, modes, 24000.0 / 1001) is DisplayModeMatcher.Result.Keep)
        assertTrue(DisplayModeMatcher.choose(uhd5994, modes, 0.0) is DisplayModeMatcher.Result.Keep)
    }

    @Test fun pauseFramesAreLeftOutOfTheClock() {
        val pauses = listOf(PauseSpan(startFrame = 192_000, frames = 19_200))  // 100 ms at 192 kHz, after 1 s
        assertEquals(0, pauseFramesPlayed(pauses, 100_000))
        assertEquals(9_600, pauseFramesPlayed(pauses, 192_000 + 9_600))  // halfway through the pause
        assertEquals(19_200, pauseFramesPlayed(pauses, 400_000))
    }
}
