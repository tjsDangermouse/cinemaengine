package dev.cinemaengine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.ScreenTitle
import dev.cinemaengine.ui.SectionTitle
import dev.cinemaengine.ui.TvTextField

@Composable
fun AddServerScreen(vm: AppViewModel) {
    var text by remember { mutableStateOf("") }
    val state by vm.addServer.collectAsState()
    val field = remember { FocusRequester() }
    InitialFocus(field, Unit)

    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScreenTitle("Add media server", "Use this when automatic discovery does not find the server.")
        val connectButton = remember { FocusRequester() }
        TvTextField(text, { text = it }, field, KeyboardType.Uri, onSubmit = { vm.addServer(text) }, placeholder = "192.168.1.10", down = connectButton)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FocusButton(if (state.running) "Connecting…" else "Connect", { vm.addServer(text) }, Modifier.focusRequester(connectButton), enabled = !state.running && text.isNotBlank())
            FocusButton("Cancel", { vm.back() })
            FocusButton("Forget added servers", { vm.forgetManualServers() })
        }
        if (state.problems.isNotEmpty()) {
            SectionTitle("Not found")
            state.problems.forEach { Note(it, Palette.Warn) }
        }
        SectionTitle("Accepted forms")
        Note("192.168.1.10               the Plex server's IP (Plex's DLNA server listens on port 32469)")
        Note("192.168.1.10:8200          another DLNA server's IP and port")
        Note("http://192.168.1.10:32469/DeviceDescription.xml   the full device description URL")
        Note("Common description paths are tried in turn. Each attempt has a 4 s timeout and is logged.")
    }
}
