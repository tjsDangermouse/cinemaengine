package dev.cinemaengine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.cinemaengine.engine.audio.AudioCodecKey
import dev.cinemaengine.engine.audio.AudioEncodings
import dev.cinemaengine.engine.audio.Verdict
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.KeyValue
import dev.cinemaengine.ui.Note
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.ScreenTitle
import dev.cinemaengine.ui.SectionTitle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun CapabilitiesScreen(vm: AppViewModel) {
    val report by vm.capabilities.collectAsState()
    val first = remember { FocusRequester() }
    InitialFocus(first, Unit)

    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ScreenTitle("Audio capabilities", "What Fire OS advertises. Advertised is not the same as delivered over HDMI.")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FocusButton("Refresh", { vm.refreshCapabilities() }, Modifier.focusRequester(first))
            FocusButton("Back", { vm.back() })
        }
        val r = report
        if (r == null) {
            Note("Probing…")
            return
        }
        Row(Modifier.fillMaxSize().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
            Column(Modifier.width(430.dp).verticalScroll(rememberScrollState())) {
                SectionTitle("Device")
                r.device.forEach { (k, v) -> KeyValue(k, v) }
                SectionTitle("HDMI sink (ACTION_HDMI_AUDIO_PLUG)")
                KeyValue("Encodings", r.hdmiPlugEncodings?.joinToString() ?: "no sticky broadcast")
                KeyValue("Max channels", r.hdmiPlugMaxChannels?.toString() ?: "unknown")
                SectionTitle("Global settings")
                r.globalSettings.forEach { (k, v) -> KeyValue(k, v ?: "(not set)", mono = true) }
                r.audioManagerProps.forEach { (k, v) -> KeyValue(k, v ?: "-", mono = true) }
                SectionTitle("Output devices")
                r.outputs.forEach { d ->
                    KeyValue("${d.type} #${d.id}", d.name)
                    Note("  encodings: ${d.encodings.joinToString().ifEmpty { "(any)" }}")
                    Note("  channels: ${d.channelCounts.joinToString().ifEmpty { "(any)" }}  rates: ${d.sampleRates.joinToString().ifEmpty { "(any)" }}")
                }
            }
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                SectionTitle("AudioTrack.isDirectPlaybackSupported / getMinBufferSize")
                r.direct.forEach { d ->
                    val color = when (d.directSupported) {
                        true -> Palette.Good
                        false -> Palette.Muted
                        null -> Palette.Warn
                    }
                    KeyValue(
                        d.label,
                        "${if (d.directSupported == true) "direct" else if (d.directSupported == false) "no" else "?"}   minBuf=${d.minBufferSize}   ${AudioEncodings.channelMaskName(d.channelMask)}",
                        color, mono = true,
                    )
                }
                SectionTitle("Platform audio decoders (MediaCodec, for reference)")
                r.audioDecoders.forEach { Note(it) }
            }
        }
    }
}

@Composable
fun ResultsScreen(vm: AppViewModel) {
    val records by vm.store.records.collectAsState()
    val first = remember { FocusRequester() }
    InitialFocus(first, Unit)
    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    Row(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
        Column(Modifier.width(360.dp).verticalScroll(rememberScrollState())) {
            ScreenTitle("Validation results", "Mode D sends Dolby/DTS as Mode B and decodes AAC/LPCM to PCM")
            FocusButton("Export", { vm.exportDiagnostics() }, Modifier.focusRequester(first))
            MessagePanel(vm)
            SectionTitle("Mode B on your Denon")
            AudioCodecKey.entries.filter { it.bitstream }.forEach { k ->
                val r = vm.store.modeBReading(k)
                KeyValue(
                    k.label,
                    when {
                        r == null -> "not yet confirmed"
                        r.verdict == Verdict.PASS -> "confirmed: ${r.receiverFormat.label}"
                        else -> "${r.receiverFormat.label} (${r.verdict.name})"
                    },
                    when {
                        r == null -> Palette.Muted
                        r.verdict == Verdict.PASS -> Palette.Good
                        else -> Palette.Bad
                    },
                )
            }
        }
        LazyColumn(Modifier.fillMaxWidth()) {
            if (records.isEmpty()) item { Note("No results saved yet.") }
            items(records, key = { it.id }) { r ->
                val color = when (r.verdict) {
                    Verdict.PASS -> Palette.Good
                    Verdict.DEGRADED -> Palette.Warn
                    Verdict.FAIL -> Palette.Bad
                }
                Column(Modifier.padding(vertical = 6.dp)) {
                    Text("${r.codecKey.label}  →  ${r.receiverFormat.label}   [${r.verdict.name}]", color = color, fontSize = 15.sp)
                    Note("${fmt.format(Date(r.timeMs))}  ·  ${r.mode.label}  ·  ${r.options.summary(r.mode, r.codecKey)}")
                    Note("${r.encodingName} @ ${r.sampleRate} Hz ${r.channelMaskName}  ·  direct=${r.appDirectSupported}  ·  ${r.appTrackInit}")
                    Note("written ${r.appBytesWritten} B  ·  underruns ${r.appUnderruns}  ·  ${r.appRoutedDevice}")
                    r.appError?.let { Note(it, Palette.Bad) }
                    Note("${r.sourceName}  ·  ${r.streamDescription}")
                    FocusButton("Delete", { vm.deleteResult(r.id) }, Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}

@Composable
fun LogScreen(vm: AppViewModel) {
    val log by DiagnosticsLog.recent.collectAsState()
    val first = remember { FocusRequester() }
    InitialFocus(first, Unit)
    val fmt = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }

    Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp)) {
        ScreenTitle("Diagnostic log", "Full structured log: ${DiagnosticsLog.currentFile?.absolutePath ?: "(not available)"}")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FocusButton("Back", { vm.back() }, Modifier.focusRequester(first))
            FocusButton("Export diagnostics", { vm.exportDiagnostics() })
        }
        MessagePanel(vm)
        LazyColumn(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            items(log.reversed()) { e ->
                FocusableLogLine(
                    "${fmt.format(Date(e.timeMs))} ${e.level.name.first()} [${e.module}] ${e.message}" +
                        if (e.fields.isEmpty()) "" else "  ${e.fields}",
                    when (e.level) {
                        DiagnosticsLog.Level.ERROR -> Palette.Bad
                        DiagnosticsLog.Level.WARN -> Palette.Warn
                        else -> Palette.Text
                    },
                )
            }
        }
    }
}

@Composable
private fun FocusableLogLine(text: String, color: androidx.compose.ui.graphics.Color) {
    // Lines are focusable so the remote can scroll the list; colour marks warnings and errors.
    FocusButton(text, {}, Modifier.fillMaxWidth().padding(vertical = 1.dp), subtitle = null, textColor = color)
}
