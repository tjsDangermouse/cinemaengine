package dev.cinemaengine.ui.screens

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.ScreenTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A text in the APK's `licences` assets (LICENSES/ in the repo, see licenceAssets in build.gradle.kts). */
private enum class Licence(val title: String, val covers: String, val file: String) {
    APP("CinemaEngine", "MIT", "CinemaEngine-MIT.txt"),
    COMPONENTS("What the app includes", "Every component and its source", "THIRD_PARTY.md"),
    FFMPEG("FFmpeg", "LGPL 2.1", "LGPL-2.1.txt"),
    APACHE("AndroidX, Media3, Kotlin and others", "Apache 2.0", "Apache-2.0.txt"),
    LLVM("C++ library", "LLVM exception to Apache 2.0", "LLVM-exception.txt"),
    POPPINS("Poppins font", "SIL Open Font License 1.1", "Poppins-OFL.txt"),
}

private fun read(context: Context, l: Licence): List<String> =
    context.assets.open("licences/${l.file}").bufferedReader().use { it.readLines() }

/** The licence texts: the list on the left; Right moves into the text, which Up and Down scroll. */
@Composable
fun LicencesScreen(vm: AppViewModel) {
    val context = LocalContext.current
    val first = remember { FocusRequester() }
    var shown by remember { mutableStateOf(Licence.APP) }
    InitialFocus(first, Unit)
    BackHandler { vm.back() }

    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp)) {
        ScreenTitle("Licences", "Right to read the text, then Up and Down to scroll")
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
            Column(Modifier.width(270.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Licence.entries.forEach { l ->
                    FocusButton(
                        l.title, { shown = l },
                        Modifier.fillMaxWidth().then(if (l == Licence.APP) Modifier.focusRequester(first) else Modifier)
                            .onFocusChanged { if (it.hasFocus) shown = l },
                        selected = l == shown, subtitle = l.covers,
                    )
                }
            }
            key(shown) {
                val lines by produceState(emptyList<String>()) {
                    value = withContext(Dispatchers.IO) { runCatching { read(context, shown) }.getOrElse { listOf("Could not read this licence: ${it.message}") } }
                }
                LicenceText(lines)
            }
        }
    }
}

@Composable
private fun LicenceText(lines: List<String>) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxWidth().fillMaxHeight()
            .border(1.dp, if (focused) Palette.Accent else Color.Transparent, RoundedCornerShape(8.dp))
            .onFocusChanged { focused = it.isFocused }
            .onKeyEvent { e ->
                val step = when (e.key) {
                    Key.DirectionDown -> if (list.canScrollForward) 1 else 0
                    Key.DirectionUp -> if (list.canScrollBackward) -1 else 0
                    else -> return@onKeyEvent false
                }
                // At either end the key is kept too, so the text doesn't lose focus by scrolling.
                if (step != 0 && e.type == KeyEventType.KeyDown) {
                    scope.launch { list.animateScrollBy(step * list.layoutInfo.viewportSize.height * 0.6f) }
                }
                true
            }
            .focusable()
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        items(lines) { Text(it, fontSize = 13.sp, color = Palette.Text) }
    }
}
