package dev.cinemaengine.ui

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.cinemaengine.engine.audio.AudioCapabilityProbe
import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog

/**
 * Tells Fire OS a film is playing, the standard Android way:
 * - a [MediaSession], so Alexa and transport keys the Player screen doesn't take itself reach the
 *   film, and the system knows what is playing;
 * - audio focus, so another app's sound or Alexa speaking pauses the film, and a short
 *   interruption (Alexa answering) resumes it afterwards.
 *
 * Neither touches the audio output: focus is a policy only, and the AudioTrack stays as the
 * output plan made it. The film pauses instead of ducking, because bitstream audio can't be
 * turned down. Active only while a film is on the Player and the app is in the foreground.
 * All calls and callbacks run on the main thread.
 */
class FilmSystemSession(context: Context, private val controls: Controls) {

    /** What the session's buttons and Alexa ask the film to do. Positions are from the film's start. */
    interface Controls {
        fun play()
        fun pause()
        fun seekToFilmUs(us: Long)
        fun seekBy(deltaUs: Long)
        fun nextChapter()
        fun previousChapter()
        fun stop()
    }

    private val main = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val session = MediaSession(context, "CinemaEngine").apply {
        setCallback(
            object : MediaSession.Callback() {
                override fun onPlay() = command("play") { controls.play() }
                override fun onPause() = command("pause") { controls.pause() }
                override fun onSeekTo(pos: Long) = command("seek to ${pos / 1000} s") { controls.seekToFilmUs(pos * 1000) }
                override fun onFastForward() = command("fast forward") { controls.seekBy(30_000_000) }
                override fun onRewind() = command("rewind") { controls.seekBy(-10_000_000) }
                override fun onSkipToNext() = command("next chapter") { controls.nextChapter() }
                override fun onSkipToPrevious() = command("previous chapter") { controls.previousChapter() }
                override fun onStop() = command("stop") { controls.stop() }
            },
            main,
        )
    }

    private var active = false
    private var hasFocus = false
    /** Paused by a short focus loss: resume when the focus comes back. */
    private var resumeOnFocusGain = false
    private var lastState: AudioEngine.State? = null
    private var title: String? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                DiagnosticsLog.i("app", "Audio focus back", mapOf("resume" to resumeOnFocusGain))
                if (resumeOnFocusGain) controls.play()
                resumeOnFocusGain = false
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Another app is playing for good: pause and stay paused.
                hasFocus = false
                resumeOnFocusGain = false
                DiagnosticsLog.i("app", "Audio focus lost: pausing the film")
                controls.pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Alexa or a short sound: pause, and carry on afterwards if the film was playing.
                resumeOnFocusGain = resumeOnFocusGain || lastState == AudioEngine.State.PLAYING
                DiagnosticsLog.i("app", "Audio focus lost for a moment: pausing the film", mapOf("resumeAfter" to resumeOnFocusGain))
                controls.pause()
            }
        }
    }

    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioCapabilityProbe.movieAttributes)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener(focusListener, main)
        .build()

    /**
     * The film's state now. [on] = a film is on the Player and the app is in the foreground.
     * Called when the state, the screen or the position jumps (a seek), not with every status update.
     */
    fun update(on: Boolean, state: AudioEngine.State?, filmPositionUs: Long, durationUs: Long, title: String) {
        if (on != active) setActive(on)
        if (!on) return
        if (title != this.title) {
            this.title = title
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, if (durationUs > 0) durationUs / 1000 else -1)
                    .build(),
            )
        }
        lastState = state
        val playbackState = when (state) {
            AudioEngine.State.PLAYING -> PlaybackState.STATE_PLAYING
            AudioEngine.State.PAUSED -> PlaybackState.STATE_PAUSED
            AudioEngine.State.FAILED -> PlaybackState.STATE_ERROR
            AudioEngine.State.STOPPED, AudioEngine.State.ENDED -> PlaybackState.STATE_STOPPED
            else -> PlaybackState.STATE_BUFFERING
        }
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP,
                )
                .setState(
                    playbackState, filmPositionUs.coerceAtLeast(0) / 1000,
                    if (playbackState == PlaybackState.STATE_PLAYING) 1f else 0f, SystemClock.elapsedRealtime(),
                )
                .build(),
        )
        // A film started (or resumed by the user) while another app held the focus asks for it again.
        if (state == AudioEngine.State.PLAYING && !hasFocus) requestFocus()
    }

    fun release() {
        setActive(false)
        session.release()
    }

    private fun setActive(on: Boolean) {
        active = on
        if (on) {
            session.isActive = true
            requestFocus()
            DiagnosticsLog.i("app", "Media session active", mapOf("audioFocus" to hasFocus))
        } else {
            session.isActive = false
            title = null
            lastState = null
            resumeOnFocusGain = false
            if (hasFocus) audioManager.abandonAudioFocusRequest(focusRequest)
            hasFocus = false
            DiagnosticsLog.i("app", "Media session inactive")
        }
    }

    private fun requestFocus() {
        val r = audioManager.requestAudioFocus(focusRequest)
        hasFocus = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        // Not granted (a call, say): the film plays anyway, as before; the log says so.
        if (!hasFocus) DiagnosticsLog.w("app", "Audio focus not granted", mapOf("result" to r))
    }

    private fun command(what: String, action: () -> Unit) {
        DiagnosticsLog.i("app", "Media session command: $what")
        action()
    }
}
