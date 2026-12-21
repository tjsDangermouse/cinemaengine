package dev.cinemaengine.engine.clock

import android.media.AudioTimestamp
import android.media.AudioTrack

/**
 * Media clock interface. Phase 1 only has an audio-master clock; Phase 3 adds A/V sync,
 * drift monitoring and manual offset on top of this interface.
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
    fun resetPauses() = pauses.clear()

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

    override fun positionUs(): Long {
        if (anchorPtsUs < 0 || frameRate <= 0) return -1
        val frames: Long = if (runCatching { track.getTimestamp(ts) }.getOrDefault(false)) {
            lastSource = "AudioTrack.getTimestamp"
            lastFramePosition = ts.framePosition
            // Extrapolate from the timestamp's capture time to now.
            val elapsedNs = System.nanoTime() - ts.nanoTime
            ts.framePosition + (elapsedNs * frameRate / 1_000_000_000L).coerceAtLeast(0)
        } else {
            lastSource = "playbackHeadPosition"
            // Unsigned 32-bit counter.
            track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        }
        lastHeadPosition = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        return anchorPtsUs + (frames - pauseFramesPlayed(pauses, frames)) * 1_000_000L / frameRate
    }
}

data class PauseSpan(val startFrame: Long, val frames: Long)

/** Frames of inserted pause already played after [played] output frames (a pause in progress counts in part). */
fun pauseFramesPlayed(pauses: List<PauseSpan>, played: Long): Long =
    pauses.sumOf { (played - it.startFrame).coerceIn(0, it.frames) }
