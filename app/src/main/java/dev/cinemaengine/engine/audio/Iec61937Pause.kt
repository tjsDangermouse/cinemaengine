package dev.cinemaengine.engine.audio

/**
 * IEC 61937-1 pause bursts (data type 3): bitstream silence. Written during a Mode B seek
 * ([AudioEngine.pause] with [AudioEngine.seekComing]) so the AudioTrack keeps playing instead of
 * being flushed: on the Fire TV a flush makes Fire OS close the HDMI bitstream output, and the
 * receiver loses the signal (Denon's DIG light goes out) until the sound comes back.
 *
 * One burst fills [periodBytes], the same length as the stream's own bursts, so the receiver sees
 * the repetition period it expects. Words are little-endian, like the spdif muxer's output and the
 * native TrueHD pause (`Iec61937Packetizer::emitPause`).
 */
object Iec61937Pause {
    /** One pause burst of [periodBytes] bytes (a multiple of 4, at least 12), or null if it can't be one. */
    fun burst(periodBytes: Int): ByteArray? {
        if (periodBytes < 12 || periodBytes % 4 != 0) return null
        // Pa, Pb (sync), Pc = data type 3 (pause), Pd = 32 bits of payload, then the gap length in
        // IEC 60958 frames (4 bytes each), as in the native TrueHD pause.
        val gapFrames = minOf(periodBytes / 4, 0xFFFF)
        val words = intArrayOf(0xF872, 0x4E1F, 0x0003, 32, gapFrames, 0)
        val b = ByteArray(periodBytes)
        for (i in words.indices) {
            b[2 * i] = (words[i] and 0xFF).toByte()
            b[2 * i + 1] = (words[i] shr 8).toByte()
        }
        return b
    }
}
