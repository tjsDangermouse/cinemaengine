package dev.cinemaengine.ui.screens

import android.content.Context
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.cinemaengine.provider.plex.PlexConnections
import dev.cinemaengine.provider.plex.PlexItem
import dev.cinemaengine.provider.plex.PlexMedia
import dev.cinemaengine.provider.plex.PlexServerRecord
import dev.cinemaengine.provider.plex.PlexTv
import dev.cinemaengine.provider.plex.formatBytes
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.CinemaIcons
import dev.cinemaengine.ui.PillButton
import dev.cinemaengine.ui.NavTab
import dev.cinemaengine.ui.TopNav
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.LocalCardFillBudget
import dev.cinemaengine.ui.rememberCardFillBudget
import androidx.compose.runtime.CompositionLocalProvider
import dev.cinemaengine.ui.LinesAheadPrefetchStrategy
import dev.cinemaengine.ui.KeyValue
import dev.cinemaengine.ui.Note
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.PlexArtwork
import dev.cinemaengine.ui.PlexCard
import dev.cinemaengine.ui.PlexController
import dev.cinemaengine.ui.Screen
import dev.cinemaengine.ui.ScreenTitle
import dev.cinemaengine.ui.SectionTitle
import dev.cinemaengine.ui.TvTextField
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

fun plexServerSubtitle(r: PlexServerRecord): String = listOfNotNull(
    when (r.owned) { true -> "your server"; false -> "shared with you"; null -> null },
    r.connections.map { it.source }.distinct().joinToString("+").takeIf { it.isNotEmpty() }?.let { "found via $it" },
    r.version.takeIf { it.isNotEmpty() }?.let { "v${it.substringBefore('-')}" },
).joinToString("  ·  ")

// ---------------------------------------------------------------------------------- home panels

/** Discovery and connection status for the home screen's right-hand column. */
@Composable
fun PlexStatusPanel(vm: AppViewModel) {
    val account by vm.plex.accountState.collectAsState()
    val disc by vm.plex.discovery.collectAsState()
    val connect by vm.plex.connect.collectAsState()
    val now = rememberNow(disc.running || connect?.running == true)
    SectionTitle("Plex servers")
    Text(
        when {
            account.signedIn -> "Signed in as ${account.user}" + if (!account.persistent) " (kept only until the app closes: encrypted storage unavailable)" else ""
            else -> "Not signed in. Servers on this network are still listed (found by GDM); most need a sign-in to browse."
        },
        fontSize = 15.sp, color = Palette.Text,
    )
    account.problem?.let { Note(it, Palette.Warn) }
    when {
        disc.running -> Note("Asking plex.tv and the local network… %.1f s (local search %.0f s, plex.tv gives up after %d s)".format(
            (now - disc.startedMs) / 1000.0, disc.windowMs / 1000.0, PlexController.REQUEST_LIMIT_S))
        disc.summary != null -> Note(disc.summary!!)
    }
    disc.problems.forEach { Note(it, Palette.Warn) }
    connect?.let { c ->
        SectionTitle(if (c.running) "Connecting to ${c.serverName}" else "Could not connect to ${c.serverName}")
        if (c.running) Note("Trying every address at once, 3 s each… %.1f s".format((now - c.startedMs) / 1000.0))
        c.error?.let { Text(it, fontSize = 15.sp, color = Palette.Bad) }
        c.attempts.forEach { a -> Note("${if (a.ok) "OK" else "–"}  ${a.connection.label}: ${a.result}", if (a.ok) Palette.Text else Palette.Warn) }
        if (c.error != null) Note("If only the plex.direct (HTTPS) addresses fail, the router may block DNS rebinding; add the server by its IP address, or allow plex.direct in the router.")
    }
}

// ---------------------------------------------------------------------------------- sign-in

@Composable
fun PlexSignInScreen(vm: AppViewModel) {
    val st by vm.plex.signIn.collectAsState()
    val focus = remember { FocusRequester() }
    InitialFocus(focus, Unit)
    val now = rememberNow(true)
    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTitle("Sign in to Plex", "No password is typed on the TV: you approve this device from your Plex account.")
        val s = st
        Text("1.  On a phone or computer, open", fontSize = 18.sp, color = Palette.Text)
        Text(PlexTv.LINK_URL, fontSize = 30.sp, color = Palette.Accent, modifier = Modifier.padding(start = 28.dp))
        Text("2.  Sign in there and enter this code:", fontSize = 18.sp, color = Palette.Text)
        Text(
            s?.code?.toCharArray()?.joinToString("  ") ?: "…",
            fontSize = 64.sp, fontWeight = FontWeight.Light, color = Palette.Accent, letterSpacing = 6.sp,
            modifier = Modifier.padding(start = 28.dp, top = 4.dp, bottom = 4.dp),
        )
        if (s != null) {
            if (s.error != null) Text(s.error, fontSize = 16.sp, color = Palette.Bad)
            else {
                val left = ((s.expiresAtMs - now) / 1000).coerceAtLeast(0)
                Note(
                    s.status + if (s.code != null) "  ·  checked every 2 s (${s.checks} so far)  ·  the code expires in %d:%02d".format(left / 60, left % 60)
                    else "  ·  %.1f s".format((now - s.startedMs) / 1000.0),
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FocusButton("Cancel", { vm.back() }, Modifier.focusRequester(focus))
            FocusButton("New code", { vm.plex.startSignIn() })
        }
        Spacer(Modifier.height(8.dp))
        Note("The token Plex issues is kept on this Fire TV in Android Keystore-encrypted storage, sent only to plex.tv and your Plex servers, and redacted from every log and export.")
        Note("It appears in your Plex account under Authorized Devices as \"CinemaEngine\", where it can be revoked.")
    }
}

// ---------------------------------------------------------------------------------- add by address

@Composable
fun PlexAddServerScreen(vm: AppViewModel) {
    var text by remember { mutableStateOf("") }
    val state by vm.plex.addServer.collectAsState()
    val field = remember { FocusRequester() }
    InitialFocus(field, Unit)
    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTitle("Add Plex server", "For a server that isn't found automatically (another network or VLAN, or multicast blocked).")
        val connectButton = remember { FocusRequester() }
        TvTextField(text, { text = it }, field, KeyboardType.Uri, onSubmit = { vm.plex.addServer(text) }, placeholder = "192.168.1.10", down = connectButton)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FocusButton(if (state.running) "Connecting…" else "Connect", { vm.plex.addServer(text) }, Modifier.focusRequester(connectButton), enabled = !state.running && text.isNotBlank())
            FocusButton("Cancel", { vm.back() })
            FocusButton("Forget added Plex servers", { vm.plex.forgetManualServers() })
        }
        state.problem?.let {
            SectionTitle("Not reachable")
            Note(it, Palette.Warn)
        }
        SectionTitle("Accepted forms")
        Note("192.168.1.10                     the server's IP (Plex's port 32400 is added)")
        Note("192.168.1.10:32400               IP and port")
        Note("https://192-168-1-10.<id>.plex.direct:32400   a full address")
        Note("The address is checked with the server's /identity (3 s limit). Browsing then needs a Plex sign-in unless the server allows this network without one.")
        PlexConnections.manualUri(text)?.let { Note("Will try: $it", Palette.Text) }
    }
}

// ---------------------------------------------------------------------------------- browse grid

private const val GRID_NAV_HINT_SEEN = "grid_navigation_hint_seen"

@Composable
fun PlexBrowseScreen(vm: AppViewModel, screen: Screen.PlexBrowse) {
    val all by vm.plex.browse.collectAsState()
    val server by vm.plex.server.collectAsState()
    val st = all[screen.path] ?: return
    val focus = remember(screen.path) { FocusRequester() }
    // Where the focus starts: the card last focused here, or (a season or episode grid, first
    // loaded) the one to watch next. Decided again once the first page has arrived.
    val loaded = st.items.isNotEmpty()
    val restoreIndex = remember(screen.path, loaded) { st.focusIndex.coerceIn(0, (st.items.size - 1).coerceAtLeast(0)) }
    // Three rows built ahead of the scroll, not one: see LinesAheadPrefetchStrategy.
    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    // Back on a page already seen: exactly where it was scrolled, so the focused card is where it was
    // and focusing it moves nothing. A page seen for the first time starts at its starting card.
    val grid = rememberLazyGridState(
        initialFirstVisibleItemIndex = if (st.scrollIndex >= 0) st.scrollIndex else restoreIndex,
        initialFirstVisibleItemScrollOffset = if (st.scrollIndex >= 0) st.scrollOffset else 0,
        prefetchStrategy = remember { LinesAheadPrefetchStrategy() },
    )
    // Leaving the page (a film's page, another tab): note the scroll on the current state for the way back.
    androidx.compose.runtime.DisposableEffect(screen.path) {
        onDispose {
            vm.plex.browse.value[screen.path]?.let {
                it.scrollIndex = grid.firstVisibleItemIndex
                it.scrollOffset = grid.firstVisibleItemScrollOffset
            }
        }
    }
    // The starting card may be below the first rows: bring it on screen so it can take the focus.
    LaunchedEffect(screen.path, loaded) {
        if (loaded && restoreIndex > 0 && grid.layoutInfo.visibleItemsInfo.none { it.index == restoreIndex }) grid.scrollToItem(restoreIndex)
    }
    InitialFocus(focus, screen.path, st.items.isNotEmpty(), st.error != null)
    val now = rememberNow(st.loading)
    val wide = st.items.isNotEmpty() && st.items.all { it.type == "episode" }
    val home by vm.plex.home.collectAsState()
    val root = screen.sectionKey != null
    val collections = screen.path.endsWith("/collections")
    val tab = if (!root) screen.tab else if (collections) NavTab.COLLECTIONS else NavTab.LIBRARY
    val headerFocus = remember(screen.path) { FocusRequester() }
    val submenuFocus = remember(screen.path) { FocusRequester() }
    var shortcutReturn by remember(screen.path) { mutableStateOf<FocusRequester?>(null) }
    val context = LocalContext.current
    val hintPrefs = remember(context) { context.getSharedPreferences("navigation", Context.MODE_PRIVATE) }
    var hintSeen by remember(hintPrefs) { mutableStateOf(hintPrefs.getBoolean(GRID_NAV_HINT_SEEN, false)) }
    var showHint by remember(screen.path) { mutableStateOf(false) }
    fun markHintSeen() {
        if (!hintSeen) {
            hintSeen = true
            hintPrefs.edit().putBoolean(GRID_NAV_HINT_SEEN, true).apply()
        }
    }
    LaunchedEffect(screen.path, root) {
        if (!root || hintSeen) return@LaunchedEffect
        snapshotFlow { grid.firstVisibleItemIndex }.first { it >= 12 }
        if (!hintSeen) {
            markHintSeen()
            showHint = true
            delay(6_000)
            showHint = false
        }
    }
    Column(Modifier.fillMaxSize()) {
        // A page below the tabs (a collection, show or season) keeps the bar, with the tab it was opened under.
        TopNav(
            vm, tab,
            modifier = Modifier.onPreviewKeyEvent {
                it.key == Key.DirectionDown && it.type == KeyEventType.KeyDown &&
                    shortcutReturn != null && runCatching { submenuFocus.requestFocus() }.isSuccess
            },
            selectedFocus = if (root) headerFocus else null,
        )
        Column(Modifier.fillMaxSize().padding(start = ContentStart, end = ContentStart, top = 18.dp)) {
        if (root) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(bottom = 10.dp).onPreviewKeyEvent {
                    if (it.key != Key.DirectionDown || it.type != KeyEventType.KeyDown) {
                        return@onPreviewKeyEvent false
                    }
                    val card = shortcutReturn ?: return@onPreviewKeyEvent false
                    shortcutReturn = null
                    runCatching { card.requestFocus() }.isSuccess
                },
            ) {
                Column(Modifier.padding(end = 16.dp)) {
                    Text(if (collections) "Collections" else screen.title, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Palette.Text)
                    Text(
                        listOfNotNull(if (st.total != null) "${st.total} ${if (collections) "collections" else "titles"}" else null, if (collections) screen.title else null).joinToString("  ·  "),
                        fontSize = 13.sp, color = Palette.Muted,
                    )
                }
                // One chip per film or TV library, then Search.
                val sections = home.sections.filter { it.supported }.takeIf { it.size > 1 }.orEmpty()
                sections.forEach { sec ->
                    val selected = sec.key == screen.sectionKey
                    PillButton(
                        sec.title, { if (!selected) vm.plex.openLibrary(sec, collections) },
                        modifier = if (selected) Modifier.focusRequester(submenuFocus) else Modifier,
                        selected = selected,
                    )
                }
                PillButton(
                    "Search", { vm.navigate(Screen.PlexSearch) },
                    modifier = if (sections.none { it.key == screen.sectionKey }) Modifier.focusRequester(submenuFocus) else Modifier,
                    icon = CinemaIcons.Search,
                )
            }
        } else {
            Column(Modifier.padding(bottom = 10.dp)) {
                Text(screen.title, fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Palette.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val noun = when {
                    st.items.isEmpty() -> "titles"
                    st.items.all { it.type == "season" } -> "seasons"
                    st.items.all { it.type == "episode" } -> "episodes"
                    else -> "titles"
                }
                val total = st.total
                Text(
                    when {
                        total == null -> if (st.items.isEmpty()) " " else "${st.items.size} $noun"
                        st.items.size < total -> "${st.items.size} of $total $noun"
                        else -> "$total $noun"
                    },
                    fontSize = 13.sp, color = Palette.Muted,
                )
            }
        }
        // New cards fill in a few per frame, grey until then, so flying down the grid never stalls it.
        val fillBudget = rememberCardFillBudget(screen.path)
        Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalCardFillBudget provides fillBudget) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(if (wide) 266.dp else 166.dp),
            state = grid,
            // Each card carries its own room above and below for its focus zoom (roomToGrow), so
            // rows sit close; the sides keep enough padding for the zoom of the outer columns.
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            itemsIndexed(st.items, key = { i, it -> "$i:${it.ratingKey}" }) { i, item ->
                var cardModifier = if (i == restoreIndex) Modifier.focusRequester(focus) else Modifier
                if (root) {
                    val cardFocus = remember { FocusRequester() }
                    cardModifier = cardModifier.focusRequester(cardFocus).onPreviewKeyEvent {
                        if (it.key != Key.Menu) return@onPreviewKeyEvent false
                        if (it.type == KeyEventType.KeyUp && runCatching { headerFocus.requestFocus() }.isSuccess) {
                            shortcutReturn = cardFocus
                            markHintSeen()
                            showHint = false
                        }
                        true
                    }
                }
                PlexCard(
                    server, item, { vm.plex.openItem(item) },
                    modifier = cardModifier,
                    wide = wide,
                    onFocused = {
                        shortcutReturn = null
                        st.focusIndex = i
                        vm.plex.warmFilmPage(item)
                        if (i >= st.items.size - 12) vm.plex.loadMore(screen.path)
                    },
                )
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                when {
                    st.loading -> Note("Loading… %.1f s (gives up after %d s)".format((now - st.loadingSinceMs) / 1000.0, PlexController.REQUEST_LIMIT_S))
                    st.error != null -> Column {
                        Text("Could not load: ${st.error}", color = Palette.Bad, fontSize = 15.sp)
                        FocusButton("Retry", { vm.plex.loadMore(screen.path) }, Modifier.padding(top = 4.dp).then(if (st.items.isEmpty()) Modifier.focusRequester(focus) else Modifier))
                    }
                    st.items.isEmpty() -> Note("Nothing here.")
                    else -> Spacer(Modifier.height(1.dp))
                }
            }
        }
        }
        if (showHint) {
            Text(
                "Press Menu (☰) for navigation",
                modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)
                    .background(Palette.Panel, RoundedCornerShape(8.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                fontSize = 14.sp,
                color = Palette.Text,
            )
        }
        }
    }
    }
}

// ---------------------------------------------------------------------------------- search

@Composable
fun PlexSearchScreen(vm: AppViewModel) {
    val st by vm.plex.search.collectAsState()
    val server by vm.plex.server.collectAsState()
    var text by remember { mutableStateOf(st.query) }
    val field = remember { FocusRequester() }
    InitialFocus(field, Unit)
    val now = rememberNow(st.running)
    Column(Modifier.fillMaxSize().padding(start = ContentStart, end = 48.dp, top = 28.dp)) {
        ScreenTitle("Search", server?.name)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.width(520.dp)) {
                TvTextField(text, { text = it }, field, KeyboardType.Text, onSubmit = { vm.plex.search(text) }, placeholder = "Title, actor, director…")
            }
            FocusButton("Search", { vm.plex.search(text) }, enabled = text.isNotBlank() && !st.running)
        }
        when {
            st.running -> Note("Searching… %.1f s (gives up after %d s)".format((now - st.startedMs) / 1000.0, PlexController.REQUEST_LIMIT_S))
            st.error != null -> Text("Search failed: ${st.error}", color = Palette.Bad, fontSize = 15.sp)
            st.hubs?.isEmpty() == true -> Note("Nothing found for \"${st.query}\".")
        }
        val hubs = st.hubs.orEmpty().filter { h -> h.items.any { it.type in setOf("movie", "show", "season", "episode", "collection") } }
        @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
        val searchGrid = rememberLazyGridState(prefetchStrategy = remember { LinesAheadPrefetchStrategy() })
        LazyVerticalGrid(
            columns = GridCells.Adaptive(166.dp),
            state = searchGrid,
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            modifier = Modifier.fillMaxSize().padding(top = 8.dp),
        ) {
            hubs.forEach { hub ->
                item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle(hub.title) }
                itemsIndexed(hub.items, key = { i, it -> "${hub.type}:$i:${it.ratingKey}" }) { _, item ->
                    PlexCard(
                        server, item, { vm.plex.openItem(item) },
                        subtitle = when (item.type) {
                            "episode" -> listOfNotNull(item.grandparentTitle, item.episodeCode).joinToString(" · ")
                            else -> null
                        },
                        onFocused = { vm.plex.warmFilmPage(item) },
                    )
                }
            }
        }
    }
}
