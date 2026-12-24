@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.cinemaengine.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.runtime.LaunchedEffect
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
import dev.cinemaengine.provider.plex.formatBytes
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.OptionRow
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.PlexController
import dev.cinemaengine.ui.TechTile

private enum class Page { MAIN, AUDIO, SUBTITLES, VERSION, PART }

/** Which page the panel opens on: Home's Version, Audio and Subtitles icons go straight to their list. */
enum class FilmPanelStart { DETAILS, VERSION, AUDIO, SUBTITLES }

/**
 * Home's Details panel for the featured film (there is no separate film page): the technical facts
 * on the left; on the right, version, split files, the watched state and the audio test bench
 * (playing from the start, audio and subtitles have their own icons on the film page). Back goes up one page, then closes; focus stays inside.
 */
@Composable
fun FilmDetailsPanel(vm: AppViewModel, item: PlexItem, start: FilmPanelStart = FilmPanelStart.DETAILS, onClose: () -> Unit) {
    val details by vm.plex.details.collectAsState()
    val opening by vm.opening.collectAsState()
    val rk = item.ratingKey
    LaunchedEffect(rk) { vm.plex.prefetchDetail(item) }
    val st = details[rk]
    // Home's Audio and Subtitles icons open straight on their page: there, a choice or Back closes the panel.
    val home = when (start) {
        FilmPanelStart.VERSION -> Page.VERSION
        FilmPanelStart.AUDIO -> Page.AUDIO
        FilmPanelStart.SUBTITLES -> Page.SUBTITLES
        FilmPanelStart.DETAILS -> Page.MAIN
    }
    val direct = start != FilmPanelStart.DETAILS
    var page by remember(rk, start) { mutableStateOf(home) }
    fun chosen() { if (direct) onClose() else page = Page.MAIN }
    fun up() { if (page != home) page = home else onClose() }
    BackHandler { up() }
    val first = remember(rk, page) { FocusRequester() }
    InitialFocus(first, rk, page, st?.full)

    // From Home's Audio and Subtitles icons only the list shows, in a narrower panel with the film
    // page dimmed beside it; the full Details panel adds the file's facts on the left.
    Box(
        Modifier.fillMaxSize().background(
            if (direct) Brush.horizontalGradient(0f to Palette.Background.copy(alpha = 0.35f), 0.55f to Palette.Background.copy(alpha = 0.97f))
            else Brush.horizontalGradient(0f to Palette.Background.copy(alpha = 0.9f), 0.2f to Palette.Background.copy(alpha = 0.97f)),
        ),
    ) {
        Row(
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(if (direct) 420.dp else 780.dp)
                .padding(start = 8.dp, end = 40.dp, top = 40.dp, bottom = 28.dp),
            horizontalArrangement = Arrangement.spacedBy(32.dp),
        ) {
            // ---- facts
            if (!direct) Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Text(item.title, fontSize = 28.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold, color = Palette.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val tech = techLine(st?.takeIf { it.full }, item.media.firstOrNull())
                if (tech.isNotEmpty()) Text(tech, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Palette.TechLine, modifier = Modifier.padding(top = 2.dp))
                if (item.directors.isNotEmpty() || st?.item?.directors?.isNotEmpty() == true) {
                    Text("Directed by ${(st?.item ?: item).directors.joinToString(", ")}", fontSize = 13.sp, color = Palette.Muted, modifier = Modifier.padding(top = 4.dp))
                }
                Spacer(Modifier.height(14.dp))
                when {
                    st == null || (!st.full && st.error == null) -> Text("Loading the file details…", fontSize = 14.sp, color = Palette.Muted)
                    st.error != null && !st.full -> Text("Could not load the file details: ${st.error}", fontSize = 14.sp, color = Palette.Bad)
                    else -> FactTiles(st)
                }
            }
            // ---- choices
            Column(
                Modifier.width(if (direct) 372.dp else 320.dp).fillMaxHeight().verticalScroll(rememberScrollState())
                    .focusProperties { exit = { FocusRequester.Cancel } }.focusGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                var taken = false
                fun firstMod(selected: Boolean = true): Modifier = if (!taken && selected) { taken = true; Modifier.focusRequester(first) } else Modifier
                val full = st?.takeIf { it.full }
                val part = full?.part
                Text(
                    when (page) {
                        Page.MAIN -> "Details"
                        Page.AUDIO -> "Audio"
                        Page.SUBTITLES -> "Subtitles"
                        Page.VERSION -> "Version"
                        Page.PART -> "File"
                    },
                    fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Palette.Muted, modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
                )
                when (page) {
                    Page.MAIN -> {
                        // Playing from the start, audio and subtitles have their own icons on the film page.
                        val media = full?.item?.media.orEmpty()
                        if (media.size > 1) OptionRow(
                            "Version", { page = Page.VERSION }, firstMod(),
                            subtitle = "${full?.mediaIndex?.plus(1)} of ${media.size}" + if (full?.mediaIndex == full?.bestMediaIndex) " · best quality" else "",
                        )
                        full?.media?.takeIf { it.parts.size > 1 }?.let { m ->
                            OptionRow("File", { page = Page.PART }, firstMod(), subtitle = "Split into ${m.parts.size} files: part ${full.partIndex + 1}")
                        }
                        val watched = (full?.item ?: item).watched
                        OptionRow(if (watched) "Mark as unwatched" else "Mark as watched", { vm.plex.setWatched(rk, !watched) }, firstMod())
                        full?.notice?.let { Text(it, fontSize = 13.sp, color = if ("not saved" in it || it.startsWith("Could not")) Palette.Bad else Palette.Accent) }
                        // The audio test bench is for development: only the debug build offers it.
                        if (dev.cinemaengine.BuildConfig.DEBUG) {
                            Text("Diagnostics", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Palette.Muted, modifier = Modifier.padding(top = 12.dp, start = 4.dp))
                            OptionRow(
                                "Analyse streams", { onClose(); vm.plex.play(rk, fromStart = true, analyse = true) }, firstMod(),
                                enabled = opening == null && full != null,
                                subtitle = "The audio test bench: what FFmpeg finds, and the output method chosen by hand",
                            )
                        }
                    }
                    Page.AUDIO -> if (part == null) {
                        // Something focusable while the tracks load, so the remote stays in the panel.
                        OptionRow(
                            if (st?.error != null) "Could not load the audio tracks" else "Loading the audio tracks…", { up() }, firstMod(),
                            subtitle = st?.error,
                        )
                    } else part.audio.forEach { a ->
                        val sel = a.id == full.audio?.id
                        OptionRow(
                            a.menuName, { vm.plex.chooseAudio(rk, a); chosen() }, firstMod(sel), selected = sel,
                            subtitle = listOfNotNull(
                                dev.cinemaengine.engine.audio.AudioTrackName.extraTitle(a.title, a.menuName), a.bitrateKbps?.let { "$it kb/s" },
                                if (a.mentionsAtmos) "Atmos named by Plex" else null, if (a.mentionsDtsX) "DTS:X named by Plex" else null,
                            ).joinToString("  ·  ").ifEmpty { null },
                        )
                    }
                    Page.SUBTITLES -> if (part == null) {
                        // Something focusable while the tracks load, so the remote stays in the panel.
                        OptionRow(
                            if (st?.error != null) "Could not load the subtitles" else "Loading the subtitles…", { up() }, firstMod(),
                            subtitle = st?.error,
                        )
                    } else {
                        Text("Shown when the film plays, and saved to Plex for its other apps.", fontSize = 12.sp, color = Palette.Muted)
                        OptionRow("Off", { vm.plex.chooseSubtitle(rk, null); chosen() }, firstMod(full.subtitle == null), selected = full.subtitle == null)
                        if (part.subtitles.isEmpty()) Text("This film has no subtitles.", fontSize = 13.sp, color = Palette.Muted)
                        part.subtitles.forEach { t ->
                            val sel = t.id == full.subtitle?.id
                            OptionRow(
                                t.label, { vm.plex.chooseSubtitle(rk, t); chosen() }, firstMod(sel), selected = sel,
                                subtitle = listOfNotNull(t.codec.uppercase(), if (t.forced) "forced" else null, if (t.index == null) "external file" else null).joinToString("  ·  "),
                            )
                        }
                    }
                    Page.VERSION -> if (full == null) {
                        // Something focusable while the versions load, so the remote stays in the panel.
                        OptionRow(
                            if (st?.error != null) "Could not load the versions" else "Loading the versions…", { up() }, firstMod(),
                            subtitle = st?.error,
                        )
                    } else {
                        Text("The best quality is chosen for you; pick another to watch it instead.", fontSize = 12.sp, color = Palette.Muted)
                        val best = full.bestMediaIndex
                        full.item?.media?.forEachIndexed { i, m ->
                            val sel = i == full.mediaIndex
                            // The picture and sound as on the film page, then the file's own facts.
                            val title = techLine(full.copy(mediaIndex = i, partIndex = 0), m).ifEmpty { m.label }
                            OptionRow(
                                title, { vm.plex.chooseVersion(rk, i); chosen() }, firstMod(sel), selected = sel,
                                subtitle = listOfNotNull(
                                    "Best quality".takeIf { i == best },
                                    m.editionTitle.takeIf { it.isNotEmpty() },
                                    m.container.uppercase().takeIf { it.isNotEmpty() },
                                    m.totalSize?.let { formatBytes(it) },
                                    m.bitrateKbps?.let { "%.1f Mb/s".format(it / 1000.0) },
                                    if (m.parts.size > 1) "${m.parts.size} files" else null,
                                ).joinToString("  ·  ") + (m.parts.firstOrNull()?.fileName?.let { "\n$it" } ?: ""),
                            )
                        }
                    }
                    Page.PART -> {
                        full?.media?.parts?.forEachIndexed { i, p ->
                            val sel = i == full.partIndex
                            OptionRow("Part ${i + 1}: ${p.fileName}", { vm.plex.choosePart(rk, i); page = Page.MAIN }, firstMod(sel), selected = sel, subtitle = p.size?.let { formatBytes(it) })
                        }
                        Text("Each part plays on its own; the resume point is not used for split files.", fontSize = 12.sp, color = Palette.Muted)
                    }
                }
            }
        }
    }
}

/** The facts that decide how the film plays, from Plex's metadata (the engine re-checks on open). */
@Composable
private fun FactTiles(st: PlexController.DetailState) {
    val media = st.media
    val part = st.part
    if (media == null || part == null) {
        Text("Plex lists no file for this title.", fontSize = 14.sp, color = Palette.Warn)
        return
    }
    val v = part.video
    val audio = st.audio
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
        audio?.let { a -> Triple("Audio", listOfNotNull(a.audioFormat, a.samplingRate?.let { r -> "${r / 1000.0} kHz" }).joinToString(" · "), false) },
        audio?.let { a ->
            val obj = listOfNotNull(if (a.mentionsAtmos) "Dolby Atmos" else null, if (a.mentionsDtsX) "DTS:X" else null)
            Triple("Object audio", if (obj.isEmpty()) "Not named by Plex" else "${obj.joinToString(", ")} (checked on open)", false)
        },
        Triple("File", listOfNotNull(
            part.container.ifEmpty { media.container }.uppercase().takeIf { it.isNotEmpty() },
            part.size?.let { formatBytes(it) },
            // A word joiner keeps "Mb/s" on one line.
            media.bitrateKbps?.let { "%.1f Mb/\u2060s".format(it / 1000.0) },
        ).joinToString(" · "), false),
        Triple("Tracks", "${part.audio.size} audio · ${part.subtitles.size} subtitle" + if ((st.item?.media?.size ?: 1) > 1) " · ${st.item?.media?.size} versions" else "", false),
    )
    tiles.chunked(2).forEach { row ->
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            row.forEach { (k, value, warn) -> TechTile(k, value, Modifier.weight(1f).fillMaxHeight(), warn) }
            if (row.size == 1) Spacer(Modifier.weight(1f))
        }
    }
    if (v?.doviProfile == 7) {
        Text(
            "Profile 7 plays as Profile 8.1 (converted metadata) or as its HDR10 base layer; the full enhancement layer can't be reproduced on this device.",
            fontSize = 12.sp, color = Palette.Muted,
        )
    }
    Text(
        "Direct Play: the original file is streamed, never transcoded. Dolby and DTS go to the receiver as bitstream; only the Denon's display confirms what arrives.",
        fontSize = 12.sp, lineHeight = 16.sp, color = Palette.Muted, modifier = Modifier.padding(top = 4.dp),
    )
}
