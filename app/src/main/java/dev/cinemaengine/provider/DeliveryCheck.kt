package dev.cinemaengine.provider

import dev.cinemaengine.engine.demux.MediaInfo
import dev.cinemaengine.engine.source.SourceStats

/**
 * After the stream is opened, compares what the server advertised with what actually arrived:
 * HTTP headers and FFmpeg's own analysis of the bytes. Advertised metadata is never trusted alone.
 */
object DeliveryCheck {

    enum class Status(val label: String) {
        ORIGINAL_DECLARED("Original file (declared by server, consistent with delivery)"),
        ORIGINAL_MATCHED("Original file (Plex part: byte size and container match the server's file record)"),
        UNVERIFIED("Original delivery could not be verified"),
        SUSPECT("Delivery differs from what was advertised: possibly converted"),
        TRANSCODED("Server reports the delivered stream as converted"),
    }

    data class Report(val status: Status, val findings: List<String>, val advertised: List<String>, val delivered: List<String>) {
        val blocksPlayback: Boolean get() = status == Status.TRANSCODED
    }

    /** Container family from a MIME type, for comparison with FFmpeg's detected format. */
    fun mimeFamily(mime: String?): String? {
        val m = mime?.lowercase()?.substringBefore(';')?.trim() ?: return null
        return when {
            "matroska" in m || "mkv" in m || m == "video/webm" || m == "audio/webm" -> "matroska"
            m == "video/mp4" || m == "audio/mp4" || "m4v" in m || "m4a" in m || "quicktime" in m -> "mp4"
            "mp2t" in m || "mpeg-tts" in m || "vnd.dlna.mpeg-tts" in m || "m2ts" in m -> "mpegts"
            m == "video/mpeg" || m == "video/mp2p" -> "mpeg"
            "avi" in m || "msvideo" in m -> "avi"
            else -> null
        }
    }

    /** Container family from FFmpeg's demuxer name. */
    fun ffmpegFamily(container: String): String? = when {
        container.startsWith("matroska") -> "matroska"
        container.startsWith("mov") -> "mp4"
        container == "mpegts" -> "mpegts"
        container == "mpeg" -> "mpeg"
        container == "avi" -> "avi"
        else -> null
    }

    fun evaluate(resolved: ResolvedMedia?, http: SourceStats, info: MediaInfo): Report {
        val findings = mutableListOf<String>()
        var suspect = false
        val res = resolved?.resource
        val headerFlags = http.dlnaContentFeatures?.let { DlnaFlags.parse(it) }
        val plexPart = resolved?.evidence == OriginalEvidence.PLEX_PART

        val advertised = buildList {
            if (res != null) {
                if (plexPart) add("Plex file record")
                add("MIME ${res.mimeType}")
                res.size?.let { add("size $it B") }
                res.duration?.let { add("duration $it") }
                res.bitrate?.let { add("bitrate ${it * 8 / 1000} kb/s") }
                res.audioChannels?.let { add("$it audio ch") }
                res.dlna.profile?.let { add("DLNA profile $it") }
                res.dlna.conversionIndicator?.let { add("DLNA.ORG_CI=$it") }
            } else {
                add("(direct URL: nothing advertised)")
            }
        }
        val delivered = buildList {
            add("HTTP ${http.httpStatus}")
            http.contentType?.let { add("Content-Type $it") }
            add(if (http.contentLength >= 0) "Content-Length ${http.contentLength} B" else "no Content-Length")
            add("range " + when (http.rangeSupported) { true -> "supported"; false -> "NOT supported"; null -> "unknown" })
            headerFlags?.conversionIndicator?.let { add("contentFeatures DLNA.ORG_CI=$it") }
            add("FFmpeg: ${info.container}")
            info.video.forEach { add("video ${it.codec} ${it.width}x${it.height}") }
            info.audio.forEach { add("audio #${it.index} ${it.codec} ${it.channels}ch") }
        }

        if (headerFlags?.conversionIndicator == 1) {
            return Report(
                Status.TRANSCODED,
                listOf("The server's contentFeatures.dlna.org header says DLNA.ORG_CI=1 (converted). Rejected: CinemaEngine only plays original streams."),
                advertised, delivered,
            )
        }
        if (http.contentLength < 0) {
            suspect = true
            findings += "No Content-Length: typical of a stream generated on the fly (transcode)."
        }
        if (res?.size != null && res.size > 0 && http.contentLength > 0 && res.size != http.contentLength) {
            suspect = true
            findings += "Delivered size ${http.contentLength} B differs from advertised ${res.size} B."
        }
        val actual = ffmpegFamily(info.container)
        val advertisedFamily = mimeFamily(res?.mimeType)
        if (advertisedFamily != null && actual != null && advertisedFamily != actual) {
            suspect = true
            findings += "Advertised ${res?.mimeType} but FFmpeg found ${info.container}."
        }
        val headerFamily = mimeFamily(http.contentType)
        if (headerFamily != null && actual != null && headerFamily != actual) {
            suspect = true
            findings += "HTTP Content-Type ${http.contentType} but FFmpeg found ${info.container}."
        }
        if (http.rangeSupported == false) findings += "Server does not support byte ranges: seeking will fail."

        val declaredOriginal = res?.dlna?.conversionIndicator == 0 || headerFlags?.conversionIndicator == 0
        // A Plex part is the file itself: the same byte count as the file Plex indexed is the proof.
        val plexMatched = plexPart && res?.size != null && res.size > 0 && http.contentLength == res.size
        val status = when {
            suspect -> Status.SUSPECT
            plexMatched -> Status.ORIGINAL_MATCHED
            declaredOriginal -> Status.ORIGINAL_DECLARED
            else -> Status.UNVERIFIED
        }
        if (status == Status.UNVERIFIED) {
            findings += if (plexPart) "Plex did not record this file's size, so the delivered bytes can't be matched against it."
            else "Neither the resource nor the HTTP response carries DLNA.ORG_CI; size and container are consistent with the advertised file."
        }
        return Report(status, findings, advertised, delivered)
    }
}
