package dev.cinemaengine

import dev.cinemaengine.engine.audio.AudioCodecKey
import dev.cinemaengine.engine.audio.AudioTrackName
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioTrackNameTest {
    private fun name(lang: String, key: AudioCodecKey, ch: Int?, layout: String = "", codec: String = "") =
        AudioTrackName.of(lang, key, codec, ch, layout)

    @Test fun dolbyFormats() {
        assertEquals("Eng AC3 5.1", name("eng", AudioCodecKey.AC3, 6, "5.1(side)"))
        assertEquals("Eng Dolby TrueHD 7.1", name("eng", AudioCodecKey.TRUEHD, 8, "7.1"))
        assertEquals("Eng E-AC3 5.1", name("eng", AudioCodecKey.EAC3, 6))
    }

    @Test fun objectAudioHasNoChannelCount() {
        assertEquals("Eng TrueHD Atmos", name("eng", AudioCodecKey.TRUEHD_ATMOS, 8, "7.1"))
        assertEquals("Eng DD+ Atmos", name("eng", AudioCodecKey.EAC3_JOC, 6))
        assertEquals("Eng DTS:X", name("eng", AudioCodecKey.DTS_X, 8))
    }

    @Test fun dtsAndOthers() {
        assertEquals("Ger DTS-HD MA 7.1", name("ger", AudioCodecKey.DTS_HD_MA, 8, "7.1"))
        assertEquals("Fre AAC Stereo", name("fre", AudioCodecKey.AAC, 2, "stereo"))
        assertEquals("Jpn FLAC Mono", name("jpn", AudioCodecKey.OTHER, 1, codec = "flac"))
        assertEquals("Eng PCM 2.1", name("eng", AudioCodecKey.LPCM, 3, "2.1"))
    }

    @Test fun languageForms() {
        assertEquals("Eng", AudioTrackName.language("en"))
        assertEquals("Eng", AudioTrackName.language("English"))
        assertEquals(null, AudioTrackName.language("und"))
        assertEquals("AC3 5.1", name("", AudioCodecKey.AC3, 6))
        assertEquals("DTS", name("und", AudioCodecKey.DTS, null))
    }

    @Test fun titleShownOnlyWhenItAddsSomething() {
        assertEquals(null, AudioTrackName.extraTitle("Surround 5.1", "Eng AC3 5.1"))
        assertEquals(null, AudioTrackName.extraTitle("English Dolby TrueHD 7.1 Atmos", "Eng TrueHD Atmos"))
        assertEquals(null, AudioTrackName.extraTitle("DTS-HD MA 7.1 24-bit", "Eng DTS-HD MA 7.1"))
        assertEquals("Director's commentary", AudioTrackName.extraTitle("Director's commentary", "Eng AC3 Stereo"))
        assertEquals("Audio description", AudioTrackName.extraTitle("Audio description", "Eng E-AC3 5.1"))
    }
}
