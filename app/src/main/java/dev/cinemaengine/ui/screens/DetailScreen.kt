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
import dev.cinemaengine.provider.plex.PlexMedia
import dev.cinemaengine.provider.plex.PlexPart
import dev.cinemaengine.provider.plex.PlexStream
import dev.cinemaengine.provider.plex.formatBytes
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.BadgeRow
import dev.cinemaengine.ui.CinemaIcons
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.HeroBackdrop
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.PillButton
import dev.cinemaengine.ui.PlexController
import dev.cinemaengine.ui.Screen
import dev.cinemaengine.ui.itemMetaLine

private fun clock(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** The side panel that is open on the film page, if any. */
private enum class Sheet { AUDIO, SUBTITLES, VERSION, PART, MORE }

/**
 * A film or episode before playback: full-screen artwork, Play / Resume first, the technical
 * facts that matter for Direct Play on the page, and track, version and test choices in a side panel.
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
        Column(
            Modifier.fillMaxHeight().width(640.dp).padding(start = 64.dp, top = 52.dp, bottom = 28.dp).verticalScroll(rememberScrollState()),
        ) {
            if (item == null) {
                if (st.error != null) {
                    Text("Could not load this item", fontSize = 32.sp, fontWeight = FontWeight.Light, color = Palette.Text)
                    Text(st.error, color = Palette.Bad, fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
                    PillButton("Retry", { vm.plex.reloadDetail(screen.ratingKey) }, Modifier.padding(top = 20.dp).focusRequester(focus), primary = true)
                } else {
                    Text("Loading…", fontSize = 32.sp, fontWeight = FontWeight.Light, color = Palette.Text)
                    Text("%.1f s (gives up after %d s)".format((now - st.loadingSinceMs) / 1000.0, PlexController.REQUEST_LIMIT_S), fontSize = 14.sp, color = Palette.Muted)
                }
                return@Column
            }
            if (item.type == "episode") Text(item.grandparentTitle, fontSize = 18.sp, color = Palette.Accent, maxLines = 1)
            Text(item.title, fontSize = 40.sp, lineHeight = 46.sp, fontWeight = FontWeight.Light, color = Palette.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(itemMetaLine(item).takeIf { it.isNotEmpty() }, if (item.watched) "Watched" else null).joinToString("   ·   "),
                fontSize = 14.sp, color = Palette.Text.copy(alpha = 0.72f), modifier = Modifier.padding(top = 4.dp),
            )
            BadgeRow(detailBadges(st.media, st.part, st.audio), Modifier.padding(top = 12.dp))
            if (item.tagline.isNotEmpty()) {
                Text(item.tagline, fontSize = 15.sp, color = Palette.Accent.copy(alpha = 0.9f), modifier = Modifier.padding(top = 14.dp))
            }
            if (item.summary.isNotEmpty()) {
                Text(
                    item.summary, fontSize = 14.sp, lineHeight = 20.sp, color = Palette.Text.copy(alpha = 0.82f),
                    maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 10.dp),
                )
            }
            if (item.directors.isNotEmpty()) {
                Text("Directed by ${item.directors.joinToString(", ")}", fontSize = 13.sp, color = Palette.Muted, modifier = Modifier.padding(top = 8.dp))
            }

            // ---- actions
            val busy = opening != null
            val resume = item.viewOffsetMs?.takeIf { it > 0 && (st.media?.parts?.size ?: 1) == 1 }
            Row(Modifier.padding(top = 22.dp).focusGroup(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (resume != null) {
                    PillButton(
                        if (busy) "Opening…" else "Resume  ${clock(resume)}", { vm.plex.play(screen.ratingKey, fromStart = false) },
                        Modifier.focusRequester(focus), icon = CinemaIcons.Play, primary = true, enabled = !busy,
                    )
                    PillButton("From the start", { vm.plex.play(screen.ratingKey, fromStart = true) }, enabled = !busy)
                } else {
                    PillButton(
                        if (busy) "Opening…" else "Play", { vm.plex.play(screen.ratingKey, fromStart = true) },
                        Modifier.focusRequester(focus), icon = CinemaIcons.Play, primary = true, enabled = !busy,
                    )
                }
                val part = st.part
                if (part != null && part.audio.size > 1) PillButton("", { sheet = Sheet.AUDIO }, icon = CinemaIcons.Audio)
                if (part != null && part.subtitles.isNotEmpty()) PillButton("", { sheet = Sheet.SUBTITLES }, icon = CinemaIcons.Subtitles)
                PillButton("", { sheet = Sheet.MORE }, icon = CinemaIcons.More)
            }
            // What the remote's choices currently are, so the icons need no labels of their own.
            val choiceLine = listOfNotNull(
                st.audio?.let { "Audio: ${it.label}" },
                st.part?.takeIf { it.subtitles.isNotEmpty() }?.let { "Subtitles: ${st.subtitle?.label ?: "off"}" },
                st.media?.takeIf { (item.media.size) > 1 }?.let { "Version ${st.mediaIndex + 1} of ${item.media.size}" },
            ).joinToString("   ·   ")
            if (choiceLine.isNotEmpty()) Text(choiceLine, fontSize = 13.sp, color = Palette.Muted, maxLines = 2, modifier = Modifier.padding(top = 10.dp))

            opening?.let { o ->
                Text(
                    "Opening the original file and checking its audio…  %.1f s (gives up after %d s)".format((now - o.startedMs) / 1000.0, o.timeoutMs / 1000),
                    fontSize = 14.sp, color = Palette.Text, modifier = Modifier.padding(top = 10.dp),
                )
            }
            openFailure?.let { f ->
                Text("${f.category.label}: ${f.message}", fontSize = 14.sp, color = Palette.Bad, maxLines = 4, modifier = Modifier.padding(top = 10.dp))
            }
            st.notice?.let {
                val bad = it.startsWith("Not playable") || "not saved" in it || it.startsWith("Could not") || it.startsWith("Plex lists no")
                Text(it, fontSize = 14.sp, color = if (bad) Palette.Bad else Palette.Accent, modifier = Modifier.padding(top = 10.dp))
            }
            Spacer(Modifier.height(22.dp))
            TechnicalSummary(st.media, st.part, st.audio, item.media.size)
        }

        sheet?.let { s -> DetailSheet(vm, screen.ratingKey, st, s, onClose = { sheet = null }, onOpen = { sheet = it }) }
    }
}

/** Badges for the chosen version: resolution, HDR, video codec and the chosen audio track. */
private fun detailBadges(media: PlexMedia?, part: PlexPart?, audio: PlexStream?): List<Pair<String, Boolean>> {
    val m = media ?: return emptyList()
    val v = part?.video
    return listOfNotNull(
        when (m.videoResolution.lowercase()) {
            "" -> null
            "4k" -> "4K" to true
            "sd" -> "SD" to false
            else -> "${m.videoResolution}p" to false
        },
        v?.let {
            when {
                it.doviProfile != null -> "Dolby Vision" to true
                it.colorTrc == "smpte2084" -> "HDR10" to true
                it.colorTrc == "arib-std-b67" -> "HLG" to true
                else -> null
            }
        },
        m.videoCodec.uppercase().takeIf { it.isNotEmpty() }?.let { (if (it == "H265") "HEVC" else it) to false },
        audio?.audioFormat?.let { it to false },
        if (audio?.mentionsAtmos == true) "Atmos" to true else null,
        if (audio?.mentionsDtsX == true) "DTS:X" to true else null,
    )
}

/** The facts that decide how the film plays, from Plex's metadata (the engine re-checks on open). */
@Composable
private fun TechnicalSummary(media: PlexMedia?, part: PlexPart?, audio: PlexStream?, versions: Int) {
    if (media == null || part == null) {
        Text("Plex lists no file for this item.", fontSize = 14.sp, color = Palette.Warn)
        return
    }
    val v = part.video
    val rows = listOfNotNull(
        "Video" to (v?.let {
            listOfNotNull(
                it.codec.uppercase().let { c -> if (c == "H265") "HEVC" else c },
                it.profile.takeIf { p -> p.isNotEmpty() },
                it.bitDepth?.let { b -> "$b-bit" },
            ).joinToString(" ")
        } ?: media.videoCodec.uppercase().ifEmpty { "none" }),
        v?.let { "Picture" to listOfNotNull(
            if (it.width != null && it.height != null) "${it.width}×${it.height}" else null,
            it.frameRate?.let { f -> "%.3f fps".format(f) } ?: media.videoFrameRate.takeIf { f -> f.isNotEmpty() },
        ).joinToString("  @  ") },
        v?.let { "HDR" to it.hdrLabel },
        audio?.let { a ->
            "Audio" to listOfNotNull(
                a.audioFormat,
                a.samplingRate?.let { r -> "${r / 1000.0} kHz" },
                a.bitrateKbps?.let { b -> "$b kb/s" },
            ).joinToString("  ·  ")
        },
        audio?.let { a ->
            val obj = listOfNotNull(if (a.mentionsAtmos) "Atmos" else null, if (a.mentionsDtsX) "DTS:X" else null)
            "Object audio" to (if (obj.isEmpty()) "not named by Plex" else "${obj.joinToString(", ")} named by Plex; checked in the bitstream on open")
        },
        "File" to listOfNotNull(
            part.container.ifEmpty { media.container }.uppercase().takeIf { it.isNotEmpty() },
            part.size?.let { formatBytes(it) },
            media.bitrateKbps?.let { "%.1f Mb/s".format(it / 1000.0) },
        ).joinToString("  ·  "),
        "Tracks" to "${part.audio.size} audio  ·  ${part.subtitles.size} subtitle" + if (versions > 1) "  ·  $versions versions" else "",
    )
    Column(
        Modifier.fillMaxWidth()
            .background(Palette.Background.copy(alpha = 0.55f), androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        rows.forEach { (k, value) ->
            Row(Modifier.padding(vertical = 2.dp)) {
                Text(k, fontSize = 13.sp, color = Palette.Muted, modifier = Modifier.width(110.dp))
                Text(
                    value, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = if (k == "HDR" && v?.doviProfile == 7) Palette.Warn else Palette.Text,
                )
            }
        }
        if (v?.doviProfile == 7) {
            Text(
                "Profile 7 plays as Profile 8.1 (converted metadata) or as its HDR10 base layer; the full enhancement layer can't be reproduced on this device.",
                fontSize = 12.sp, color = Palette.Muted, modifier = Modifier.padding(top = 4.dp),
            )
        }
        Text(
            "Direct Play: the original file is streamed, never transcoded. Dolby and DTS go to the receiver as bitstream; only the Denon's display confirms what arrives.",
            fontSize = 12.sp, color = Palette.Muted, modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** Right-hand panel for track, version and test choices. Back closes it. */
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
            Brush.horizontalGradient(0f to Palette.Background.copy(alpha = 0f), 0.45f to Palette.Background.copy(alpha = 0.7f), 0.6f to Palette.Background),
        ),
    ) {
        Column(
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(420.dp)
                .padding(start = 8.dp, end = 48.dp, top = 52.dp, bottom = 28.dp)
                .verticalScroll(rememberScrollState())
                // Focus stays in the panel until Back closes it.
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
                fontSize = 26.sp, fontWeight = FontWeight.Light, color = Palette.Text, modifier = Modifier.padding(bottom = 8.dp),
            )
            var focusTaken = false
            fun firstMod(selected: Boolean = true): Modifier =
                if (!focusTaken && selected) { focusTaken = true; Modifier.focusRequester(first) } else Modifier
            when (sheet) {
                Sheet.AUDIO -> part?.audio?.forEach { a ->
                    val sel = a.id == st.audio?.id
                    FocusButton(
                        a.label, { vm.plex.chooseAudio(rk, a); onClose() }, Modifier.fillMaxWidth().then(firstMod(sel)), selected = sel,
                        subtitle = listOfNotNull(
                            a.audioFormat, a.bitrateKbps?.let { "$it kb/s" },
                            if (a.mentionsAtmos) "Atmos named by Plex" else null, if (a.mentionsDtsX) "DTS:X named by Plex" else null,
                            if (a.default) "default" else null,
                        ).joinToString("  ·  "),
                    )
                }
                Sheet.SUBTITLES -> {
                    Text("Saved to Plex for its other apps. CinemaEngine doesn't show subtitles yet.", fontSize = 13.sp, color = Palette.Warn)
                    FocusButton("Off", { vm.plex.chooseSubtitle(rk, null); onClose() }, Modifier.fillMaxWidth().then(firstMod(st.subtitle == null)), selected = st.subtitle == null)
                    part?.subtitles?.forEach { t ->
                        val sel = t.id == st.subtitle?.id
                        FocusButton(
                            t.label, { vm.plex.chooseSubtitle(rk, t); onClose() }, Modifier.fillMaxWidth().then(firstMod(sel)), selected = sel,
                            subtitle = listOfNotNull(t.codec.uppercase(), if (t.forced) "forced" else null, if (t.index == null) "external file" else null).joinToString("  ·  "),
                        )
                    }
                }
                Sheet.VERSION -> item.media.forEachIndexed { i, m ->
                    val sel = i == st.mediaIndex
                    FocusButton(m.label, { vm.plex.chooseVersion(rk, i); onClose() }, Modifier.fillMaxWidth().then(firstMod(sel)), selected = sel, subtitle = m.parts.firstOrNull()?.fileName)
                }
                Sheet.PART -> {
                    st.media?.parts?.forEachIndexed { i, p ->
                        val sel = i == st.partIndex
                        FocusButton(
                            "Part ${i + 1}: ${p.fileName}", { vm.plex.choosePart(rk, i); onClose() }, Modifier.fillMaxWidth().then(firstMod(sel)), selected = sel,
                            subtitle = listOfNotNull(p.size?.let { formatBytes(it) }).joinToString("  ·  "),
                        )
                    }
                    Text("Each part plays on its own; the resume point is not used for split files.", fontSize = 13.sp, color = Palette.Muted)
                }
                Sheet.MORE -> {
                    if (item.media.size > 1) {
                        FocusButton("Version…", { onOpen(Sheet.VERSION) }, Modifier.fillMaxWidth().then(firstMod()), subtitle = st.media?.label)
                    }
                    st.media?.takeIf { it.parts.size > 1 }?.let { m ->
                        FocusButton("File…", { onOpen(Sheet.PART) }, Modifier.fillMaxWidth().then(firstMod()), subtitle = "This version is split into ${m.parts.size} files")
                    }
                    if (part != null && part.audio.size == 1) {
                        FocusButton("Audio", { onOpen(Sheet.AUDIO) }, Modifier.fillMaxWidth().then(firstMod()), subtitle = part.audio.first().label)
                    }
                    FocusButton(
                        if (item.watched) "Mark as unwatched" else "Mark as watched",
                        { vm.plex.setWatched(rk, !item.watched); onClose() }, Modifier.fillMaxWidth().then(firstMod()),
                    )
                    Text("Diagnostics", fontSize = 14.sp, color = Palette.Muted, modifier = Modifier.padding(top = 12.dp, start = 4.dp))
                    FocusButton(
                        "Analyse streams (audio test bench)", { onClose(); vm.plex.play(rk, fromStart = true, analyse = true) }, Modifier.fillMaxWidth(),
                        enabled = vm.opening.value == null,
                        subtitle = "Opens the file, shows what FFmpeg finds, and lets you choose the audio output method by hand",
                    )
                }
            }
        }
    }
}
