package dev.cinemaengine.engine.exo

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.MediaClock
import androidx.media3.exoplayer.RendererCapabilities
import dev.cinemaengine.engine.audio.AudioEngine

/**
 * ExoPlayer's audio renderer and master clock, backed by CinemaEngine's [AudioEngine] (IEC 61937
 * bitstream or PCM, its own thread, its own buffering). ExoPlayer only starts, stops and resets it,
 * and paces the picture by [getPositionUs]: the audio clock plus the user's audio delay, in
 * ExoPlayer's renderer time (period time + stream offset).
 */
@UnstableApi
class PassthroughAudioRenderer(
    private val audio: AudioEngine,
    private val startTimeUs: Long,
    private val audioDelayUs: () -> Long,
) : BaseRenderer(C.TRACK_TYPE_AUDIO), MediaClock {
    @Volatile private var positionUs = 0L
    private var parameters = PlaybackParameters.DEFAULT

    override fun getName(): String = "CinemaEngineAudio"

    override fun supportsFormat(format: Format): Int =
        RendererCapabilities.create(if (MimeTypes.isAudio(format.sampleMimeType)) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE)

    override fun getMediaClock(): MediaClock = this

    /**
     * After enabling and after every seek: audio starts again from the new position, paused (written
     * ahead, not playing). A Mode B seek made while playing keeps the output running with pause
     * bursts instead ([AudioEngine.continuesAfterSeek]); the new audio follows them on [onStarted].
     */
    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        this.positionUs = positionUs
        if (audio.continuesAfterSeek()) return
        audio.stop()
        audio.start(paused = true)
    }

    override fun onStarted() = audio.resume()
    override fun onStopped() = audio.pause()
    override fun onDisabled() = audio.stop()

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) = Unit

    override fun isReady(): Boolean = true  // AudioEngine rebuffers on its own, pausing the clock

    override fun isEnded(): Boolean = audio.status.value.state == AudioEngine.State.ENDED

    override fun getPositionUs(): Long {
        val c = audio.clockUs()
        if (c >= 0) positionUs = c - startTimeUs + streamOffsetUs + audioDelayUs()
        return positionUs
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        parameters = playbackParameters  // speed changes aren't offered; kept only to answer
    }

    override fun getPlaybackParameters(): PlaybackParameters = parameters
}
