@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.cinemaengine.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.cinemaengine.provider.plex.PlexItem
import dev.cinemaengine.provider.plex.PlexMedia
import dev.cinemaengine.provider.plex.PlexPart
import dev.cinemaengine.provider.plex.PlexStream
import dev.cinemaengine.provider.plex.formatBytes
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.CinemaIcons
import dev.cinemaengine.ui.HeroBackdrop
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.OptionRow
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.PillButton
import dev.cinemaengine.ui.PlexController
import dev.cinemaengine.ui.Screen
import dev.cinemaengine.ui.TechTile
import dev.cinemaengine.ui.TopNav
import dev.cinemaengine.ui.shortDuration

private fun clock(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** The side panel that is open on the film page, if any. */
private enum class Sheet { AUDIO, SUBTITLES, VERSION, PART, MORE }

/**
 * A film or episode before playback, in Home's style: full-screen artwork, a bold title, the
 * year and runtime, the gold technical line, Watch / Resume first, and the technical facts that
 * matter for Direct Play as tiles. Track, version and test choices open in a side panel.
 */
@Composable
fun PlexDetailScreen(vm: AppViewModel, screen: Screen.PlexDetail) {
    val all by vm.plex.details.collectAsState()
    val server by vm.plex.server.collectAsState()
    val opening by vm.opening.collectAsState()
    val openFailure by vm.openFailure.collectAsState()
    val st = all[screen.ratingKey] ?: return
    val item = st.item
    val focus = remember(screen.ratingKey) { FocusRequester() }
    var sheet by remember(screen.ratingKey) { mutableStateOf<Sheet?>(null) }
    InitialFocus(focus, screen.ratingKey, item != null, st.error != null, sheet == null)
    val now = rememberNow(st.loading || opening != null)
    BackHandler(enabled = sheet != null) { sheet = null }

    Box(Modifier.fillMaxSize()) {
        HeroBackdrop(server, item?.backdropPath, Modifier.fillMaxSize())
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            TopNav(vm, null, showTabs = false)
            Column(Modifier.padding(start = ContentStart, end = 48.dp, top = 22.dp, bottom = 28.dp)) {
                if (item == null) {
                    if (st.error != null) {
                        Text("Could not load this title", fontSize = 40.sp, fontWeight = FontWeight.Bold, color = Palette.Text)
                        Text(st.error, color = Palette.Bad, fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
                        PillButton("Retry", { vm.plex.reloadDetail(screen.ratingKey) }, Modifier.padding(top = 20.dp).focusRequester(focus), primary = true)
                    } else {
                        Text("Loading…", fontSize = 40.sp, fontWeight = FontWeight.Bold, color = Palette.Text)
                        Text("%.1f s (gives up after %d s)".format((now - st.loadingSinceMs) / 1000.0, PlexController.REQUEST_LIMIT_S), fontSize = 15.sp, color = Palette.Muted)
                    }
                    return@Column
                }
                Column(Modifier.width(600.dp)) {
                    TitleBlock(item, st)
                    Actions(vm, screen.ratingKey, st, item, busy = opening != null, focus = focus, onSheet = { sheet = it })
                    val problem = openFailure?.let { "${it.category.label}: ${it.message}" }
                    opening?.let { o ->
                        Text(
                            "Opening the original file and checking its audio…  %.0f s (gives up after %d s)".format((now - o.startedMs) / 1000.0, o.timeoutMs / 1000),
                            fontSize = 14.sp, color = Palette.Text, modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    problem?.let { Text(it, fontSize = 14.sp, color = Palette.Bad, maxLines = 4, modifier = Modifier.padding(top = 12.dp)) }
                    st.notice?.let {
                        val bad = it.startsWith("Not playable") || "not saved" in it || it.startsWith("Could not") || it.startsWith("Plex lists no")
                        Text(it, fontSize = 14.sp, color = if (bad) Palette.Bad else Palette.Accent, modifier = Modifier.padding(top = 12.dp))
                    }
                }
                Spacer(Modifier.height(24.dp))
                TechnicalTiles(st.media, st.part, st.audio, item.media.size)
            }
        }
        sheet?.let { s -> DetailSheet(vm, screen.ratingKey, st, s, onClose = { sheet = null }, onOpen = { sheet = it }) }
    }
}

@Composable
private fun TitleBlock(item: PlexItem, st: PlexController.DetailState) {
    if (item.type == "episode") Text(item.grandparentTitle, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = Palette.Accent, maxLines = 1)
    Text(item.title, fontSize = 44.sp, lineHeight = 50.sp, fontWeight = FontWeight.Bold, color = Palette.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
    val meta = listOfNotNull(
        item.episodeCode?.let { "Season ${item.parentIndex}, episode ${item.index}" },
        item.year?.toString().takeIf { item.type != "episode" },
        item.durationMs?.takeIf { it >= 60_000 }?.let { shortDuration(it) },
        item.contentRating.takeIf { it.isNotEmpty() },
        item.genres.take(3).joinToString(", ").takeIf { it.isNotEmpty() },
        if (item.watched) "Watched" else null,
    ).joinToString("  ·  ")
    if (meta.isNotEmpty()) Text(meta, fontSize = 17.sp, color = Palette.Text, modifier = Modifier.padding(top = 2.dp))
    val tech = techLine(st.takeIf { it.full }, st.media)
    if (tech.isNotEmpty()) Text(tech, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Palette.TechLine, modifier = Modifier.padding(top = 4.dp))
    if (item.tagline.isNotEmpty()) {
        Text(item.tagline, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Palette.Text.copy(alpha = 0.9f), modifier = Modifier.padding(top = 12.dp))
    }
    if (item.summary.isNotEmpty()) {
        Text(
            item.summary, fontSize = 15.sp, lineHeight = 21.sp, color = Palette.Text.copy(alpha = 0.92f),
            maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = if (item.tagline.isNotEmpty()) 4.dp else 10.dp),
        )
    }
    if (item.directors.isNotEmpty()) {
        Text("Directed by ${item.directors.joinToString(", ")}", fontSize = 13.sp, color = Palette.Muted, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun Actions(
    vm: AppViewModel,
    rk: String,
    st: PlexController.DetailState,
    item: PlexItem,
    busy: Boolean,
    focus: FocusRequester,
    onSheet: (Sheet) -> Unit,
) {
    val resume = item.viewOffsetMs?.takeIf { it > 0 && (st.media?.parts?.size ?: 1) == 1 }
    val watch = if (item.type == "episode") "Watch episode" else "Watch film"
    Row(Modifier.padding(top = 20.dp).focusGroup(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        if (resume != null) {
            PillButton(
                if (busy) "Opening…" else "Resume from ${clock(resume)}", { vm.plex.play(rk, fromStart = false) },
                Modifier.focusRequester(focus), icon = CinemaIcons.Play, primary = true, enabled = !busy,
            )
            PillButton("From the start", { vm.plex.play(rk, fromStart = true) }, enabled = !busy)
        } else {
            PillButton(
                if (busy) "Opening…" else watch, { vm.plex.play(rk, fromStart = true) },
                Modifier.focusRequester(focus), icon = CinemaIcons.Play, primary = true, enabled = !busy,
            )
        }
        val part = st.part
        if (part != null && part.audio.size > 1) PillButton("Audio", { onSheet(Sheet.AUDIO) }, icon = CinemaIcons.Audio)
        if (part != null && part.subtitles.isNotEmpty()) PillButton("Subtitles", { onSheet(Sheet.SUBTITLES) }, icon = CinemaIcons.Subtitles)
        PillButton("", { onSheet(Sheet.MORE) }, icon = CinemaIcons.More)
    }
    // The current choices, so the buttons need no long labels.
    val choices = listOfNotNull(
        st.audio?.let { "Audio: ${it.label}" },
        st.part?.takeIf { it.subtitles.isNotEmpty() }?.let { "Subtitles: ${st.subtitle?.label ?: "off"}" },
        st.media?.takeIf { item.media.size > 1 }?.let { "Version ${st.mediaIndex + 1} of ${item.media.size}" },
    ).joinToString("   ·   ")
    if (choices.isNotEmpty()) Text(choices, fontSize = 13.sp, color = Palette.Muted, maxLines = 2, modifier = Modifier.padding(top = 12.dp))
}

/** The facts that decide how the film plays, from Plex's metadata (the engine re-checks on open). */
@Composable
private fun TechnicalTiles(media: PlexMedia?, part: PlexPart?, audio: PlexStream?, versions: Int) {
    Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.Bottom) {
        Text("Technical details", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = Palette.Text)
        Text(
            "    Direct Play: the original file, never transcoded",
            fontSize = 13.sp, color = Palette.Muted, modifier = Modifier.padding(bottom = 2.dp),
        )
    }
    if (media == null || part == null) {
        Text("Plex lists no file for this title.", fontSize = 14.sp, color = Palette.Warn)
        return
    }
    val v = part.video
    val tiles = listOfNotNull(
        Triple("Video", v?.let {
            listOfNotNull(
                it.codec.uppercase().let { c -> if (c == "H265") "HEVC" else c },
                it.profile.takeIf { p -> p.isNotEmpty() }?.replaceFirstChar { c -> c.uppercase() },
                it.bitDepth?.let { b -> "$b-bit" },
            ).joinToString(" · ")
        } ?: media.videoCodec.uppercase().ifEmpty { "none" }, false),
        v?.let {
            Triple("Picture", listOfNotNull(
                if (it.width != null && it.height != null) "${it.width}×${it.height}" else null,
                it.frameRate?.let { f -> "%.3f fps".format(f) } ?: media.videoFrameRate.takeIf { f -> f.isNotEmpty() },
            ).joinToString(" · "), false)
        },
        v?.let { Triple("HDR", it.hdrLabel, it.doviProfile == 7) },
        audio?.let { a ->
            Triple("Audio", listOfNotNull(a.audioFormat, a.samplingRate?.let { r -> "${r / 1000.0} kHz" }).joinToString(" · "), false)
        },
        audio?.let { a ->
            val obj = listOfNotNull(if (a.mentionsAtmos) "Dolby Atmos" else null, if (a.mentionsDtsX) "DTS:X" else null)
            Triple("Object audio", if (obj.isEmpty()) "Not named by Plex" else "${obj.joinToString(", ")} (checked on open)", false)
        },
        Triple("File", listOfNotNull(
            part.container.ifEmpty { media.container }.uppercase().takeIf { it.isNotEmpty() },
            part.size?.let { formatBytes(it) },
            media.bitrateKbps?.let { "%.1f Mb/s".format(it / 1000.0) },
        ).joinToString(" · "), false),
        Triple("Tracks", "${part.audio.size} audio · ${part.subtitles.size} subtitle" + if (versions > 1) " · $versions versions" else "", false),
    )
    tiles.chunked(4).forEach { row ->
        Row(
            Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min).padding(bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            row.forEach { (k, value, warn) -> TechTile(k, value, Modifier.weight(1f).fillMaxHeight(), warn) }
            repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
    if (v?.doviProfile == 7) {
        Text(
            "Profile 7 plays as Profile 8.1 (converted metadata) or as its HDR10 base layer; the full enhancement layer can't be reproduced on this device.",
            fontSize = 12.sp, color = Palette.Muted,
        )
    }
}

/** Right-hand panel for track, version and test choices. Back closes it; focus stays inside. */
@Composable
private fun DetailSheet(
    vm: AppViewModel,
    rk: String,
    st: PlexController.DetailState,
    sheet: Sheet,
    onClose: () -> Unit,
    onOpen: (Sheet) -> Unit,
) {
    val item = st.item ?: return
    val part = st.part
    val first = remember(sheet) { FocusRequester() }
    InitialFocus(first, sheet)
    Box(
        Modifier.fillMaxSize().background(
            Brush.horizontalGradient(0f to Palette.Background.copy(alpha = 0f), 0.4f to Palette.Background.copy(alpha = 0.75f), 0.58f to Palette.Background.copy(alpha = 0.97f)),
        ),
    ) {
        Column(
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(430.dp)
                .padding(start = 8.dp, end = 40.dp, top = 40.dp, bottom = 28.dp)
                .verticalScroll(rememberScrollState())
                .focusProperties { exit = { FocusRequester.Cancel } }
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                when (sheet) {
                    Sheet.AUDIO -> "Audio"
                    Sheet.SUBTITLES -> "Subtitles"
                    Sheet.VERSION -> "Version"
                    Sheet.PART -> "File"
                    Sheet.MORE -> "More"
                },
                fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Palette.Text, modifier = Modifier.padding(bottom = 6.dp),
            )
            var focusTaken = false
            fun firstMod(selected: Boolean = true): Modifier =
                if (!focusTaken && selected) { focusTaken = true; Modifier.focusRequester(first) } else Modifier
            when (sheet) {
                Sheet.AUDIO -> part?.audio?.forEach { a ->
                    val sel = a.id == st.audio?.id
                    OptionRow(
                        a.label, { vm.plex.chooseAudio(rk, a); onClose() }, firstMod(sel), selected = sel,
                        subtitle = listOfNotNull(
                            a.audioFormat, a.bitrateKbps?.let { "$it kb/s" },
                            if (a.mentionsAtmos) "Atmos named by Plex" else null, if (a.mentionsDtsX) "DTS:X named by Plex" else null,
                            if (a.default) "default" else null,
                        ).joinToString("  ·  "),
                    )
                }
                Sheet.SUBTITLES -> {
                    Text("Saved to Plex for its other apps. CinemaEngine doesn't show subtitles yet.", fontSize = 13.sp, color = Palette.Warn)
                    OptionRow("Off", { vm.plex.chooseSubtitle(rk, null); onClose() }, firstMod(st.subtitle == null), selected = st.subtitle == null)
                    part?.subtitles?.forEach { t ->
                        val sel = t.id == st.subtitle?.id
                        OptionRow(
                            t.label, { vm.plex.chooseSubtitle(rk, t); onClose() }, firstMod(sel), selected = sel,
                            subtitle = listOfNotNull(t.codec.uppercase(), if (t.forced) "forced" else null, if (t.index == null) "external file" else null).joinToString("  ·  "),
                        )
                    }
                }
                Sheet.VERSION -> item.media.forEachIndexed { i, m ->
                    val sel = i == st.mediaIndex
                    OptionRow(m.label, { vm.plex.chooseVersion(rk, i); onClose() }, firstMod(sel), selected = sel, subtitle = m.parts.firstOrNull()?.fileName)
                }
                Sheet.PART -> {
                    st.media?.parts?.forEachIndexed { i, p ->
                        val sel = i == st.partIndex
                        OptionRow(
                            "Part ${i + 1}: ${p.fileName}", { vm.plex.choosePart(rk, i); onClose() }, firstMod(sel), selected = sel,
                            subtitle = p.size?.let { formatBytes(it) },
                        )
                    }
                    Text("Each part plays on its own; the resume point is not used for split files.", fontSize = 13.sp, color = Palette.Muted)
                }
                Sheet.MORE -> {
                    if (item.media.size > 1) OptionRow("Version", { onOpen(Sheet.VERSION) }, firstMod(), subtitle = st.media?.label)
                    st.media?.takeIf { it.parts.size > 1 }?.let { m ->
                        OptionRow("File", { onOpen(Sheet.PART) }, firstMod(), subtitle = "This version is split into ${m.parts.size} files")
                    }
                    if (part != null && part.audio.size == 1) OptionRow("Audio", { onOpen(Sheet.AUDIO) }, firstMod(), subtitle = part.audio.first().label)
                    OptionRow(
                        if (item.watched) "Mark as unwatched" else "Mark as watched",
                        { vm.plex.setWatched(rk, !item.watched); onClose() }, firstMod(),
                    )
                    Text("Diagnostics", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Palette.Muted, modifier = Modifier.padding(top = 14.dp, start = 4.dp))
                    OptionRow(
                        "Analyse streams (audio test bench)", { onClose(); vm.plex.play(rk, fromStart = true, analyse = true) },
                        enabled = vm.opening.value == null,
                        subtitle = "Opens the file, shows what FFmpeg finds, and lets you choose the audio output method by hand",
                    )
                }
            }
        }
    }
}
