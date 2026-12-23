package dev.cinemaengine.engine.audio

/**
 * IEC 61937-1 pause bursts (data type 3): bitstream silence. A receiver that gets them stays
 * locked onto the bitstream and its decoder goes quiet, instead of meeting a stream cut off mid-way
 * (heard as a click as loud as the film was at that moment). Used at the start and end of Mode B
 * output ([AudioEngine.cleanBitstreamEdges]).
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

    /** How many bursts of [periodBytes] cover at least [ms] of output at [sampleRate] with [bytesPerFrame]. */
    fun count(ms: Int, periodBytes: Int, sampleRate: Int, bytesPerFrame: Long): Int {
        if (ms <= 0 || periodBytes <= 0 || sampleRate <= 0 || bytesPerFrame <= 0) return 0
        val bytes = ms.toLong() * sampleRate * bytesPerFrame / 1000
        return ((bytes + periodBytes - 1) / periodBytes).toInt()
    }
}
