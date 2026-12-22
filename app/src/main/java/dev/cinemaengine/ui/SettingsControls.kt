@file:OptIn(ExperimentalTvMaterial3Api::class)

package dev.cinemaengine.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Surface
import androidx.tv.material3.Text

/*
 * The rows of the Settings page: an on/off setting, a value changed with Left/Right, and an action
 * (opens a screen or runs something). Same look as FocusButton: dark panel, solid gold when focused.
 */

/** An on/off setting: OK switches it. */
@Composable
fun SettingToggle(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    SettingRow(title, subtitle, { onChange(!checked) }, modifier) { focused ->
        Text(if (checked) "On" else "Off", fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(end = 10.dp))
        Switch(checked, focused)
    }
}

/** A value changed with Left and Right ([onStep] -1 or +1); OK runs [onOk] (e.g. reset). */
@Composable
fun SettingStepper(title: String, subtitle: String?, value: String, onStep: (Int) -> Unit, onOk: () -> Unit, modifier: Modifier = Modifier) {
    SettingRow(
        title, subtitle, onOk,
        modifier.onPreviewKeyEvent { ev ->
            val step = when (ev.key) {
                Key.DirectionLeft -> -1
                Key.DirectionRight -> 1
                else -> return@onPreviewKeyEvent false
            }
            if (ev.type == KeyEventType.KeyDown) onStep(step)
            true  // Left/Right never move focus away from this row
        },
    ) { focused ->
        val arrow = if (focused) Palette.Background.copy(alpha = 0.6f) else Palette.Muted
        Text("‹", fontSize = 20.sp, color = arrow)
        Text(value, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.width(96.dp).padding(horizontal = 8.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Text("›", fontSize = 20.sp, color = arrow)
    }
}

/** An action: opens a screen or runs something. [value] is shown on the right (e.g. "Connected"). */
@Composable
fun SettingAction(
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    value: String? = null,
    enabled: Boolean = true,
    selected: Boolean = false,
) {
    SettingRow(title, subtitle, onClick, modifier, enabled = enabled, selected = selected) { focused ->
        if (value != null) Text(value, fontSize = 13.sp, color = if (focused) Palette.Background.copy(alpha = 0.72f) else Palette.Accent, modifier = Modifier.padding(end = 10.dp))
        Text("›", fontSize = 22.sp, color = if (focused) Palette.Background.copy(alpha = 0.6f) else Palette.Muted)
    }
}

@Composable
private fun SettingRow(
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    trailing: @Composable (focused: Boolean) -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    // Drawn from the real focus state (see FocusButton).
    var focused by remember { mutableStateOf(false) }
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.onFocusChanged { focused = it.hasFocus }.focusProperties { canFocus = enabled },
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = when {
                focused -> Palette.Accent
                selected -> Palette.Selected
                else -> Palette.Panel
            },
            contentColor = if (focused) Palette.Background else Palette.Text,
            focusedContainerColor = Palette.Accent,
            focusedContentColor = Palette.Background,
            pressedContainerColor = Palette.Accent,
            pressedContentColor = Palette.Background,
            disabledContainerColor = Palette.Panel.copy(alpha = 0.4f),
            disabledContentColor = Palette.Muted.copy(alpha = 0.6f),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(title, fontSize = 16.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) {
                    Text(subtitle, fontSize = 12.sp, color = if (focused) Palette.Background.copy(alpha = 0.72f) else Palette.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) { trailing(focused) }
        }
    }
}

/** On: knob right, filled track; off: knob left, faint track. Dark on a focused (gold) row. */
@Composable
private fun Switch(checked: Boolean, focused: Boolean) {
    val track: Color = when {
        focused && checked -> Palette.Background
        focused -> Palette.Background.copy(alpha = 0.25f)
        checked -> Palette.Accent
        else -> Palette.Muted.copy(alpha = 0.35f)
    }
    val knob: Color = when {
        focused && checked -> Palette.Accent
        focused -> Palette.Background
        checked -> Palette.Background
        else -> Palette.Text
    }
    Box(
        Modifier.width(46.dp).height(26.dp).background(track, RoundedCornerShape(50)).padding(3.dp),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(Modifier.size(20.dp).background(knob, CircleShape))
    }
}
