package dev.cinemaengine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.cinemaengine.engine.diagnostics.Redact
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.Note
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.Screen
import dev.cinemaengine.ui.ScreenTitle
import dev.cinemaengine.ui.SectionTitle
import kotlinx.coroutines.delay

/** Ticks every 200 ms while [active], for elapsed-time displays. */
@Composable
fun rememberNow(active: Boolean): Long {
    val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(active) {
        while (active) {
            now.longValue = System.currentTimeMillis()
            delay(200)
        }
    }
    return now.longValue
}

@Composable
fun HomeScreen(vm: AppViewModel) {
    val servers by vm.servers.collectAsState()
    val disc by vm.discoveryState.collectAsState()
    val session by vm.session.collectAsState()
    val first = remember { FocusRequester() }
    // Re-focus when servers first appear, so the remote lands on the server rather than a moved button.
    InitialFocus(first, servers.isNotEmpty())
    val now = rememberNow(disc.running)

    Row(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp), horizontalArrangement = Arrangement.spacedBy(40.dp)) {
        Column(Modifier.width(380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ScreenTitle("CinemaEngine", "Phase 1: audio passthrough validation over the network")
            SectionTitle("Media servers (DLNA)")
            if (servers.isEmpty()) {
                FocusButton(
                    if (disc.running) "Searching…" else "Search again",
                    { vm.discoverServers() }, Modifier.fillMaxWidth().focusRequester(first), enabled = !disc.running,
                )
            } else {
                servers.forEachIndexed { i, d ->
                    FocusButton(
                        d.friendlyName, { vm.openServer(d) },
                        Modifier.fillMaxWidth().then(if (i == 0) Modifier.focusRequester(first) else Modifier),
                        subtitle = listOf(d.modelName, d.host).filter { it.isNotBlank() }.joinToString(" · "),
                    )
                }
                FocusButton(if (disc.running) "Searching…" else "Search again", { vm.discoverServers() }, Modifier.fillMaxWidth(), enabled = !disc.running)
            }
            FocusButton("Add server by address", { vm.navigate(Screen.AddServer) }, Modifier.fillMaxWidth())
            if (session != null) {
                FocusButton("Back to open film", { vm.navigate(Screen.Tracks) }, Modifier.fillMaxWidth(), subtitle = vm.sourceName)
            }
            Spacer(Modifier.height(6.dp))
            SectionTitle("Diagnostics")
            FocusButton("Direct URL (bypasses DLNA)", { vm.navigate(Screen.UrlEntry) }, Modifier.fillMaxWidth())
            FocusButton("Audio capabilities", { vm.navigate(Screen.Capabilities) }, Modifier.fillMaxWidth())
            FocusButton("Validation results", { vm.navigate(Screen.Results) }, Modifier.fillMaxWidth())
            FocusButton("Diagnostic log", { vm.navigate(Screen.Log) }, Modifier.fillMaxWidth())
            FocusButton("Export diagnostics", { vm.exportDiagnostics() }, Modifier.fillMaxWidth())
        }

        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            SectionTitle("Server discovery")
            val r = disc.result
            when {
                disc.running -> Text(
                    "Searching the local network (SSDP)… %.1f s of %.0f s".format((now - disc.startedMs) / 1000.0, disc.windowMs / 1000.0),
                    fontSize = 15.sp, color = Palette.Text,
                )
                r != null -> Text(
                    "Found ${r.devices.size} media server(s) from ${r.ssdpResponses} SSDP answer(s) in %.1f s over ${r.network}.".format(r.durationMs / 1000.0),
                    fontSize = 15.sp, color = if (r.devices.isEmpty()) Palette.Warn else Palette.Text,
                )
            }
            r?.problems?.forEach { Note(it, Palette.Warn) }
            if (!disc.running && r != null && r.devices.isEmpty()) {
                Note("Nothing found. Check: Plex Settings > DLNA > Enable the DLNA server; the Fire TV and server on the same network/VLAN; " +
                    "router not blocking multicast (IGMP snooping). Or add the server by address (Plex uses port 32469).")
            }
            OpenStatusPanel(vm)
            MessagePanel(vm)

            val recents = vm.recentSources.urls()
            if (recents.isNotEmpty()) {
                SectionTitle("Recent direct URLs")
                recents.forEach { url ->
                    FocusButton(Redact.url(url), { vm.openUrl(url) }, Modifier.fillMaxWidth().padding(vertical = 3.dp))
                }
            }

            SectionTitle("Before testing")
            Note("1. Fire TV Settings > Display & Sounds > Audio > Surround Sound: Best Available.")
            Note("2. Plex Media Server: Settings > DLNA > Enable the DLNA server.")
            Note("3. Pick the server, browse to a film, choose an audio track and an output method, press Start.")
            Note("4. Read the Denon's input signal info and record it. Only that confirms passthrough.")
            SectionTitle("Engine")
            Note(vm.ffmpegInfo.take(300))
        }
    }
}

/** Opening progress and open failures; shown wherever a stream can be opened from. */
@Composable
fun OpenStatusPanel(vm: AppViewModel) {
    val opening by vm.opening.collectAsState()
    val failure by vm.openFailure.collectAsState()
    opening?.let { o ->
        val now = rememberNow(true)
        SectionTitle("Opening")
        Text(o.sourceName, fontSize = 18.sp, color = Palette.Text)
        Text(
            "Connecting to the server, reading container headers and decoding the first audio packets to identify Atmos / DTS:X. " +
                "%.1f s elapsed; gives up after %d s.".format((now - o.startedMs) / 1000.0, o.timeoutMs / 1000),
            fontSize = 14.sp, color = Palette.Muted,
        )
    }
    failure?.let { f ->
        SectionTitle("Could not open")
        Text(f.category.label, color = Palette.Bad, fontSize = 18.sp)
        Text(f.message, color = Palette.Text, fontSize = 14.sp)
    }
}

@Composable
fun MessagePanel(vm: AppViewModel) {
    val msg by vm.message.collectAsState()
    msg?.let {
        SectionTitle("Notice")
        Text(it, fontSize = 14.sp, color = Palette.Warn)
        FocusButton("Dismiss", { vm.clearMessage() }, Modifier.padding(top = 6.dp))
    }
}
