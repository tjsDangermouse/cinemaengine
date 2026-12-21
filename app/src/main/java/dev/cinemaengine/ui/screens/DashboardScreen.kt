package dev.cinemaengine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import dev.cinemaengine.engine.audio.AudioEncodings
import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.engine.audio.OutputMode
import dev.cinemaengine.engine.audio.RawChannelConfig
import dev.cinemaengine.engine.audio.ReceiverFormat
import dev.cinemaengine.engine.audio.Verdict
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.KeyValue
import dev.cinemaengine.ui.Note
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.SectionTitle

private fun yesNo(b: Boolean?): String = when (b) {
    true -> "yes"
    false -> "no"
    null -> "unknown"
}

private fun bytes(n: Long): String = when {
    n >= 1L shl 20 -> "%.2f MB".format(n / (1L shl 20).toDouble())
    n >= 1024 -> "%.1f KB".format(n / 1024.0)
    else -> "$n B"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(vm: AppViewModel) {
    val stream by vm.selected.collectAsState()
    val mode by vm.mode.collectAsState()
    val options by vm.options.collectAsState()
    val status by vm.status.collectAsState()
    val receiver by vm.receiver.collectAsState()
    val records by vm.store.records.collectAsState()
    val log by DiagnosticsLog.recent.collectAsState()
    val video by vm.videoDrainStats.collectAsState()
    val a = stream ?: return
    val key = a.codecKey
    val modeBReading = remember(records, key) { vm.store.modeBReading(key) }
    val startFocus = remember { FocusRequester() }
    InitialFocus(startFocus, a)

    val active = status.state == AudioEngine.State.PLAYING || status.state == AudioEngine.State.PAUSED

    Row(Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 24.dp), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
        // ------------------------------------------------------------- controls
        Column(Modifier.width(380.dp).verticalScroll(rememberScrollState())) {
            Text(vm.sourceName, fontSize = 18.sp, color = Palette.Text, maxLines = 2)
            Text(a.label, fontSize = 13.sp, color = Palette.Muted)

            SectionTitle("Transport")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FocusButton(if (active) "Restart output" else "Start", { vm.start() }, Modifier.focusRequester(startFocus))
                FocusButton("Stop", { vm.stop() }, enabled = active)
                FocusButton(if (status.state == AudioEngine.State.PAUSED) "Resume" else "Pause", { vm.pauseResume() }, enabled = active)
                FocusButton("-30 s", { vm.seekBy(-30_000_000) }, enabled = active)
                FocusButton("+60 s", { vm.seekBy(60_000_000) }, enabled = active)
                FocusButton("+10 min", { vm.seekBy(600_000_000) }, enabled = active)
                FocusButton("From start", { vm.restartFromBeginning() }, enabled = active)
            }

            SectionTitle("Output method")
            OutputMode.entries.forEach { m ->
                val sub = when (m) {
                    OutputMode.A_RAW -> "AudioTrack with the codec's own ENCODING_*"
                    OutputMode.B_IEC61937 -> "ENCODING_IEC61937 bursts (FFmpeg spdif muxer)"
                    OutputMode.C_PCM -> if (key.bitstream) "Diagnostic only: decodes ${key.label}" else "Normal path for ${key.label}"
                    OutputMode.D_AUTO ->
                        if (key.bitstream) "Sends ${key.label} as IEC 61937 (Mode B)"
                        else "Decodes ${key.label} to PCM by design"
                }
                FocusButton(m.label, { vm.setMode(m) }, Modifier.fillMaxWidth().padding(vertical = 3.dp), selected = mode == m, subtitle = sub)
            }
            if (key.bitstream) {
                val r = modeBReading
                when {
                    r == null -> Note("Mode B not yet confirmed on your Denon for ${key.label}", Palette.Warn)
                    r.verdict == Verdict.PASS -> Note("Mode B confirmed on your Denon: ${r.receiverFormat.label}", Palette.Good)
                    else -> Note("Last Mode B reading for ${key.label}: ${r.receiverFormat.label} (${r.verdict.name})", Palette.Bad)
                }
            }

            if (key.bitstream && (mode == OutputMode.A_RAW || mode == OutputMode.B_IEC61937)) {
                SectionTitle("Variant")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (mode == OutputMode.A_RAW) {
                        RawChannelConfig.entries.forEach { c ->
                            FocusButton(c.label, { vm.updateOptions { it.copy(rawChannelConfig = c) } }, selected = options.rawChannelConfig == c)
                        }
                        if (key == dev.cinemaengine.engine.audio.AudioCodecKey.EAC3_JOC) {
                            FocusButton("E_AC3_JOC", { vm.updateOptions { it.copy(useJocEncoding = true) } }, selected = options.useJocEncoding)
                            FocusButton("E_AC3", { vm.updateOptions { it.copy(useJocEncoding = false) } }, selected = !options.useJocEncoding)
                        }
                        if (key.isTrueHd) {
                            listOf(8, 16, 24).forEach { n ->
                                FocusButton("TrueHD x$n", { vm.updateOptions { it.copy(truehdChunk = n) } }, selected = options.truehdChunk == n)
                            }
                        }
                    }
                    if (key.isDtsHd) {
                        FocusButton("Full DTS-HD", { vm.updateOptions { it.copy(dtsCoreOnly = false) } }, selected = !options.dtsCoreOnly)
                        FocusButton("DTS core only (explicit)", { vm.updateOptions { it.copy(dtsCoreOnly = true) } }, selected = options.dtsCoreOnly)
                    }
                }
            }

            val pcmPath = mode == OutputMode.C_PCM || (mode == OutputMode.D_AUTO && !key.bitstream)
            if (pcmPath) {
                SectionTitle("PCM format")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FocusButton("Float32 (exact for 24-bit)", { vm.updateOptions { it.copy(pcmFloat = true) } }, selected = options.pcmFloat)
                    FocusButton("16-bit", { vm.updateOptions { it.copy(pcmFloat = false) } }, selected = !options.pcmFloat)
                }
            }

            SectionTitle("What does the Denon show?")
            Note("Read it from the Denon's Info / input signal display while audio is playing.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ReceiverFormat.entries.forEach { r ->
                    FocusButton(r.label, { vm.setReceiver(r) }, selected = receiver == r)
                }
            }
            receiver?.let { r ->
                val v = Verdict.of(key, r)
                Text(
                    v.label, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp),
                    color = when (v) {
                        Verdict.PASS -> Palette.Good
                        Verdict.DEGRADED -> Palette.Warn
                        Verdict.FAIL -> Palette.Bad
                    },
                )
            }
            FocusButton(
                "Save result", { vm.saveResult() }, Modifier.padding(top = 8.dp),
                enabled = receiver != null && status.plan != null,
                subtitle = "Stores app state + your Denon reading for ${key.label}",
            )
            MessagePanel(vm)
        }

        // ------------------------------------------------------------- diagnostics
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            SectionTitle("Source")
            KeyValue("File", vm.sourceName)
            KeyValue("Codec", "${a.codec} · ${a.profileName.ifEmpty { a.codecLongName }}")
            KeyValue("Classified as", key.label)
            KeyValue("Channels", "${a.channels} (${a.channelLayout.ifEmpty { "?" }})" + if (a.decodedChannels > 0) "  decoded: ${a.decodedChannels} ${a.decodedLayout}" else "")
            KeyValue("Sample rate", "${a.sampleRate} Hz" + if (a.bitsPerRawSample > 0) "  ${a.bitsPerRawSample}-bit" else "")
            KeyValue("Bitrate", if (a.bitrateBps > 0) "${a.bitrateBps / 1000} kb/s (${a.bitrateSource})" else "unknown")
            KeyValue("Atmos / DTS:X", a.objectAudioEvidence, if (a.atmos || a.dtsX) Palette.Good else Palette.Text)
            KeyValue("Expected on Denon", key.expected.joinToString(" / ") { it.label })

            DeliveryPanel(vm)
            NetworkPanel(vm)

            SectionTitle("Output (app state, not HDMI proof)")
            val plan = status.plan
            KeyValue("State", status.state.name, when (status.state) {
                AudioEngine.State.PLAYING -> Palette.Good
                AudioEngine.State.FAILED -> Palette.Bad
                else -> Palette.Text
            })
            KeyValue("Requested method", plan?.mode?.label ?: mode.label)
            KeyValue("Requested encoding", plan?.let { "${it.encodingName} @ ${it.sampleRate} Hz ${AudioEncodings.channelMaskName(it.channelMask)}" } ?: "-", mono = true)
            KeyValue("Variant", plan?.options?.summary(plan.mode, key) ?: "-")
            KeyValue("Native packetizer", status.nativeDescription.ifEmpty { "-" })
            KeyValue("isDirectPlaybackSupported", yesNo(status.directSupported), if (status.directSupported == false) Palette.Warn else Palette.Text)
            KeyValue("AudioTrack init", status.trackInit, if (status.trackInit.startsWith("FAILED")) Palette.Bad else Palette.Text)
            KeyValue("Routed device", status.routedDevice.ifEmpty { "-" } + if (status.routingChanges > 0) "  (${status.routingChanges} changes)" else "")
            KeyValue("Bytes written", "${bytes(status.bytesWritten)} in ${status.unitsWritten} units", mono = true)
            KeyValue("Position", formatDuration(status.positionUs) + "  (written to ${formatDuration(status.lastWrittenPtsUs)})", mono = true)
            KeyValue("Clock source", "${status.clockSource}  head=${status.headPosition}", mono = true)
            KeyValue("Buffer underruns", status.underruns.toString(), if (status.underruns > 0) Palette.Warn else Palette.Text)
            KeyValue("Write errors / zero writes", "${status.writeErrors} / ${status.zeroWrites}")
            status.nativeStats?.let { ns ->
                val fallbacks = ns.optLong("dtshdCoreFallbackFrames")
                if (key.isDtsHd) KeyValue("DTS-HD frames sent as core", fallbacks.toString(), if (fallbacks > 0) Palette.Bad else Palette.Good)
                if (ns.has("truehdUnitsDroppedBeforeSync")) KeyValue("TrueHD units before sync", ns.optLong("truehdUnitsDroppedBeforeSync").toString())
                if (ns.has("iecBursts")) KeyValue("IEC 61937 bursts", ns.optLong("iecBursts").toString())
                if (ns.has("pcmDecodeErrors")) KeyValue("PCM decode errors", ns.optLong("pcmDecodeErrors").toString())
                KeyValue("Source read", "${bytes(ns.optLong("ioBytesRead"))}, ${ns.optLong("ioErrors")} errors", mono = true)
                ns.optJSONObject("reader")?.let { rd ->
                    SectionTitle("Read-ahead (one reader for audio and video)")
                    KeyValue("Reader", rd.optString("state") + rd.optString("error").let { if (it.isEmpty()) "" else ": $it" },
                        if (rd.optString("error").isNotEmpty()) Palette.Bad else Palette.Text)
                    KeyValue("Audio queued", "%.1f s, %s".format(rd.optDouble("audioQueuedSec"), bytes(rd.optLong("audioQueuedBytes"))), mono = true)
                    if (rd.optInt("videoStream", -1) >= 0) {
                        KeyValue("Video queued", "%.1f s, %s".format(rd.optDouble("videoQueuedSec"), bytes(rd.optLong("videoQueuedBytes"))), mono = true)
                    }
                    KeyValue("Peak queued", "${bytes(rd.optLong("peakQueuedBytes"))} of ${bytes(rd.optLong("softLimitBytes"))}", mono = true)
                    KeyValue("Longest network read", "${rd.optLong("longestReadMs")} ms",
                        if (rd.optLong("longestReadMs") > 1000) Palette.Warn else Palette.Text)
                    KeyValue("Audio waited for data", if (status.starvedMs > 0) "now ${status.starvedMs} ms" else "longest ${status.longestStarvationMs} ms",
                        if (status.starvedMs > 0 || status.longestStarvationMs > 0) Palette.Warn else Palette.Text)
                }
            }
            video?.let { v ->
                SectionTitle("Video packets (demuxed, not decoded yet)")
                KeyValue("Packets", "${v.packets} (${v.keyframes} keyframes), ${bytes(v.bytes)}", mono = true)
                KeyValue("Video bitrate", "%.1f Mb/s".format(v.mbps(System.currentTimeMillis())), mono = true)
                KeyValue("Behind audio clock", "now ${v.lagMs} ms, worst ${v.maxLagMs} ms",
                    if (v.maxLagMs > 500) Palette.Warn else Palette.Text)
                if (v.waitingForDataMs > 0 || v.longestDataWaitMs > 0) {
                    KeyValue("Waited for data", "now ${v.waitingForDataMs} ms, longest ${v.longestDataWaitMs} ms", Palette.Warn)
                }
                v.error?.let { Note("Video packets stopped: $it", Palette.Bad) }
            }
            plan?.notes?.forEach { Note(it, Palette.Warn) }
            status.failure?.let { f ->
                SectionTitle("Error")
                Text(f.category.label, color = Palette.Bad, fontSize = 16.sp)
                Text(f.message, color = Palette.Text, fontSize = 13.sp)
            }

            SectionTitle("Recent log")
            log.takeLast(14).forEach { e ->
                Text(
                    "${e.level.name.first()} [${e.module}] ${e.message}",
                    fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 2,
                    color = when (e.level) {
                        DiagnosticsLog.Level.ERROR -> Palette.Bad
                        DiagnosticsLog.Level.WARN -> Palette.Warn
                        else -> Palette.Muted
                    },
                )
            }
        }
    }
}
