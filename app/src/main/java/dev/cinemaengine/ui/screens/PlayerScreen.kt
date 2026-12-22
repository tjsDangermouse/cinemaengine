package dev.cinemaengine.ui.screens

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.tv.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.Palette
import kotlinx.coroutines.delay

private const val OVERLAY_MS = 6000L

@Composable
fun PlayerScreen(vm: AppViewModel) {
    val status by vm.status.collectAsState()
    val video by vm.videoStats.collectAsState()
    val pv by vm.playerVideo.collectAsState()
    val error by vm.playerError.collectAsState()
    val stream by vm.selected.collectAsState()
    val session by vm.session.collectAsState()
    val display by vm.displayStatus.collectAsState()
    val phase by vm.playerPhase.collectAsState()
    val playerFailure by vm.playerFailure.collectAsState()
    val warning by vm.playerWarning.collectAsState()
    val driftPpm by vm.clockDriftPpm.collectAsState()
    val delayMs by vm.audioDelayMs.collectAsState()
    var showTracks by remember { mutableStateOf(false) }

    var lastKeyMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            now = System.currentTimeMillis()
        }
    }
    val failure = error ?: playerFailure?.toString() ?: status.failure?.toString() ?: video?.failure?.toString()
    val overlay = now - lastKeyMs < OVERLAY_MS || status.state != AudioEngine.State.PLAYING || failure != null || phase != null || showTracks
    val first = remember { FocusRequester() }
    InitialFocus(first, Unit)

    Box(
        Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { ev ->
            if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val hidden = !overlay
            lastKeyMs = System.currentTimeMillis()
            now = lastKeyMs
            // The remote's media keys work whether or not the overlay is showing.
            when (ev.key) {
                Key.MediaPlayPause, Key.MediaPlay, Key.MediaPause -> { vm.pauseResume(); return@onPreviewKeyEvent true }
                Key.MediaFastForward -> { vm.seekBy(30_000_000); return@onPreviewKeyEvent true }
                Key.MediaRewind -> { vm.seekBy(-10_000_000); return@onPreviewKeyEvent true }
                Key.Back -> if (showTracks) { showTracks = false; return@onPreviewKeyEvent true }
            }
            // While the overlay is hidden, the first key press only shows it (Back still goes back).
            hidden && ev.key != Key.Back
        },
    ) {
        val cfg = pv?.first
        val aspect = if (cfg != null && cfg.width > 0 && cfg.height > 0) cfg.width.toFloat() / cfg.height else 16f / 9f
        AndroidView(
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) = vm.onVideoSurface(h.surface)
                        override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}
                        override fun surfaceDestroyed(h: SurfaceHolder) = vm.onVideoSurface(null)
                    })
                }
            },
            // Sized to the film (e.g. 2.39:1 is letterboxed), not stretched to the screen.
            modifier = Modifier.align(Alignment.Center).aspectRatio(aspect),
        )

        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().alpha(if (overlay) 1f else 0f)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE6000000))))
                .padding(horizontal = 48.dp, vertical = 28.dp),
        ) {
            Text(vm.sourceName, fontSize = 22.sp, color = Palette.Text)
            val startUs = session?.info?.startTimeUs ?: 0
            val posPts = status.positionUs.takeIf { it >= 0 } ?: status.lastWrittenPtsUs
            val pos = formatDuration((posPts - startUs).coerceAtLeast(0))
            val dur = formatDuration(session?.info?.durationUs ?: -1)
            val state = when (status.state) {
                AudioEngine.State.BUFFERING -> "buffering ${(now - status.bufferingSinceMs).coerceAtLeast(0) / 1000} of ${AudioEngine.STARVATION_LIMIT_MS / 1000} s" +
                    status.bufferingDetail.takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()
                else -> status.state.name.lowercase()
            }
            val chapter = if (posPts >= 0) vm.chapterLabel(posPts) else null
            Text(
                "$pos / $dur   ·   $state" + (chapter?.let { "   ·   $it" } ?: "") +
                    (if (status.rebuffers > 0) "   ·   rebuffered ${status.rebuffers}×" else ""),
                fontSize = 14.sp, color = if (status.state == AudioEngine.State.BUFFERING) Palette.Warn else Palette.Muted,
            )
            phase?.let { Text(it, fontSize = 14.sp, color = Palette.Warn) }
            pv?.let { (c, p) ->
                Text(
                    "Video: ${c.codec.uppercase()} ${c.width}x${c.height} @ ${"%.3f".format(c.frameRate)} fps  ·  ${p.outputLabel}  ·  ${p.decoderName}",
                    fontSize = 13.sp, color = Palette.Text,
                )
                p.notes.forEach { Text(it, fontSize = 13.sp, color = Palette.Warn) }
            }
            video?.let { v ->
                Text(
                    "Frames shown ${v.framesRendered}, dropped ${v.framesDropped}" +
                        (if (v.droppedAtStart > 0) " (${v.droppedAtStart} right after a start or seek)" else "") +
                        "  ·  decoder output ${v.outputFormat.ifEmpty { "-" }}" +
                        if (v.waitingForDataMs > 0) "  ·  waiting for data ${v.waitingForDataMs} ms" else "",
                    fontSize = 13.sp, color = if (v.framesDropped > v.droppedAtStart) Palette.Warn else Palette.Muted,
                )
                Text(
                    if (v.syncFrames > 0) {
                        "Render times reported by Fire OS (not verified on the TV): picture ${signed(v.syncMeanMs)} ms vs sound clock, ${v.displayLagMs} ms after release (${v.syncFrames} reports)"
                    } else {
                        "Render times: none reported by Fire OS yet"
                    } + (driftPpm?.let { "  ·  audio clock ${signed(it.toLong())} ppm vs system" } ?: ""),
                    fontSize = 13.sp, color = if (warning != null) Palette.Warn else Palette.Muted,
                )
            }
            display?.let { Text("Display: $it", fontSize = 13.sp, color = Palette.Text) }
            stream?.let { a ->
                val plan = status.plan
                Text(
                    "Audio: ${a.label}  ·  ${plan?.mode?.label ?: "-"}" + (plan?.let { "  ·  ${it.encodingName} @ ${it.sampleRate} Hz" } ?: ""),
                    fontSize = 13.sp, color = Palette.Text,
                )
            }
            Text(
                "Audio delay ${signed(delayMs.toLong())} ms (positive = sound later)  ·  What reaches the TV and Denon is shown on their own displays; the app can't confirm it.",
                fontSize = 12.sp, color = Palette.Muted,
            )
            warning?.let { Text(it, fontSize = 14.sp, color = Palette.Warn, modifier = Modifier.padding(top = 6.dp)) }
            failure?.let { Text(it, fontSize = 14.sp, color = Palette.Bad, modifier = Modifier.padding(top = 6.dp)) }
            val chapters = session?.info?.chapters.orEmpty()
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FocusButton(if (status.state == AudioEngine.State.PAUSED) "Play" else "Pause", { vm.pauseResume() }, Modifier.focusRequester(first))
                FocusButton("-10 s", { vm.seekBy(-10_000_000) })
                FocusButton("+30 s", { vm.seekBy(30_000_000) })
                FocusButton("+10 min", { vm.seekBy(600_000_000) })
                if (chapters.isNotEmpty()) {
                    FocusButton("Previous chapter", { vm.previousChapter() })
                    FocusButton("Next chapter", { vm.nextChapter() })
                }
                if (failure != null) FocusButton("Retry from here", { vm.retryPlayer() })
                FocusButton("Stop", { vm.back() })
            }
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val tracks = session?.info?.audio.orEmpty()
                if (tracks.size > 1) FocusButton(if (showTracks) "Hide audio tracks" else "Audio track…", { showTracks = !showTracks }, selected = showTracks)
                FocusButton("Delay -10 ms", { vm.adjustAudioDelay(-10) })
                FocusButton("Delay +10 ms", { vm.adjustAudioDelay(10) })
                if (delayMs != 0) FocusButton("Delay 0", { vm.adjustAudioDelay(-delayMs) })
            }
            if (showTracks) {
                Row(Modifier.padding(top = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    session?.info?.audio.orEmpty().forEach { a ->
                        FocusButton(
                            a.label,
                            {
                                showTracks = false
                                vm.switchAudioTrack(a)
                            },
                            selected = a.index == stream?.index,
                        )
                    }
                }
            }
        }
    }
}

private fun signed(v: Long): String = if (v > 0) "+$v" else v.toString()
