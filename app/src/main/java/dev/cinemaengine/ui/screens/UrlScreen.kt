package dev.cinemaengine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.Note
import dev.cinemaengine.ui.ScreenTitle
import dev.cinemaengine.ui.SectionTitle
import dev.cinemaengine.ui.TvTextField

/** Secondary diagnostic path: stream a URL directly, bypassing DLNA discovery and browsing. */
@Composable
fun UrlScreen(vm: AppViewModel) {
    var text by remember { mutableStateOf("http://") }
    val field = remember { FocusRequester() }
    InitialFocus(field, Unit)

    fun submit() {
        val url = text.trim()
        if (url.startsWith("http://") || url.startsWith("https://")) {
            vm.openUrl(url)
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTitle("Direct URL (diagnostic)", "Streams one HTTP/HTTPS URL without DLNA. Use it to separate discovery problems from streaming or audio problems.")
        val openButton = remember { FocusRequester() }
        TvTextField(text, { text = it }, field, KeyboardType.Uri, onSubmit = { submit() }, down = openButton)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FocusButton("Open", { submit() }, Modifier.focusRequester(openButton))
            FocusButton("Cancel", { vm.back() })
        }
        OpenStatusPanel(vm)
        SectionTitle("Notes")
        Note("The server must support byte-range requests. Original-file delivery cannot be verified in advance for a direct URL; the delivery check still compares headers and FFmpeg's analysis.")
        Note("A DLNA resource URL from the diagnostic log can be pasted here to test the same stream outside the browser.")
        Note("Typing on the remote is slow; send a URL from a computer instead:")
        Note("adb shell am start -n <package>/dev.cinemaengine.MainActivity --es url '<url>'")
        Note("URLs are stored encrypted on this device, and tokens are redacted from every log and screen.")
    }
}
