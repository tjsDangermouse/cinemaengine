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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.cinemaengine.BuildConfig
import dev.cinemaengine.engine.diagnostics.Redact
import dev.cinemaengine.provider.plex.PlexTv
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.NavTab
import dev.cinemaengine.ui.TopNav
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.Note
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.Screen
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

private enum class SettingsGroup { PLEX, DLNA, DIAGNOSTICS, ABOUT }

/**
 * Settings: Plex account and servers, DLNA servers, and every diagnostic and test tool. Actions on
 * the left; the right-hand pane shows the status of the group that has focus.
 */
@Composable
fun SettingsScreen(vm: AppViewModel) {
    val servers by vm.servers.collectAsState()
    val disc by vm.discoveryState.collectAsState()
    val session by vm.session.collectAsState()
    val account by vm.plex.accountState.collectAsState()
    val plexServers by vm.plex.servers.collectAsState()
    val plexDisc by vm.plex.discovery.collectAsState()
    val connect by vm.plex.connect.collectAsState()
    val current by vm.plex.server.collectAsState()
    val first = remember { FocusRequester() }
    InitialFocus(first, Unit)
    var group by remember { mutableStateOf(SettingsGroup.PLEX) }
    fun Modifier.group(g: SettingsGroup) = onFocusChanged { if (it.hasFocus) group = g }

    Column(Modifier.fillMaxSize()) {
    TopNav(vm, NavTab.SETTINGS)
    Row(Modifier.fillMaxSize().padding(start = ContentStart, end = 56.dp, top = 18.dp), horizontalArrangement = Arrangement.spacedBy(56.dp)) {
        Column(
            Modifier.width(460.dp).verticalScroll(rememberScrollState()).padding(bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Settings", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Palette.Text, modifier = Modifier.padding(bottom = 4.dp))

            SettingsHeading("Plex")
            Column(Modifier.group(SettingsGroup.PLEX), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                var focusTaken = false
                fun firstMod(): Modifier = if (!focusTaken) { focusTaken = true; Modifier.focusRequester(first) } else Modifier
                plexServers.forEach { r ->
                    val isCurrent = current?.machineId == r.machineId
                    FocusButton(
                        if (connect?.running == true && connect?.serverName == r.name) "Connecting to ${r.name}…" else r.name,
                        { vm.plex.openServer(r) }, Modifier.fillMaxWidth().then(firstMod()),
                        selected = isCurrent,
                        subtitle = (if (isCurrent) "Connected  ·  " else "") + plexServerSubtitle(r),
                    )
                }
                if (!account.signedIn) {
                    FocusButton("Sign in to Plex", { vm.plex.startSignIn() }, Modifier.fillMaxWidth().then(firstMod()), subtitle = "Enter a code at ${PlexTv.LINK_URL} on your phone or computer")
                }
                FocusButton(
                    if (plexDisc.running) "Looking for Plex servers…" else "Look for Plex servers again",
                    { vm.plex.refreshServers() }, Modifier.fillMaxWidth().then(firstMod()), enabled = !plexDisc.running,
                )
                FocusButton("Add Plex server by address", { vm.navigate(Screen.PlexAddServer) }, Modifier.fillMaxWidth())
                if (account.signedIn) {
                    FocusButton("Sign out of Plex", { vm.plex.signOut() }, Modifier.fillMaxWidth(), subtitle = "Signed in as ${account.user}")
                }
            }

            SettingsHeading("DLNA media servers")
            Column(Modifier.group(SettingsGroup.DLNA), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                servers.forEach { d ->
                    FocusButton(
                        d.friendlyName, { vm.openServer(d) }, Modifier.fillMaxWidth(),
                        subtitle = listOf(d.modelName, d.host).filter { it.isNotBlank() }.joinToString(" · "),
                    )
                }
                FocusButton(if (disc.running) "Searching for DLNA servers…" else "Search for DLNA servers again", { vm.discoverServers() }, Modifier.fillMaxWidth(), enabled = !disc.running)
                FocusButton("Add DLNA server by address", { vm.navigate(Screen.AddServer) }, Modifier.fillMaxWidth())
            }

            SettingsHeading("Diagnostics")
            Column(Modifier.group(SettingsGroup.DIAGNOSTICS), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (session != null) {
                    FocusButton("Back to open film (test bench)", { vm.navigate(Screen.Tracks) }, Modifier.fillMaxWidth(), subtitle = vm.sourceName)
                }
                FocusButton("Direct URL", { vm.navigate(Screen.UrlEntry) }, Modifier.fillMaxWidth(), subtitle = "Stream one HTTP address, bypassing Plex and DLNA")
                FocusButton("Audio capabilities", { vm.navigate(Screen.Capabilities) }, Modifier.fillMaxWidth())
                FocusButton("Validation results", { vm.navigate(Screen.Results) }, Modifier.fillMaxWidth(), subtitle = "What the Denon showed for each codec and mode")
                FocusButton("Diagnostic log", { vm.navigate(Screen.Log) }, Modifier.fillMaxWidth())
                FocusButton("Export diagnostics", { vm.exportDiagnostics() }, Modifier.fillMaxWidth(), subtitle = "To /sdcard/Download/CinemaEngine/")
            }

            SettingsHeading("About")
            FocusButton("CinemaEngine ${BuildConfig.VERSION_NAME}", { group = SettingsGroup.ABOUT }, Modifier.fillMaxWidth().group(SettingsGroup.ABOUT))
        }

        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 52.dp, bottom = 40.dp)) {
            MessagePanel(vm)
            OpenStatusPanel(vm)
            when (group) {
                SettingsGroup.PLEX -> PlexStatusPanel(vm)
                SettingsGroup.DLNA -> DlnaStatusPanel(vm)
                SettingsGroup.DIAGNOSTICS -> {
                    SectionTitle("Before testing")
                    Note("1. Fire TV Settings > Display & Sounds > Audio > Surround Sound: Best Available.")
                    Note("2. Films play in Mode D: IEC 61937 bitstream for Dolby and DTS, PCM for AAC and LPCM. Only the Denon's display confirms what arrives.")
                    Note("3. For audio tests, open a film's More menu > Analyse streams, choose a track and an output method, then read the Denon's input signal info and record it.")
                    Note("4. Export diagnostics writes the log, the validation results and the capability report for comparison across files.")
                    val recents = vm.recentSources.urls()
                    if (recents.isNotEmpty()) {
                        SectionTitle("Recent direct URLs")
                        recents.forEach { url ->
                            FocusButton(Redact.url(url), { vm.openUrl(url) }, Modifier.fillMaxWidth().padding(vertical = 3.dp))
                        }
                    }
                }
                SettingsGroup.ABOUT -> {
                    SectionTitle("CinemaEngine")
                    Note("Version ${BuildConfig.VERSION_NAME}. Direct Play only: original files, no transcoding, no re-encoding.")
                    SectionTitle("Engine")
                    Note(vm.ffmpegInfo.take(600))
                }
            }
        }
    }
    }
}

@Composable
private fun SettingsHeading(text: String) {
    Text(text, fontSize = 15.sp, color = Palette.Muted, modifier = Modifier.padding(top = 20.dp, bottom = 2.dp, start = 4.dp))
}

@Composable
private fun DlnaStatusPanel(vm: AppViewModel) {
    val disc by vm.discoveryState.collectAsState()
    val now = rememberNow(disc.running)
    SectionTitle("DLNA discovery")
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
    Spacer(Modifier.height(6.dp))
    Note("DLNA is a fallback for servers without the Plex API. Plex servers are better used through Plex above.")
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
