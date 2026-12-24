@file:OptIn(ExperimentalTvMaterial3Api::class)

package dev.cinemaengine.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.animateFloat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme

/** Dark home-cinema palette: near-black, warm amber accent. */
object Palette {
    val Background = Color(0xFF0A0908)
    val Panel = Color(0xFF141210)
    val PanelFocused = Color(0xFF2B241B)
    /** The Home row cards: unfocused and focused fill. */
    val Card = Color(0xFF191817)
    val CardFocused = Color(0xFF211E1A)
    /** The gold of "Engine" in the logo. */
    val Accent = Color(0xFFD3B075)
    /** The cream of "Cinema" in the logo. */
    val Text = Color(0xFFF8F2E6)
    val Muted = Color(0xFF9A9184)
    val Good = Color(0xFF93C47D)
    val Warn = Color(0xFFE8C15A)
    val Bad = Color(0xFFE5735C)
    val Selected = Color(0xFF3A2E1E)
    /** Action buttons on the home cinema screens: unfocused and focused fill. */
    val Key = Color(0xE61D1E21)
    val KeyFocused = Color(0xF214140F)
    /** The gold-beige of technical lines under titles (4K UHD · Dolby Vision · Dolby Atmos). */
    val TechLine = Accent
}

/** Poppins (SIL Open Font License, docs/licenses/Poppins-OFL.txt): the app's one typeface. */
val Poppins = FontFamily(
    androidx.compose.ui.text.font.Font(dev.cinemaengine.R.font.poppins_regular, FontWeight.Normal),
    androidx.compose.ui.text.font.Font(dev.cinemaengine.R.font.poppins_medium, FontWeight.Medium),
    androidx.compose.ui.text.font.Font(dev.cinemaengine.R.font.poppins_semibold, FontWeight.SemiBold),
    androidx.compose.ui.text.font.Font(dev.cinemaengine.R.font.poppins_bold, FontWeight.Bold),
)

/**
 * How big the whole UI is drawn: every dp and sp in the app is multiplied by this. 0.75 shrinks
 * the layout the screens were designed at, which was too big on the LG (0.5 was too small; 2026-12-22).
 * Change it here rather than resizing screens one by one.
 */
const val UI_SCALE = 0.75f

/**
 * How bright the UI drawn over an HDR film is, as a fraction of normal. In HDR the TV shows the
 * app's white far brighter than in SDR, so controls and subtitles glare over a dark scene.
 */
const val HDR_UI_BRIGHTNESS = 0.6f

/**
 * Dims everything drawn inside to [HDR_UI_BRIGHTNESS] when [hdr] is true: the content is drawn
 * into its own layer, then darkened where it is drawn (SrcAtop keeps its transparency, so the
 * film behind is not darkened). Does nothing in SDR, so no extra layer then.
 */
fun Modifier.hdrDim(hdr: Boolean): Modifier = if (!hdr) this else this
    .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        drawRect(Color.Black.copy(alpha = 1f - HDR_UI_BRIGHTNESS), blendMode = androidx.compose.ui.graphics.BlendMode.SrcAtop)
    }

/** Draws [content] at the screen's real density, undoing [UI_SCALE] (used for subtitle text). */
@Composable
fun UnscaledUi(content: @Composable () -> Unit) {
    val d = androidx.compose.ui.platform.LocalDensity.current
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density / UI_SCALE, d.fontScale),
        content = content,
    )
}

@Composable
fun CinemaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Palette.Accent,
            onPrimary = Palette.Background,
            background = Palette.Background,
            onBackground = Palette.Text,
            surface = Palette.Panel,
            onSurface = Palette.Text,
            error = Palette.Bad,
        ),
    ) {
        val screen = androidx.compose.ui.platform.LocalDensity.current
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.tv.material3.LocalTextStyle provides androidx.tv.material3.LocalTextStyle.current.copy(fontFamily = Poppins),
            androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(screen.density * UI_SCALE, screen.fontScale),
        ) {
            Box(Modifier.fillMaxSize().background(Palette.Background)) { content() }
        }
    }
}

/** Large control for the Fire TV remote: solid gold with dark text when focused. */
@Composable
fun FocusButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    subtitle: String? = null,
    minWidth: Dp = 0.dp,
    textColor: Color? = null,
) {
    val shape = RoundedCornerShape(8.dp)
    // The highlight follows the real focus state, not only Surface's focus interaction: that
    // interaction can be missed when focus is requested as the screen appears (seen on the track
    // screen after opening a film from the library), leaving a focused button drawn as unfocused.
    var focused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Surface(
        onClick = onClick,
        enabled = enabled,
        // Disabled controls are skipped by D-pad navigation instead of trapping focus.
        modifier = modifier
            .then(if (minWidth > 0.dp) Modifier.width(minWidth) else Modifier)
            .onFocusChanged { focused = it.hasFocus }
            .focusProperties { canFocus = enabled },
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = when {
                focused -> Palette.Accent
                selected -> Palette.Selected
                else -> Palette.Panel
            },
            contentColor = if (focused) Palette.Background else if (selected) Palette.Accent else Palette.Text,
            focusedContainerColor = Palette.Accent,
            focusedContentColor = Palette.Background,
            pressedContainerColor = Palette.Accent,
            pressedContentColor = Palette.Background,
            disabledContainerColor = Palette.Panel.copy(alpha = 0.4f),
            disabledContentColor = Palette.Muted.copy(alpha = 0.6f),
        ),
        border = ClickableSurfaceDefaults.border(
            border = if (selected && !focused) Border(BorderStroke(1.dp, Palette.Accent.copy(alpha = 0.6f)), shape = shape) else Border.None,
            focusedBorder = Border.None,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text(
                text, fontSize = 16.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                // A warning colour would be unreadable on gold: focused text is always dark.
                color = textColor?.takeUnless { focused } ?: androidx.compose.ui.graphics.Color.Unspecified,
            )
            if (subtitle != null) Text(subtitle, fontSize = 12.sp, color = if (focused) Palette.Background.copy(alpha = 0.72f) else Palette.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Header of the diagnostic and test screens (the home cinema screens have none). */
@Composable
fun AppHeader() {
    Column(Modifier.fillMaxWidth().padding(start = 48.dp, end = 48.dp, top = 24.dp)) {
        CinemaEngineLogo(
            CinemaEngineLogoVariant.Header,
            Modifier.width(220.dp).padding(bottom = 4.dp),
        )
        Text(
            "Diagnostics and test tools  ·  v${dev.cinemaengine.BuildConfig.VERSION_NAME}",
            fontSize = 13.sp, color = Palette.Muted,
        )
    }
}

@Composable
fun ScreenTitle(title: String, subtitle: String? = null) {
    Column(Modifier.padding(bottom = 12.dp)) {
        Text(title, fontSize = 26.sp, fontWeight = FontWeight.Light, color = Palette.Text)
        if (subtitle != null) Text(subtitle, fontSize = 13.sp, color = Palette.Muted)
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(), fontSize = 12.sp, letterSpacing = 1.5.sp, color = Palette.Accent, modifier = modifier.padding(top = 14.dp, bottom = 6.dp))
}

@Composable
fun KeyValue(label: String, value: String, valueColor: Color = Palette.Text, mono: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        Text(label, fontSize = 13.sp, color = Palette.Muted, modifier = Modifier.width(150.dp))
        Text(value, fontSize = 13.sp, color = valueColor, fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default)
    }
}

@Composable
fun Note(text: String, color: Color = Palette.Muted) {
    Text(text, fontSize = 12.sp, color = color, modifier = Modifier.padding(vertical = 2.dp))
}

/** Single-line text entry that shows a clear focus border; Fire OS shows its on-screen keyboard. */
@Composable
fun TvTextField(
    value: String,
    onValueChange: (String) -> Unit,
    focusRequester: androidx.compose.ui.focus.FocusRequester,
    keyboardType: androidx.compose.ui.text.input.KeyboardType,
    onSubmit: () -> Unit,
    placeholder: String = "",
    /** Where Down goes (the form's main button); by default the nearest control below. */
    down: androidx.compose.ui.focus.FocusRequester? = null,
) {
    var focused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    Box(
        Modifier
            .fillMaxWidth()
            // A single-line field keeps Up and Down for its cursor, which traps the remote in it:
            // send them on to the controls above and below instead.
            .onPreviewKeyEvent { ev ->
                if (ev.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    androidx.compose.ui.input.key.Key.DirectionDown ->
                        down?.let { runCatching { it.requestFocus() }.isSuccess } ?: focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
                    androidx.compose.ui.input.key.Key.DirectionUp -> focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Up)
                    else -> false
                }
            }
            .background(Palette.Panel, shape)
            .border(BorderStroke(if (focused) 3.dp else 1.dp, if (focused) Palette.Accent else Palette.Muted), shape)
            .padding(14.dp),
    ) {
        if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, fontSize = 18.sp, color = Palette.Muted)
        androidx.compose.foundation.text.BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(color = Palette.Text, fontSize = 18.sp),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(Palette.Accent),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = keyboardType, imeAction = androidx.compose.ui.text.input.ImeAction.Go,
            ),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onGo = { onSubmit() }),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .onFocusChanged { focused = it.isFocused },
        )
    }
}

/**
 * Gives [requester] focus once the screen is laid out. A plain requestFocus() in the first
 * composition can run before the target is attached, which leaves nothing focused and the
 * remote unable to move. Waits a frame and retries briefly.
 */
@Composable
fun InitialFocus(requester: androidx.compose.ui.focus.FocusRequester, vararg keys: Any?) {
    androidx.compose.runtime.LaunchedEffect(*keys) {
        repeat(10) {
            androidx.compose.runtime.withFrameNanos { }
            if (runCatching { requester.requestFocus() }.isSuccess) {
                // One more frame, then confirm by requesting again (cheap, idempotent).
                androidx.compose.runtime.withFrameNanos { }
                runCatching { requester.requestFocus() }
                return@LaunchedEffect
            }
            kotlinx.coroutines.delay(50)
        }
    }
}

/**
 * Three dots, a button's "working" sign, in [color]: the first lights and stays lit, then the
 * second and the third take turns beside it (1, 2, 3, 2, 3...). The step is read only when
 * drawing, so it doesn't recompose.
 */
@Composable
fun LoadingDots(color: Color, modifier: Modifier = Modifier) {
    val step = androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(DOT_STEP_MS)
            step.intValue++
        }
    }
    androidx.compose.foundation.Canvas(modifier.size(width = 52.dp, height = 12.dp)) {
        val lit = loadingDotsLit(step.intValue)
        val r = size.height / 2
        val gap = (size.width - 6 * r) / 2
        for (k in lit) drawCircle(color, r, androidx.compose.ui.geometry.Offset(r + k * (2 * r + gap), r))
    }
}

/**
 * Which of [LoadingDots]' dots (0, 1, 2) show at [step] (0, 1, 2…): the first alone, then the
 * first with the second, the first with the third, the first with the second…
 */
internal fun loadingDotsLit(step: Int): List<Int> = if (step <= 0) listOf(0) else if (step % 2 == 1) listOf(0, 1) else listOf(0, 2)

/** How long each step of [LoadingDots] shows. */
private const val DOT_STEP_MS = 400L

/**
 * The loading ring: a gold arc (the logo's "Engine" gold) turning round a faint track, no text.
 * Shown over the held frame while the player seeks or buffers (not while a film opens: that is plain black).
 */
@Composable
fun LoadingRing(modifier: Modifier = Modifier) {
    val turn by androidx.compose.animation.core.rememberInfiniteTransition(label = "loading").animateFloat(
        initialValue = 0f, targetValue = 360f, label = "turn",
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(1000, easing = androidx.compose.animation.core.LinearEasing),
        ),
    )
    androidx.compose.foundation.Canvas(modifier.size(56.dp)) {
        val stroke = 5.dp.toPx()
        val inset = stroke / 2
        val arc = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke)
        val topLeft = androidx.compose.ui.geometry.Offset(inset, inset)
        val track = androidx.compose.ui.graphics.drawscope.Stroke(stroke)
        drawArc(Palette.Accent.copy(alpha = 0.18f), 0f, 360f, useCenter = false, topLeft = topLeft, size = arc, style = track)
        drawArc(
            Palette.Accent, turn - 90f, 100f, useCenter = false, topLeft = topLeft, size = arc,
            style = androidx.compose.ui.graphics.drawscope.Stroke(stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round),
        )
    }
}
