@file:OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)

package dev.cinemaengine.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text

/** One entry of the navigation rail. [id] identifies the destination ("home", "lib:3", …). */
data class RailItem(val id: String, val label: String, val icon: ImageVector, val onClick: () -> Unit)

object Rail {
    val CollapsedWidth = 88.dp
    val ExpandedWidth = 280.dp
}

/**
 * The slim left rail of the top-level screens. Collapsed it shows icons only; when it takes focus
 * (Left from the content) it widens over the content with labels. Entering it always lands on the
 * current destination, so Left then Right returns to where you were.
 */
@Composable
fun NavRail(items: List<RailItem>, bottom: List<RailItem>, selectedId: String, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    val width by animateDpAsState(if (expanded) Rail.ExpandedWidth else Rail.CollapsedWidth, label = "rail")
    val requesters = remember(items.map { it.id } + bottom.map { it.id }) { (items + bottom).associate { it.id to FocusRequester() } }
    val selected = requesters[selectedId] ?: requesters.values.firstOrNull()
    Box(
        modifier
            .fillMaxHeight()
            .width(width)
            .background(
                if (expanded) Brush.horizontalGradient(0f to Palette.Background, 0.75f to Palette.Background.copy(alpha = 0.96f), 1f to Palette.Background.copy(alpha = 0f))
                else Brush.horizontalGradient(listOf(Palette.Background.copy(alpha = 0.85f), Palette.Background.copy(alpha = 0f))),
            )
            .onFocusChanged { expanded = it.hasFocus }
            .focusProperties { if (selected != null) enter = { selected } }
            .focusGroup(),
    ) {
        Column(Modifier.fillMaxHeight().padding(start = 16.dp, end = 12.dp, top = 28.dp, bottom = 28.dp)) {
            Box(Modifier.height(56.dp).padding(start = 8.dp), contentAlignment = Alignment.CenterStart) {
                if (expanded) Image(painterResource(dev.cinemaengine.R.drawable.logo), "CinemaEngine", Modifier.width(180.dp))
            }
            Spacer(Modifier.height(24.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items.forEach { RailEntry(it, it.id == selectedId, expanded, requesters.getValue(it.id)) }
            }
            Spacer(Modifier.weight(1f))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                bottom.forEach { RailEntry(it, it.id == selectedId, expanded, requesters.getValue(it.id)) }
            }
        }
    }
}

@Composable
private fun RailEntry(item: RailItem, selected: Boolean, expanded: Boolean, requester: FocusRequester) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(28.dp)
    Surface(
        onClick = item.onClick,
        modifier = Modifier.fillMaxWidth().height(56.dp).focusRequester(requester).onFocusChanged { focused = it.hasFocus },
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
            contentColor = if (selected) Palette.Accent else Palette.Muted,
            focusedContainerColor = Palette.Accent,
            focusedContentColor = Palette.Background,
            pressedContainerColor = Palette.Accent,
            pressedContentColor = Palette.Background,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) {
        Row(Modifier.fillMaxHeight().padding(start = 16.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(item.icon, contentDescription = item.label, modifier = Modifier.size(26.dp))
            if (expanded) {
                Text(
                    item.label, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 18.dp),
                )
            }
        }
        // The current destination keeps a small accent mark while the rail is collapsed.
        if (selected && !focused && !expanded) {
            Box(
                Modifier.align(Alignment.CenterStart).padding(start = 2.dp).width(3.dp).height(20.dp)
                    .background(Palette.Accent, RoundedCornerShape(2.dp)),
            )
        }
    }
}
