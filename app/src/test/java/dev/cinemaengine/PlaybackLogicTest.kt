package dev.cinemaengine

import dev.cinemaengine.engine.clock.extrapolateFrames
import dev.cinemaengine.engine.player.Chapter
import dev.cinemaengine.engine.player.ChapterNav
import dev.cinemaengine.engine.player.ClockRateMonitor
import dev.cinemaengine.engine.player.RebufferPolicy
import dev.cinemaengine.engine.player.SyncMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackLogicTest {
    private val s = 1_000_000L
    private val chapters = listOf(Chapter(0, "Opening"), Chapter(300 * s, ""), Chapter(900 * s, "Finale"))

    @Test fun chapterNavigation() {
        assertEquals(300 * s, ChapterNav.next(chapters, 10 * s)?.startUs)
        assertEquals(900 * s, ChapterNav.next(chapters, 300 * s)?.startUs)
        assertNull(ChapterNav.next(chapters, 901 * s))
        // Well into a chapter: back to its start. Just after a start: the chapter before.
        assertEquals(300 * s, ChapterNav.previous(chapters, 400 * s)?.startUs)
        assertEquals(0L, ChapterNav.previous(chapters, 301 * s)?.startUs)
        assertEquals(0L, ChapterNav.previous(chapters, 1 * s)?.startUs)
        assertEquals("Chapter 2 (2/3)", ChapterNav.label(chapters, 400 * s))
        assertEquals("Finale (3/3)", ChapterNav.label(chapters, 950 * s))
        assertNull(ChapterNav.label(emptyList(), 5 * s))
    }

    @Test fun clockDoesNotJumpAfterAResume() {
        val rate = 48_000
        // Timestamp captured at t=10 s at frame 480,000; paused at once; resumed at t=70 s; now t=71 s.
        val f = extrapolateFrames(480_000, 10 * NS, 71 * NS, rate, resumedAtNs = 70 * NS, framesWritten = 0)
        assertEquals(480_000L + 48_000, f)  // 1 s after the resume, not 61 s
        // Without a resume, normal extrapolation.
        assertEquals(480_000L + 48_000, extrapolateFrames(480_000, 10 * NS, 11 * NS, rate, 0, 0))
        // Never past what was written.
        assertEquals(500_000L, extrapolateFrames(480_000, 10 * NS, 20 * NS, rate, 0, framesWritten = 500_000))
    }

    @Test fun rebufferWaitsForBothStreams() {
        assertFalse(RebufferPolicy.ready(5.0, 1.0, "reading"))
        assertFalse(RebufferPolicy.ready(1.0, 5.0, "reading"))
        assertTrue(RebufferPolicy.ready(4.0, 4.0, "reading"))
        assertTrue(RebufferPolicy.ready(4.0, null, "reading"))  // audio only
        assertTrue(RebufferPolicy.ready(0.5, 0.5, "end of file"))
        assertTrue(RebufferPolicy.ready(2.0, 2.0, "buffer full"))
        // About to run dry while still reading: pause first. At the end of the file: play out.
        assertTrue(RebufferPolicy.low(0.1, 5, 3.0, 50, "reading"))
        assertTrue(RebufferPolicy.low(3.0, 100, 0.2, 4, "reading"))
        assertFalse(RebufferPolicy.low(3.0, 100, 3.0, 70, "reading"))
        assertFalse(RebufferPolicy.low(3.0, 100, null, 0, "reading"))
        assertFalse(RebufferPolicy.low(0.0, 0, 0.0, 0, "end of file"))
    }

    @Test fun syncErrorFromRenderTimes() {
        // Frame 10.000 s shown at t=5 s; at t=5.010 s the audio clock reads 10.010 s: on time.
        assertEquals(0L, SyncMonitor.frameErrorUs(10 * s, 5 * NS, 10_010_000, 5 * NS + 10_000_000, 0))
        // Same, but the clock reads 10.050 s: the picture is 40 ms late.
        assertEquals(40_000L, SyncMonitor.frameErrorUs(10 * s, 5 * NS, 10_050_000, 5 * NS + 10_000_000, 0))
        // With +40 ms audio delay a frame shown 40 ms early by the audio clock is on time.
        assertEquals(0L, SyncMonitor.frameErrorUs(10 * s, 5 * NS, 9_970_000, 5 * NS + 10_000_000, 40_000))

        val m = SyncMonitor(window = 4)
        listOf(10_000L, 20_000, 30_000, 40_000).forEach(m::add)
        assertEquals(25_000L, m.meanUs())
        assertEquals(40_000L, m.maxAbsUs())
        assertNull(m.baselineUs)  // the first window may still be settling
        listOf(50_000L, 60_000, 70_000, 80_000).forEach(m::add)
        assertEquals(65_000L, m.baselineUs)
        listOf(90_000L, 100_000, 110_000, 120_000).forEach(m::add)
        assertEquals(105_000L, m.meanUs())
        assertEquals(40_000L, m.driftUs())
    }

    @Test fun clockRate() {
        val r = ClockRateMonitor(warmupSeconds = 0.0)
        fun feed(fromSec: Int, toSec: Int, ppm: Long, offsetUs: Long = 0): Double? {
            var last: Double? = null
            for (t in fromSec..toSec) last = r.sample(offsetUs + t * s + t * ppm, t * NS)
            return last
        }
        assertNull(feed(0, 10, 100))  // not long enough yet
        // 30 s of real time with media time running 100 ppm fast.
        assertEquals(100.0, feed(11, 31, 100)!!, 1.0)
        // A seek (clock jumps 60 s) restarts the measurement instead of reporting nonsense.
        assertNull(r.sample(60 * s + 32 * s, 32 * NS))
    }

    private companion object { const val NS = 1_000_000_000L }
}
