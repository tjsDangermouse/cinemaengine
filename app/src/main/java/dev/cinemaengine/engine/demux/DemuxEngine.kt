package dev.cinemaengine.engine.demux

import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.diagnostics.FailureCategory
import dev.cinemaengine.engine.diagnostics.PlaybackFailure
import dev.cinemaengine.engine.nativebridge.NativeBridge
import dev.cinemaengine.engine.source.MediaSource
import org.json.JSONObject

/** Opens a [MediaSource] and exposes its streams. Replaceable behind this interface. */
interface DemuxEngine {
    sealed interface OpenResult {
        data class Ok(val session: EngineSession) : OpenResult
        data class Failed(val failure: PlaybackFailure) : OpenResult
    }

    /** Blocking; call off the main thread. Fails within [timeoutMs]. */
    fun open(source: MediaSource, timeoutMs: Int): OpenResult
}

/** An opened source: native handle + parsed stream information. */
class EngineSession internal constructor(
    val handle: Long,
    val source: MediaSource,
    val info: MediaInfo,
) : AutoCloseable {
    @Volatile private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        NativeBridge.abort(handle)
        source.abort()
        NativeBridge.close(handle)
        runCatching { source.close() }
    }
}

/** FFmpeg libavformat implementation (native/demux_engine.cpp). */
object FfmpegDemuxEngine : DemuxEngine {
    override fun open(source: MediaSource, timeoutMs: Int): DemuxEngine.OpenResult {
        DiagnosticsLog.i("demux", "Opening source", mapOf("source" to source.description, "timeoutMs" to timeoutMs))
        val started = System.nanoTime()
        val handle = NativeBridge.openSession(source, timeoutMs)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        if (handle == 0L) {
            val err = runCatching { JSONObject(NativeBridge.lastOpenError()) }.getOrNull()
            val category = when (err?.optString("category")) {
                "NETWORK" -> FailureCategory.NETWORK
                "CONTAINER" -> FailureCategory.CONTAINER
                "TIMEOUT" -> FailureCategory.TIMEOUT
                "UNSUPPORTED_MEDIA" -> FailureCategory.UNSUPPORTED_MEDIA
                else -> FailureCategory.INTERNAL
            }
            val failure = PlaybackFailure(category, err?.optString("message") ?: "open failed")
            DiagnosticsLog.e("demux", "Open failed after $elapsedMs ms: $failure")
            runCatching { source.close() }
            return DemuxEngine.OpenResult.Failed(failure)
        }
        val info = MediaInfo.parse(NativeBridge.mediaInfo(handle))
        val readBytes = runCatching { JSONObject(NativeBridge.stats(handle)).optLong("ioBytesRead") }.getOrDefault(-1L)
        DiagnosticsLog.i(
            "demux", "Opened in $elapsedMs ms",
            mapOf(
                "bytesReadDuringOpen" to readBytes,
                "container" to info.container, "durationUs" to info.durationUs,
                "audioStreams" to info.audio.size, "videoStreams" to info.video.size,
                "subtitles" to info.subtitleCount, "attachments" to info.attachmentCount, "chapters" to info.chapterCount,
            ),
        )
        info.audio.forEach { a ->
            DiagnosticsLog.i(
                "demux", "Audio stream ${a.index}",
                mapOf(
                    "codec" to a.codec, "profile" to a.profileName, "key" to a.codecKey.name, "channels" to a.channels,
                    "layout" to a.channelLayout, "sampleRate" to a.sampleRate, "bitrate" to a.bitrateBps,
                    "objectAudio" to a.objectAudioEvidence, "probeError" to a.probeError,
                ),
            )
        }
        return DemuxEngine.OpenResult.Ok(EngineSession(handle, source, info))
    }
}
