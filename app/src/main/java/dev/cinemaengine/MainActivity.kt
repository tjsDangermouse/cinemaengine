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
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.engine.audio.OutputMode
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.ui.AppHeader
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.CinemaTheme
import dev.cinemaengine.ui.QuitDialog
import dev.cinemaengine.ui.Screen
import dev.cinemaengine.ui.screens.AddServerScreen
import dev.cinemaengine.ui.screens.SplashScreen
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

    /**
     * Only when it changes: every addFlags/clearFlags, even with the flag already set, makes the
     * window send a relayout to the window manager. Called from the composition, which re-runs with
     * every 250 ms status update, it sent ~4 relayouts a second through a whole film, and on the
     * Fire TV the first frame drawn after 15-20 minutes of that stalled the window manager and the
     * compositor for 4-19 s (22 Dec). Plex sets the flag once.
     */
    fun setKeepScreenOn(on: Boolean) {
        val isOn = window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        if (on == isOn) return
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    @Composable
    private fun AppRoot(vm: AppViewModel) {
        val screen by vm.screen.collectAsState()
        val status by vm.status.collectAsState()
        val keepOn = status.state == AudioEngine.State.PLAYING || status.state == AudioEngine.State.PAUSED || status.state == AudioEngine.State.BUFFERING
        androidx.compose.runtime.LaunchedEffect(keepOn) { setKeepScreenOn(keepOn) }
        val freezeTest by vm.repeatKeepScreenOn.collectAsState()
        if (freezeTest) RepeatKeepScreenOn(vm)
        val modeId by vm.preferredDisplayModeId.collectAsState()
        androidx.compose.runtime.LaunchedEffect(modeId) {
            // Frame-rate matching: 0 hands the choice back to the system (the user's Fire TV setting).
            window.attributes = window.attributes.apply { preferredDisplayModeId = modeId }
        }

        // Home can sit on the back stack (a film chosen from a library opens Home with it), so
        // Back on Home goes back too; only at the root does it ask whether to leave the app.
        var confirmQuit by rememberSaveable { mutableStateOf(false) }
        BackHandler { if (!vm.back()) confirmQuit = true }
        if (confirmQuit) QuitDialog(onQuit = { confirmQuit = false; finish() }, onStay = { confirmQuit = false })

        // At start-up, until the last Plex server's home is ready (or the wait gives up).
        val startingUp by vm.plex.startingUp.collectAsState()
        if (startingUp && screen == Screen.Home) {
            SplashScreen(vm)
            return
        }
        if (screen == Screen.Player) {
            PlayerScreen(vm)  // full screen, no header
            return
        }
        // Home cinema screens: full-bleed, no header. The top-level ones draw the tab bar themselves.
        if (screen.isCinemaScreen()) {
            CinemaContent(vm, screen)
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

    /**
     * Freeze test only (Settings > Playback, off by default and after every app start): the fault
     * fixed on 23 Dec, kept to compare runs on the same boot. It sets the flag from the composition
     * with every status update, as the code before 031925c did. It reads the status itself, so it
     * keeps working whatever [AppRoot] collects.
     */
    @Composable
    private fun RepeatKeepScreenOn(vm: AppViewModel) {
        val status by vm.status.collectAsState()
        val keepOn = status.state == AudioEngine.State.PLAYING || status.state == AudioEngine.State.PAUSED || status.state == AudioEngine.State.BUFFERING
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        repeatedFlagCalls++
        if (repeatedFlagCalls % 1200 == 0) DiagnosticsLog.i("app", "Freeze test: keep-screen-on set again", mapOf("calls" to repeatedFlagCalls))
    }

    private var repeatedFlagCalls = 0

    @Composable
    private fun CinemaContent(vm: AppViewModel, screen: Screen) {
        when (screen) {
            Screen.Home -> HomeScreen(vm)
            Screen.Settings -> SettingsScreen(vm)
            Screen.PlexSignIn -> PlexSignInScreen(vm)
            Screen.PlexAddServer -> PlexAddServerScreen(vm)
            Screen.PlexSearch -> PlexSearchScreen(vm)
            is Screen.PlexBrowse -> PlexBrowseScreen(vm, screen)
            // A film or episode: Home, featuring it.
            is Screen.PlexDetail -> HomeScreen(vm, featuredKey = screen.ratingKey)
            else -> Unit
        }
    }

    private fun Screen.isCinemaScreen(): Boolean = when (this) {
        Screen.Home, Screen.Settings, Screen.PlexSignIn, Screen.PlexAddServer, Screen.PlexSearch,
        is Screen.PlexBrowse, is Screen.PlexDetail -> true
        else -> false
    }
}
