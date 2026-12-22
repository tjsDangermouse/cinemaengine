package dev.cinemaengine.engine.subtitle

/** A run of subtitle text with one style. */
data class TextRun(val text: String, val italic: Boolean = false, val bold: Boolean = false)

/** One cue's text, ready to draw: runs with `\n` between lines, and where it goes. */
data class StyledSubtitle(val runs: List<TextRun>, val top: Boolean) {
    val plain: String get() = runs.joinToString("") { it.text }
}

/**
 * Reads ASS event text (what FFmpeg's decoders give for SRT, ASS, MP4 and WebVTT subtitles):
 * italic and bold tags are kept, `\an7`-`\an9` (or SSA's `\a5`-`\a7`) put the line at the top,
 * other tags (fonts, colours, positions, karaoke) are dropped, and drawing commands (`\p1`) are
 * skipped, so only words are shown.
 */
object SubtitleText {
    private val TAG = Regex("""\\([a-zA-Z]+)(-?\d*)""")

    fun parse(ass: String): StyledSubtitle {
        val runs = ArrayList<TextRun>()
        var italic = false
        var bold = false
        var drawing = false
        var top = false
        val buf = StringBuilder()
        fun flush() {
            if (buf.isNotEmpty()) {
                runs += TextRun(buf.toString(), italic, bold)
                buf.setLength(0)
            }
        }
        var i = 0
        while (i < ass.length) {
            val ch = ass[i]
            if (ch == '{') {
                val close = ass.indexOf('}', i)
                if (close > i) {
                    flush()
                    for (m in TAG.findAll(ass.substring(i + 1, close))) {
                        val name = m.groupValues[1]
                        val arg = m.groupValues[2]
                        when (name) {
                            "i" -> italic = arg != "0"
                            "b" -> bold = arg.isNotEmpty() && arg != "0"
                            "an" -> top = arg in setOf("7", "8", "9")
                            "a" -> top = arg in setOf("5", "6", "7")
                            "p" -> drawing = arg.isNotEmpty() && arg != "0"
                            "r" -> { italic = false; bold = false }
                        }
                    }
                    i = close + 1
                    continue
                }
            }
            if (ch == '\\' && i + 1 < ass.length) {
                when (ass[i + 1]) {
                    'N', 'n' -> { if (!drawing) buf.append('\n'); i += 2; continue }
                    'h' -> { if (!drawing) buf.append(' '); i += 2; continue }
                }
            }
            if (!drawing) buf.append(if (ch == '\r') ' ' else ch)
            i++
        }
        flush()
        // Tidy line ends: no spaces around breaks, no empty first or last line.
        val tidy = ArrayList<TextRun>()
        runs.forEach { r -> tidy += r.copy(text = r.text.replace(Regex(" *\n *"), "\n")) }
        while (tidy.isNotEmpty() && tidy.first().text.trimStart('\n', ' ').isEmpty()) tidy.removeAt(0)
        while (tidy.isNotEmpty() && tidy.last().text.trimEnd('\n', ' ').isEmpty()) tidy.removeAt(tidy.size - 1)
        if (tidy.isNotEmpty()) {
            tidy[0] = tidy[0].copy(text = tidy[0].text.trimStart('\n', ' '))
            tidy[tidy.size - 1] = tidy.last().copy(text = tidy.last().text.trimEnd('\n', ' '))
        }
        return StyledSubtitle(tidy.filter { it.text.isNotEmpty() }, top)
    }
}
