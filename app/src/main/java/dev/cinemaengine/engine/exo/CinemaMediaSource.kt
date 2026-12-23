package dev.cinemaengine.engine.exo

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.BaseMediaSource
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import dev.cinemaengine.engine.demux.EngineSession
import dev.cinemaengine.engine.diagnostics.DiagnosticsLog
import dev.cinemaengine.engine.nativebridge.NativeBridge
import java.io.IOException
import java.nio.ByteBuffer

/**
 * ExoPlayer's view of a film CinemaEngine has opened: one period over our [EngineSession]. Video
 * packets come from our demuxer (already Annex-B, Dolby Vision converted as planned); audio never
 * passes through ExoPlayer ([PassthroughAudioRenderer] drives AudioEngine), so its stream is empty.
 * Reading ahead and rebuffering stay with our PacketReader and AudioEngine: the period reports
 * itself fully loaded, so ExoPlayer's own load control never holds playback.
 *
 * Period time = stream PTS - [EngineSession.info].startTimeUs, the same as NativeBridge.seek takes.
 */
@UnstableApi
class CinemaMediaSource(
    private val session: EngineSession,
    private val videoFormat: Format,
    private val audioFormat: Format,
    /** Called on ExoPlayer's playback thread before every seek, to stop (or, Mode B, hold) the audio output first. */
    private val beforeSeek: () -> Unit,
) : BaseMediaSource() {
    private val item = MediaItem.Builder().setMediaId("cinemaengine").build()
    @Volatile var period: CinemaMediaPeriod? = null
        private set

    override fun getMediaItem(): MediaItem = item

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        val durationUs = session.info.durationUs.takeIf { it > 0 } ?: C.TIME_UNSET
        refreshSourceInfo(SinglePeriodTimeline(durationUs, /* isSeekable */ true, /* isDynamic */ false, /* useLiveConfiguration */ false, null, item))
    }

    override fun maybeThrowSourceInfoRefreshError() = Unit

    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        CinemaMediaPeriod(session, videoFormat, audioFormat, beforeSeek).also { period = it }

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        if (period === mediaPeriod) period = null
    }

    override fun releaseSourceInternal() = Unit
}

@UnstableApi
class CinemaMediaPeriod(
    private val session: EngineSession,
    private val videoFormat: Format,
    private val audioFormat: Format,
    private val beforeSeek: () -> Unit,
) : MediaPeriod {
    private val videoGroup = TrackGroup("video", videoFormat)
    private val audioGroup = TrackGroup("audio", audioFormat)
    val video = VideoSampleStream(session, videoFormat)
    private val audio = EmptySampleStream(audioFormat)
    @Volatile private var seekError: String? = null

    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        if (positionUs > 0) seekNative(positionUs)
        callback.onPrepared(this)
    }

    override fun maybeThrowPrepareError() {
        seekError?.let { throw IOException(it) }
    }

    override fun getTrackGroups() = TrackGroupArray(videoGroup, audioGroup)

    override fun selectTracks(
        selections: Array<out ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long,
    ): Long {
        for (i in selections.indices) {
            val s = selections[i]
            val wanted: SampleStream? = when (s?.trackGroup) {
                videoGroup -> video
                audioGroup -> audio
                else -> null
            }
            if (streams[i] !== wanted || !mayRetainStreamFlags[i]) {
                streams[i] = wanted
                streamResetFlags[i] = wanted != null
            }
        }
        return positionUs
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) = Unit
    override fun readDiscontinuity(): Long = C.TIME_UNSET

    override fun seekToUs(positionUs: Long): Long {
        seekNative(positionUs)
        return positionUs
    }

    private fun seekNative(positionUs: Long) {
        beforeSeek()
        val t0 = System.currentTimeMillis()
        val ok = NativeBridge.seek(session.handle, positionUs.coerceAtLeast(0), true)
        video.reset()
        if (!ok) {
            seekError = "Seek to ${positionUs / 1000} ms failed: ${NativeBridge.lastError(session.handle)}"
            DiagnosticsLog.e("player", seekError!!)
        } else {
            DiagnosticsLog.i("player", "Seek", mapOf("targetUs" to positionUs + session.info.startTimeUs, "ms" to System.currentTimeMillis() - t0, "renderer" to "ExoPlayer"))
        }
    }

    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long = positionUs
    override fun getBufferedPositionUs(): Long = C.TIME_END_OF_SOURCE
    override fun getNextLoadPositionUs(): Long = C.TIME_END_OF_SOURCE
    override fun continueLoading(loadingInfo: LoadingInfo): Boolean = false
    override fun isLoading(): Boolean = false
    override fun reevaluateBuffer(positionUs: Long) = Unit
}

/**
 * The film's video packets from NativeBridge.readVideoPacket, never blocking ExoPlayer's playback
 * thread (timeout 0): an empty read-ahead is RESULT_NOTHING_READ, and AudioEngine's rebuffer (via
 * [waitingMs]) pauses the clock until it refills. One packet of look-ahead serves FLAG_PEEK.
 */
@UnstableApi
class VideoSampleStream(private val session: EngineSession, private val format: Format) : SampleStream {
    private val packet: ByteBuffer = ByteBuffer.allocateDirect(16 * 1024 * 1024)
    private val info = LongArray(3)
    private val startTimeUs = session.info.startTimeUs
    private var formatSent = false
    private var pendingSize = -1
    private var pendingTimeUs = 0L
    private var pendingKey = false
    @Volatile private var ended = false
    @Volatile private var error: String? = null
    /** Since when reads have found nothing (0 = has data). */
    @Volatile private var emptySinceMs = 0L
    /** Packets handed to the decoder, for the stats. */
    @Volatile var packetsRead = 0L
        private set

    /** How long the decoder has been asking for packets the read-ahead doesn't have; 0 = none. */
    fun waitingMs(): Long = emptySinceMs.let { if (it == 0L || ended) 0 else System.currentTimeMillis() - it }
    val isEnded: Boolean get() = ended

    /** After a seek: forget the look-ahead and the end of stream. */
    fun reset() {
        pendingSize = -1
        ended = false
        emptySinceMs = 0L
    }

    override fun isReady(): Boolean = true  // rebuffering is AudioEngine's (see class comment)

    override fun maybeThrowError() {
        error?.let { throw IOException(it) }
    }

    private fun fetch(): Boolean {
        if (pendingSize >= 0) return true
        if (ended) return false
        packet.clear()
        val n = NativeBridge.readVideoPacket(session.handle, packet, 0)
        when {
            n == NativeBridge.READ_WOULD_BLOCK -> {
                if (emptySinceMs == 0L) emptySinceMs = System.currentTimeMillis()
                return false
            }
            n == NativeBridge.READ_EOF -> { ended = true; return false }
            n == NativeBridge.READ_ABORTED -> return false
            n < 0 -> {
                error = "Video read failed: ${NativeBridge.lastError(session.handle)}"
                return false
            }
        }
        emptySinceMs = 0L
        NativeBridge.lastVideoPacket(session.handle, info)
        val pts = if (info[0] >= 0) info[0] else info[1].coerceAtLeast(0)
        pendingSize = n
        pendingTimeUs = pts - startTimeUs
        pendingKey = info[2] == 1L
        return true
    }

    override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        if (!formatSent || readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) {
            formatHolder.format = format
            formatSent = true
            return C.RESULT_FORMAT_READ
        }
        if (!fetch()) {
            if (ended) {
                buffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }
            return C.RESULT_NOTHING_READ
        }
        buffer.timeUs = pendingTimeUs
        buffer.setFlags(if (pendingKey) C.BUFFER_FLAG_KEY_FRAME else 0)
        if (readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
            buffer.ensureSpaceForWrite(pendingSize)
            packet.position(0)
            packet.limit(pendingSize)
            buffer.data!!.put(packet)
        }
        if (readFlags and SampleStream.FLAG_PEEK == 0) {
            pendingSize = -1
            packetsRead++
        }
        return C.RESULT_BUFFER_READ
    }

    override fun skipData(positionUs: Long): Int = 0
}

/** The audio track's stream: its format only; the audio itself goes AudioEngine's own way. */
@UnstableApi
class EmptySampleStream(private val format: Format) : SampleStream {
    private var formatSent = false
    override fun isReady(): Boolean = true
    override fun maybeThrowError() = Unit
    override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
        if (!formatSent || readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0) {
            formatHolder.format = format
            formatSent = true
            return C.RESULT_FORMAT_READ
        }
        return C.RESULT_NOTHING_READ
    }
    override fun skipData(positionUs: Long): Int = 0
}
