package dev.cinemaengine.engine.clock

import android.media.AudioTimestamp
import android.media.AudioTrack

/**
 * Media clock interface. The audio clock is the master; ExoPlayer presents the video against it
 * (with the user's audio delay applied by the player).
 */
interface PlaybackClock {
    /** Media position in microseconds, or -1 when unknown. */
    fun positionUs(): Long
    val source: String
}

/**
 * Audio-master clock derived from what the AudioTrack reports as presented.
 *
 * position = PTS of the first unit written after (re)start + frames presented / frame rate.
 * For IEC 61937 the frame rate is the carrier rate (e.g. 192 kHz for E-AC3), which maps 1:1 to
 * media time. For compressed (Mode A) tracks Android reports frames at the stream sample rate.
 */
class AudioTrackClock(
    private val track: AudioTrack,
    private val frameRate: Int,
) : PlaybackClock {
    @Volatile var anchorPtsUs: Long = -1

    /** Inserted pauses (IEC 61937 pause bursts) since the last (re)start: output time that isn't film time. */
    private val pauses = java.util.concurrent.CopyOnWriteArrayList<PauseSpan>()

    /** Call on (re)start, together with resetting [anchorPtsUs]: frame counting starts again at 0. */
    fun resetPauses() {
        pauses.clear()
        resumedAtNs = 0L
        playedSinceResetNs = Long.MAX_VALUE
        pausedAtUs = -1L
        pausedAtFrames = -1L
        lastFrames = -1L
        lastTsNs = Long.MIN_VALUE
        jumpPending = false
        framesWritten = 0
        baseFrame = 0L
        awaitingRebase = false
    }

    /**
     * Output frame where [anchorPtsUs] starts: 0 after a (re)start; after a seek made without
     * flushing the track ([rebase]), the first frame of the new position's audio.
     */
    @Volatile private var baseFrame = 0L

    /** A seek is under way in the unflushed track: no position until [rebase]. */
    @Volatile private var awaitingRebase = false

    /** A Mode B seek without a flush has begun: the clock has no position until [rebase]. */
    fun awaitRebase() { awaitingRebase = true }

    /**
     * The new position's first audio unit is written at output frame [frame] and has [ptsUs]: from
     * then the clock counts from there. Everything before it (the old position's tail, pause
     * bursts) plays first; until it has, the clock has no position (the picture holds).
     */
    @Synchronized
    fun rebase(frame: Long, ptsUs: Long) {
        pauses.clear()
        baseFrame = frame
        anchorPtsUs = ptsUs
        resumedAtNs = 0L
        pausedAtUs = -1L
        pausedAtFrames = -1L
        jumpPending = false
        awaitingRebase = false
    }

    /** Records [frames] of inserted pause written starting at output frame [startFrame]. */
    fun addPause(startFrame: Long, frames: Long) { pauses.add(PauseSpan(startFrame, frames)) }
    private val ts = AudioTimestamp()

    @Volatile var lastSource: String = "none"
        private set
    override val source: String get() = lastSource

    @Volatile var lastFramePosition: Long = 0
        private set
    @Volatile var lastHeadPosition: Long = 0
        private set

    /** System.nanoTime() of the last play() after a pause or rebuffer, 0 = none since (re)start. */
    @Volatile private var resumedAtNs = 0L

    /**
     * System.nanoTime() of the first play() since the last (re)start. A timestamp captured before
     * it belongs to the previous run (before the flush of a seek or track switch) and is ignored.
     */
    @Volatile private var playedSinceResetNs = Long.MAX_VALUE

    /** Position when the track was last paused (for [lastResumeJumpUs]); -1 = none pending. */
    @Volatile private var pausedAtUs = -1L

    /**
     * How far the position moved across the last pause/resume beyond the real time since the
     * resume (0 = clean; positive = the output skipped ahead, e.g. buffered audio discarded).
     */
    @Volatile var lastResumeJumpUs: Long = 0
        private set

    /** Call right before AudioTrack.pause() for a pause or rebuffer (not a stop). */
    fun markPausing() {
        jumpPending = false
        pausedAtUs = positionUs()
        pausedAtFrames = lastFrames
    }
    /** Output frames presented when the track was paused; the base after the resume until a new timestamp arrives. */
    @Volatile private var pausedAtFrames = -1L
    @Volatile private var lastFrames = -1L
    @Volatile private var jumpPending = false

    /** Call right after every AudioTrack.play(): a fresh start, a resume, or the end of a rebuffer. */
    fun markPlayed() {
        val now = System.nanoTime()
        if (playedSinceResetNs == Long.MAX_VALUE) {
            playedSinceResetNs = now
        } else {
            resumedAtNs = now
            jumpPending = pausedAtUs >= 0
        }
    }

    /** Output frames handed to the AudioTrack since the last (re)start; the clock never runs past them. */
    @Volatile var framesWritten: Long = 0

    /** The newest timestamp of this run (since the last (re)start); lastTsNs < playedSinceResetNs = none. */
    @Volatile private var lastTsFrame = 0L
    @Volatile private var lastTsNs = Long.MIN_VALUE

    // Called from the renderer, the render-time listener, the UI poll and the player's watch:
    // the shared AudioTimestamp and the last-timestamp pair must not be mixed between calls.
    @Synchronized
    override fun positionUs(): Long {
        if (anchorPtsUs < 0 || frameRate <= 0 || awaitingRebase) return -1
        val now = System.nanoTime()
        if (runCatching { track.getTimestamp(ts) }.getOrDefault(false) && ts.nanoTime >= playedSinceResetNs) {
            lastTsFrame = ts.framePosition
            lastTsNs = ts.nanoTime
            lastFramePosition = ts.framePosition
        }
        val haveTs = playedSinceResetNs != Long.MAX_VALUE && lastTsNs >= playedSinceResetNs
        val resumed = resumedAtNs
        // The first timestamp captured after a resume shows whether the output moved: on IEC 61937
        // Fire OS skips ~100 ms there. Measured and logged, not hidden.
        if (jumpPending && haveTs && lastTsNs >= resumed) {
            jumpPending = false
            val f = extrapolateFrames(lastTsFrame, lastTsNs, now, frameRate, 0, framesWritten)
            val nowUs = ptsAt(f)
            lastResumeJumpUs = nowUs - pausedAtUs - (now - resumed) / 1000
        }
        val frames: Long = when {
            // Resumed, and no timestamp since: continue from the pause point. (getTimestamp can fail
            // for ~100 ms after resuming IEC 61937, and the last timestamp before the pause can be
            // far older than the pause, as they come rarely there.)
            resumed != 0L && pausedAtFrames >= 0 && lastTsNs < resumed -> {
                lastSource = "position at pause + time since resume"
                val f = pausedAtFrames + (now - resumed).coerceAtLeast(0) * frameRate / 1_000_000_000L
                if (framesWritten > 0) minOf(f, framesWritten) else f
            }
            // The newest timestamp of this run, extrapolated (also when this call's request failed:
            // the play-head position would jump ~250-450 ms ahead and make video drop frames).
            haveTs -> {
                lastSource = "AudioTrack.getTimestamp"
                extrapolateFrames(lastTsFrame, lastTsNs, now, frameRate, resumed, framesWritten)
            }
            // No timestamp yet in this run. The play-head position counts frames the system has
            // taken, not presented, so right after a (re)start it runs ahead by the track's buffer;
            // until [FRESH_TIMESTAMP_WAIT_NS] has passed the position is unknown (video holds its
            // first frame), then the head position is used.
            playedSinceResetNs == Long.MAX_VALUE || now - playedSinceResetNs < FRESH_TIMESTAMP_WAIT_NS -> {
                lastSource = "waiting for the first AudioTrack timestamp"
                return -1
            }
            else -> {
                lastSource = "playbackHeadPosition"
                // Unsigned 32-bit counter; reset to 0 by the flush of a (re)start.
                val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                if (framesWritten > 0) minOf(head, framesWritten) else head
            }
        }
        lastHeadPosition = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        lastFrames = frames
        return ptsAt(frames)
    }

    /** Film time at output frame [frames]; -1 while what plays is still from before [rebase]. */
    private fun ptsAt(frames: Long): Long =
        if (frames < baseFrame) -1
        else anchorPtsUs + (frames - baseFrame - pauseFramesPlayed(pauses, frames)) * 1_000_000L / frameRate
}

/** How long after a (re)start the clock waits for a real AudioTrack timestamp before using the play-head position. */
const val FRESH_TIMESTAMP_WAIT_NS = 1_000_000_000L

data class PauseSpan(val startFrame: Long, val frames: Long)

/** Frames of inserted pause already played after [played] output frames (a pause in progress counts in part). */
fun pauseFramesPlayed(pauses: List<PauseSpan>, played: Long): Long =
    pauses.sumOf { (played - it.startFrame).coerceIn(0, it.frames) }

/**
 * Frames presented now, extrapolated from an AudioTimestamp (frame [tsFrame] presented at [tsNs]).
 *
 * After a pause, getTimestamp() can keep returning the timestamp captured before the pause for a
 * while; extrapolating from its capture time would jump the clock forward by the length of the
 * pause and make video drop frames. Time before [resumedAtNs] is therefore not counted. The result
 * also never passes [framesWritten] (when known), the most that can have been presented.
 */
fun extrapolateFrames(tsFrame: Long, tsNs: Long, nowNs: Long, frameRate: Int, resumedAtNs: Long, framesWritten: Long): Long {
    val from = if (resumedAtNs > tsNs) resumedAtNs else tsNs
    val elapsedNs = (nowNs - from).coerceAtLeast(0)
    val frames = tsFrame + elapsedNs * frameRate / 1_000_000_000L
    return if (framesWritten > 0) minOf(frames, framesWritten) else frames
}
