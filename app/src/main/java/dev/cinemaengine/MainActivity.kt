package dev.cinemaengine

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.engine.audio.OutputMode
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.ui.AppHeader
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.CinemaIcons
import dev.cinemaengine.ui.CinemaTheme
import dev.cinemaengine.ui.NavRail
import dev.cinemaengine.ui.RailItem
import dev.cinemaengine.ui.Screen
import dev.cinemaengine.ui.screens.AddServerScreen
import dev.cinemaengine.ui.screens.CapabilitiesScreen
import dev.cinemaengine.ui.screens.DashboardScreen
import dev.cinemaengine.ui.screens.PlayerScreen
import dev.cinemaengine.ui.screens.HomeScreen
import dev.cinemaengine.ui.screens.LibraryScreen
import dev.cinemaengine.ui.screens.LogScreen
import dev.cinemaengine.ui.screens.ResultsScreen
import dev.cinemaengine.ui.screens.TracksScreen
import dev.cinemaengine.ui.screens.UrlScreen
import dev.cinemaengine.ui.screens.PlexAddServerScreen
import dev.cinemaengine.ui.screens.PlexBrowseScreen
import dev.cinemaengine.ui.screens.PlexDetailScreen
import dev.cinemaengine.ui.screens.SettingsScreen
import dev.cinemaengine.ui.screens.PlexSearchScreen
import dev.cinemaengine.ui.screens.PlexSignInScreen

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CinemaTheme { AppRoot(vm) }
        }
        if (savedInstanceState == null) handleLaunchIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLaunchIntent(intent)
    }

    /**
     * Scripted tests from a computer (the media itself is always on the network):
     *   adb shell am start -n <package>/dev.cinemaengine.MainActivity --es url 'http://...'
     * Optionally select a track and mode and start playback:
     *   ... --ei stream 1 --es mode B --ez autostart true
     * or write the selected mode's output to /sdcard/Download/CinemaEngine/dumps/ instead of playing it:
     *   ... --es mode B --ez dump true
     * or play the film full screen (video + the default or given audio track, Mode D):
     *   ... --ez play true [--ei startsec 110]
     */
    private fun handleLaunchIntent(intent: Intent?) {
        val url = intent?.getStringExtra("url")
        val mode = intent?.getStringExtra("mode")?.uppercase()?.let { m -> OutputMode.entries.firstOrNull { it.shortLabel == m } }
        val stream = intent?.takeIf { it.hasExtra("stream") }?.getIntExtra("stream", -1)
        val autostart = intent?.getBooleanExtra("autostart", false) ?: false
        val dump = intent?.getBooleanExtra("dump", false) ?: false
        val play = intent?.getBooleanExtra("play", false) ?: false
        val startUs = (intent?.getIntExtra("startsec", 0) ?: 0) * 1_000_000L
        vm.setAutoStart(if (mode != null || stream != null || autostart || dump || play) AppViewModel.AutoStart(stream, mode, autostart, dump, play, startUs) else null)
        if (!url.isNullOrBlank()) {
            DiagnosticsLog.i("app", "Opening URL from launch intent")
            vm.openUrl(url)
        }
    }

    fun setKeepScreenOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    @Composable
    private fun AppRoot(vm: AppViewModel) {
        val screen by vm.screen.collectAsState()
        val status by vm.status.collectAsState()
        setKeepScreenOn(status.state == AudioEngine.State.PLAYING || status.state == AudioEngine.State.PAUSED || status.state == AudioEngine.State.BUFFERING)
        val modeId by vm.preferredDisplayModeId.collectAsState()
        androidx.compose.runtime.LaunchedEffect(modeId) {
            // Frame-rate matching: 0 hands the choice back to the system (the user's Fire TV setting).
            window.attributes = window.attributes.apply { preferredDisplayModeId = modeId }
        }

        BackHandler(enabled = screen != Screen.Home) { vm.back() }

        if (screen == Screen.Player) {
            PlayerScreen(vm)  // full screen, no header
            return
        }
        // Home cinema screens: full-bleed, no header. The top-level ones carry the navigation rail.
        val railId = railId(screen)
        if (railId != null || screen.isCinemaScreen()) {
            Box(Modifier.fillMaxSize()) {
                CinemaContent(vm, screen)
                if (railId != null) RootRail(vm, railId, Modifier.align(Alignment.CenterStart))
            }
            return
        }
        // Diagnostic and test screens keep the logo header; each scrolls in the space below it.
        Column(Modifier.fillMaxSize()) {
            AppHeader()
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when (screen) {
                    Screen.AddServer -> AddServerScreen(vm)
                    Screen.Library -> LibraryScreen(vm)
                    Screen.UrlEntry -> UrlScreen(vm)
                    Screen.Tracks -> TracksScreen(vm)
                    Screen.Dashboard -> DashboardScreen(vm)
                    Screen.Capabilities -> CapabilitiesScreen(vm)
                    Screen.Results -> ResultsScreen(vm)
                    Screen.Log -> LogScreen(vm)
                    else -> Unit
                }
            }
        }
    }

    @Composable
    private fun CinemaContent(vm: AppViewModel, screen: Screen) {
        when (screen) {
            Screen.Home -> HomeScreen(vm)
            Screen.Settings -> SettingsScreen(vm)
            Screen.PlexSignIn -> PlexSignInScreen(vm)
            Screen.PlexAddServer -> PlexAddServerScreen(vm)
            Screen.PlexSearch -> PlexSearchScreen(vm)
            is Screen.PlexBrowse -> PlexBrowseScreen(vm, screen)
            is Screen.PlexDetail -> PlexDetailScreen(vm, screen)
            else -> Unit
        }
    }

    private fun Screen.isCinemaScreen(): Boolean = when (this) {
        Screen.Home, Screen.Settings, Screen.PlexSignIn, Screen.PlexAddServer, Screen.PlexSearch,
        is Screen.PlexBrowse, is Screen.PlexDetail -> true
        else -> false
    }

    /** The rail's selected entry on a top-level screen; null where the rail isn't shown. */
    private fun railId(screen: Screen): String? = when (screen) {
        Screen.Home -> "home"
        Screen.PlexSearch -> "search"
        Screen.Settings -> "settings"
        is Screen.PlexBrowse -> screen.sectionKey?.let { "lib:$it" }
        else -> null
    }

    @Composable
    private fun RootRail(vm: AppViewModel, selectedId: String, modifier: Modifier) {
        val server by vm.plex.server.collectAsState()
        val home by vm.plex.home.collectAsState()
        val items = buildList {
            add(RailItem("home", "Home", CinemaIcons.Home) { vm.goTo(Screen.Home) })
            if (server != null) {
                add(RailItem("search", "Search", CinemaIcons.Search) { vm.goTo(Screen.PlexSearch) })
                home.sections.filter { it.supported }.forEach { sec ->
                    add(RailItem("lib:${sec.key}", sec.title, if (sec.type == "show") CinemaIcons.Tv else CinemaIcons.Film) { vm.plex.openLibrary(sec) })
                }
            }
        }
        val bottom = listOf(RailItem("settings", "Settings", CinemaIcons.Settings) { vm.goTo(Screen.Settings) })
        NavRail(items, bottom, selectedId, modifier)
    }
}
