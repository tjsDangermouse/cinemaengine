package dev.cinemaengine

import android.media.AudioFormat
import dev.cinemaengine.engine.audio.AudioCodecKey
import dev.cinemaengine.engine.audio.ConcreteMode
import dev.cinemaengine.engine.audio.OutputMode
import dev.cinemaengine.engine.audio.OutputOptions
import dev.cinemaengine.engine.audio.OutputPlan
import dev.cinemaengine.engine.audio.OutputPlanner
import dev.cinemaengine.engine.audio.RawChannelConfig
import dev.cinemaengine.engine.audio.ReceiverFormat
import dev.cinemaengine.engine.audio.Verdict
import dev.cinemaengine.engine.demux.AudioStreamInfo
import dev.cinemaengine.engine.diagnostics.Redact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputPlannerTest {

    private fun stream(
        codec: String,
        profile: Int = -99,
        channels: Int = 6,
        sampleRate: Int = 48_000,
        atmos: Boolean = false,
        dtsX: Boolean = false,
        decodedChannels: Int = 0,
    ) = AudioStreamInfo(
        index = 1, codec = codec, codecLongName = "", profile = profile, profileName = "",
        channels = channels, channelLayout = "", sampleRate = sampleRate, bitsPerRawSample = 0,
        bitRate = 0, bpsTag = 0, approxKbps = 0.0, language = "", title = "", isDefault = true,
        atmos = atmos, dtsX = dtsX, titleMentionsAtmos = false, titleMentionsDtsX = false,
        probeDecoded = true, decodedChannels = decodedChannels, decodedLayout = "", decodedSampleFormat = "", probeError = "",
    )

    private fun ok(r: OutputPlanner.Result): OutputPlan = (r as OutputPlanner.Result.Ok).plan

    @Test fun classifiesObjectAudioOnlyFromBitstreamFlags() {
        assertEquals(AudioCodecKey.EAC3_JOC, stream("eac3", atmos = true).codecKey)
        assertEquals(AudioCodecKey.EAC3, stream("eac3").codecKey)
        assertEquals(AudioCodecKey.TRUEHD_ATMOS, stream("truehd", atmos = true).codecKey)
        assertEquals(AudioCodecKey.DTS_HD_MA, stream("dts", profile = 60).codecKey)
        assertEquals(AudioCodecKey.DTS_X, stream("dts", profile = 61).codecKey)
        assertEquals(AudioCodecKey.DTS_HD_HRA, stream("dts", profile = 50).codecKey)
        assertEquals(AudioCodecKey.DTS, stream("dts", profile = 20).codecKey)
        assertEquals(AudioCodecKey.AAC, stream("aac").codecKey)
        assertEquals(AudioCodecKey.LPCM, stream("pcm_s24le").codecKey)
    }

    @Test fun iecCarrierParametersAreFormatSpecific() {
        val ac3 = ok(OutputPlanner.plan(stream("ac3"), OutputMode.B_IEC61937, OutputOptions()))
        assertEquals(48_000, ac3.sampleRate); assertEquals(2, ac3.channelCount)

        val eac3 = ok(OutputPlanner.plan(stream("eac3", atmos = true), OutputMode.B_IEC61937, OutputOptions()))
        assertEquals(192_000, eac3.sampleRate); assertEquals(2, eac3.channelCount)

        val thd = ok(OutputPlanner.plan(stream("truehd", channels = 8, atmos = true), OutputMode.B_IEC61937, OutputOptions()))
        assertEquals(192_000, thd.sampleRate); assertEquals(8, thd.channelCount)
        assertEquals(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND, thd.channelMask)

        val ma = ok(OutputPlanner.plan(stream("dts", profile = 60, channels = 8), OutputMode.B_IEC61937, OutputOptions()))
        assertEquals(192_000, ma.sampleRate); assertEquals(8, ma.channelCount); assertEquals(768_000, ma.dtshdRate)

        val core = ok(OutputPlanner.plan(stream("dts", profile = 20), OutputMode.B_IEC61937, OutputOptions()))
        assertEquals(48_000, core.sampleRate); assertEquals(2, core.channelCount); assertEquals(0, core.dtshdRate)

        assertTrue(listOf(ac3, eac3, thd, ma, core).all { it.encoding == AudioFormat.ENCODING_IEC61937 })
    }

    @Test fun rawEncodingsPerCodec() {
        fun enc(s: AudioStreamInfo, o: OutputOptions = OutputOptions()) = ok(OutputPlanner.plan(s, OutputMode.A_RAW, o)).encoding
        assertEquals(AudioFormat.ENCODING_AC3, enc(stream("ac3")))
        assertEquals(AudioFormat.ENCODING_E_AC3, enc(stream("eac3")))
        assertEquals(AudioFormat.ENCODING_E_AC3_JOC, enc(stream("eac3", atmos = true)))
        assertEquals(AudioFormat.ENCODING_E_AC3, enc(stream("eac3", atmos = true), OutputOptions(useJocEncoding = false)))
        assertEquals(AudioFormat.ENCODING_DOLBY_TRUEHD, enc(stream("truehd")))
        assertEquals(AudioFormat.ENCODING_DTS_HD, enc(stream("dts", profile = 60)))
        assertEquals(AudioFormat.ENCODING_DTS, enc(stream("dts", profile = 20)))
    }

    @Test fun dtsCoreOnlyIsNeverDefault() {
        val ma = stream("dts", profile = 60, channels = 8)
        val plan = ok(OutputPlanner.plan(ma, OutputMode.A_RAW, OutputOptions()))
        assertFalse(plan.options.dtsCoreOnly)
        assertEquals(AudioFormat.ENCODING_DTS_HD, plan.encoding)
        val explicit = ok(OutputPlanner.plan(ma, OutputMode.A_RAW, OutputOptions(dtsCoreOnly = true)))
        assertEquals(AudioFormat.ENCODING_DTS, explicit.encoding)
        assertTrue(explicit.notes.any { it.contains("explicitly") })
    }

    @Test fun modeDSendsEveryDolbyAndDtsCodecAsIec61937() {
        val streams = listOf(
            stream("ac3"), stream("eac3"), stream("eac3", atmos = true),
            stream("truehd", channels = 8), stream("truehd", channels = 8, atmos = true),
            stream("dts", profile = 20), stream("dts", profile = 50), stream("dts", profile = 60), stream("dts", profile = 61),
        )
        streams.forEach { s ->
            assertTrue(s.codecKey.bitstream)
            val plan = ok(OutputPlanner.plan(s, OutputMode.D_AUTO, OutputOptions()))
            assertEquals(s.codecKey.name, ConcreteMode.IEC61937, plan.mode)
            assertEquals(s.codecKey.name, AudioFormat.ENCODING_IEC61937, plan.encoding)
        }
    }

    @Test fun modeDNeverAppliesVariantsAutomatically() {
        // Options left over from a manual Mode A/B test must not change what Mode D sends.
        val leftover = OutputOptions(dtsCoreOnly = true, rawChannelConfig = RawChannelConfig.STEREO, useJocEncoding = false)
        val ma = ok(OutputPlanner.plan(stream("dts", profile = 60, channels = 8), OutputMode.D_AUTO, leftover))
        assertFalse(ma.options.dtsCoreOnly)
        assertEquals(768_000, ma.dtshdRate)
        assertEquals(OutputOptions(), ma.options)
    }

    @Test fun aacDecodesToSourceChannelCount() {
        val plan = ok(OutputPlanner.plan(stream("aac", channels = 6), OutputMode.D_AUTO, OutputOptions()))
        assertEquals(ConcreteMode.PCM, plan.mode)
        assertEquals(6, plan.channelCount)
        assertEquals(AudioFormat.CHANNEL_OUT_5POINT1, plan.channelMask)
        assertEquals(AudioFormat.ENCODING_PCM_FLOAT, plan.encoding)
        val s16 = ok(OutputPlanner.plan(stream("aac", channels = 6), OutputMode.D_AUTO, OutputOptions(pcmFloat = false)))
        assertEquals(AudioFormat.ENCODING_PCM_16BIT, s16.encoding)
        assertTrue(OutputPlanner.plan(stream("aac"), OutputMode.A_RAW, OutputOptions()) is OutputPlanner.Result.Error)
    }

    @Test fun pcmOfDolbyIsFlaggedDiagnostic() {
        val plan = ok(OutputPlanner.plan(stream("eac3", atmos = true), OutputMode.C_PCM, OutputOptions()))
        assertTrue(plan.notes.any { it.contains("Diagnostic only") })
    }

    @Test fun verdicts() {
        assertEquals(Verdict.PASS, Verdict.of(AudioCodecKey.TRUEHD_ATMOS, ReceiverFormat.DOLBY_ATMOS_TRUEHD))
        assertEquals(Verdict.DEGRADED, Verdict.of(AudioCodecKey.TRUEHD_ATMOS, ReceiverFormat.MULTICHANNEL_PCM))
        assertEquals(Verdict.DEGRADED, Verdict.of(AudioCodecKey.DTS_HD_MA, ReceiverFormat.DTS))
        assertEquals(Verdict.DEGRADED, Verdict.of(AudioCodecKey.EAC3_JOC, ReceiverFormat.DOLBY_DIGITAL_PLUS))
        assertEquals(Verdict.FAIL, Verdict.of(AudioCodecKey.AC3, ReceiverFormat.NO_AUDIO))
        assertEquals(Verdict.PASS, Verdict.of(AudioCodecKey.AAC, ReceiverFormat.MULTICHANNEL_PCM))
    }

    @Test fun redactsTokensAndUserInfo() {
        val url = "http://user:pw@10.0.0.5:32400/library/parts/1/2/file.mkv?X-Plex-Token=abcDEF123&download=1"
        val r = Redact.url(url)
        assertFalse(r.contains("abcDEF123"))
        assertFalse(r.contains("user:pw"))
        assertTrue(r.contains("download=1"))
        assertFalse(Redact.text("header X-Plex-Token: secret42")!!.contains("secret42"))
    }
}
