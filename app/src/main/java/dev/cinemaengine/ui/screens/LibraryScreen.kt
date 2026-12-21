package dev.cinemaengine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.cinemaengine.provider.MediaEntry
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.Note
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.ScreenTitle
import dev.cinemaengine.ui.SectionTitle

private fun sizeLabel(bytes: Long?): String? = bytes?.let {
    when {
        it >= 1L shl 30 -> "%.1f GB".format(it / (1L shl 30).toDouble())
        it >= 1L shl 20 -> "%.0f MB".format(it / (1L shl 20).toDouble())
        else -> "${it / 1024} KB"
    }
}

@Composable
fun LibraryScreen(vm: AppViewModel) {
    val lib by vm.library.collectAsState()
    val rejection by vm.rejection.collectAsState()
    val state = lib ?: return
    val level = state.current
    val focus = remember(level.containerId) { FocusRequester() }
    InitialFocus(focus, level.containerId, level.entries.isNotEmpty(), level.error != null)
    val now = rememberNow(level.loading)

    Row(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
        Column(Modifier.width(520.dp)) {
            ScreenTitle(level.title, state.path)
            val count = if (level.total > 0) "${level.entries.size} of ${level.total}" else "${level.entries.size}"
            Note("${state.provider.displayName} · $count entries · Back goes up one level")
            LazyColumn(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                itemsIndexed(level.entries, key = { i, e -> "$i:${e.id}" }) { i, e ->
                    val mod = Modifier.fillMaxWidth().padding(vertical = 3.dp).then(if (i == 0) Modifier.focusRequester(focus) else Modifier)
                    when (e) {
                        is MediaEntry.Container -> FocusButton(
                            "▸  ${e.title}", { vm.openContainer(e) }, mod,
                            subtitle = e.childCount?.let { "$it entries" },
                        )
                        is MediaEntry.Item -> {
                            val main = e.resources.maxByOrNull { it.size ?: 0 }
                            FocusButton(
                                e.title, { vm.openItem(e) }, mod, enabled = e.resources.isNotEmpty(),
                                subtitle = listOfNotNull(
                                    e.primaryDuration?.substringBefore('.'),
                                    sizeLabel(main?.size),
                                    main?.mimeType,
                                    "${e.resources.size} resource(s)",
                                ).joinToString("  ·  "),
                            )
                        }
                    }
                }
                item {
                    when {
                        level.loading -> Note(
                            "Loading from server… %.1f s (gives up after 10 s)".format((now - level.loadingSinceMs) / 1000.0),
                        )
                        level.error != null -> Column {
                            Text("Browse failed", color = Palette.Bad, fontSize = 15.sp)
                            Note(level.error)
                            FocusButton("Retry", { vm.loadMore() }, Modifier.padding(top = 4.dp).then(if (level.entries.isEmpty()) Modifier.focusRequester(focus) else Modifier))
                        }
                        level.hasMore -> FocusButton(
                            "Load more (${level.entries.size}${if (level.total > 0) " of ${level.total}" else ""})",
                            { vm.loadMore() }, Modifier.padding(top = 4.dp),
                        )
                        level.entries.isEmpty() -> Note("This folder is empty.")
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            OpenStatusPanel(vm)
            rejection?.let { r ->
                SectionTitle("Not playable")
                Text(r.title, fontSize = 17.sp, color = Palette.Text)
                Text(r.reason, fontSize = 14.sp, color = Palette.Bad)
                SectionTitle("Resources offered by the server")
                r.candidates.forEach { c ->
                    Note("${if (c.accepted) "OK" else "REJECTED"}: ${c.reason}", if (c.accepted) Palette.Text else Palette.Warn)
                    Note("    ${c.resource.protocolInfo.take(120)}  ${sizeLabel(c.resource.size) ?: ""}")
                }
                Note("If Plex only offers converted streams, check Plex Settings > DLNA (direct play) and the DLNA client preferences.")
            }
            SectionTitle("How a stream is chosen")
            Note("The server may list several versions of a film. CinemaEngine rejects anything marked converted (DLNA.ORG_CI=1) or pointing at a transcode URL, then prefers the version the server declares original (CI=0), then the largest file.")
            Note("After opening, FFmpeg analyses the bytes that actually arrive and compares them with what the server advertised.")
        }
    }
}
