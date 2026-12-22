package dev.cinemaengine.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text

/**
 * "Are you sure you want to quit?", shown when Back would leave the app. Yes has focus, so a
 * second press of OK quits; No or Back stays. A dialog window of its own, so the remote's focus
 * can't wander to the screen behind it.
 */
@Composable
fun QuitDialog(onQuit: () -> Unit, onStay: () -> Unit) {
    Dialog(onDismissRequest = onStay, properties = DialogProperties(dismissOnClickOutside = false)) {
        val yes = remember { FocusRequester() }
        InitialFocus(yes, Unit)
        Column(
            Modifier.width(420.dp).clip(RoundedCornerShape(14.dp)).background(Palette.Panel).padding(horizontal = 32.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Are you sure you want to quit?", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Palette.Text)
            Row(Modifier.padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                PillButton("Yes", onQuit, Modifier.focusRequester(yes), primary = true)
                PillButton("No", onStay, primary = true)
            }
        }
    }
}
