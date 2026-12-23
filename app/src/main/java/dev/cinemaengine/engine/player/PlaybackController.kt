package dev.cinemaengine.engine.player

import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.engine.audio.OutputPlan
import dev.cinemaengine.engine.demux.EngineSession
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.diagnostics.FailureCategory
import dev.cinemaengine.engine.diagnostics.PlaybackFailure
import dev.cinemaengine.engine.nativebridge.NativeBridge
import dev.cinemaengine.engine.subtitle.SubtitleEngine
import dev.cinemaengine.engine.video.VideoEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import kotlin.math.abs

/**
 * Runs one film on the Player: an [AudioEngine] (the master clock) and optionally a [VideoEngine]
 * presented against it. Every operation (start, seek, pause, audio track switch, retry) runs in
 * order on one lock, and each wait it makes is bounded and shown in [phase].
 *
 * Positions here are on the stream's clock (packet times, as the audio clock reports them); the
 * native seek takes them relative to the container's start time.
 */
class PlaybackController(
    private val session: EngineSession,
    override val audio: AudioEngine,
    private val scope: CoroutineScope,
    /** Creates (and prepares) the video engine; null result = failed, see the log. Null factory = no video. */
    private val videoFactory: ((clockUs: () -> Long) -> VideoEngine?)?,
) : FilmPlayer {
    companion object {
        const val VIDEO_PREROLL_TIMEOUT_MS = 15_000L
        const val CLOCK_STALL_MS = 5_000L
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

    /** What playback is waiting for right now, with elapsed time and limit; null when nothing. */
    private val _phase = MutableStateFlow<String?>(null)
    override val phase: StateFlow<String?> = _phase

    /** A failure the controller itself detected or a step failed (audio/video engines report their own). */
    private val _failure = MutableStateFlow<PlaybackFailure?>(null)
    override val failure: StateFlow<PlaybackFailure?> = _failure

    /** A non-fatal warning (the audio clock's rate is off), null when fine. */
    private val _warning = MutableStateFlow<String?>(null)
    override val warning: StateFlow<String?> = _warning

    private val _clockDriftPpm = MutableStateFlow<Double?>(null)
    override val clockDriftPpm: StateFlow<Double?> = _clockDriftPpm

    @Volatile var video: VideoEngine? = null
        private set

    /** The film's subtitles; drawn by the screen against [subtitleClockUs]. */
    override val subtitles = SubtitleEngine(session)

    override fun videoStats(): VideoEngine.Stats? = video?.stats?.value

    /**
     * The time the subtitles are drawn for: the picture's clock (audio plus the user's delay), and
     * the last position while paused, so a line stays up when the film is paused. -1 = none.
     */
    override fun subtitleClockUs(): Long {
        val c = presentationClockUs()
        if (c >= 0) return c
        return if (audio.status.value.state == AudioEngine.State.PAUSED && positionUs >= 0) positionUs + audioDelayUs else -1
    }

    /** Positive = sound later relative to the picture (the picture is shown earlier against the audio clock). */
    @Volatile override var audioDelayUs: Long = 0
        set(v) {
            field = v.coerceIn(-MAX_AUDIO_DELAY_MS * 1000L, MAX_AUDIO_DELAY_MS * 1000L)
        }

    /** The last known position (stream clock); kept while paused, seeking or failed. */
    @Volatile override var positionUs: Long = -1
        private set

    /** Whether the user wants the film paused; kept across a restart (the app coming back, Retry). */
    @Volatile override var wantsPaused: Boolean = false
        private set

    /** True while the controller is restarting after the HDMI audio output went away (the screen hides that failure meanwhile). */
    @Volatile override var recoveringAudio: Boolean = false
        private set
    private val videoStallRestartsMs = ArrayDeque<Long>()
    private var routingRecoveries = 0
    private var lastRoutingRecoveryMs = 0L

    /** Target of a seek in progress, so repeated presses add up. */
    @Volatile private var pendingSeekUs: Long = -1

    private val lock = Mutex()
    private var watchJob: Job? = null
    @Volatile private var released = false
    private lateinit var audioPlan: OutputPlan
    private var audioStream = -1

    private val startTimeUs get() = session.info.startTimeUs
    private val durationUs get() = session.info.durationUs

    /** Presentation clock for the video: audio clock plus the user's delay, -1 while audio isn't playing. */
    private fun presentationClockUs(): Long {
        val c = audio.clockUs()
        return if (c < 0) -1 else c + audioDelayUs
    }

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

    // ------------------------------------------------------------------ operations

    /** Prepares audio and video and starts at [startPtsUs] (stream clock; <= start = from the beginning). */
    override fun start(plan: OutputPlan, streamIndex: Int, startPtsUs: Long, paused: Boolean) = launchOp("start") {
        audioPlan = plan
        audioStream = streamIndex
        positionUs = startPtsUs.coerceAtLeast(startTimeUs)
        wantsPaused = paused
        if (!prepareEngines()) {
            startWatch()  // an output lost while being prepared is recovered there
            return@launchOp
        }
        // Right after open the reader is at the start already; only seek for a later start.
        restartAtLocked(startPtsUs.coerceAtLeast(startTimeUs), paused = paused, seek = startPtsUs > startTimeUs)
        startWatch()
    }

    override fun pauseResume() {
        when (audio.status.value.state) {
            AudioEngine.State.PAUSED -> { wantsPaused = false; audio.resume() }
            AudioEngine.State.PLAYING, AudioEngine.State.BUFFERING -> { wantsPaused = true; audio.pause() }
            else -> Unit
        }
    }

    /** Seeks by [deltaUs] from the current position (or from a seek still in progress). */
    override fun seekBy(deltaUs: Long) {
        val from = pendingSeekUs.takeIf { it >= 0 } ?: positionUs.takeIf { it >= 0 } ?: return
        seekTo(from + deltaUs)
    }

    override fun seekTo(ptsUs: Long) {
        val max = if (durationUs > 0) startTimeUs + durationUs - 1_000_000 else Long.MAX_VALUE
        val target = ptsUs.coerceIn(startTimeUs, max.coerceAtLeast(startTimeUs))
        pendingSeekUs = target
        launchOp("seek") {
            if (pendingSeekUs != target) return@launchOp  // superseded by a later press
            val paused = audio.status.value.state == AudioEngine.State.PAUSED
            restartAtLocked(target, paused)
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

    /** Switches to another audio stream at the current position (new output plan, new AudioTrack). */
    override fun switchAudio(plan: OutputPlan, streamIndex: Int) = launchOp("audio switch") {
        val pos = positionUs
        val paused = audio.status.value.state == AudioEngine.State.PAUSED
        DiagnosticsLog.i("player", "Switching audio", mapOf("from" to audioStream, "to" to streamIndex, "mode" to plan.mode.label, "atUs" to pos))
        audioPlan = plan
        audioStream = streamIndex
        video?.flush()
        _phase.value = "Preparing audio track ${streamIndex}…"
        if (!audio.prepare(plan, streamIndex)) {
            fail(audio.status.value.failure?.category ?: FailureCategory.AUDIO_INIT, "Audio: ${audio.status.value.failure?.message ?: "output could not be started"}")
            return@launchOp
        }
        restartAtLocked(pos, paused)
    }

    /** After a failure: rebuild the engines and continue from the last position. */
    override fun retry() = launchOp("retry") { retryLocked() }

    private suspend fun retryLocked() {
        val reader = runCatching { JSONObject(NativeBridge.stats(session.handle)).optJSONObject("reader") }.getOrNull()
        if (reader?.optString("state") == "aborted") {
            fail(FailureCategory.NETWORK, "The source was aborted after a blocked network read; go back and open the film again")
            return
        }
        DiagnosticsLog.i("player", "Retrying from ${fmt(positionUs - startTimeUs)}")
        _failure.value = null
        video?.release()
        video = null
        if (!prepareEngines()) return
        restartAtLocked(positionUs.coerceAtLeast(startTimeUs), paused = wantsPaused)
    }

    /**
     * Fire OS tears the HDMI audio output down when the app goes to the background, and can do it
     * again while it rebuilds the output as the app comes back (the new AudioTrack dies before any
     * byte is written). Restart from the last position a bounded number of times before reporting it.
     */
    private suspend fun recoverRouting(attempt: Int) {
        recoveringAudio = true
        try {
            val waitMs = ROUTING_RECOVERY_DELAY_MS * attempt
            DiagnosticsLog.w("player", "The HDMI audio output went away; restarting from ${fmt(positionUs - startTimeUs)}",
                mapOf("attempt" to attempt, "of" to MAX_ROUTING_RECOVERIES, "waitMs" to waitMs))
            _phase.value = "The HDMI audio output went away; reconnecting in ${waitMs / 1000.0} s (attempt $attempt of $MAX_ROUTING_RECOVERIES)…"
            delay(waitMs)
            lock.withLock { if (!released) retryLocked() }
        } finally {
            recoveringAudio = false
        }
    }

    override fun release() {
        released = true
        watchJob?.cancel()
        watchJob = null
        subtitles.release()
        video?.release()
        video = null
        audio.stop()
        _phase.value = null
    }

    // ------------------------------------------------------------------ internals

    private fun launchOp(name: String, block: suspend () -> Unit) {
        scope.launch(Dispatchers.IO) {
            lock.withLock {
                if (released) return@withLock
                try {
                    block()
                } catch (e: Exception) {
                    fail(FailureCategory.INTERNAL, "$name: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
    }

    private fun prepareEngines(): Boolean {
        if (videoFactory != null && video == null) {
            _phase.value = "Starting the video decoder…"
            val v = videoFactory.invoke(::presentationClockUs)
            if (v == null) {
                // The factory has reported the failure through the log and the player error.
                _phase.value = null
                return false
            }
            video = v
            audio.videoStarved = {
                val vs = v.stats.value
                vs.waitingForDataMs > 500 && !vs.ended
            }
        }
        _phase.value = "Preparing audio output…"
        if (!audio.prepare(audioPlan, audioStream)) {
            val f = audio.status.value.failure
            fail(f?.category ?: FailureCategory.AUDIO_INIT, "Audio: ${f?.message ?: "output could not be started"}")
            video?.release()
            video = null
            return false
        }
        return true
    }

    /**
     * Stops output, repositions accurately at [targetUs] (stream clock), lets the video decoder
     * reach the target (frames before it are not shown) and starts audio there.
     */
    private suspend fun restartAtLocked(targetUs: Long, paused: Boolean, seek: Boolean = true) {
        val v = video
        val fromStart = targetUs <= startTimeUs
        _phase.value = if (fromStart) "Starting…" else "Seeking to ${fmt(targetUs - startTimeUs)}…"
        v?.flush()   // nothing decoded before the seek may be shown after it
        audio.stop()
        if (seek) {
            val rel = (targetUs - startTimeUs).coerceAtLeast(0)
            val t0 = System.currentTimeMillis()
            if (!NativeBridge.seek(session.handle, rel, true)) {
                fail(FailureCategory.CONTAINER, "Seek to ${fmt(rel)} failed: ${NativeBridge.lastError(session.handle)}")
                pendingSeekUs = -1
                return
            }
            DiagnosticsLog.i("player", "Seek", mapOf("targetUs" to targetUs, "ms" to System.currentTimeMillis() - t0, "paused" to paused))
        }
        positionUs = targetUs
        wantsPaused = paused
        if (pendingSeekUs == targetUs) pendingSeekUs = -1
        if (v != null) {
            v.start(prerollUntilUs = if (fromStart) -1 else targetUs)
            val started = System.currentTimeMillis()
            while (v.firstFramePtsUs < 0 && v.stats.value.failure == null && !v.stats.value.ended) {
                val waited = System.currentTimeMillis() - started
                if (waited > VIDEO_PREROLL_TIMEOUT_MS) {
                    DiagnosticsLog.w("player", "Video did not reach ${fmt(targetUs - startTimeUs)} within ${waited / 1000} s; starting audio anyway",
                        mapOf("preroll" to v.stats.value.prerollFrames, "videoWaitMs" to v.stats.value.waitingForDataMs))
                    break
                }
                val vs = v.stats.value
                _phase.value = "Waiting for the video decoder to reach ${fmt(targetUs - startTimeUs)} " +
                    "(${vs.prerollFrames} frames decoded ahead of it" +
                    (if (vs.waitingForDataMs > 0) ", waiting ${vs.waitingForDataMs / 1000} s for network data" else "") +
                    ", ${waited / 1000} of ${VIDEO_PREROLL_TIMEOUT_MS / 1000} s)"
                delay(50)
            }
            v.stats.value.failure?.let { f ->
                _phase.value = null
                DiagnosticsLog.e("player", "Video failed before playback: $f")
                return
            }
        }
        audio.start(paused)
        _phase.value = null
    }

    private fun startWatch() {
        watchJob?.cancel()
        watchJob = scope.launch(Dispatchers.IO) {
            val rate = ClockRateMonitor()
            var lastClock = -1L
            var clockStuckSinceMs = 0L
            var lastBytes = 0L
            var lastHealthMs = System.currentTimeMillis()
            while (isActive) {
                delay(250)
                val st = audio.status.value
                val now = System.currentTimeMillis()
                val clock = audio.clockUs()
                if (clock >= 0) positionUs = clock

                // The HDMI audio output was taken away: restart a few times before showing the failure.
                val outputLost = (st.state == AudioEngine.State.FAILED && st.failure?.category == FailureCategory.ROUTING && _failure.value == null) ||
                    _failure.value?.category == FailureCategory.ROUTING  // lost while being prepared
                if (outputLost && routingRecoveries < MAX_ROUTING_RECOVERIES) {
                    routingRecoveries++
                    lastRoutingRecoveryMs = now
                    recoverRouting(routingRecoveries)
                    continue
                }
                // The picture froze while the sound plays on and data is queued (seen once on the Fire
                // TV, with the app's screen stuck too): restart from here, a bounded number of times.
                val stalled = video?.stalledSeconds ?: 0
                if (st.state == AudioEngine.State.PLAYING && stalled >= VIDEO_STALL_RESTART_S && _failure.value == null) {
                    while (videoStallRestartsMs.isNotEmpty() && now - videoStallRestartsMs.first() > VIDEO_STALL_WINDOW_MS) videoStallRestartsMs.removeFirst()
                    if (videoStallRestartsMs.size < MAX_VIDEO_STALL_RESTARTS) {
                        videoStallRestartsMs.addLast(now)
                        DiagnosticsLog.w("player", "The picture froze for $stalled s while the sound played; restarting from ${fmt(positionUs - startTimeUs)}",
                            mapOf("restart" to videoStallRestartsMs.size, "of" to MAX_VIDEO_STALL_RESTARTS, "windowMin" to VIDEO_STALL_WINDOW_MS / 60_000))
                        lock.withLock { if (!released) retryLocked() }
                        continue
                    } else {
                        fail(FailureCategory.VIDEO_DECODER, "The picture froze for $stalled s while the sound played, again after $MAX_VIDEO_STALL_RESTARTS restarts in ${VIDEO_STALL_WINDOW_MS / 60_000} minutes")
                    }
                }
                if (routingRecoveries > 0 && (st.state == AudioEngine.State.PLAYING || st.state == AudioEngine.State.PAUSED) &&
                    now - lastRoutingRecoveryMs > ROUTING_RECOVERY_RESET_MS
                ) {
                    routingRecoveries = 0
                }

                // Clock drift against the system clock while playing steadily.
                if (st.state == AudioEngine.State.PLAYING && clock >= 0) {
                    rate.sample(clock, System.nanoTime())?.let { _clockDriftPpm.value = it }
                } else {
                    rate.reset()
                }

                // Synchronisation error: playing and audio is being accepted, but the clock doesn't move.
                if (st.state == AudioEngine.State.PLAYING && clock >= 0) {
                    val bytes = st.bytesWritten
                    if (clock == lastClock && bytes > lastBytes) {
                        if (clockStuckSinceMs == 0L) clockStuckSinceMs = now
                        if (now - clockStuckSinceMs > CLOCK_STALL_MS && _failure.value == null) {
                            fail(FailureCategory.SYNC, "The audio clock has not advanced for ${(now - clockStuckSinceMs) / 1000} s although audio is still being accepted (clock source ${st.clockSource})")
                        }
                    } else {
                        clockStuckSinceMs = 0L
                        if (_failure.value?.category == FailureCategory.SYNC) _failure.value = null
                    }
                    lastBytes = bytes
                } else {
                    clockStuckSinceMs = 0L
                }
                lastClock = clock

                // The audio clock running at the wrong speed against the system clock (sustained):
                // a warning, not a stop. Fire OS's render reports are not used for warnings: their
                // offset changes by tens of ms with every pause or restart, whatever the picture does.
                val vs = video?.stats?.value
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
                    logHealth(st, vs)
                }
            }
        }
    }

    private fun logHealth(st: AudioEngine.Status, vs: VideoEngine.Stats?) {
        val native = runCatching { JSONObject(NativeBridge.stats(session.handle)) }.getOrNull()
        val reader = native?.optJSONObject("reader")
        DiagnosticsLog.i(
            "player", "Playback health",
            mapOf(
                "state" to st.state.name, "positionUs" to positionUs,
                "framesShown" to vs?.framesRendered, "framesDropped" to vs?.framesDropped, "droppedAtStart" to vs?.droppedAtStart,
                "displayLagMs" to vs?.displayLagMs, "videoWaitMs" to vs?.waitingForDataMs,
                "syncMeanMs" to vs?.syncMeanMs, "syncMaxMs" to vs?.syncMaxMs, "syncDriftMs" to vs?.syncDriftMs,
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
