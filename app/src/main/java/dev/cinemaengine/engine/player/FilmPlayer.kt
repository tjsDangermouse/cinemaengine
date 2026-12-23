package dev.cinemaengine.engine.player

import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.engine.audio.OutputPlan
import dev.cinemaengine.engine.diagnostics.PlaybackFailure
import dev.cinemaengine.engine.subtitle.SubtitleEngine
import dev.cinemaengine.engine.video.VideoEngine
import kotlinx.coroutines.flow.StateFlow

/**
 * One film on the Player: audio through [AudioEngine] (the master clock), the picture through
 * either CinemaEngine's own renderer ([PlaybackController]) or ExoPlayer's ([ExoFilmPlayer]),
 * chosen in Settings. The UI talks to this interface only.
 */
interface FilmPlayer {
    val audio: AudioEngine
    val subtitles: SubtitleEngine

    /** What playback is waiting for right now, with elapsed time and limit; null when nothing. */
    val phase: StateFlow<String?>
    /** A failure the player itself detected (audio and video engines report their own). */
    val failure: StateFlow<PlaybackFailure?>
    val warning: StateFlow<String?>
    val clockDriftPpm: StateFlow<Double?>

    /** The last known position (stream clock), kept while paused, seeking or failed; -1 = none. */
    val positionUs: Long
    /** Whether the user wants the film paused; kept across a restart. */
    val wantsPaused: Boolean
    /** True while restarting after the HDMI audio output went away. */
    val recoveringAudio: Boolean
    /** Positive = sound later relative to the picture. */
    var audioDelayUs: Long

    /** The picture's counters for the Info panel and the health log; null without video. */
    fun videoStats(): VideoEngine.Stats?
    /** Subtitles' time: the picture's clock, or the last position while paused; -1 = none. */
    fun subtitleClockUs(): Long

    fun start(plan: OutputPlan, streamIndex: Int, startPtsUs: Long, paused: Boolean = false)
    fun pauseResume()
    fun seekBy(deltaUs: Long)
    fun seekTo(ptsUs: Long)
    fun nextChapter()
    fun previousChapter()
    fun switchAudio(plan: OutputPlan, streamIndex: Int)
    fun retry()
    fun release()
}
