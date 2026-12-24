package dev.cinemaengine.engine.player

import kotlin.math.abs

/** A chapter as the container reports it (start in the stream's clock, like packet times). */
data class Chapter(val startUs: Long, val title: String)

/** Chapter navigation for the Player. Positions are in the stream's clock (packet times). */
object ChapterNav {
    /** Going back within this much of a chapter's start goes to the previous chapter instead. */
    const val RESTART_WINDOW_US = 3_000_000L

    /** Index of the chapter playing at [posUs], or -1 before the first one (or with none). */
    fun current(chapters: List<Chapter>, posUs: Long): Int = chapters.indexOfLast { it.startUs <= posUs }

    fun next(chapters: List<Chapter>, posUs: Long): Chapter? = chapters.firstOrNull { it.startUs > posUs }

    /** The current chapter's start, or the one before it if playback is within [RESTART_WINDOW_US] of that start. */
    fun previous(chapters: List<Chapter>, posUs: Long): Chapter? {
        val i = current(chapters, posUs)
        if (i < 0) return chapters.firstOrNull()
        return if (posUs - chapters[i].startUs > RESTART_WINDOW_US || i == 0) chapters[i] else chapters[i - 1]
    }

    /**
     * The Player's chapter label: only where it is, "Chapter 3/12". Chapter names are left out:
     * many files name them by their start time ("00:05:00.000"), which says nothing new.
     */
    fun label(chapters: List<Chapter>, posUs: Long): String? {
        val i = current(chapters, posUs)
        if (i < 0) return null
        return "Chapter ${i + 1}/${chapters.size}"
    }
}

/**
 * When playback that ran out of data may continue: the read-ahead holds [targetSec] of audio and
 * (if video is selected) of video again, or the reader can't add any more (end of file, or its
 * byte limit reached with less than the target because the film's bitrate is very high).
 */
object RebufferPolicy {
    const val TARGET_SEC = 4.0

    fun ready(audioQueuedSec: Double, videoQueuedSec: Double?, readerState: String, targetSec: Double = TARGET_SEC): Boolean {
        if (readerState == "end of file" || readerState == "buffer full") return true
        return audioQueuedSec >= targetSec && (videoQueuedSec == null || videoQueuedSec >= targetSec)
    }

    /** Below this much read ahead (of either stream) playback pauses before it runs dry. */
    const val LOW_WATER_SEC = 0.3

    /**
     * True when the read-ahead is about to run dry: less than [LOW_WATER_SEC] of audio or video
     * queued while the reader is still reading (not at the end of the file, not failed).
     */
    fun low(audioQueuedSec: Double, audioPackets: Int, videoQueuedSec: Double?, videoPackets: Int, readerState: String): Boolean {
        if (readerState != "reading" && readerState != "starting" && readerState != "idle") return false
        val audioLow = audioPackets < 2 || audioQueuedSec < LOW_WATER_SEC
        val videoLow = videoQueuedSec != null && (videoPackets < 2 || videoQueuedSec < LOW_WATER_SEC)
        return audioLow || videoLow
    }

    fun describe(audioQueuedSec: Double, videoQueuedSec: Double?, targetSec: Double = TARGET_SEC): String =
        "audio %.1f s".format(audioQueuedSec) + (videoQueuedSec?.let { ", video %.1f s".format(it) } ?: "") +
            " of %.0f s read ahead".format(targetSec)
}

/**
 * Audio clock drift against the system clock: how fast media time advances per second of real time
 * while playing, in parts per million. A healthy HDMI/AudioTrack path stays within a few hundred ppm.
 */
class ClockRateMonitor(private val warmupSeconds: Double = 3.0) {
    private var firstNs = -1L
    private var startClockUs = -1L
    private var startNs = 0L
    private var lastClockUs = -1L
    private var lastNs = 0L

    fun reset() { firstNs = -1; startClockUs = -1; lastClockUs = -1 }

    /**
     * Feeds a reading; returns ppm once at least [minSeconds] have passed since the reference was
     * taken. The reference is taken [warmupSeconds] after the first reading (the clock's start-up,
     * before AudioTrack timestamps are valid, is left out), and everything restarts if the clock
     * jumps (a seek) by more than half a second against real time.
     */
    fun sample(clockUs: Long, nowNs: Long, minSeconds: Double = 20.0): Double? {
        if (clockUs < 0) { reset(); return null }
        if (lastClockUs >= 0 && abs((clockUs - lastClockUs) - (nowNs - lastNs) / 1000) > 500_000) reset()
        lastClockUs = clockUs; lastNs = nowNs
        if (firstNs < 0) { firstNs = nowNs; return null }
        if (startClockUs < 0) {
            if (nowNs - firstNs >= warmupSeconds * 1e9) { startClockUs = clockUs; startNs = nowNs }
            return null
        }
        val wallUs = (nowNs - startNs) / 1000.0
        if (wallUs < minSeconds * 1e6) return null
        return ((clockUs - startClockUs) - wallUs) / wallUs * 1e6
    }
}
