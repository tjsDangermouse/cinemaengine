package dev.cinemaengine.engine.player

import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.engine.audio.OutputPlan
import dev.cinemaengine.engine.diagnostics.PlaybackFailure
import dev.cinemaengine.engine.subtitle.SubtitleEngine
import dev.cinemaengine.engine.video.VideoStats
import kotlinx.coroutines.flow.StateFlow

/**
 * One film on the Player: audio through [AudioEngine] (the master clock), the picture through
 * ExoPlayer ([ExoFilmPlayer]). CinemaEngine's own video renderer (PlaybackController and
 * VideoEngine) was removed on 23 Dec 2026, once ExoPlayer had passed the checks on the Fire TV.
 * The UI talks to this interface only.
 */
interface FilmPlayer {
    companion object {
        const val HEALTH_LOG_MS = 30_000L
        const val MAX_AUDIO_DELAY_MS = 1_000
        const val CLOCK_RATE_WARN_PPM = 1_000.0
        /** Automatic restarts after Fire OS takes the HDMI audio output away (app sent to the background and back, HDMI re-sync). */
        const val MAX_ROUTING_RECOVERIES = 3
        const val ROUTING_RECOVERY_DELAY_MS = 1_500L
        /** Playing this long without losing the output again gives the full number of recoveries back. */
        const val ROUTING_RECOVERY_RESET_MS = 30_000L
        /** The decoder showing no picture this long (sound playing, data queued) restarts playback where it is. */
        const val VIDEO_STALL_RESTART_S = 5
        const val MAX_VIDEO_STALL_RESTARTS = 2
        const val VIDEO_STALL_WINDOW_MS = 10 * 60_000L
    }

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
    fun videoStats(): VideoStats?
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
