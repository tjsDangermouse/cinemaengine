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
import dev.cinemaengine.ui.SettingAction
import dev.cinemaengine.ui.SettingStepper
import dev.cinemaengine.ui.SettingToggle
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

private enum class SettingsGroup { PLAYBACK, DISPLAY, PLEX, DLNA, DIAGNOSTICS, ABOUT }

/** The playback settings, for the explanation shown beside the list. */
private enum class PlaybackSetting { FRAME_RATE, RESOLUTION, AUDIO_DELAY, CLOSE_APPS, RENDERER, FREEZE_TEST }

/**
 * Settings: playback options (on/off and values), Plex account and servers, DLNA servers, and
 * every diagnostic and test tool. The list on the left; the right-hand pane explains the playback
 * option with focus, or shows the status of the group that has focus.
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
    val matchRate by vm.matchFrameRate.collectAsState()
    val matchRes by vm.matchResolution.collectAsState()
    val delayMs by vm.audioDelayMs.collectAsState()
    val closeApps by vm.closeOtherApps.collectAsState()
    val renderer by vm.videoRenderer.collectAsState()
    val clock24h by vm.clock24h.collectAsState()
    val freezeTest by vm.repeatKeepScreenOn.collectAsState()
    val first = remember { FocusRequester() }
    InitialFocus(first, Unit)
    var group by remember { mutableStateOf(SettingsGroup.PLAYBACK) }
    var playback by remember { mutableStateOf(PlaybackSetting.FRAME_RATE) }
    fun Modifier.group(g: SettingsGroup) = onFocusChanged { if (it.hasFocus) group = g }
    fun Modifier.explains(s: PlaybackSetting) = onFocusChanged { if (it.hasFocus) playback = s }
    val row = Modifier.fillMaxWidth()

    Column(Modifier.fillMaxSize()) {
    TopNav(vm, NavTab.SETTINGS)
    Row(Modifier.fillMaxSize().padding(start = ContentStart, end = 56.dp, top = 18.dp), horizontalArrangement = Arrangement.spacedBy(56.dp)) {
        Column(
            Modifier.width(520.dp).verticalScroll(rememberScrollState()).padding(bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Settings", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Palette.Text, modifier = Modifier.padding(bottom = 4.dp))

            SettingsHeading("Playback")
            Column(Modifier.group(SettingsGroup.PLAYBACK), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingToggle(
                    "Match frame rate", "Switch the TV to the film's frame rate (e.g. 23.976 Hz)",
                    matchRate, vm::setMatchFrameRate, row.focusRequester(first).explains(PlaybackSetting.FRAME_RATE),
                )
                SettingToggle(
                    "Match resolution", "Send a 1080p film as 1080p, so the TV upscales it",
                    matchRes, vm::setMatchResolution, row.explains(PlaybackSetting.RESOLUTION),
                )
                SettingStepper(
                    "Audio delay", if (delayMs == 0) "Left / Right to change" else "Left / Right to change, OK to reset",
                    "${if (delayMs > 0) "+" else ""}$delayMs ms",
                    onStep = { vm.adjustAudioDelay(it * AUDIO_DELAY_STEP_MS) }, onOk = { vm.adjustAudioDelay(-delayMs) },
                    modifier = row.explains(PlaybackSetting.AUDIO_DELAY),
                )
                SettingToggle(
                    "Close other apps when a film starts", "Frees the memory apps in the background hold",
                    closeApps, vm::setCloseOtherApps, row.explains(PlaybackSetting.CLOSE_APPS),
                )
                SettingAction(
                    "Video renderer", "OK to switch; applies from the next film",
                    {
                        vm.setVideoRenderer(
                            if (renderer == AppViewModel.VideoRenderer.EXOPLAYER) AppViewModel.VideoRenderer.CINEMAENGINE
                            else AppViewModel.VideoRenderer.EXOPLAYER,
                        )
                    },
                    row.explains(PlaybackSetting.RENDERER), value = renderer.label,
                )
                SettingToggle(
                    "Freeze test", "Puts the 23 Dec freeze fault back until the app restarts",
                    freezeTest, vm::setRepeatKeepScreenOn, row.explains(PlaybackSetting.FREEZE_TEST),
                )
            }

            SettingsHeading("Display")
            Column(Modifier.group(SettingsGroup.DISPLAY), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingToggle(
                    "24-hour clock", if (clock24h) "The clock shows 14:35" else "The clock shows 2:35 PM",
                    clock24h, vm::setClock24h, row,
                )
            }

            SettingsHeading("Plex")
            Column(Modifier.group(SettingsGroup.PLEX), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                plexServers.forEach { r ->
                    val isCurrent = current?.machineId == r.machineId
                    SettingAction(
                        if (connect?.running == true && connect?.serverName == r.name) "Connecting to ${r.name}…" else r.name,
                        plexServerSubtitle(r), { vm.plex.openServer(r) }, row,
                        value = if (isCurrent) "Connected" else null, selected = isCurrent,
                    )
                }
                if (!account.signedIn) {
                    SettingAction("Sign in to Plex", "Enter a code at ${PlexTv.LINK_URL} on your phone or computer", { vm.plex.startSignIn() }, row)
                }
                SettingAction(
                    if (plexDisc.running) "Looking for Plex servers…" else "Look for Plex servers again", null,
                    { vm.plex.refreshServers() }, row, enabled = !plexDisc.running,
                )
                SettingAction("Add Plex server by address", null, { vm.navigate(Screen.PlexAddServer) }, row)
                if (account.signedIn) {
                    SettingAction("Sign out of Plex", "Signed in as ${account.user}", { vm.plex.signOut() }, row)
                }
            }

            SettingsHeading("DLNA media servers")
            Column(Modifier.group(SettingsGroup.DLNA), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                servers.forEach { d ->
                    SettingAction(
                        d.friendlyName, listOf(d.modelName, d.host).filter { it.isNotBlank() }.joinToString(" · "),
                        { vm.openServer(d) }, row,
                    )
                }
                SettingAction(
                    if (disc.running) "Searching for DLNA servers…" else "Search for DLNA servers again", null,
                    { vm.discoverServers() }, row, enabled = !disc.running,
                )
                SettingAction("Add DLNA server by address", null, { vm.navigate(Screen.AddServer) }, row)
            }

            SettingsHeading("Diagnostics")
            Column(Modifier.group(SettingsGroup.DIAGNOSTICS), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (session != null) {
                    SettingAction("Back to open film (test bench)", vm.sourceName, { vm.navigate(Screen.Tracks) }, row)
                }
                SettingAction("Direct URL", "Stream one HTTP address, bypassing Plex and DLNA", { vm.navigate(Screen.UrlEntry) }, row)
                SettingAction("Audio capabilities", null, { vm.navigate(Screen.Capabilities) }, row)
                SettingAction("Validation results", "What the Denon showed for each codec and mode", { vm.navigate(Screen.Results) }, row)
                SettingAction("Diagnostic log", null, { vm.navigate(Screen.Log) }, row)
                SettingAction("Export diagnostics", "To /sdcard/Download/CinemaEngine/", { vm.exportDiagnostics() }, row)
            }

            SettingsHeading("About")
            SettingAction("CinemaEngine", null, { group = SettingsGroup.ABOUT }, row.group(SettingsGroup.ABOUT), value = BuildConfig.VERSION_NAME)
        }

        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 52.dp, bottom = 40.dp)) {
            MessagePanel(vm)
            OpenStatusPanel(vm)
            when (group) {
                SettingsGroup.PLAYBACK -> PlaybackHelp(playback)
                SettingsGroup.DISPLAY -> {
                    SectionTitle("24-hour clock")
                    Note("On: the clock at the top of the screen shows the time as 14:35. Off: as 2:35 PM.", Palette.Text)
                    Note("Kept between runs of the app.")
                }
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

/** As the Player's Audio panel. */
private const val AUDIO_DELAY_STEP_MS = 10

/** What the playback setting with focus does. */
@Composable
private fun PlaybackHelp(s: PlaybackSetting) {
    when (s) {
        PlaybackSetting.FRAME_RATE -> {
            SectionTitle("Match frame rate")
            Note("Before a film starts, the TV is switched to the film's frame rate (most films: 23.976 Hz), so motion is smooth with no judder.", Palette.Text)
            Note("The switch takes a second or two, and the TV and receiver re-sync their HDMI connection. The film starts once sound is accepted again.")
            Note("Off: the TV stays at the Fire TV's own rate (usually 59.94 Hz).")
        }
        PlaybackSetting.RESOLUTION -> {
            SectionTitle("Match resolution")
            Note("A 1080p film is sent to the TV as 1080p, so the TV does the upscaling to 4K, not the Fire TV. Never a smaller size than the film.", Palette.Text)
            Note("Off: the output stays at its current size (usually 4K) and the Fire TV upscales.")
            Note("Works with frame-rate matching: when both are on, both change in one switch.")
        }
        PlaybackSetting.AUDIO_DELAY -> {
            SectionTitle("Audio delay")
            Note("Lip-sync adjustment, in steps of $AUDIO_DELAY_STEP_MS ms, up to ±1000 ms. Positive: the sound plays later than the picture.", Palette.Text)
            Note("Kept between films. Also in the Player's Audio panel, to adjust while watching.")
        }
        PlaybackSetting.CLOSE_APPS -> {
            SectionTitle("Close other apps when a film starts")
            Note("Asks Android to close the background processes of every app on the home screen (Plex, Netflix, Prime Video…) as a film starts. The Fire TV has little memory to spare, and apps left open hold a lot of it.", Palette.Text)
            Note("Apps in use (music playing) and Fire TV's own services are not closed. A closed app opens from the start next time; watch progress kept by its service is not affected.")
            Note("The diagnostic log records how much memory it freed.")
        }
        PlaybackSetting.RENDERER -> {
            SectionTitle("Video renderer")
            Note("ExoPlayer (default): the picture is decoded and timed by ExoPlayer's video renderer, as in Plex and most Android TV apps. Sound, Dolby Vision handling and subtitles stay CinemaEngine's.", Palette.Text)
            Note("CinemaEngine: the app's own video renderer, kept for comparison while ExoPlayer is being proven. It needs an invisible redraw to avoid a freeze on this Fire TV.")
            Note("Applies from the next film.")
        }
        PlaybackSetting.FREEZE_TEST -> {
            SectionTitle("Freeze test")
            Note("A test, not a setting. On: the app sets keep-screen-on again with every status update (about 4 times a second), as it did before the fix of 23 Dec. That was found to freeze the picture when the controls next appear after 15-20 minutes untouched.", Palette.Text)
            Note("Use it to compare two runs on the same boot of the Fire TV: one with it off, one with it on, each 25 minutes untouched, then Up.")
            Note("It turns itself off when the app restarts. The log records it and the Fire TV's uptime with each film start.")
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
