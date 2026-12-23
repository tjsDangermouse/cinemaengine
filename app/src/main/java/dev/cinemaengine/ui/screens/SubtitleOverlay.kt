package dev.cinemaengine.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.cinemaengine.engine.subtitle.StyledSubtitle
import dev.cinemaengine.engine.subtitle.SubtitleCue
import dev.cinemaengine.engine.subtitle.SubtitleText
import dev.cinemaengine.ui.AppViewModel
import kotlinx.coroutines.delay

private const val POLL_MS = 40L

/**
 * The subtitles over the film. Text sits near the bottom of the screen (raised while the
 * controls show, so they never cover it; `\an8` lines go to the top), white with a black
 * outline. Pictures (PGS, DVD) are placed on the video frame where the disc put them.
 */
@Composable
fun SubtitleOverlay(vm: AppViewModel, videoW: Int, videoH: Int, aspect: Float, controlsShowing: Boolean, modifier: Modifier = Modifier) {
    var cues by remember { mutableStateOf<List<SubtitleCue>>(emptyList()) }
    val notice by vm.subtitleNotice.collectAsState()
    // A subtitle that failed to load says so while the controls are up (not over the whole film).
    if (controlsShowing) notice?.let { n ->
        Box(modifier.fillMaxSize()) {
            Text(n, fontSize = 15.sp, color = Color(0xFFE8C26A), modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 200.dp))
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            val now = vm.visibleSubtitles()
            // Only a change of cue redraws; the same list again does nothing.
            if (now.size != cues.size || now.indices.any { now[it] !== cues[it] }) cues = now
            delay(POLL_MS)
        }
    }
    if (cues.isEmpty()) return
    val pictures = cues.filter { it.pictures.isNotEmpty() }
    val texts = cues.flatMap { c -> c.text.map { SubtitleText.parse(it) } }.filter { it.runs.isNotEmpty() }

    Box(modifier.fillMaxSize()) {
        pictures.lastOrNull()?.let { cue ->
            // The same box as the video surface, so picture coordinates land on the film.
            Box(Modifier.align(Alignment.Center).aspectRatio(aspect)) {
                PictureCue(cue, videoW, videoH, lift = if (controlsShowing) 190.dp else 0.dp)
            }
        }
        val top = texts.filter { it.top }
        val bottom = texts.filter { !it.top }
        if (top.isNotEmpty()) TextBlock(top, Modifier.align(Alignment.TopCenter).padding(top = 40.dp))
        if (bottom.isNotEmpty()) {
            // 88 dp (about 12% of the screen height) off the bottom; 44 dp sat too low on the LG
            // (2026-12-23).
            TextBlock(bottom, Modifier.align(Alignment.BottomCenter).padding(bottom = if (controlsShowing) 230.dp else 88.dp))
        }
    }
}

@Composable
private fun PictureCue(cue: SubtitleCue, videoW: Int, videoH: Int, lift: Dp) {
    val images = remember(cue) { cue.pictures.map { (it.image as Bitmap).asImageBitmap() } }
    val cw = cue.canvasW.takeIf { it > 0 } ?: videoW.takeIf { it > 0 } ?: 1920
    val ch = cue.canvasH.takeIf { it > 0 } ?: videoH.takeIf { it > 0 } ?: 1080
    Canvas(Modifier.fillMaxSize()) {
        val sx = size.width / cw
        val sy = size.height / ch
        // Pictures in the lower half move up while the controls show, as text lines do.
        val up = lift.toPx()
        cue.pictures.forEachIndexed { i, p ->
            val img: ImageBitmap = images[i]
            drawImage(
                img,
                dstOffset = IntOffset((p.x * sx).toInt(), (p.y * sy - if (p.y * sy > size.height / 2) up else 0f).toInt()),
                dstSize = IntSize((p.w * sx).toInt().coerceAtLeast(1), (p.h * sy).toInt().coerceAtLeast(1)),
            )
        }
    }
}

private fun styled(s: StyledSubtitle): AnnotatedString = buildAnnotatedString {
    s.runs.forEach { r ->
        withStyle(SpanStyle(fontStyle = if (r.italic) FontStyle.Italic else FontStyle.Normal, fontWeight = if (r.bold) FontWeight.Bold else null)) {
            append(r.text)
        }
    }
}

@Composable
private fun TextBlock(lines: List<StyledSubtitle>, modifier: Modifier) {
    val text = remember(lines) {
        buildAnnotatedString {
            lines.forEachIndexed { i, s ->
                if (i > 0) append('\n')
                append(styled(s))
            }
        }
    }
    // 22.5 sp at the screen's real density (75% of the first 30 sp, which was too big on the LG;
    // 2026-12-23). Set here, not through UI_SCALE.
    val base = TextStyle(fontSize = 22.5.sp, lineHeight = 28.5.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    Box(modifier) {
        dev.cinemaengine.ui.UnscaledUi {
            Box(Modifier.padding(horizontal = 120.dp)) {
                // Outline underneath, fill on top: readable on any picture without a box behind it.
                Text(text, style = base.copy(color = Color.Black, drawStyle = Stroke(width = 5f)))
                Text(text, style = base.copy(color = Color.White))
            }
        }
    }
}
