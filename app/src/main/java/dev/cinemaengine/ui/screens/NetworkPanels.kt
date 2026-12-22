package dev.cinemaengine.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.cinemaengine.engine.audio.AudioEngine
import dev.cinemaengine.provider.DeliveryCheck
import dev.cinemaengine.ui.AppViewModel
import dev.cinemaengine.ui.KeyValue
import dev.cinemaengine.ui.Note
import dev.cinemaengine.ui.Palette
import dev.cinemaengine.ui.SectionTitle

private fun mbps(bytesPerSecond: Double): String = "%.1f Mb/s".format(bytesPerSecond * 8 / 1_000_000)

/** Where the stream came from and whether it is the original file. */
@Composable
fun DeliveryPanel(vm: AppViewModel) {
    val resolved by vm.resolved.collectAsState()
    val report by vm.delivery.collectAsState()
    val r = resolved ?: return
    SectionTitle("Source delivery")
    KeyValue("Provider", r.providerName)
    val st = report?.status
    KeyValue(
        "Original file", st?.label ?: "-",
        when (st) {
            DeliveryCheck.Status.ORIGINAL_DECLARED, DeliveryCheck.Status.ORIGINAL_MATCHED -> Palette.Good
            DeliveryCheck.Status.UNVERIFIED -> Palette.Warn
            DeliveryCheck.Status.SUSPECT, DeliveryCheck.Status.TRANSCODED -> Palette.Bad
            null -> Palette.Text
        },
    )
    KeyValue("Resource choice", r.evidence.label)
    val rejected = r.candidates.count { !it.accepted }
    if (r.candidates.isNotEmpty()) KeyValue("Resources offered", "${r.candidates.size} (${rejected} rejected as converted/unusable)")
    report?.let { rep ->
        KeyValue("Advertised", rep.advertised.joinToString(", "))
        KeyValue("Delivered", rep.delivered.joinToString(", "))
        rep.findings.forEach { Note(it, if (rep.status == DeliveryCheck.Status.SUSPECT) Palette.Bad else Palette.Muted) }
    }
}

/** Live transport diagnostics: HTTP facts, throughput vs what the file needs, stalls. */
@Composable
fun NetworkPanel(vm: AppViewModel) {
    val net by vm.network.collectAsState()
    val status by vm.status.collectAsState()
    val s = net.stats
    if (s.httpStatus == 0) return
    SectionTitle("Network")
    KeyValue("HTTP", "${s.transport} ${s.httpStatus} · ${s.requests} request(s) · ${s.reconnects} reconnect(s)")
    KeyValue("Content-Type", s.contentType ?: "(none)")
    KeyValue("Content-Length", if (s.contentLength >= 0) "%.2f GB".format(s.contentLength / 1e9) else "unknown (chunked)", if (s.contentLength < 0) Palette.Warn else Palette.Text)
    KeyValue(
        "Range requests", when (s.rangeSupported) { true -> "supported"; false -> "NOT supported"; null -> "unknown" } +
            (s.acceptRanges?.let { " (Accept-Ranges: $it)" } ?: ""),
        if (s.rangeSupported == false) Palette.Bad else Palette.Text,
    )
    s.dlnaContentFeatures?.let { KeyValue("contentFeatures", it.take(90), mono = true) }
    val needed = net.requiredBps.toDouble()
    val keepingUp = needed <= 0 || net.recentBps >= needed * 1.1 || status.state != AudioEngine.State.PLAYING
    KeyValue("Throughput (last 1 s)", mbps(net.recentBps), if (keepingUp) Palette.Text else Palette.Warn)
    KeyValue("Throughput (average)", mbps(net.averageBps))
    if (needed > 0) KeyValue("File bitrate (all streams)", mbps(needed) + "  (the whole file is read, video included)")
    KeyValue("Read stalls (>1 s)", "${s.stalls}, longest ${s.longestReadMs} ms", if (s.stalls > 0) Palette.Warn else Palette.Text)
    KeyValue("Downloaded", "%.1f MB".format(s.bytesRead / 1e6))
    if (status.positionUs >= 0 && status.lastWrittenPtsUs >= 0) {
        val ahead = (status.lastWrittenPtsUs - status.positionUs) / 1000
        KeyValue("Audio buffered ahead", "$ahead ms", if (status.state == AudioEngine.State.PLAYING && ahead < 50) Palette.Warn else Palette.Text)
    }
    s.lastError?.let { Note(it, Palette.Bad) }
}
