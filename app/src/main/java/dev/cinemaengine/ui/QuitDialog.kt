package dev.cinemaengine.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.tv.material3.Text

/**
 * "Are you sure you want to quit?", shown when Back would leave the app. Drawn like the film page's
 * Audio and Subtitles panels: the screen dimmed from the left, choices in a panel on the right.
 * Yes has focus, so a second press of OK quits; No or Back stays. A dialog window of its own, so
 * the remote's focus can't wander to the screen behind it.
 */
@Composable
fun QuitDialog(onQuit: () -> Unit, onStay: () -> Unit) {
    // A dialog window measures with the screen's own density, so carry over the app's (with UI_SCALE).
    val density = LocalDensity.current
    Dialog(onDismissRequest = onStay, properties = DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false)) {
      CompositionLocalProvider(LocalDensity provides density) {
        // The panel draws its own dimming, so turn off the dialog window's grey one (once, not per frame).
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        LaunchedEffect(window) { window?.setDimAmount(0f) }
        val yes = remember { FocusRequester() }
        InitialFocus(yes, Unit)
        Box(
            Modifier.fillMaxSize().background(
                Brush.horizontalGradient(0f to Palette.Background.copy(alpha = 0.35f), 0.55f to Palette.Background.copy(alpha = 0.97f)),
            ),
        ) {
            Column(
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(420.dp)
                    .padding(start = 8.dp, end = 40.dp, top = 40.dp, bottom = 28.dp).focusGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Quit", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Palette.Muted, modifier = Modifier.padding(start = 4.dp, bottom = 2.dp))
                Text(
                    "Are you sure you want to quit?", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Palette.Text,
                    modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
                )
                OptionRow("Yes", onQuit, Modifier.focusRequester(yes), subtitle = "Close CinemaEngine")
                OptionRow("No", onStay, subtitle = "Stay in the app")
            }
        }
      }
    }
}
