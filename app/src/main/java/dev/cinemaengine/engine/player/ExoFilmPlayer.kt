package dev.cinemaengine.engine.player

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.engine.audio.OutputPlan
import dev.cinemaengine.engine.demux.EngineSession
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.diagnostics.FailureCategory
import dev.cinemaengine.engine.diagnostics.PlaybackFailure
import dev.cinemaengine.engine.exo.CinemaMediaSource
import dev.cinemaengine.engine.exo.ExoFormats
import dev.cinemaengine.engine.exo.PassthroughAudioRenderer
import dev.cinemaengine.engine.exo.PlanCodecSelector
import dev.cinemaengine.engine.nativebridge.NativeBridge
import dev.cinemaengine.engine.subtitle.SubtitleEngine
import dev.cinemaengine.engine.video.VideoConfig
import dev.cinemaengine.engine.video.VideoStats
import dev.cinemaengine.engine.video.VideoPlan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * The Player: ExoPlayer presents the picture.
 *
 * ExoPlayer's MediaCodecVideoRenderer decodes and releases the frames, as in Plex and other
 * ExoPlayer apps; everything else stays CinemaEngine's: the source and demuxer
 * ([CinemaMediaSource] over our [EngineSession], Dolby Vision converted natively), the decoder
 * choice ([PlanCodecSelector]), the audio output and master clock ([PassthroughAudioRenderer] over
 * [AudioEngine], which also does all rebuffering), subtitles and diagnostics.
 *
 * ExoPlayer is built and driven on its own thread ([playerThread], its application looper), never
 * the screen's, so a busy or stalled screen can't hold up the picture or the player's events. The
 * operations here may be called from any thread.
 */
@UnstableApi
class ExoFilmPlayer(
    private val context: Context,
    private val session: EngineSession,
    override val audio: AudioEngine,
    private val scope: CoroutineScope,
    /** Selects and plans the video stream (native selectVideo, Dolby Vision mode); null = failed, already reported. */
    private val prepareVideo: () -> Pair<VideoConfig, VideoPlan>?,
    private val surface: Surface,
) : FilmPlayer {
    companion object {
        const val MAX_ROUTING_RECOVERIES = FilmPlayer.MAX_ROUTING_RECOVERIES
        const val ROUTING_RECOVERY_DELAY_MS = FilmPlayer.ROUTING_RECOVERY_DELAY_MS
        const val ROUTING_RECOVERY_RESET_MS = FilmPlayer.ROUTING_RECOVERY_RESET_MS
        const val VIDEO_STALL_RESTART_S = FilmPlayer.VIDEO_STALL_RESTART_S
        const val MAX_VIDEO_STALL_RESTARTS = FilmPlayer.MAX_VIDEO_STALL_RESTARTS
        const val VIDEO_STALL_WINDOW_MS = FilmPlayer.VIDEO_STALL_WINDOW_MS
        const val HEALTH_LOG_MS = FilmPlayer.HEALTH_LOG_MS
        const val CLOCK_RATE_WARN_PPM = FilmPlayer.CLOCK_RATE_WARN_PPM
        /** Most frames ExoPlayer may drop in a row before it reports them (diagnostics only). */
        private const val MAX_DROPPED_FRAMES_TO_NOTIFY = 50
    }

    /** ExoPlayer's application thread: its listeners and every call on it run here. Ended in [release]. */
    private val playerThread = HandlerThread("CinemaEngine-exoplayer").apply { start() }
    private val playerHandler = Handler(playerThread.looper)
    private val startTimeUs = session.info.startTimeUs
    private val durationUs = session.info.durationUs

    private val _phase = MutableStateFlow<String?>(null)
    override val phase: StateFlow<String?> = _phase
    private val _failure = MutableStateFlow<PlaybackFailure?>(null)
    override val failure: StateFlow<PlaybackFailure?> = _failure
    private val _warning = MutableStateFlow<String?>(null)
    override val warning: StateFlow<String?> = _warning
    private val _clockDriftPpm = MutableStateFlow<Double?>(null)
    override val clockDriftPpm: StateFlow<Double?> = _clockDriftPpm

    override val subtitles = SubtitleEngine(session)

    @Volatile override var positionUs: Long = -1
        private set
    @Volatile override var wantsPaused: Boolean = false
        private set
    @Volatile override var recoveringAudio: Boolean = false
        private set
    @Volatile override var audioDelayUs: Long = 0
        set(v) {
            field = v.coerceIn(-FilmPlayer.MAX_AUDIO_DELAY_MS * 1000L, FilmPlayer.MAX_AUDIO_DELAY_MS * 1000L)
        }

    // Main thread only.
    private var exo: ExoPlayer? = null
    private var source: CinemaMediaSource? = null
    @Volatile private var counters: DecoderCounters? = null
    @Volatile private var decoderName = ""
    @Volatile private var firstFrameShown = false
    @Volatile private var videoPlan: VideoPlan? = null
    @Volatile private var videoConfig: VideoConfig? = null
    @Volatile private var released = false
    @Volatile private var pendingSeekUs = -1L

    private lateinit var audioPlan: OutputPlan
    private var audioStream = -1
    private var watchJob: Job? = null
    private var routingRecoveries = 0
    private var lastRoutingRecoveryMs = 0L
    private val videoStallRestartsMs = ArrayDeque<Long>()

    private fun fmt(us: Long): String {
        val s = (us.coerceAtLeast(0) / 1_000_000)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    private fun fail(category: FailureCategory, message: String) {
        val f = PlaybackFailure(category, message)
        DiagnosticsLog.e("player", f.toString())
        _failure.value = f
        _phase.value = null
    }

    /** Runs [block] on ExoPlayer's thread and waits for it (bounded), or runs it now if already there. */
    private fun onPlayer(block: () -> Unit) {
        if (Looper.myLooper() == playerThread.looper) return block()
        val done = CountDownLatch(1)
        if (!playerHandler.post { try { block() } finally { done.countDown() } }) return  // thread already ended
        if (!done.await(10, TimeUnit.SECONDS)) DiagnosticsLog.w("player", "ExoPlayer did not answer on its thread within 10 s")
    }

    // ------------------------------------------------------------------ operations

    override fun start(plan: OutputPlan, streamIndex: Int, startPtsUs: Long, paused: Boolean) {
        audioPlan = plan
        audioStream = streamIndex
        wantsPaused = paused
        positionUs = startPtsUs.coerceAtLeast(startTimeUs)
        scope.launch(Dispatchers.IO) {
            _phase.value = "Starting the video decoder…"
            val v = prepareVideo()
            if (v == null) {
                _phase.value = null
                return@launch
            }
            videoConfig = v.first
            videoPlan = v.second
            if (!prepareAudio()) return@launch
            onPlayer { build(positionUs, wantsPaused) }
            startWatch()
        }
    }

    private fun prepareAudio(): Boolean {
        _phase.value = "Preparing audio output…"
        if (!audio.prepare(audioPlan, audioStream)) {
            val f = audio.status.value.failure
            fail(f?.category ?: FailureCategory.AUDIO_INIT, "Audio: ${f?.message ?: "output could not be started"}")
            return false
        }
        audio.videoStarved = { (source?.period?.video?.waitingMs() ?: 0L) > 500 }
        return true
    }

    /** Builds ExoPlayer over the open session and starts it at [ptsUs] (stream clock). ExoPlayer's thread. */
    private fun build(ptsUs: Long, paused: Boolean) {
        if (released) return
        val cfg = videoConfig ?: return
        val plan = videoPlan ?: return
        val audioInfo = session.info.audio.firstOrNull { it.index == audioStream } ?: session.info.audio.first()
        val src = CinemaMediaSource(session, ExoFormats.video(cfg, plan), ExoFormats.audio(audioInfo)) { audio.prepareForSeek() }
        val audioRenderer = PassthroughAudioRenderer(audio, startTimeUs) { audioDelayUs }
        // The factory's handler and listener carry the video renderer's events (decoder started,
        // first frame, counters) to the analytics listener below.
        val p = ExoPlayer.Builder(context, RenderersFactory { handler, videoListener, _, _, _ ->
            arrayOf<Renderer>(
                MediaCodecVideoRenderer.Builder(context)
                    .setMediaCodecSelector(PlanCodecSelector(plan))
                    .setAllowedJoiningTimeMs(0L)
                    .setEnableDecoderFallback(false)
                    .setEventHandler(handler)
                    .setEventListener(videoListener)
                    .setMaxDroppedFramesToNotify(MAX_DROPPED_FRAMES_TO_NOTIFY)
                    .build(),
                audioRenderer,
            )
        })
            .setLooper(playerThread.looper)
            .build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> if (_failure.value == null) {
                        _phase.value = if (!firstFrameShown) "Starting…" else "Seeking to ${fmt(positionUs - startTimeUs)}…"
                    }
                    Player.STATE_READY -> _phase.value = null
                    Player.STATE_ENDED -> DiagnosticsLog.i("player", "End of film")
                }
            }

            override fun onRenderedFirstFrame() {
                if (!firstFrameShown) DiagnosticsLog.i("video", "First frame", mapOf("renderer" to "ExoPlayer", "decoder" to decoderName))
                firstFrameShown = true
            }

            override fun onPlayerError(error: PlaybackException) {
                val cause = generateSequence(error.cause) { it.cause }.lastOrNull()
                val category = if (error.errorCode in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED) {
                    FailureCategory.VIDEO_DECODER
                } else {
                    FailureCategory.CONTAINER
                }
                fail(category, "ExoPlayer: ${error.errorCodeName}: ${error.message}" + (cause?.let { " (${it.javaClass.simpleName}: ${it.message})" } ?: ""))
            }
        })
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoEnabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {
                counters = decoderCounters
            }

            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                this@ExoFilmPlayer.decoderName = decoderName
                DiagnosticsLog.i("video", "ExoPlayer decoder started", mapOf("decoder" to decoderName, "ms" to initializationDurationMs, "output" to plan.outputLabel))
            }
        })
        p.setVideoSurface(surface)
        p.setMediaSource(src, ((ptsUs - startTimeUs) / 1000).coerceAtLeast(0))
        p.playWhenReady = !paused
        p.prepare()
        source = src
        exo = p
    }

    override fun pauseResume() {
        playerHandler.post {
            val p = exo ?: return@post
            audio.seekComing = false  // a seek ExoPlayer skipped must not turn this pause into a held seek
            p.playWhenReady = !p.playWhenReady
            wantsPaused = !p.playWhenReady
        }
    }

    override fun seekBy(deltaUs: Long) {
        val from = pendingSeekUs.takeIf { it >= 0 } ?: positionUs.takeIf { it >= 0 } ?: return
        seekTo(from + deltaUs)
    }

    override fun seekTo(ptsUs: Long) {
        val max = if (durationUs > 0) startTimeUs + durationUs - 1_000_000 else Long.MAX_VALUE
        val target = ptsUs.coerceIn(startTimeUs, max.coerceAtLeast(startTimeUs))
        pendingSeekUs = target
        positionUs = target
        playerHandler.post {
            exo?.let {
                // Mode B keeps its output playing through the seek instead of flushing it (AudioEngine.seekComing).
                audio.seekComing = true
                it.seekTo((target - startTimeUs) / 1000)
            }
            if (pendingSeekUs == target) pendingSeekUs = -1
        }
    }

    override fun nextChapter() {
        val pos = positionUs.takeIf { it >= 0 } ?: return
        ChapterNav.next(session.info.chapters, pos)?.let { seekTo(it.startUs) }
    }

    override fun previousChapter() {
        val pos = positionUs.takeIf { it >= 0 } ?: return
        ChapterNav.previous(session.info.chapters, pos)?.let { seekTo(it.startUs) }
    }

    /** A new audio output for the new stream, then a seek to here so audio and picture start together again. */
    override fun switchAudio(plan: OutputPlan, streamIndex: Int) {
        scope.launch(Dispatchers.IO) {
            val pos = positionUs
            DiagnosticsLog.i("player", "Switching audio", mapOf("from" to audioStream, "to" to streamIndex, "mode" to plan.mode.label, "atUs" to pos, "renderer" to "ExoPlayer"))
            audioPlan = plan
            audioStream = streamIndex
            audio.stop()
            if (!prepareAudio()) return@launch
            _phase.value = null
            onPlayer { exo?.seekTo(((pos - startTimeUs) / 1000).coerceAtLeast(0)) }
        }
    }

    /** After a failure: a new audio output and a new ExoPlayer, from the last position. */
    override fun retry() {
        scope.launch(Dispatchers.IO) { rebuild("retry") }
    }

    private fun rebuild(reason: String) {
        if (released) return
        val reader = runCatching { JSONObject(NativeBridge.stats(session.handle)).optJSONObject("reader") }.getOrNull()
        if (reader?.optString("state") == "aborted") {
            fail(FailureCategory.NETWORK, "The source was aborted after a blocked network read; go back and open the film again")
            return
        }
        val pos = positionUs.coerceAtLeast(startTimeUs)
        DiagnosticsLog.i("player", "Restarting from ${fmt(pos - startTimeUs)}", mapOf("reason" to reason, "renderer" to "ExoPlayer"))
        _failure.value = null
        firstFrameShown = false
        onPlayer {
            exo?.release()
            exo = null
            source = null
            counters = null
        }
        audio.stop()
        if (!prepareAudio()) return
        onPlayer { build(pos, wantsPaused) }
    }

    override fun release() {
        released = true
        watchJob?.cancel()
        watchJob = null
        subtitles.release()
        // Waits for ExoPlayer to let go of the surface: this runs from surfaceDestroyed too.
        onPlayer {
            exo?.release()
            exo = null
            source = null
        }
        playerThread.quitSafely()
        audio.stop()
        _phase.value = null
    }

    override fun subtitleClockUs(): Long {
        val c = audio.clockUs()
        if (c >= 0) return c + audioDelayUs
        return if (audio.status.value.state == AudioEngine.State.PAUSED && positionUs >= 0) positionUs + audioDelayUs else -1
    }

    override fun videoStats(): VideoStats? {
        val plan = videoPlan ?: return null
        val c = counters
        c?.ensureUpdated()
        val stream = source?.period?.video
        return VideoStats(
            decoder = decoderName.ifEmpty { plan.decoderName },
            outputLabel = plan.outputLabel,
            outputFormat = "ExoPlayer",
            packetsIn = stream?.packetsRead ?: 0,
            framesRendered = c?.renderedOutputBufferCount?.toLong() ?: 0,
            framesDropped = c?.droppedBufferCount?.toLong() ?: 0,
            prerollFrames = c?.skippedOutputBufferCount?.toLong() ?: 0,
            waitingForDataMs = stream?.waitingMs() ?: 0,
            ended = stream?.isEnded ?: false,
            failure = _failure.value?.takeIf { it.category == FailureCategory.VIDEO_DECODER },
        )
    }

    // ------------------------------------------------------------------ watch

    private fun startWatch() {
        watchJob?.cancel()
        watchJob = scope.launch(Dispatchers.IO) {
            val rate = ClockRateMonitor()
            var lastHealthMs = System.currentTimeMillis()
            var lastRendered = -1L
            var renderedStillSinceMs = 0L
            while (isActive && !released) {
                delay(250)
                val st = audio.status.value
                val now = System.currentTimeMillis()
                val clock = audio.clockUs()
                if (clock >= 0 && pendingSeekUs < 0) positionUs = clock

                // The HDMI audio output was taken away (app to the background and back, HDMI re-sync): restart a few times.
                if (st.state == AudioEngine.State.FAILED && st.failure?.category == FailureCategory.ROUTING && routingRecoveries < MAX_ROUTING_RECOVERIES) {
                    routingRecoveries++
                    lastRoutingRecoveryMs = now
                    recoveringAudio = true
                    val waitMs = ROUTING_RECOVERY_DELAY_MS * routingRecoveries
                    DiagnosticsLog.w("player", "The HDMI audio output went away; restarting from ${fmt(positionUs - startTimeUs)}",
                        mapOf("attempt" to routingRecoveries, "of" to MAX_ROUTING_RECOVERIES, "waitMs" to waitMs))
                    _phase.value = "The HDMI audio output went away; reconnecting in ${waitMs / 1000.0} s (attempt $routingRecoveries of $MAX_ROUTING_RECOVERIES)…"
                    delay(waitMs)
                    rebuild("HDMI audio output lost")
                    recoveringAudio = false
                    continue
                }
                if (routingRecoveries > 0 && st.state == AudioEngine.State.PLAYING && now - lastRoutingRecoveryMs > ROUTING_RECOVERY_RESET_MS) routingRecoveries = 0

                // The picture stopped while the sound plays and data is there: restart from here (bounded).
                val rendered = counters?.renderedOutputBufferCount?.toLong() ?: -1
                val waiting = source?.period?.video?.waitingMs() ?: 0
                if (st.state == AudioEngine.State.PLAYING && rendered >= 0 && rendered == lastRendered && waiting == 0L && firstFrameShown) {
                    if (renderedStillSinceMs == 0L) renderedStillSinceMs = now
                    val stalledS = (now - renderedStillSinceMs) / 1000
                    if (stalledS >= VIDEO_STALL_RESTART_S && _failure.value == null) {
                        while (videoStallRestartsMs.isNotEmpty() && now - videoStallRestartsMs.first() > VIDEO_STALL_WINDOW_MS) videoStallRestartsMs.removeFirst()
                        if (videoStallRestartsMs.size < MAX_VIDEO_STALL_RESTARTS) {
                            videoStallRestartsMs.addLast(now)
                            DiagnosticsLog.w("player", "The picture froze for $stalledS s while the sound played; restarting from ${fmt(positionUs - startTimeUs)}",
                                mapOf("restart" to videoStallRestartsMs.size, "of" to MAX_VIDEO_STALL_RESTARTS, "renderer" to "ExoPlayer"))
                            renderedStillSinceMs = 0L
                            lastRendered = -1
                            rebuild("picture froze")
                            continue
                        } else {
                            fail(FailureCategory.VIDEO_DECODER, "The picture froze for $stalledS s while the sound played, again after $MAX_VIDEO_STALL_RESTARTS restarts in ${VIDEO_STALL_WINDOW_MS / 60_000} minutes")
                        }
                    }
                } else {
                    renderedStillSinceMs = 0L
                }
                lastRendered = rendered

                if (st.state == AudioEngine.State.PLAYING && clock >= 0) {
                    rate.sample(clock, System.nanoTime())?.let { _clockDriftPpm.value = it }
                } else {
                    rate.reset()
                }
                val ppm = _clockDriftPpm.value
                if (ppm != null && abs(ppm) > CLOCK_RATE_WARN_PPM && st.state == AudioEngine.State.PLAYING) {
                    if (_warning.value == null) {
                        _warning.value = "The audio clock runs ${"%.0f".format(ppm)} ppm against the system clock (over ${"%.0f".format(CLOCK_RATE_WARN_PPM)} ppm suggests the output isn't playing at the film's rate)"
                        DiagnosticsLog.w("player", "Synchronisation: ${_warning.value}")
                    }
                } else if (_warning.value != null) {
                    _warning.value = null
                }

                if (now - lastHealthMs >= HEALTH_LOG_MS) {
                    lastHealthMs = now
                    logHealth(st)
                }
            }
        }
    }

    private fun logHealth(st: AudioEngine.Status) {
        val c = counters
        c?.ensureUpdated()
        val native = runCatching { JSONObject(NativeBridge.stats(session.handle)) }.getOrNull()
        val reader = native?.optJSONObject("reader")
        DiagnosticsLog.i(
            "player", "Playback health",
            mapOf(
                "renderer" to "ExoPlayer", "state" to st.state.name, "positionUs" to positionUs,
                "framesShown" to c?.renderedOutputBufferCount, "framesDropped" to c?.droppedBufferCount,
                "maxConsecutiveDropped" to c?.maxConsecutiveDroppedBufferCount, "framesSkipped" to c?.skippedOutputBufferCount,
                "videoWaitMs" to source?.period?.video?.waitingMs(),
                "audioDelayMs" to audioDelayUs / 1000, "clockDriftPpm" to _clockDriftPpm.value?.let { "%.0f".format(it) },
                "audioUnderruns" to st.underruns, "rebuffers" to st.rebuffers, "audioLongestWaitMs" to st.longestStarvationMs,
                "audioQueuedSec" to reader?.optDouble("audioQueuedSec"), "videoQueuedSec" to reader?.optDouble("videoQueuedSec"),
                "queuedMB" to ((reader?.optLong("audioQueuedBytes") ?: 0) + (reader?.optLong("videoQueuedBytes") ?: 0)) / 1_048_576,
                "longestReadMs" to reader?.optLong("longestReadMs"),
                "javaHeapMB" to Runtime.getRuntime().let { (it.totalMemory() - it.freeMemory()) / 1_048_576 },
                "dvP7EnhancementLayer" to native?.optString("dvP7EnhancementLayer")?.takeIf { it.isNotEmpty() },
            ),
        )
    }
}
