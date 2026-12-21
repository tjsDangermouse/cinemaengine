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
