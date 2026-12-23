package dev.cinemaengine

import dev.cinemaengine.engine.audio.Iec61937Pause
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Iec61937PauseTest {
    private fun word(b: ByteArray, i: Int) = (b[2 * i].toInt() and 0xFF) or ((b[2 * i + 1].toInt() and 0xFF) shl 8)

    @Test
    fun matPauseMatchesTheNativeTrueHdPause() {
        // Iec61937Packetizer::emitPause: 61440 bytes, F872 4E1F 0003 0020 3C00 0000, then zeros.
        val b = Iec61937Pause.burst(61440)!!
        assertEquals(61440, b.size)
        assertArrayEquals(intArrayOf(0xF872, 0x4E1F, 0x0003, 32, 15360, 0), IntArray(6) { word(b, it) })
        assertEquals(0, b.drop(12).count { it != 0.toByte() })
    }

    @Test
    fun burstLengthFollowsTheStream() {
        // E-AC3 at 192 kHz stereo: 24576-byte bursts, gap 6144 frames. AC3: 6144 bytes, 1536 frames.
        assertEquals(6144, word(Iec61937Pause.burst(24576)!!, 4))
        assertEquals(1536, word(Iec61937Pause.burst(6144)!!, 4))
        assertNull(Iec61937Pause.burst(6))
        assertNull(Iec61937Pause.burst(6146))
    }
}
