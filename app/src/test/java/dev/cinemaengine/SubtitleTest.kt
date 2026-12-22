package dev.cinemaengine

import dev.cinemaengine.engine.subtitle.SubtitleCue
import dev.cinemaengine.engine.subtitle.SubtitleFile
import dev.cinemaengine.engine.subtitle.SubtitlePicture
import dev.cinemaengine.engine.subtitle.SubtitleText
import dev.cinemaengine.engine.subtitle.SubtitleTimeline
import dev.cinemaengine.provider.plex.PlexSubtitleUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTest {
    private fun pic(start: Long, end: Long = -1) = SubtitleCue(start, end, pictures = listOf(SubtitlePicture(0, 0, 1, 1, Any())))
    private fun clear(start: Long) = SubtitleCue(start, -1)

    @Test fun textCuesShowBetweenStartAndEnd() {
        val t = SubtitleTimeline()
        t.add(SubtitleCue(1_000_000, 3_000_000, text = listOf("a")))
        assertTrue(t.at(999_999).isEmpty())
        assertEquals(1, t.at(1_000_000).size)
        assertTrue(t.at(3_000_000).isEmpty())
    }

    @Test fun overlappingTextCuesShowTogether() {
        val t = SubtitleTimeline()
        t.add(SubtitleCue(1_000_000, 5_000_000, text = listOf("a")))
        t.add(SubtitleCue(2_000_000, 4_000_000, text = listOf("b")))
        assertEquals(listOf("a", "b"), t.at(3_000_000).flatMap { it.text })
    }

    @Test fun openPictureCueEndsAtTheNextCue() {
        val t = SubtitleTimeline()
        t.add(pic(1_000_000))
        t.add(clear(2_500_000))
        assertEquals(1, t.at(2_000_000).size)
        assertTrue(t.at(2_500_000).isEmpty())
    }

    @Test fun newerPictureReplacesOlder() {
        val t = SubtitleTimeline()
        val a = pic(1_000_000, 10_000_000)
        val b = pic(2_000_000, 10_000_000)
        t.add(a); t.add(b)
        assertEquals(listOf(b), t.at(3_000_000))
    }

    @Test fun openCueWithNoSuccessorIsTakenDown() {
        val t = SubtitleTimeline()
        t.add(pic(0))
        assertEquals(1, t.at(SubtitleTimeline.OPEN_CUE_LIMIT_US - 1).size)
        assertTrue(t.at(SubtitleTimeline.OPEN_CUE_LIMIT_US).isEmpty())
    }

    @Test fun repeatedStartReplacesAndOldCuesAreDropped() {
        val t = SubtitleTimeline()
        t.add(SubtitleCue(1_000_000, 2_000_000, text = listOf("old")))
        t.add(SubtitleCue(1_000_000, 2_000_000, text = listOf("new")))
        assertEquals(listOf("new"), t.at(1_500_000).flatMap { it.text })
        t.add(SubtitleCue(200_000_000, 201_000_000, text = listOf("later")))
        assertEquals(1, t.size())
    }

    @Test fun assTagsBecomeStyleAndLineBreaks() {
        val s = SubtitleText.parse("{\\i1}Hello{\\i0}\\Nworld")
        assertEquals("Hello\nworld", s.plain)
        assertTrue(s.runs[0].italic)
        assertFalse(s.runs[1].italic)
        assertFalse(s.top)
    }

    @Test fun anTopAndDrawingsAndUnknownTags() {
        assertTrue(SubtitleText.parse("{\\an8}Top").top)
        assertEquals("Words", SubtitleText.parse("{\\fnArial\\fs20\\c&H00FFFF&}Words").plain)
        assertEquals("", SubtitleText.parse("{\\p1}m 0 0 l 100 0 100 100{\\p0}").plain)
        assertEquals("a b", SubtitleText.parse("a\\hb").plain)
    }

    @Test fun srtFileWithItalicsAndCommaTimes() {
        val srt = "1\n00:00:01,600 --> 00:00:04,200\n<i>Hello</i>\nthere\n\n2\r\n00:01:00,000 --> 00:01:02,500\r\nAgain &amp; again\r\n"
        val cues = SubtitleFile.parse(srt.toByteArray(), "srt", offsetUs = 10)
        assertEquals(2, cues.size)
        assertEquals(1_600_010L, cues[0].startUs)
        assertEquals(4_200_010L, cues[0].endUs)
        val first = SubtitleText.parse(cues[0].text[0])
        assertEquals("Hello\nthere", first.plain)
        assertTrue(first.runs[0].italic)
        assertEquals("Again & again", SubtitleText.parse(cues[1].text[0]).plain)
    }

    @Test fun vttFileWithShortTimesAndTopLine() {
        val vtt = "WEBVTT\n\nNOTE a comment\nmore\n\n00:01.000 --> 00:02.000 line:0\nUp here\n\n00:00:03.000 --> 00:00:04.000\n<c.yellow>Down</c>\n"
        val cues = SubtitleFile.parse(vtt.toByteArray(), "vtt")
        assertEquals(2, cues.size)
        assertTrue(SubtitleText.parse(cues[0].text[0]).top)
        assertEquals("Down", SubtitleText.parse(cues[1].text[0]).plain)
    }

    @Test fun assFileUsesItsFormatLine() {
        val ass = "[Script Info]\nTitle: x\n\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
            "Dialogue: 0,0:00:01.50,0:00:03.00,Default,,0,0,0,,Hi, you\\Nthere\n"
        val cues = SubtitleFile.parse(ass.toByteArray(), "ass")
        assertEquals(1, cues.size)
        assertEquals(1_500_000L, cues[0].startUs)
        assertEquals("Hi, you\nthere", SubtitleText.parse(cues[0].text[0]).plain)
    }

    @Test fun nonUtf8FilesAreReadAsWindows1252() {
        val bytes = "1\n00:00:01,000 --> 00:00:02,000\nCaf\u00e9\n".toByteArray(Charsets.ISO_8859_1)
        assertEquals("Café", SubtitleText.parse(SubtitleFile.parse(bytes, "srt")[0].text[0]).plain)
    }

    @Test fun onlyPlainPlexSubtitleFilesAreFetched() {
        assertNull(PlexSubtitleUrl.problem("/library/streams/123"))
        assertNotNull(PlexSubtitleUrl.problem("/library/streams/123?format=srt"))
        assertNotNull(PlexSubtitleUrl.problem("/video/:/transcode/universal/subtitles"))
        assertNotNull(PlexSubtitleUrl.problem("/library/parts/1/2/file.mkv"))
        assertNotNull(PlexSubtitleUrl.problem(""))
    }
}
