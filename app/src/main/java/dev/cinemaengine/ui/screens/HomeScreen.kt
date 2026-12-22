package dev.cinemaengine.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.cinemaengine.provider.plex.PlexItem
import dev.cinemaengine.provider.plex.PlexServer
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.ArtworkCard
import dev.cinemaengine.ui.BadgeRow
import dev.cinemaengine.ui.CinemaIcons
import dev.cinemaengine.ui.HeroBackdrop
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.PillButton
import dev.cinemaengine.ui.PlexController
import dev.cinemaengine.ui.Rail
import dev.cinemaengine.ui.RowHeading
import dev.cinemaengine.ui.Screen
import dev.cinemaengine.ui.itemMetaLine
import dev.cinemaengine.ui.mediaBadges

/** Left edge of the content on rail screens: clear of the collapsed rail. */
val ContentStart = Rail.CollapsedWidth + 36.dp

/** The app's root: the connected server's home, or the way to connect one. */
@Composable
fun HomeScreen(vm: AppViewModel) {
    val server by vm.plex.server.collectAsState()
    val srv = server
    if (srv == null) WelcomeHome(vm) else ServerHome(vm, srv)
}

@Composable
private fun ServerHome(vm: AppViewModel, server: PlexServer) {
    val home by vm.plex.home.collectAsState()
    val now = rememberNow(home.loading)
    val rows = listOfNotNull(
        home.continueWatching.takeIf { it.isNotEmpty() }?.let { Triple("Continue watching", it, true) },
        home.recentlyAdded.filter { it.type != "episode" }.takeIf { it.isNotEmpty() }?.let { Triple("Recently added", it, false) },
        home.recentlyAdded.filter { it.type == "episode" }.takeIf { it.isNotEmpty() }?.let { Triple("New episodes", it, true) },
    )
    var focused by remember(server.machineId) { mutableStateOf<PlexItem?>(null) }
    val hero = focused ?: rows.firstOrNull()?.second?.firstOrNull()
    val first = remember { FocusRequester() }
    InitialFocus(first, server.machineId, rows.isNotEmpty(), home.error != null)

    Box(Modifier.fillMaxSize()) {
        HeroBackdrop(server, hero?.backdropPath, Modifier.fillMaxWidth().height(420.dp))
        Column(Modifier.padding(start = ContentStart, top = 44.dp).width(600.dp)) {
            when {
                hero != null -> HeroText(hero)
                home.loading -> {
                    Text(server.name, fontSize = 40.sp, fontWeight = FontWeight.Light, color = Palette.Text)
                    Text("Loading the libraries…  %.0f s".format((now - home.loadingSinceMs) / 1000.0), fontSize = 15.sp, color = Palette.Muted)
                }
                home.error != null -> {
                    Text(server.name, fontSize = 40.sp, fontWeight = FontWeight.Light, color = Palette.Text)
                    Text(home.error!!, fontSize = 15.sp, color = Palette.Bad, modifier = Modifier.padding(top = 8.dp))
                    Row(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        PillButton("Retry", { vm.plex.loadHome() }, Modifier.focusRequester(first), primary = true)
                        PillButton("Settings", { vm.goTo(Screen.Settings) })
                    }
                }
                else -> {
                    Text(server.name, fontSize = 40.sp, fontWeight = FontWeight.Light, color = Palette.Text)
                    Text("Nothing to continue and nothing recently added.", fontSize = 15.sp, color = Palette.Muted)
                }
            }
        }
        LazyColumn(
            Modifier.fillMaxSize().padding(top = 262.dp),
            contentPadding = PaddingValues(bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            rows.forEachIndexed { r, (title, items, wide) ->
                item(key = title) {
                    Column {
                        RowHeading(title, Modifier.padding(start = ContentStart))
                        LazyRow(
                            contentPadding = PaddingValues(start = ContentStart, end = 48.dp, top = 4.dp, bottom = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            itemsIndexed(items, key = { i, it -> "$i:${it.ratingKey}" }) { i, item ->
                                ArtworkCard(
                                    server, item, { vm.plex.openItem(item) },
                                    modifier = if (r == 0 && i == 0) Modifier.focusRequester(first) else Modifier,
                                    wide = wide,
                                    onFocused = { focused = item },
                                )
                            }
                        }
                    }
                }
            }
            if (home.rowProblems.isNotEmpty()) item {
                Column(Modifier.padding(start = ContentStart)) { home.rowProblems.forEach { Text(it, fontSize = 13.sp, color = Palette.Warn) } }
            }
        }
    }
}

@Composable
private fun HeroText(item: PlexItem) {
    if (item.type == "episode") {
        Text(item.grandparentTitle, fontSize = 17.sp, color = Palette.Accent, maxLines = 1)
    }
    Text(
        item.title, fontSize = 40.sp, fontWeight = FontWeight.Light, color = Palette.Text,
        maxLines = 1, overflow = TextOverflow.Ellipsis, lineHeight = 46.sp,
    )
    Text(itemMetaLine(item), fontSize = 14.sp, color = Palette.Text.copy(alpha = 0.7f), modifier = Modifier.padding(top = 4.dp))
    BadgeRow(mediaBadges(item.media.firstOrNull()), Modifier.padding(top = 10.dp))
    if (item.summary.isNotEmpty()) {
        Text(
            item.summary, fontSize = 14.sp, lineHeight = 20.sp, color = Palette.Text.copy(alpha = 0.78f),
            maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 12.dp),
        )
    }
}

/** No server connected yet: finding, connecting, or asking for a sign-in or a server. */
@Composable
private fun WelcomeHome(vm: AppViewModel) {
    val account by vm.plex.accountState.collectAsState()
    val servers by vm.plex.servers.collectAsState()
    val disc by vm.plex.discovery.collectAsState()
    val connect by vm.plex.connect.collectAsState()
    val first = remember { FocusRequester() }
    InitialFocus(first, servers.size, account.signedIn, connect?.running)
    val now = rememberNow(disc.running || connect?.running == true)

    Column(Modifier.fillMaxSize().padding(start = ContentStart, top = 72.dp, end = 64.dp)) {
        Image(painterResource(dev.cinemaengine.R.drawable.logo), "CinemaEngine", Modifier.width(300.dp))
        Spacer(Modifier.height(28.dp))
        val c = connect
        val status = when {
            c?.running == true -> "Connecting to ${c.serverName}…  %.0f s".format((now - c.startedMs) / 1000.0)
            c?.error != null -> "Could not connect to ${c.serverName}. ${c.error}"
            disc.running -> "Looking for your Plex server…  %.0f s".format((now - disc.startedMs) / 1000.0)
            servers.isEmpty() && !account.signedIn -> "Sign in to Plex to see your servers, or add one by its address."
            servers.isEmpty() -> "No Plex server found on this network or in your account."
            else -> "Choose a server."
        }
        Text(status, fontSize = 18.sp, color = if (c?.error != null) Palette.Warn else Palette.Text.copy(alpha = 0.85f))
        if (c?.error != null) {
            Text("Settings shows each address that was tried.", fontSize = 14.sp, color = Palette.Muted, modifier = Modifier.padding(top = 4.dp))
        }
        Spacer(Modifier.height(28.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            var focusTaken = false
            fun firstMod(): Modifier = if (!focusTaken) { focusTaken = true; Modifier.focusRequester(first) } else Modifier
            servers.take(3).forEach { r ->
                PillButton(r.name, { vm.plex.openServer(r) }, firstMod(), icon = CinemaIcons.Play, primary = true, enabled = c?.running != true)
            }
            if (!account.signedIn) PillButton("Sign in to Plex", { vm.plex.startSignIn() }, firstMod(), primary = servers.isEmpty())
            PillButton("Add server by address", { vm.navigate(Screen.PlexAddServer) }, firstMod())
            PillButton("Settings", { vm.goTo(Screen.Settings) }, firstMod(), icon = CinemaIcons.Settings)
        }
        if (!disc.running && disc.summary != null) {
            Text(disc.summary!!, fontSize = 13.sp, color = Palette.Muted, modifier = Modifier.padding(top = 28.dp))
        }
        Text(
            "Looking takes up to %d s.".format(PlexController.REQUEST_LIMIT_S).takeIf { disc.running } ?: "",
            fontSize = 13.sp, color = Palette.Muted, modifier = Modifier.padding(top = 4.dp),
        )
    }
}
