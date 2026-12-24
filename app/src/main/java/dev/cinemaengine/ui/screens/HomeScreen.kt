package dev.cinemaengine.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.alpha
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.cinemaengine.provider.plex.PlexItem
import dev.cinemaengine.provider.plex.PlexMedia
import dev.cinemaengine.provider.plex.PlexServer
import dev.cinemaengine.provider.plex.PlexStream
import dev.cinemaengine.provider.plex.PlexStreamMap
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.CinemaIcons
import dev.cinemaengine.ui.HeroBackdrop
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.LoadingRing
import dev.cinemaengine.ui.NavTab
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.PersonCard
import dev.cinemaengine.ui.PillButton
import dev.cinemaengine.ui.PlexController
import dev.cinemaengine.ui.PosterCard
import dev.cinemaengine.ui.ContinueCard
import dev.cinemaengine.ui.ScreenStart
import dev.cinemaengine.ui.StillCard
import dev.cinemaengine.ui.TopNav
import dev.cinemaengine.ui.shortDuration
import dev.cinemaengine.ui.remainingLine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Left edge of the content on the top-level screens. */
val ContentStart = ScreenStart

/**
 * The app's root: the connected server's home, or the way to connect one. With [featuredKey]
 * (a film chosen anywhere, Home's rows included) it is that film's own page: the same hero and
 * buttons over a full-screen backdrop, then its cast and More like this rows.
 */
@Composable
fun HomeScreen(vm: AppViewModel, featuredKey: String? = null) {
    val server by vm.plex.server.collectAsState()
    val srv = server
    if (srv == null) WelcomeHome(vm) else ServerHome(vm, srv, featuredKey)
}

/**
 * The server's home, laid out like Plex's: the three latest of Continue watching, each a poster
 * with its details and how far it was watched, then Recently added movies and Recently added TV
 * as posters with their titles below. On a film's page ([featuredKey]) the hero is that film, with Watch film
 * and the Version, Audio, Subtitles and Details icons; below them the film's cast and More like this.
 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun ServerHome(vm: AppViewModel, server: PlexServer, featuredKey: String?) {
    val home by vm.plex.home.collectAsState()
    val details by vm.plex.details.collectAsState()
    val opening by vm.opening.collectAsState()
    val openFailure by vm.openFailure.collectAsState()
    val now = rememberNow(home.loading || featuredKey?.let { details[it]?.loading } == true)
    val rows = listOfNotNull(
        // Only the three most recent: they fill the width, each with room for its details.
        home.continueWatching.take(CONTINUE_MAX).takeIf { it.isNotEmpty() }?.let { Triple("Continue watching", it, true) },
        home.recentlyAdded.filter { it.type == "movie" }.takeIf { it.isNotEmpty() }?.let { Triple("Recently added movies", it, false) },
        home.recentlyAdded.filter { it.type != "movie" }.takeIf { it.isNotEmpty() }?.let { Triple("Recently added TV", it, false) },
    )
    val filmPage = featuredKey != null
    // The Continue watching cards show picture and sound tags, which need each file's streams.
    LaunchedEffect(filmPage, home.continueWatching.take(CONTINUE_MAX).map { it.ratingKey }) {
        if (filmPage) return@LaunchedEffect
        delay(500)
        home.continueWatching.take(CONTINUE_MAX).forEach { vm.plex.prefetchDetail(it) }
    }
    // Back from a film's page: the card that opened it, if it is still in its row.
    val spot = remember(server.machineId, featuredKey) { vm.homeSpot.takeIf { !filmPage }.also { if (!filmPage) vm.homeSpot = null } }
    val spotItems = spot?.let { sp -> rows.firstOrNull { it.first == sp.rowTitle }?.second }
    val spotIndex = spot?.let { sp ->
        spotItems?.indexOfFirst { it.ratingKey == sp.ratingKey }?.takeIf { it >= 0 }
            ?: sp.index.takeIf { spotItems != null && it < spotItems.size }
    }
    val spotCard = remember { FocusRequester() }
    val featuredState = featuredKey?.let { details[it] }
    // Only a film's page has a hero; Home is just its rows.
    val hero = if (filmPage) featuredState?.item else null
    var panelFor by remember(featuredKey) { mutableStateOf<PlexItem?>(null) }
    var panelStart by remember(featuredKey) { mutableStateOf(FilmPanelStart.DETAILS) }
    val heroDetail = hero?.let { details[it.ratingKey] }
    // What the film page already had when it opened (usually all of it, fetched while its card had
    // the focus). Only what arrives after that fades in; a page that opens complete doesn't flicker.
    val fullAtOpen = remember(featuredKey) { featuredKey?.let { details[it]?.full } == true }
    val relatedAtOpen = remember(featuredKey) { featuredKey?.let { details[it]?.related } != null }
    // The badges need the file's streams, which lists don't carry: fetch them once the focus rests.
    LaunchedEffect(hero?.ratingKey) {
        val h = hero ?: return@LaunchedEffect
        delay(350)
        vm.plex.prefetchDetail(h)
    }
    val watch = remember { FocusRequester() }
    // Home itself (at launch, or back from another tab or screen) starts on the Home tab.
    val homeTab = remember { FocusRequester() }
    // Closing a panel puts focus back on the icon that opened it; otherwise Watch film has it.
    val versionIcon = remember { FocusRequester() }
    val audioIcon = remember { FocusRequester() }
    val subtitleIcon = remember { FocusRequester() }
    val infoIcon = remember { FocusRequester() }
    var panelWasOpen by remember(server.machineId, featuredKey) { mutableStateOf(false) }
    val focusTarget = if (!panelWasOpen) (if (spotIndex != null) spotCard else if (filmPage) watch else homeTab) else when (panelStart) {
        FilmPanelStart.VERSION -> versionIcon
        FilmPanelStart.AUDIO -> audioIcon
        FilmPanelStart.SUBTITLES -> subtitleIcon
        FilmPanelStart.DETAILS -> infoIcon
    }
    fun openPanel(item: PlexItem, start: FilmPanelStart) {
        panelStart = start
        panelWasOpen = true
        panelFor = item
    }
    // opening == null is a key so focus comes back to the buttons if the film fails to open.
    InitialFocus(focusTarget, server.machineId, featuredKey, hero != null, spotIndex, home.error != null, panelFor == null, opening == null)
    val list = androidx.compose.foundation.lazy.rememberLazyListState(spot?.listIndex ?: 0, spot?.listOffset ?: 0)
    val rowStates = rows.associate { (title, _, _) ->
        title to androidx.compose.runtime.key(title) {
            androidx.compose.foundation.lazy.rememberLazyListState(
                spot?.takeIf { it.rowTitle == title }?.rowIndex ?: 0, spot?.takeIf { it.rowTitle == title }?.rowOffset ?: 0,
            )
        }
    }
    // Choosing a card opens the film's own page (a show or season opens its episodes); Back returns to the card.
    fun feature(item: PlexItem, rowTitle: String, index: Int) {
        val row = rowStates[rowTitle]
        vm.homeSpot = AppViewModel.HomeSpot(
            rowTitle, item.ratingKey, index, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset,
            row?.firstVisibleItemIndex ?: 0, row?.firstVisibleItemScrollOffset ?: 0,
        )
        vm.plex.openItem(item)
    }

    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val screenWidth = maxWidth
        if (filmPage) HeroBackdrop(server, hero?.backdropPath, Modifier.fillMaxSize())
        else Box(Modifier.fillMaxSize().background(HomeBackground))
        // The tab bar stays put; only the hero and the rows below it scroll.
        Column(Modifier.fillMaxSize()) {
        TopNav(vm, if (filmPage) null else NavTab.HOME, selectedFocus = homeTab) // a film page belongs to no tab
        // On a TV, Compose scrolls a list so the focused control sits a third of the way down ("pivot"),
        // which pushed the film page's title off the top. The film page scrolls only as far as it must,
        // keeping a margin round the focused card (see filmPageScroll), and returns to the top whenever
        // the focus is back on the buttons. The rows keep the TV behaviour.
        val tvScroll = LocalBringIntoViewSpec.current
        val scope = rememberCoroutineScope()
        val density = androidx.compose.ui.platform.LocalDensity.current
        val filmScroll = remember(density) { with(density) { filmPageScroll(FilmRowAbove.toPx(), FilmRowBelow.toPx()) } }
        CompositionLocalProvider(LocalBringIntoViewSpec provides if (filmPage) filmScroll else tvScroll) {
        // Home: Up from the first row to the tab bar puts the rows back at the top.
        var rowsHadFocus by remember { mutableStateOf(false) }
        val backToTop = if (filmPage) Modifier else Modifier.onFocusChanged {
            if (rowsHadFocus && !it.hasFocus && opening == null) scope.launch { list.animateScrollToItem(0) }
            rowsHadFocus = it.hasFocus
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).then(backToTop), state = list, contentPadding = PaddingValues(bottom = if (filmPage) 40.dp else 12.dp)) {
            // Home shows this top part only to say it is loading, failed or has nothing to show.
            if (filmPage || rows.isEmpty() || home.error != null) item {
                Column(
                    Modifier
                        .onFocusChanged { if (filmPage && it.hasFocus) scope.launch { list.animateScrollToItem(0) } }
                        .padding(start = ContentStart, top = if (filmPage) 48.dp else 34.dp, end = 48.dp).width(if (filmPage) 600.dp else 560.dp),
                ) {
                    when {
                        hero != null -> {
                            Hero(hero, heroDetail, server, summaryLines = 6, fadeLate = !fullAtOpen)
                            Row(
                                Modifier.padding(top = 20.dp).focusGroup(),
                                horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val resume = hero.viewOffsetMs?.takeIf { it > 0 }
                                PillButton(
                                    when {
                                        opening != null -> "Opening…"
                                        !hero.isPlayable -> "Open"
                                        resume != null -> "Resume"
                                        hero.type == "episode" -> "Watch episode"
                                        else -> "Watch film"
                                    },
                                    { vm.plex.playFromHome(hero) }, Modifier.focusRequester(watch),
                                    icon = CinemaIcons.Play, primary = true, enabled = opening == null,
                                )
                                // A film part-way through can start again from the beginning.
                                if (resume != null && hero.isPlayable) {
                                    PillButton(
                                        "", { vm.plex.playFromHome(hero, fromStart = true) },
                                        icon = CinemaIcons.Restart, compact = true, enabled = opening == null, description = "Play from the start",
                                    )
                                }
                                // Several files for this film: choose which to watch (the best quality is chosen already).
                                if (hero.isPlayable && (heroDetail?.takeIf { it.full }?.item?.media?.size ?: 0) > 1) {
                                    PillButton("", { openPanel(hero, FilmPanelStart.VERSION) }, Modifier.focusRequester(versionIcon), icon = CinemaIcons.Versions, compact = true, description = "Version")
                                }
                                // Choose the soundtrack (and below, the subtitles) before playing: opens the panel on that page.
                                if (hero.isPlayable) {
                                    PillButton("", { openPanel(hero, FilmPanelStart.AUDIO) }, Modifier.focusRequester(audioIcon), icon = CinemaIcons.Audio, compact = true, description = "Audio track")
                                }
                                // Subtitles to show when the film starts; hidden once the file is known to have none.
                                if (hero.isPlayable && heroDetail?.takeIf { it.full }?.part?.subtitles?.isEmpty() != true) {
                                    PillButton("", { openPanel(hero, FilmPanelStart.SUBTITLES) }, Modifier.focusRequester(subtitleIcon), icon = CinemaIcons.Subtitles, compact = true, description = "Subtitles")
                                }
                                PillButton(
                                    "", { if (hero.isPlayable) openPanel(hero, FilmPanelStart.DETAILS) else vm.plex.openItem(hero) }, Modifier.focusRequester(infoIcon),
                                    icon = CinemaIcons.Info, compact = true, description = "Details",
                                )
                            }
                            HeroStatus(openFailure?.let { "${it.category.label}: ${it.message}" } ?: heroDetail?.notice?.takeIf { it.startsWith("Not playable") || it.startsWith("Could not") || it.startsWith("Plex lists no") })
                        }
                        filmPage -> {
                            // The film's metadata hasn't arrived yet (or failed): say which.
                            val st = featuredState
                            if (st?.error != null) {
                                Text(st.error, fontSize = 15.sp, color = Palette.Bad)
                                PillButton("Retry", { vm.plex.reloadDetail(featuredKey!!) }, Modifier.padding(top = 20.dp).focusRequester(watch), primary = true)
                            } else {
                                Text("Loading the film…  %.0f s".format((now - (st?.loadingSinceMs ?: now)) / 1000.0), fontSize = 16.sp, color = Palette.Muted)
                            }
                        }
                        home.loading && home.error == null -> {
                            Text(server.name, fontSize = 40.sp, fontWeight = FontWeight.Bold, color = Palette.Text)
                            Text("Loading the libraries…  %.0f s".format((now - home.loadingSinceMs) / 1000.0), fontSize = 16.sp, color = Palette.Muted)
                        }
                        home.error != null -> {
                            Text(server.name, fontSize = 40.sp, fontWeight = FontWeight.Bold, color = Palette.Text)
                            Text(home.error!!, fontSize = 15.sp, color = Palette.Bad, modifier = Modifier.padding(top = 8.dp))
                            Row(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                PillButton("Retry", { vm.plex.loadHome() }, Modifier.focusRequester(watch), primary = true)
                                PillButton("Settings", { vm.goTo(dev.cinemaengine.ui.Screen.Settings) })
                            }
                        }
                        else -> {
                            Text(server.name, fontSize = 40.sp, fontWeight = FontWeight.Bold, color = Palette.Text)
                            Text("Nothing to continue and nothing recently added.", fontSize = 16.sp, color = Palette.Muted)
                        }
                    }
                }
            }
            // The film page: who is in it, then films like it (the server's related hubs).
            val full = heroDetail?.takeIf { it.full }?.item
            if (filmPage && full != null && full.cast.isNotEmpty()) item(key = "cast") {
                LateFade(!fullAtOpen, Modifier.padding(top = 30.dp)) {
                    Text("Cast", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Palette.Text, modifier = Modifier.padding(start = ContentStart + 2.dp, bottom = 4.dp))
                    CompositionLocalProvider(LocalBringIntoViewSpec provides tvScroll) {
                        LazyRow(contentPadding = PaddingValues(horizontal = ContentStart, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            itemsIndexed(full.cast, key = { i, p -> "$i:${p.name}" }) { _, person -> PersonCard(server, person) }
                        }
                    }
                }
            }
            val related = heroDetail?.related.orEmpty()
            if (filmPage && related.isNotEmpty()) item(key = "related") {
                LateFade(!relatedAtOpen, Modifier.padding(top = 22.dp)) {
                    Text("More like this", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Palette.Text, modifier = Modifier.padding(start = ContentStart + 2.dp, bottom = 4.dp))
                    val gap = 14.dp
                    CompositionLocalProvider(LocalBringIntoViewSpec provides tvScroll) {
                        LazyRow(contentPadding = PaddingValues(horizontal = ContentStart, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(gap)) {
                            itemsIndexed(related, key = { i, it -> "$i:${it.ratingKey}" }) { _, item ->
                                StillCard(server, item, { vm.plex.openItem(item) }, width = (screenWidth - ContentStart * 2 - gap * 3) / 4, onFocused = { vm.plex.warmFilmPage(item) })
                            }
                        }
                    }
                }
            }
            if (!filmPage) rows.forEachIndexed { r, (title, items, progress) ->
                item(key = title) {
                    Column(Modifier.padding(top = if (r == 0) 18.dp else 22.dp)) {
                        RowHeader(title, server.name)
                        // Eight posters fill the width (more scroll); the Continue watching cards are
                        // three across, each a poster of the same size with its details beside it.
                        val gap = 18.dp
                        val posterWidth = (screenWidth - ContentStart * 2 - gap * 7) / 8
                        LazyRow(
                            state = rowStates.getValue(title),
                            contentPadding = PaddingValues(horizontal = ContentStart, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(gap),
                        ) {
                            itemsIndexed(items, key = { i, it -> "$i:${it.ratingKey}" }) { i, item ->
                                val mark = if (spot?.rowTitle == title && spotIndex == i) Modifier.focusRequester(spotCard) else Modifier
                                if (progress) ContinueCard(
                                    server, item, { feature(item, title, i) }, mark,
                                    width = (screenWidth - ContentStart * 2 - gap * (CONTINUE_MAX - 1)) / CONTINUE_MAX, posterWidth = posterWidth,
                                    tags = techTags(details[item.ratingKey]?.takeIf { it.full }, item.media.firstOrNull()),
                                    onFocused = { vm.plex.warmFilmPage(item) },
                                )
                                else PosterCard(server, item, { feature(item, title, i) }, mark, width = posterWidth, onFocused = { vm.plex.warmFilmPage(item) })
                            }
                        }
                    }
                }
            }
            if (!filmPage && home.rowProblems.isNotEmpty()) item {
                Column(Modifier.padding(start = ContentStart, top = 16.dp)) { home.rowProblems.forEach { Text(it, fontSize = 13.sp, color = Palette.Warn) } }
            }
        }
        }
        }
        panelFor?.let { FilmDetailsPanel(vm, it, start = panelStart, onClose = { panelFor = null }) }
        if (opening != null) OpeningCover()
    }
}

/** How many Continue watching cards Home shows: the most recent ones. */
private const val CONTINUE_MAX = 3

/**
 * The film page's scrolling: only as far as needed to show the focused card, like Compose's non-TV
 * default, but with room round it. Scrolled only to its edge, a Cast or More like this card sat
 * flush with the bottom of the screen, where the TV's overscan cut it off (24 Dec). [above] keeps
 * the row's heading in view on the way back up; [below] keeps the card clear of the bottom edge.
 * One request per move (the card's own), so there is no second target to jiggle between.
 */
@OptIn(ExperimentalFoundationApi::class)
private fun filmPageScroll(above: Float, below: Float) = object : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val start = offset - above
        val end = offset + size + below
        return when {
            start >= 0f && end <= containerSize -> 0f // already in view with its margins
            end - start > containerSize -> offset - above // taller than the screen: show its top
            start < 0f -> start
            else -> end - containerSize
        }
    }
}

/** Room above a focused film page card: its row's heading ("Cast", "More like this") and a little more. */
private val FilmRowAbove = 56.dp

/** Room below a focused film page card, clear of the part of the picture a TV may crop. */
private val FilmRowBelow = 56.dp

/**
 * Covers the screen while a film opens: black, with the gold ring turning in the middle, no text.
 * The Player keeps the same cover up until the first picture. It holds the focus so the remote can't move around the page hidden behind it.
 */
@Composable
private fun OpeningCover() {
    val hold = remember { FocusRequester() }
    InitialFocus(hold, Unit)
    Box(
        Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black).focusRequester(hold).focusable(),
        contentAlignment = Alignment.Center,
    ) { LoadingRing() }
}

/** A Home row's heading, as Plex writes it: "CONTINUE WATCHING — Server". */
@Composable
private fun RowHeader(title: String, serverName: String) {
    Row(Modifier.padding(start = ContentStart + 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title.uppercase(), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp, color = Palette.Text, maxLines = 1)
        // A server saved by address has no name worth showing.
        if (serverName.isNotEmpty() && !serverName.contains("://")) {
            Text(" — $serverName", fontSize = 16.sp, color = Palette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Home's background without a hero: a dark, faintly warm wash, lighter at the top. */
private val HomeBackground = androidx.compose.ui.graphics.Brush.verticalGradient(
    0f to androidx.compose.ui.graphics.Color(0xFF1C1915),
    0.55f to androidx.compose.ui.graphics.Color(0xFF12100E),
    1f to Palette.Background,
)

/** The film page's top: title (or its logo), facts, ratings, summary and credits. */
@Composable
private fun Hero(item: PlexItem, detail: PlexController.DetailState?, server: PlexServer, summaryLines: Int = 2, fadeLate: Boolean = false) {
    if (item.type == "episode") {
        Text(item.grandparentTitle, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = Palette.Accent, maxLines = 1)
    }
    TitleLogo(server, item.logo, item.title) {
        Text(item.title, fontSize = 44.sp, lineHeight = 50.sp, fontWeight = FontWeight.Bold, color = Palette.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    val meta = listOfNotNull(
        item.episodeCode,
        item.year?.toString().takeIf { item.type != "episode" },
        item.durationMs?.takeIf { it >= 60_000 }?.let { shortDuration(it) },
        item.contentRating.takeIf { it.isNotEmpty() },
    ).joinToString("  ·  ")
    Row(Modifier.padding(top = 2.dp)) {
        // The watched state first: gold when watched or started, grey when not yet watched.
        val started = remainingLine(item)
        val (state, color) = when {
            started != null -> started to Palette.Accent
            item.watched -> "✓  Watched" to Palette.Accent
            else -> "Not watched" to Palette.Muted
        }
        Text(state, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = color)
        if (meta.isNotEmpty()) Text("  ·  $meta", fontSize = 17.sp, color = Palette.Text)
    }
    // The tags and ratings come with the full metadata. Until it is in, their lines keep their
    // height (drawn invisibly), so the summary and the buttons don't move down when they arrive.
    val full = detail?.full == true
    val waiting = item.isPlayable && !full && detail?.error == null
    val tagsModifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
    when {
        full -> LateFade(fadeLate) { dev.cinemaengine.ui.TechTags(techTags(detail, item.media.firstOrNull()), tagsModifier) }
        waiting -> dev.cinemaengine.ui.TechTags(listOf("4K UHD"), tagsModifier.alpha(0f))
        else -> dev.cinemaengine.ui.TechTags(techTags(null, item.media.firstOrNull()), tagsModifier)
    }
    when {
        // Composed first either as the page opens (ratings in the list entry: no fade) or when the
        // full metadata brings them (a fade if that was after the page opened). Likewise the credits.
        item.ratings.isNotEmpty() -> LateFade(fadeLate && full) { Ratings(item.ratings) }
        waiting -> Box(Modifier.alpha(0f)) { Ratings(listOf(dev.cinemaengine.provider.plex.PlexRating("imdb", false, 8.0, ""))) }
    }
    if (item.summary.isNotEmpty()) {
        Text(
            item.summary, fontSize = 15.sp, lineHeight = 21.sp, color = Palette.Text.copy(alpha = 0.92f),
            maxLines = summaryLines, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp),
        )
    }
    // Writers who also directed are named once: "Written and directed by".
    val both = item.directors.filter { it in item.writers }
    val credits = listOfNotNull(
        both.takeIf { it.isNotEmpty() }?.let { "Written and directed by ${it.joinToString(", ")}" },
        item.directors.filter { it !in both }.takeIf { it.isNotEmpty() }?.let { "Directed by ${it.joinToString(", ")}" },
        item.writers.filter { it !in both }.takeIf { it.isNotEmpty() }?.let { "Written by ${it.take(3).joinToString(", ")}" },
    )
    if (credits.isNotEmpty()) {
        LateFade(fadeLate && full) {
            Text(credits.joinToString("  ·  "), fontSize = 13.sp, color = Palette.Muted, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

/**
 * [content], faded in over [LATE_FADE_MS] when it is composed if [fade] (it arrived after the film
 * page opened), else drawn at once. The fade is read in the draw phase, so nothing recomposes.
 */
@Composable
private fun LateFade(fade: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val alpha = remember { androidx.compose.animation.core.Animatable(if (fade) 0f else 1f) }
    androidx.compose.runtime.LaunchedEffect(Unit) { alpha.animateTo(1f, androidx.compose.animation.core.tween(LATE_FADE_MS)) }
    Column(modifier.graphicsLayer { this.alpha = alpha.value }) { content() }
}

private const val LATE_FADE_MS = 300

/**
 * The film's title logo when Plex has one, else [fallback] (the title as text).
 *
 * With a logo, its box ([modifier]'s size) is kept from the first frame, so nothing below moves when
 * the picture arrives. A logo already in memory (fetched while its card had the focus, see
 * PlexController.warmFilmPage) is drawn at once; one that arrives later fades in. The text stands in,
 * faded in within the same box, only if the logo fails or is still missing after [LOGO_WAIT_MS], and
 * gives way to the logo if that turns up after all. Until 24 Dec the text showed first and the taller
 * logo replaced it a moment later, pushing the page down. Used on the film page and the Player's controls.
 */
@Composable
fun TitleLogo(
    server: PlexServer?,
    logo: String,
    title: String,
    modifier: Modifier = Modifier.padding(top = 4.dp, bottom = 6.dp).height(100.dp).fillMaxWidth(0.85f),
    fallback: @Composable () -> Unit,
) {
    if (logo.isEmpty() || server == null) { fallback(); return }
    val images = dev.cinemaengine.ui.PlexImages
    val key = images.key(server, logo, dev.cinemaengine.ui.TITLE_LOGO_WIDTH_PX, keepAlpha = true)
    // Keyed, so another film's page never starts from the previous film's logo.
    androidx.compose.runtime.key(key) {
        // Gave up: the logo failed (now or earlier in this run) or took longer than LOGO_WAIT_MS.
        var gaveUp by remember { mutableStateOf(images.failed(key)) }
        val bitmap by androidx.compose.runtime.produceState(images.cached(key), key) {
            if (value == null) value = images.load(server, logo, dev.cinemaengine.ui.TITLE_LOGO_WIDTH_PX, keepAlpha = true)
            if (value == null) gaveUp = true
        }
        androidx.compose.runtime.LaunchedEffect(Unit) { delay(LOGO_WAIT_MS); gaveUp = true }
        val showText = bitmap == null && gaveUp
        val logoFade = remember { androidx.compose.animation.core.Animatable(if (bitmap != null) 1f else 0f) }
        androidx.compose.runtime.LaunchedEffect(bitmap != null) {
            if (bitmap != null) logoFade.animateTo(1f, androidx.compose.animation.core.tween(LOGO_FADE_MS))
        }
        Box(modifier, contentAlignment = Alignment.CenterStart) {
            bitmap?.let {
                androidx.compose.foundation.Image(
                    it, contentDescription = title, contentScale = androidx.compose.ui.layout.ContentScale.Fit, alignment = Alignment.CenterStart,
                    modifier = Modifier.fillMaxSize().graphicsLayer { alpha = logoFade.value },
                )
            }
            androidx.compose.animation.AnimatedVisibility(
                showText,
                enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(LOGO_FADE_MS)),
                exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(LOGO_FADE_MS)),
            ) { fallback() }
        }
    }
}

/** How long the film page leaves the logo's box empty for a logo still loading before it shows the title as text. */
private const val LOGO_WAIT_MS = 800L

/** The title logo's fade when it arrives after the page (shorter than the backdrop's, so the title is first). */
private const val LOGO_FADE_MS = 200

/** "IMDb 7.4   Rotten Tomatoes 89%   Audience 71%": the source muted, the score bright. */
@Composable
private fun Ratings(ratings: List<dev.cinemaengine.provider.plex.PlexRating>) {
    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
        ratings.forEach { r ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(r.label, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Palette.Accent)
                Text(r.valueText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Palette.Text, modifier = Modifier.padding(start = 6.dp))
            }
        }
    }
}

@Composable
private fun HeroStatus(problem: String?) {
    problem?.let { Text(it, fontSize = 14.sp, color = Palette.Bad, maxLines = 3, modifier = Modifier.padding(top = 10.dp)) }
}

/** [techTags] as one line: "4K UHD  ·  Dolby Vision  ·  Dolby Atmos" (the version lists). */
fun techLine(detail: PlexController.DetailState?, listMedia: PlexMedia?): String =
    techTags(detail, listMedia).joinToString("  ·  ")

/**
 * The picture and sound a film offers, as tags ("4K UHD", "Dolby Vision", "Dolby Atmos"), from its
 * full metadata when loaded (HDR and object audio need the streams), else from the list summary.
 * [audio] overrides the track Plex has chosen (the Player passes the one actually playing), and
 * [videoSize] the picture size Plex reports (the Player passes the size the engine measured in the file).
 * The resolution tag goes by the picture's real width and height ([PlexMedia.resolutionName]).
 * Atmos and DTS:X are as Plex names them; the engine checks the bitstream on open.
 */
fun techTags(
    detail: PlexController.DetailState?,
    listMedia: PlexMedia?,
    audio: PlexStream? = detail?.audio,
    videoSize: Pair<Int, Int>? = null,
): List<String> {
    val media = detail?.media ?: listMedia ?: return emptyList()
    val video = detail?.part?.video
    val name = videoSize?.let { (w, h) -> PlexMedia.resolutionName(w, h, media.videoResolution) } ?: media.resolution
    val resolution = when (name) {
        "" -> null
        "4K" -> "4K UHD"
        else -> name
    }
    val hdr = video?.let {
        when {
            it.doviProfile != null -> "Dolby Vision"
            it.colorTrc == "smpte2084" -> "HDR10"
            it.colorTrc == "arib-std-b67" -> "HLG"
            else -> null
        }
    }
    val sound = audio?.let { soundName(it) } ?: listOfNotNull(
        when (media.audioCodec.lowercase()) {
            "" -> null
            "truehd" -> "Dolby TrueHD"
            "eac3" -> "Dolby Digital Plus"
            "ac3" -> "Dolby Digital"
            "dca", "dts" -> "DTS"
            "pcm" -> "LPCM"
            else -> media.audioCodec.uppercase()
        },
        media.audioChannels?.let { PlexMedia.channelsLabel(it) },
    ).joinToString(" ").takeIf { it.isNotEmpty() }
    return listOfNotNull(resolution, hdr, sound)
}

private fun soundName(a: PlexStream): String = when {
    a.mentionsAtmos -> "Dolby Atmos"
    a.mentionsDtsX -> "DTS:X"
    else -> {
        val ch = a.audioChannelLayout.substringBefore('(').ifEmpty { a.channels?.let { PlexMedia.channelsLabel(it) } ?: "" }
        val name = when (PlexStreamMap.family(a.codec)) {
            "truehd" -> "Dolby TrueHD"
            "eac3" -> "Dolby Digital Plus"
            "ac3" -> "Dolby Digital"
            "dts" -> if (a.profile.lowercase() == "ma") "DTS-HD MA" else if (a.profile.lowercase() == "hra") "DTS-HD HRA" else "DTS"
            "aac" -> "AAC"
            "pcm" -> "LPCM"
            else -> a.codec.uppercase()
        }
        "$name $ch".trim()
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
    val homeTab = remember { FocusRequester() }
    InitialFocus(homeTab, servers.size, account.signedIn, connect?.running)
    val now = rememberNow(disc.running || connect?.running == true)

    Column(Modifier.fillMaxSize()) {
        TopNav(vm, NavTab.HOME, selectedFocus = homeTab)
        Column(Modifier.padding(start = ContentStart, top = 64.dp, end = 64.dp)) {
            val c = connect
            Text(
                when {
                    c?.running == true -> "Connecting to ${c.serverName}"
                    c?.error != null -> "Could not connect"
                    disc.running -> "Looking for your Plex server"
                    servers.isEmpty() -> "Welcome"
                    else -> "Choose a server"
                },
                fontSize = 44.sp, fontWeight = FontWeight.Bold, color = Palette.Text,
            )
            val status = when {
                c?.running == true -> "Trying its addresses…  %.0f s".format((now - c.startedMs) / 1000.0)
                c?.error != null -> "${c.serverName}: ${c.error} Settings shows each address that was tried."
                disc.running -> "Asking your Plex account and the local network…  %.0f s (up to %d s)".format((now - disc.startedMs) / 1000.0, PlexController.REQUEST_LIMIT_S)
                servers.isEmpty() && !account.signedIn -> "Sign in to Plex to see your servers, or add one by its address."
                servers.isEmpty() -> "No Plex server found on this network or in your account."
                else -> "Your films play from the original files: no transcoding, ever."
            }
            Text(status, fontSize = 16.sp, color = if (c?.error != null) Palette.Warn else Palette.Text.copy(alpha = 0.85f), modifier = Modifier.padding(top = 6.dp).width(640.dp))
            Spacer(Modifier.height(26.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                var focusTaken = false
                fun firstMod(): Modifier = if (!focusTaken) { focusTaken = true; Modifier.focusRequester(first) } else Modifier
                servers.take(3).forEach { r ->
                    PillButton(r.name, { vm.plex.openServer(r) }, firstMod(), icon = CinemaIcons.Play, primary = true, enabled = c?.running != true)
                }
                if (!account.signedIn) PillButton("Sign in to Plex", { vm.plex.startSignIn() }, firstMod(), primary = servers.isEmpty())
                if (servers.isEmpty() && !disc.running) PillButton("Look again", { vm.plex.refreshServers() }, firstMod())
                PillButton("Add server by address", { vm.navigate(dev.cinemaengine.ui.Screen.PlexAddServer) }, firstMod())
            }
            if (!disc.running && disc.summary != null) {
                Text(disc.summary!!, fontSize = 13.sp, color = Palette.Muted, modifier = Modifier.padding(top = 26.dp))
                disc.problems.take(3).forEach { Text(it, fontSize = 13.sp, color = Palette.Warn, maxLines = 2, modifier = Modifier.padding(top = 4.dp).width(820.dp)) }
            }
        }
    }
}
