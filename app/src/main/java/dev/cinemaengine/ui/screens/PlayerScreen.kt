package dev.cinemaengine.ui.screens

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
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

    var lastKeyMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            now = System.currentTimeMillis()
        }
    }
    val failure = error ?: status.failure?.toString() ?: video?.failure?.toString()
    val overlay = now - lastKeyMs < OVERLAY_MS || status.state != AudioEngine.State.PLAYING || failure != null
    val first = remember { FocusRequester() }
    InitialFocus(first, Unit)

    Box(
        Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { ev ->
            if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val hidden = !overlay
            lastKeyMs = System.currentTimeMillis()
            now = lastKeyMs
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
            val pos = formatDuration(status.positionUs.takeIf { it >= 0 } ?: status.lastWrittenPtsUs.coerceAtLeast(0))
            val dur = formatDuration(session?.info?.durationUs ?: -1)
            Text("$pos / $dur   ·   ${status.state.name.lowercase()}", fontSize = 14.sp, color = Palette.Muted)
            pv?.let { (c, p) ->
                Text(
                    "Video: ${c.codec.uppercase()} ${c.width}x${c.height} @ ${"%.3f".format(c.frameRate)} fps  ·  ${p.outputLabel}  ·  ${p.decoderName}",
                    fontSize = 13.sp, color = Palette.Text,
                )
                p.notes.forEach { Text(it, fontSize = 13.sp, color = Palette.Warn) }
            }
            video?.let { v ->
                Text(
                    "Frames shown ${v.framesRendered}, dropped ${v.framesDropped}  ·  frames queued ${v.avOffsetMs} ms before their time  ·  decoder output ${v.outputFormat.ifEmpty { "-" }}" +
                        if (v.waitingForDataMs > 0) "  ·  waiting for data ${v.waitingForDataMs} ms" else "",
                    fontSize = 13.sp, color = if (v.framesDropped > 0) Palette.Warn else Palette.Muted,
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
            Text("What reaches the TV and Denon is shown on their own displays; the app can't confirm it.", fontSize = 12.sp, color = Palette.Muted)
            failure?.let { Text(it, fontSize = 14.sp, color = Palette.Bad, modifier = Modifier.padding(top = 6.dp)) }
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FocusButton(if (status.state == AudioEngine.State.PAUSED) "Play" else "Pause", { vm.pauseResume() }, Modifier.focusRequester(first))
                FocusButton("-30 s", { vm.seekBy(-30_000_000) })
                FocusButton("+60 s", { vm.seekBy(60_000_000) })
                FocusButton("+10 min", { vm.seekBy(600_000_000) })
                FocusButton("Stop", { vm.back() })
            }
        }
    }
}
