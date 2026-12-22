package dev.cinemaengine.engine.subtitle

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Parses a whole subtitle file served beside the film (Plex's "external" subtitles): SRT,
 * WebVTT and ASS/SSA. Times in the file are from the film's start; [offsetUs] (the container's
 * start time) puts them on the stream clock. The text comes out as ASS event text, like the
 * embedded tracks, so one renderer serves both.
 */
object SubtitleFile {
    class Unsupported(message: String) : Exception(message)

    /** [format]: the codec Plex names ("srt", "vtt"/"webvtt", "ass", "ssa"); null = guess from the text. */
    fun parse(bytes: ByteArray, format: String?, offsetUs: Long = 0): List<SubtitleCue> {
        val text = decode(bytes).replace("\r\n", "\n").replace('\r', '\n')
        val f = format?.lowercase()?.let { if (it == "subrip") "srt" else if (it == "webvtt") "vtt" else it }
            ?: guess(text)
        val cues = when (f) {
            "srt" -> srt(text)
            "vtt" -> vtt(text)
            "ass", "ssa" -> ass(text)
            else -> throw Unsupported("${format ?: "this"} subtitle format isn't supported (SRT, WebVTT and ASS are)")
        }
        return cues.map { it.copy(startUs = it.startUs + offsetUs, endUs = it.endUs + offsetUs) }.sortedBy { it.startUs }
    }

    private fun guess(text: String): String = when {
        text.trimStart().startsWith("WEBVTT") -> "vtt"
        text.contains("[Script Info]") || text.contains("[Events]") -> "ass"
        else -> "srt"
    }

    /** UTF-8 (with or without BOM), UTF-16 with a BOM, else Windows-1252 (common for older SRTs). */
    fun decode(b: ByteArray): String {
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) return String(b, 3, b.size - 3, Charsets.UTF_8)
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b)).toString()
        } catch (_: CharacterCodingException) {
            String(b, Charset.forName("windows-1252"))
        }
    }

    // 00:00:01,600 --> 00:00:04,200 (SRT) or 00:01.600 --> 00:04.200 line:10% (WebVTT)
    private val TIMING = Regex("""^\s*((?:\d+:)?\d{1,2}:\d{1,2}[,.]\d{1,3})\s*-->\s*((?:\d+:)?\d{1,2}:\d{1,2}[,.]\d{1,3})(.*)$""")

    private fun clock(s: String): Long {
        val (hms, frac) = s.replace(',', '.').split('.').let { it[0] to it.getOrElse(1) { "0" } }
        val parts = hms.split(':').map { it.trim().toLong() }
        val secs = parts.fold(0L) { acc, v -> acc * 60 + v }
        val ms = frac.padEnd(3, '0').take(3).toLong()
        return (secs * 1000 + ms) * 1000
    }

    /** SRT/WebVTT markup to ASS tags: <i> and <b> kept, every other tag dropped, entities decoded. */
    private fun htmlToAss(s: String): String = s
        .replace(Regex("(?i)<i>"), "{\\\\i1}").replace(Regex("(?i)</i>"), "{\\\\i0}")
        .replace(Regex("(?i)<b>"), "{\\\\b1}").replace(Regex("(?i)</b>"), "{\\\\b0}")
        .replace(Regex("<[^>]*>"), "")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&quot;", "\"")
        .replace("\n", "\\N")

    private fun blocks(text: String, top: (String) -> Boolean): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        val lines = text.split('\n')
        var i = 0
        while (i < lines.size) {
            val m = TIMING.find(lines[i])
            if (m == null) { i++; continue }
            val body = ArrayList<String>()
            i++
            while (i < lines.size && lines[i].isNotBlank()) {
                // A timing line without the blank line before it starts the next cue.
                if (TIMING.containsMatchIn(lines[i])) break
                body += lines[i]
                i++
            }
            val start = clock(m.groupValues[1])
            val end = clock(m.groupValues[2])
            if (end > start && body.isNotEmpty()) {
                val prefix = if (top(m.groupValues[3])) "{\\an8}" else ""
                out += SubtitleCue(start, end, text = listOf(prefix + htmlToAss(body.joinToString("\n"))))
            }
        }
        return out
    }

    private fun srt(text: String) = blocks(text) { false }

    // WebVTT: "line:0" up to about a third of the screen counts as the top.
    private fun vtt(text: String) = blocks(text.replace(Regex("""(?sm)^NOTE\b.*?(\n\n|\z)"""), "\n")) { settings ->
        Regex("""line:(-?\d+)(%?)""").find(settings)?.let { m ->
            val v = m.groupValues[1].toIntOrNull() ?: return@let false
            if (m.groupValues[2] == "%") v in 0..33 else v in 0..3
        } ?: false
    }

    private fun ass(text: String): List<SubtitleCue> {
        val out = ArrayList<SubtitleCue>()
        var inEvents = false
        var fields = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        for (raw in text.split('\n')) {
            val line = raw.trim()
            if (line.startsWith("[")) { inEvents = line.equals("[Events]", ignoreCase = true); continue }
            if (!inEvents) continue
            if (line.startsWith("Format:", ignoreCase = true)) {
                fields = line.substringAfter(':').split(',').map { it.trim().lowercase() }
                continue
            }
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            val values = line.substringAfter(':').split(',', limit = fields.size).map { it.trim() }
            if (values.size < fields.size) continue
            val get = { name: String -> values.getOrNull(fields.indexOf(name)) }
            val start = get("start")?.let(::assClock) ?: continue
            val end = get("end")?.let(::assClock) ?: continue
            val body = get("text") ?: continue
            if (end > start && body.isNotEmpty()) out += SubtitleCue(start, end, text = listOf(body))
        }
        return out
    }

    // H:MM:SS.cc
    private fun assClock(s: String): Long? = runCatching {
        val (h, m, rest) = s.split(':')
        val (sec, cs) = rest.split('.').let { it[0] to it.getOrElse(1) { "0" } }
        ((h.toLong() * 3600 + m.toLong() * 60 + sec.toLong()) * 1000 + cs.padEnd(2, '0').take(2).toLong() * 10) * 1000
    }.getOrNull()
}
