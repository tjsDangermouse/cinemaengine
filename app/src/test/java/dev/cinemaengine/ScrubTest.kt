package dev.cinemaengine

import dev.cinemaengine.ui.Scrub
import org.junit.Assert.assertEquals
import org.junit.Test

class ScrubTest {
    @Test fun stepsGrowDuringARun() {
        assertEquals(10_000_000L, Scrub.stepUs(0))
        assertEquals(10_000_000L, Scrub.stepUs(3))
        assertEquals(30_000_000L, Scrub.stepUs(4))
        assertEquals(60_000_000L, Scrub.stepUs(10))
        assertEquals(120_000_000L, Scrub.stepUs(25))
    }

    @Test fun targetStaysInsideTheFilm() {
        val dur = 600_000_000L // 10 min
        assertEquals(0L, Scrub.move(5_000_000, forward = false, n = 0, durationUs = dur))
        assertEquals(dur - 1_000_000, Scrub.move(595_000_000, forward = true, n = 0, durationUs = dur))
        assertEquals(70_000_000L, Scrub.move(60_000_000, forward = true, n = 0, durationUs = dur))
    }

    @Test fun deltaReadsLikeAClock() {
        assertEquals("+2:30", Scrub.delta(210_000_000, 60_000_000))
        assertEquals("−0:40", Scrub.delta(20_000_000, 60_000_000))
        assertEquals("+1:00:00", Scrub.delta(3_660_000_000, 60_000_000))
    }
}
