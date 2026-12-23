package dev.cinemaengine.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.unit.dp
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.InitialFocus
import dev.cinemaengine.ui.FocusButton
import dev.cinemaengine.ui.KeyValue
import dev.cinemaengine.ui.Note
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.ScreenTitle
import dev.cinemaengine.ui.SectionTitle

fun formatDuration(us: Long): String {
    if (us < 0) return "unknown"
    val s = us / 1_000_000
    return "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
}

@Composable
fun TracksScreen(vm: AppViewModel) {
    val session by vm.session.collectAsState()
    val info = session?.info
    val first = remember { FocusRequester() }
    InitialFocus(first, info)

    if (info == null) {
        Column(Modifier.padding(48.dp)) {
            ScreenTitle("No source open")
            FocusButton("Back", { vm.back() }, Modifier.focusRequester(first))
        }
        return
    }

    Row(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 32.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
        Column(Modifier.width(400.dp).verticalScroll(rememberScrollState())) {
            ScreenTitle(vm.sourceName)
            val default = info.audio.firstOrNull { it.isDefault } ?: info.audio.firstOrNull()
            // The Player plays films; a sound-only file plays on the audio test bench below.
            if (default != null && info.video.isNotEmpty()) {
                FocusButton(
                    "Play film",
                    { vm.playFilm(default) },
                    Modifier.fillMaxWidth().padding(vertical = 4.dp).focusRequester(first),
                    subtitle = "Full screen, audio: ${default.label} (Mode D)",
                )
                if (default.codecKey.bitstream) {
                    FocusButton(
                        "Play film (audio Mode A)",
                        { vm.playFilm(default, dev.cinemaengine.engine.audio.OutputMode.A_RAW) },
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        subtitle = "Same, with the codec's own AudioTrack encoding (Fire OS packs it for HDMI)",
                    )
                }
                if (info.video.firstOrNull()?.dolbyVisionProfile != null) {
                    FocusButton(
                        "Play film as HDR10 (test)",
                        { vm.playFilm(default, hdr10Only = true) },
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        subtitle = "Dolby Vision off: the HDR10 picture only, to compare with the Dolby Vision version",
                    )
                }
                val match by vm.matchFrameRate.collectAsState()
                FocusButton(
                    "Match frame rate: ${if (match) "On" else "Off"}",
                    { vm.setMatchFrameRate(!match) },
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    subtitle = "Switch the TV to the film's frame rate (e.g. 23.976 Hz) before playback",
                )
                val matchRes by vm.matchResolution.collectAsState()
                FocusButton(
                    "Match resolution: ${if (matchRes) "On" else "Off"}",
                    { vm.setMatchResolution(!matchRes) },
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    subtitle = "Send a 1080p film to the TV as 1080p (the TV upscales); off keeps the current output size",
                )
            }
            SectionTitle("Audio test bench (audio only, choose a method)")
            info.audio.forEachIndexed { i, a ->
                FocusButton(
                    a.label,
                    { vm.selectTrack(a) },
                    Modifier.fillMaxWidth().padding(vertical = 4.dp).then(if (i == 0 && default == null) Modifier.focusRequester(first) else Modifier),
                    subtitle = buildString {
                        append(a.profileName.ifEmpty { a.codecLongName })
                        if (a.bitrateBps > 0) append("  ·  ${a.bitrateBps / 1000} kb/s")
                        append("  ·  ${a.objectAudioEvidence}")
                    },
                )
            }
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            DeliveryPanel(vm)
            SectionTitle("Container (as analysed by FFmpeg)")
            KeyValue("Format", "${info.container} (${info.containerLongName})")
            KeyValue("Duration", formatDuration(info.durationUs))
            KeyValue("Overall bitrate", if (info.bitRate > 0) "${info.bitRate / 1000} kb/s" else "unknown")
            KeyValue("Chapters", info.chapterCount.toString())
            KeyValue("Subtitle tracks", info.subtitleCount.toString())
            KeyValue("Attachments (ignored)", info.attachmentCount.toString())
            info.video.forEach { v ->
                SectionTitle("Video #${v.index}")
                KeyValue("Codec", "${v.codec} ${v.profileName}")
                KeyValue("Resolution", "${v.width}x${v.height} @ ${"%.3f".format(v.frameRate)} fps")
                KeyValue("Pixel format", v.pixelFormat.ifEmpty { "determined by the decoder (step 3)" })
                KeyValue("HDR", v.hdrLabel)
            }
            info.audio.firstOrNull { it.probeError.isNotEmpty() }?.let {
                SectionTitle("Probe warnings")
                info.audio.filter { it.probeError.isNotEmpty() }.forEach { a ->
                    Note("#${a.index}: ${a.probeError}", Palette.Warn)
                }
            }
        }
    }
}
