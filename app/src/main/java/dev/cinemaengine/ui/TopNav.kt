@file:OptIn(ExperimentalTvMaterial3Api::class, ExperimentalComposeUiApi::class)

package dev.cinemaengine.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.delay

/** The top-level destinations, as tabs across the top of the screen. */
enum class NavTab(val label: String) { HOME("Home"), LIBRARY("Library"), COLLECTIONS("Collections"), SETTINGS("Settings") }

/**
 * The margin round the top bar: the logo's left and top edges and the clock's right edge are all
 * this far from the screen's edges, so the bar sits evenly in the corner (24 Dec: it was 32 at the
 * sides and about 18 at the top). The content of the top-level screens starts at the same left edge.
 */
val ScreenStart = 48.dp

/** The top bar's height (room for the focused tab's pill) and the logo's, which is centred in it. */
private val TopNavHeight = 40.dp
private val LogoHeight = 33.dp // logo_header is 220 x 33 with no empty border

/**
 * Logo, tabs and clock across the top of the top-level screens. The current tab is a filled
 * accent pill; the focused tab has an accent outline. Up from the content lands on the current tab.
 * Library and Collections need a connected server and are left out without one.
 * [selectedFocus], if given, is attached to the current tab so a screen can start with the focus there.
 */
@Composable
fun TopNav(vm: AppViewModel, selected: NavTab?, modifier: Modifier = Modifier, showTabs: Boolean = true, selectedFocus: FocusRequester? = null) {
    val server by vm.plex.server.collectAsState()
    val home by vm.plex.home.collectAsState()
    val tabs = if (server != null && home.sections.any { it.supported }) NavTab.entries else listOf(NavTab.HOME, NavTab.SETTINGS)
    val requesters = remember(tabs, selected, selectedFocus) { tabs.associateWith { if (it == selected && selectedFocus != null) selectedFocus else FocusRequester() } }
    val current = requesters[selected]
    Row(
        modifier.fillMaxWidth().padding(start = ScreenStart, end = ScreenStart, top = ScreenStart - (TopNavHeight - LogoHeight) / 2).height(TopNavHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CinemaEngineLogo(CinemaEngineLogoVariant.Header, Modifier.width(220.dp).height(LogoHeight))
        Spacer(Modifier.width(44.dp))
        // Pages below the tabs (a film's page) show the logo and clock only.
        if (showTabs) Row(
            Modifier.focusProperties { if (current != null) enter = { current } }.focusGroup(),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { tab ->
                NavTabButton(tab.label, tab == selected, Modifier.focusRequester(requesters.getValue(tab))) { vm.openTab(tab) }
            }
        }
        Spacer(Modifier.weight(1f))
        if (dev.cinemaengine.BuildConfig.DEBUG) DebugBadge()
        val clock24h by vm.clock24h.collectAsState()
        Clock(clock24h)
    }
}

@Composable
private fun NavTabButton(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(20.dp)
    val focusBorder = Border(BorderStroke(2.dp, if (selected) Palette.Text else Palette.Accent), shape = shape)
    Surface(
        onClick = onClick,
        modifier = modifier.height(36.dp).onFocusChanged { focused = it.hasFocus },
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) Palette.Accent else androidx.compose.ui.graphics.Color.Transparent,
            contentColor = if (selected) Palette.Background else Palette.Text,
            focusedContainerColor = if (selected) Palette.Accent else Palette.Text.copy(alpha = 0.08f),
            focusedContentColor = if (selected) Palette.Background else Palette.Accent,
            pressedContainerColor = Palette.Accent,
            pressedContentColor = Palette.Background,
        ),
        border = ClickableSurfaceDefaults.border(border = if (focused) focusBorder else Border.None, focusedBorder = focusBorder),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f),
    ) {
        Text(
            label, fontSize = 15.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 16.dp),
        )
    }
}

/** Marks the debug build (dev.cinemaengine.debug), so it isn't mistaken for the release app on the Fire TV. */
@Composable
private fun DebugBadge() {
    Text(
        "DEBUG", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Palette.Text,
        modifier = Modifier.padding(end = 16.dp)
            .background(Palette.Bad, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

/** The time, 24-hour ("14:35") or 12-hour ("2:35 PM") as chosen in Settings > Display, updated every few seconds. */
@Composable
private fun Clock(use24h: Boolean) {
    var text by remember { mutableStateOf("") }
    LaunchedEffect(use24h) {
        val format = java.text.SimpleDateFormat(if (use24h) "HH:mm" else "h:mm a", java.util.Locale.US)
        while (true) {
            text = format.format(java.util.Date())
            delay(5_000)
        }
    }
    Text(text, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Palette.Text.copy(alpha = 0.9f))
}
