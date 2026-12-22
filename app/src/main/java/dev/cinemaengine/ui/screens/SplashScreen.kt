package dev.cinemaengine.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.cinemaengine.R
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.LoadingRing
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.PlexController

/**
 * Shown at app start while the last Plex server is found, connected and its home loaded
 * ([PlexController.startingUp]). Says what it is waiting for and how long it has waited, up to
 * the [PlexController.STARTUP_LIMIT_MS] limit. Nothing on it takes focus; Back still asks to quit.
 */
@Composable
fun SplashScreen(vm: AppViewModel) {
    val disc by vm.plex.discovery.collectAsState()
    val connect by vm.plex.connect.collectAsState()
    val server by vm.plex.server.collectAsState()
    val now = rememberNow(true)
    val c = connect
    val step = when {
        c?.running == true -> "Connecting to ${c.serverName}"
        server != null -> "Loading ${server!!.name}"
        disc.running -> "Looking for your Plex server"
        else -> "Starting"
    }
    val waited = ((now - vm.plex.startupStarted) / 1000).coerceAtLeast(0)
    Box(Modifier.fillMaxSize().background(Palette.Background), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Image(painterResource(R.drawable.logo), "CinemaEngine", Modifier.width(420.dp))
            Spacer(Modifier.height(48.dp))
            LoadingRing()
            Spacer(Modifier.height(22.dp))
            Text(
                "$step…  $waited s (up to ${PlexController.STARTUP_LIMIT_MS / 1000} s)",
                fontSize = 14.sp, color = Palette.Muted,
            )
        }
    }
}
