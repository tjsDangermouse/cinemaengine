package dev.cinemaengine.ui.screens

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
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.InitialFocus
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

private fun clock(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

private fun runtime(ms: Long?): String? = ms?.takeIf { it > 0 }?.let {
    val m = it / 60_000
    if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
}

fun plexServerSubtitle(r: PlexServerRecord): String = listOfNotNull(
    when (r.owned) { true -> "your server"; false -> "shared with you"; null -> null },
    r.connections.map { it.source }.distinct().joinToString("+").takeIf { it.isNotEmpty() }?.let { "found via $it" },
    r.version.takeIf { it.isNotEmpty() }?.let { "v${it.substringBefore('-')}" },
).joinToString("  ·  ")

// ---------------------------------------------------------------------------------- home panels

/** The Plex part of the app's home screen: account and servers. [first] gets initial focus. */
@Composable
fun PlexServersPanel(vm: AppViewModel, first: FocusRequester) {
    val account by vm.plex.accountState.collectAsState()
    val servers by vm.plex.servers.collectAsState()
    val disc by vm.plex.discovery.collectAsState()
    val connect by vm.plex.connect.collectAsState()
    SectionTitle("Plex")
    var focusTaken = false
    fun firstMod(): Modifier = if (!focusTaken) { focusTaken = true; Modifier.focusRequester(first) } else Modifier
    servers.forEach { r ->
        FocusButton(
            if (connect?.running == true && connect?.serverName == r.name) "Connecting to ${r.name}…" else r.name,
            { vm.plex.openServer(r) }, Modifier.fillMaxWidth().then(firstMod()),
            subtitle = plexServerSubtitle(r),
        )
    }
    if (!account.signedIn) {
        FocusButton("Sign in to Plex", { vm.plex.startSignIn() }, Modifier.fillMaxWidth().then(firstMod()), subtitle = "Enter a code at ${PlexTv.LINK_URL} on your phone or computer")
    }
    FocusButton(
        if (disc.running) "Looking for Plex servers…" else "Look for Plex servers again",
        { vm.plex.refreshServers() }, Modifier.fillMaxWidth().then(firstMod()), enabled = !disc.running,
    )
    FocusButton("Add Plex server by address", { vm.navigate(Screen.PlexAddServer) }, Modifier.fillMaxWidth())
    if (account.signedIn) {
        FocusButton("Sign out of Plex", { vm.plex.signOut() }, Modifier.fillMaxWidth(), subtitle = "Signed in as ${account.user}")
    }
}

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
        TvTextField(text, { text = it }, field, KeyboardType.Uri, onSubmit = { vm.plex.addServer(text) }, placeholder = "192.168.1.10")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FocusButton(if (state.running) "Connecting…" else "Connect", { vm.plex.addServer(text) }, enabled = !state.running && text.isNotBlank())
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

// ---------------------------------------------------------------------------------- server home

@Composable
fun PlexHomeScreen(vm: AppViewModel) {
    val server by vm.plex.server.collectAsState()
    val home by vm.plex.home.collectAsState()
    val account by vm.plex.accountState.collectAsState()
    val srv = server ?: return
    val first = remember { FocusRequester() }
    InitialFocus(first, srv.machineId)
    val now = rememberNow(home.loading)
    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 20.dp)) {
        ScreenTitle(
            srv.name,
            listOfNotNull(
                account.user?.let { "Signed in as $it" } ?: "Not signed in",
                "connected via ${srv.connection.label}",
                srv.version.takeIf { it.isNotEmpty() }?.let { "Plex Media Server ${it.substringBefore('-')}" },
            ).joinToString("  ·  "),
        )
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 6.dp, horizontal = 4.dp)) {
                    item { FocusButton("Search", { vm.navigate(Screen.PlexSearch) }, Modifier.focusRequester(first)) }
                    home.sections.filter { it.supported }.forEach { sec ->
                        item {
                            FocusButton(sec.title, { vm.plex.openBrowse("/library/sections/${sec.key}/all", sec.title, sec.key) }, subtitle = if (sec.type == "show") "TV" else "Films")
                        }
                    }
                }
            }
            item {
                when {
                    home.loading -> Note("Loading from the server… %.1f s (each request gives up after %d s)".format((now - home.loadingSinceMs) / 1000.0, PlexController.REQUEST_LIMIT_S))
                    home.error != null -> Column {
                        Text(home.error!!, fontSize = 15.sp, color = Palette.Bad)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 6.dp)) {
                            FocusButton("Retry", { vm.plex.loadHome() })
                            if (!account.signedIn) FocusButton("Sign in to Plex", { vm.plex.startSignIn() })
                        }
                    }
                }
                home.rowProblems.forEach { Note(it, Palette.Warn) }
                val unsupported = home.sections.filterNot { it.supported }
                if (unsupported.isNotEmpty()) Note("Not shown (music and photo libraries aren't supported): ${unsupported.joinToString { it.title }}")
            }
            if (home.continueWatching.isNotEmpty()) item { PlexRow(vm, "Continue watching", home.continueWatching) }
            if (home.recentlyAdded.isNotEmpty()) item { PlexRow(vm, "Recently added", home.recentlyAdded) }
        }
    }
}

@Composable
private fun PlexRow(vm: AppViewModel, title: String, items: List<PlexItem>) {
    val server by vm.plex.server.collectAsState()
    Column {
        SectionTitle(title)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(vertical = 8.dp, horizontal = 6.dp)) {
            itemsIndexed(items, key = { i, it -> "$i:${it.ratingKey}" }) { _, item ->
                PlexCard(
                    server, item, { vm.plex.openItem(item) },
                    subtitle = when (item.type) {
                        "episode" -> listOfNotNull(item.grandparentTitle, item.episodeCode).joinToString(" · ")
                        else -> null
                    },
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------- browse grid

@Composable
fun PlexBrowseScreen(vm: AppViewModel, screen: Screen.PlexBrowse) {
    val all by vm.plex.browse.collectAsState()
    val server by vm.plex.server.collectAsState()
    val st = all[screen.path] ?: return
    val focus = remember(screen.path) { FocusRequester() }
    val restoreIndex = remember(screen.path) { st.focusIndex.coerceIn(0, (st.items.size - 1).coerceAtLeast(0)) }
    val grid = rememberLazyGridState(initialFirstVisibleItemIndex = restoreIndex)
    InitialFocus(focus, screen.path, st.items.isNotEmpty(), st.error != null)
    val now = rememberNow(st.loading)
    val wide = st.items.isNotEmpty() && st.items.all { it.type == "episode" }
    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ScreenTitle(
                screen.title,
                listOfNotNull(
                    if (st.total != null) "${st.items.size} of ${st.total}" else "${st.items.size}",
                    server?.name,
                ).joinToString("  ·  "),
            )
        }
        screen.sectionKey?.let { key ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                val allPath = "/library/sections/$key/all"
                val colPath = "/library/sections/$key/collections"
                FocusButton("All titles", { if (screen.path != allPath) vm.plex.openBrowse(allPath, screen.title, key, replace = true) }, selected = screen.path == allPath)
                FocusButton("Collections", { if (screen.path != colPath) vm.plex.openBrowse(colPath, screen.title, key, replace = true) }, selected = screen.path == colPath)
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(if (wide) 266.dp else 166.dp),
            state = grid,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(8.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            itemsIndexed(st.items, key = { i, it -> "$i:${it.ratingKey}" }) { i, item ->
                PlexCard(
                    server, item, { vm.plex.openItem(item) },
                    modifier = if (i == restoreIndex) Modifier.focusRequester(focus) else Modifier,
                    wide = wide,
                    onFocused = {
                        st.focusIndex = i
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
}

// ---------------------------------------------------------------------------------- detail

@Composable
fun PlexDetailScreen(vm: AppViewModel, screen: Screen.PlexDetail) {
    val all by vm.plex.details.collectAsState()
    val server by vm.plex.server.collectAsState()
    val opening by vm.opening.collectAsState()
    val st = all[screen.ratingKey] ?: return
    val item = st.item
    val focus = remember(screen.ratingKey) { FocusRequester() }
    InitialFocus(focus, screen.ratingKey, item != null, st.error != null)
    val now = rememberNow(st.loading)

    Box(Modifier.fillMaxSize()) {
        PlexArtwork(server, item?.backdropPath, 960, Modifier.fillMaxSize(), alpha = 0.16f)
        Row(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 16.dp), horizontalArrangement = Arrangement.spacedBy(36.dp)) {
            Column(Modifier.width(540.dp).verticalScroll(rememberScrollState())) {
                if (item == null) {
                    when {
                        st.error != null -> {
                            ScreenTitle("Could not load this item")
                            Text(st.error, color = Palette.Bad, fontSize = 15.sp)
                            FocusButton("Retry", { vm.plex.reloadDetail(screen.ratingKey) }, Modifier.padding(top = 8.dp).focusRequester(focus))
                        }
                        else -> {
                            ScreenTitle("Loading…")
                            Note("%.1f s (gives up after %d s)".format((now - st.loadingSinceMs) / 1000.0, PlexController.REQUEST_LIMIT_S))
                        }
                    }
                    return@Column
                }
                if (item.type == "episode") Text(item.grandparentTitle, fontSize = 18.sp, color = Palette.Muted)
                Text(item.title, fontSize = 32.sp, fontWeight = FontWeight.Light, color = Palette.Text)
                Text(
                    listOfNotNull(
                        item.episodeCode?.let { "Season ${item.parentIndex}, episode ${item.index}" },
                        item.year?.toString(),
                        runtime(item.durationMs),
                        item.contentRating.takeIf { it.isNotEmpty() },
                        item.genres.take(3).joinToString(", ").takeIf { it.isNotEmpty() },
                        if (item.watched) "Watched" else null,
                    ).joinToString("  ·  "),
                    fontSize = 14.sp, color = Palette.Muted, modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                )
                if (item.tagline.isNotEmpty()) Text(item.tagline, fontSize = 15.sp, color = Palette.Accent, modifier = Modifier.padding(bottom = 6.dp))
                if (item.summary.isNotEmpty()) Text(item.summary, fontSize = 14.sp, color = Palette.Text, maxLines = 7, overflow = TextOverflow.Ellipsis)
                if (item.directors.isNotEmpty()) Note("Directed by ${item.directors.joinToString(", ")}")

                Spacer(Modifier.height(12.dp))
                val busy = opening != null
                val resume = item.viewOffsetMs?.takeIf { it > 0 && (st.media?.parts?.size ?: 1) == 1 }
                if (resume != null) {
                    FocusButton(
                        if (busy) "Opening…" else "Resume from ${clock(resume)}", { vm.plex.play(screen.ratingKey, fromStart = false) },
                        Modifier.fillMaxWidth().padding(vertical = 3.dp).focusRequester(focus), enabled = !busy,
                    )
                    FocusButton("Play from the beginning", { vm.plex.play(screen.ratingKey, fromStart = true) }, Modifier.fillMaxWidth().padding(vertical = 3.dp), enabled = !busy)
                } else {
                    FocusButton(
                        if (busy) "Opening…" else "Play", { vm.plex.play(screen.ratingKey, fromStart = true) },
                        Modifier.fillMaxWidth().padding(vertical = 3.dp).focusRequester(focus), enabled = !busy,
                    )
                }
                FocusButton(
                    if (item.watched) "Mark as unwatched" else "Mark as watched", { vm.plex.setWatched(screen.ratingKey, !item.watched) },
                    Modifier.fillMaxWidth().padding(vertical = 3.dp),
                )
                FocusButton(
                    "Analyse streams (audio test bench)", { vm.plex.play(screen.ratingKey, fromStart = true, analyse = true) },
                    Modifier.fillMaxWidth().padding(vertical = 3.dp), enabled = !busy,
                    subtitle = "Opens the file and shows what FFmpeg finds; choose an audio output method by hand",
                )
                st.notice?.let { Note(it, if (it.startsWith("Not playable") || "not saved" in it || it.startsWith("Could not")) Palette.Bad else Palette.Accent) }

                if (item.media.size > 1) {
                    SectionTitle("Version")
                    item.media.forEachIndexed { i, m ->
                        FocusButton(m.label, { vm.plex.chooseVersion(screen.ratingKey, i) }, Modifier.fillMaxWidth().padding(vertical = 2.dp), selected = i == st.mediaIndex,
                            subtitle = m.parts.firstOrNull()?.fileName)
                    }
                }
                st.media?.takeIf { it.parts.size > 1 }?.let { m ->
                    SectionTitle("File (this version is split into ${m.parts.size} files)")
                    m.parts.forEachIndexed { i, p ->
                        FocusButton("Part ${i + 1}: ${p.fileName}", { vm.plex.choosePart(screen.ratingKey, i) }, Modifier.fillMaxWidth().padding(vertical = 2.dp), selected = i == st.partIndex,
                            subtitle = listOfNotNull(p.size?.let { formatBytes(it) }, runtime(p.durationMs)).joinToString("  ·  "))
                    }
                    Note("Each part plays on its own; the resume point is not used for split files.")
                }
                val part = st.part
                if (part != null && part.audio.isNotEmpty()) {
                    SectionTitle("Audio")
                    part.audio.forEach { a ->
                        FocusButton(
                            a.label, { vm.plex.chooseAudio(screen.ratingKey, a) }, Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            selected = a.id == st.audio?.id,
                            subtitle = listOfNotNull(
                                a.audioFormat,
                                a.bitrateKbps?.let { "$it kb/s" },
                                if (a.mentionsAtmos) "Atmos named by Plex" else null,
                                if (a.mentionsDtsX) "DTS:X named by Plex" else null,
                                if (a.default) "default" else null,
                            ).joinToString("  ·  "),
                        )
                    }
                }
                if (part != null && part.subtitles.isNotEmpty()) {
                    SectionTitle("Subtitles")
                    Note("Saved to Plex for its other apps. CinemaEngine does not display subtitles yet.", Palette.Warn)
                    FocusButton("Off", { vm.plex.chooseSubtitle(screen.ratingKey, null) }, Modifier.fillMaxWidth().padding(vertical = 2.dp), selected = st.subtitle == null)
                    part.subtitles.forEach { t ->
                        FocusButton(
                            t.label, { vm.plex.chooseSubtitle(screen.ratingKey, t) }, Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            selected = t.id == st.subtitle?.id,
                            subtitle = listOfNotNull(t.codec.uppercase(), if (t.forced) "forced" else null, if (t.index == null) "external file" else null).joinToString("  ·  "),
                        )
                    }
                }
            }
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                OpenStatusPanel(vm)
                if (item != null) PlexTechnicalPanel(st.media, st)
            }
        }
    }
}

@Composable
private fun PlexTechnicalPanel(media: PlexMedia?, st: PlexController.DetailState) {
    val part = st.part
    SectionTitle("Technical (Plex's metadata)")
    if (media == null || part == null) {
        Note("Plex lists no file for this item.", Palette.Warn)
        return
    }
    KeyValue("File", part.fileName)
    KeyValue("Container", part.container.ifEmpty { media.container }.uppercase())
    part.size?.let { KeyValue("Size", formatBytes(it)) }
    media.bitrateKbps?.let { KeyValue("Bitrate", "%.1f Mb/s".format(it / 1000.0)) }
    part.video?.let { v ->
        KeyValue("Video", listOfNotNull(v.codec.uppercase(), v.profile.takeIf { it.isNotEmpty() }, v.bitDepth?.let { "$it-bit" }).joinToString(" "))
        KeyValue("Resolution", listOfNotNull(
            if (v.width != null && v.height != null) "${v.width}x${v.height}" else null,
            v.frameRate?.let { "%.3f fps".format(it) } ?: media.videoFrameRate.takeIf { it.isNotEmpty() },
        ).joinToString(" @ "))
        KeyValue("HDR", v.hdrLabel, if (v.doviProfile == 7 && v.doviElPresent == true) Palette.Warn else Palette.Text)
        if (v.doviProfile == 7) Note("Profile 7 plays as Profile 8.1 (converted RPU) or as the HDR10 base layer; the full enhancement layer can't be reproduced on this device.")
    } ?: KeyValue("Video", media.videoCodec.uppercase().ifEmpty { "none" })
    st.audio?.let { a ->
        KeyValue("Audio (chosen)", listOfNotNull(a.audioFormat, a.samplingRate?.let { "${it / 1000.0} kHz" }).joinToString("  ·  "))
        val obj = listOfNotNull(if (a.mentionsAtmos) "Atmos" else null, if (a.mentionsDtsX) "DTS:X" else null)
        KeyValue("Object audio", if (obj.isEmpty()) "not named by Plex" else "${obj.joinToString(", ")} named by Plex (checked in the bitstream on open)")
    }
    KeyValue("Audio tracks", "${part.audio.size}")
    KeyValue("Subtitle tracks", "${part.subtitles.size}")
    if (st.item?.media?.size ?: 0 > 1) KeyValue("Versions", "${st.item?.media?.size}")
    Spacer(Modifier.height(6.dp))
    Note("Streamed as the original file (Plex part URL, byte ranges). No transcode is ever requested.")
    Note("On opening, FFmpeg analyses the stream itself: Atmos and DTS:X count only when found in the bitstream, and the delivered size is checked against Plex's file record.")
    Note("Audio goes out by Mode D: IEC 61937 bitstream for Dolby and DTS, PCM for AAC and LPCM. Only the Denon's display confirms what arrives.")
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
    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 16.dp)) {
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
        LazyVerticalGrid(
            columns = GridCells.Adaptive(166.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(8.dp),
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
                    )
                }
            }
        }
    }
}
