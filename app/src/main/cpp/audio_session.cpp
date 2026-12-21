#include "audio_session.h"

#include <cstring>

#include "json_writer.h"
#include "native_log.h"

namespace {
constexpr int kAudioWaitMs = 250;
}

AudioSession::AudioSession(std::unique_ptr<DemuxEngine> demux, JavaVM* vm) : demux_(std::move(demux)) {
    reader_ = std::make_unique<PacketReader>(*demux_, vm);
    pkt_ = av_packet_alloc();
    videoPkt_ = av_packet_alloc();
}

AudioSession::~AudioSession() {
    reader_.reset();  // joins the reader thread before the demuxer goes away
    av_packet_free(&pkt_);
    av_packet_free(&videoPkt_);
}

void AudioSession::setError(const std::string& e) {
    std::lock_guard<std::mutex> lock(errMutex_);
    lastError_ = e;
}

std::string AudioSession::lastError() const {
    std::lock_guard<std::mutex> lock(errMutex_);
    return lastError_;
}

std::string AudioSession::configure(const SessionConfig& cfg) {
    std::lock_guard<std::mutex> lock(mutex_);
    JsonWriter j;
    j.beginObject();
    AVStream* st = demux_->stream(cfg.streamIndex);
    if (!st || st->codecpar->codec_type != AVMEDIA_TYPE_AUDIO) {
        j.kv("ok", false).kv("error", "stream is not an audio stream").endObject();
        return j.str();
    }
    std::string selErr;
    if (!reader_->select(cfg.streamIndex, reader_->videoIndex(), selErr)) {
        setError(selErr);
        j.kv("ok", false).kv("error", selErr).endObject();
        return j.str();
    }
    cfg_ = cfg;
    queue_.clear();
    eof_ = false;

    std::string err;
    switch (cfg.mode) {
        case OutputMode::Raw:
            packetizer_ = std::make_unique<RawPacketizer>(st, cfg.truehdChunk, cfg.dtsCoreOnly);
            break;
        case OutputMode::Iec61937:
            packetizer_ = std::make_unique<Iec61937Packetizer>(st, cfg.dtsCoreOnly ? 0 : cfg.dtshdRate);
            break;
        case OutputMode::Pcm: {
            int ch = cfg.pcmChannels;
            if (ch <= 0) {
                const AudioProbe* p = demux_->probe(cfg.streamIndex);
                ch = (p && p->decodedChannels > 0) ? p->decodedChannels : st->codecpar->ch_layout.nb_channels;
            }
            packetizer_ = std::make_unique<PcmPacketizer>(st, ch, cfg.pcmFloat);
            break;
        }
    }
    if (!packetizer_->init(err)) {
        packetizer_.reset();
        setError(err);
        j.kv("ok", false).kv("error", err).endObject();
        return j.str();
    }
    dtshdFallbackBase_ = nlog::g_dtshdCoreFallbacks.load();
    j.kv("ok", true);
    j.kv("codec", avcodec_get_name(st->codecpar->codec_id));
    j.kv("description", packetizer_->describe());
    if (auto* pcm = dynamic_cast<PcmPacketizer*>(packetizer_.get())) {
        j.kv("pcmChannels", static_cast<int64_t>(pcm->outChannels()));
        j.kv("pcmSampleRate", static_cast<int64_t>(pcm->outSampleRate()));
    }
    j.endObject();
    LOGI("configured stream %d (%s): %s", cfg.streamIndex, avcodec_get_name(st->codecpar->codec_id),
         packetizer_->describe().c_str());
    return j.str();
}

int AudioSession::readChunk(uint8_t* dst, int capacity) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!packetizer_) {
        setError("session not configured");
        return kReadError;
    }
    while (queue_.empty()) {
        if (eof_) return kReadEof;
        int r = reader_->take(cfg_.streamIndex, pkt_, kAudioWaitMs);
        if (r == AVERROR_EOF) {
            eof_ = true;
            packetizer_->drain(queue_);
            continue;
        }
        if (r == PacketReader::kTimeout) return kReadWouldBlock;
        if (r == PacketReader::kAborted) return kReadAborted;
        if (r < 0) {
            demuxErrors_++;
            setError(reader_->lastError());  // "network: ..." or "demux: ..."
            return kReadError;
        }
        packetsIn_++;
        bytesIn_ += pkt_->size;
        std::string err;
        int pr = packetizer_->push(pkt_, queue_, err);
        av_packet_unref(pkt_);
        if (pr < 0) {
            setError(err);
            return kReadError;
        }
        if (!err.empty()) setError(err);  // non-fatal (e.g. counted decode error)
    }
    OutputUnit& u = queue_.front();
    if (static_cast<int>(u.data.size()) > capacity) {
        setError("output unit of " + std::to_string(u.data.size()) + " bytes exceeds buffer");
        return kReadNoSpace;
    }
    memcpy(dst, u.data.data(), u.data.size());
    int n = static_cast<int>(u.data.size());
    if (u.ptsUs >= 0) lastPtsUs_ = u.ptsUs;
    queue_.pop_front();
    unitsOut_++;
    bytesOut_ += n;
    return n;
}

bool AudioSession::seekUs(int64_t posUs) {
    std::lock_guard<std::mutex> lock(mutex_);
    std::string err;
    if (!reader_->seekUs(posUs, err)) {
        setError(err);
        return false;
    }
    queue_.clear();
    eof_ = false;
    if (packetizer_) packetizer_->reset();
    seeks_++;
    lastPtsUs_ = -1;
    return true;
}

std::string AudioSession::statsJson() const {
    JsonWriter j;
    j.beginObject();
    j.kv("packetsIn", packetsIn_.load());
    j.kv("bytesIn", bytesIn_.load());
    j.kv("unitsOut", unitsOut_.load());
    j.kv("bytesOut", bytesOut_.load());
    j.kv("demuxErrors", demuxErrors_.load());
    j.kv("seeks", seeks_.load());
    j.kv("lastPtsUs", lastPtsUs_.load());
    j.kv("ioBytesRead", demux_->io()->bytesRead());
    j.kv("ioReadCalls", demux_->io()->readCalls());
    j.kv("ioErrors", demux_->io()->ioErrors());
    j.kv("ioSeeks", demux_->io()->seeks());
    j.kv("dtshdCoreFallbackFrames", nlog::g_dtshdCoreFallbacks.load() - dtshdFallbackBase_);
    j.kv("videoPacketsOut", videoPacketsOut_.load());
    j.kv("videoBytesOut", videoBytesOut_.load());
    j.kvRaw("reader", reader_->statsJson());
    // Packetizer-specific counters are read without the session mutex; they are
    // only written on the playback thread and read approximately for display.
    if (auto* raw = dynamic_cast<RawPacketizer*>(packetizer_.get())) {
        j.kv("truehdUnitsDroppedBeforeSync", raw->truehdUnitsDroppedBeforeSync());
    } else if (auto* iec = dynamic_cast<Iec61937Packetizer*>(packetizer_.get())) {
        j.kv("iecBursts", iec->bursts());
    } else if (auto* pcm = dynamic_cast<PcmPacketizer*>(packetizer_.get())) {
        j.kv("pcmDecodeErrors", pcm->decodeErrors());
        j.kv("pcmInputLayout", pcm->inLayoutSeen());
        j.kv("pcmPrimingSamplesTrimmed", pcm->trimmedSamples());
    }
    j.endObject();
    return j.str();
}

bool AudioSession::selectVideo(int streamIndex, std::string& err) {
    std::lock_guard<std::mutex> lock(mutex_);  // excludes audio reads and seeks during the change
    if (streamIndex >= 0) {
        AVStream* st = demux_->stream(streamIndex);
        if (!st || st->codecpar->codec_type != AVMEDIA_TYPE_VIDEO) {
            err = "stream " + std::to_string(streamIndex) + " is not a video stream";
            return false;
        }
    }
    return reader_->select(reader_->audioIndex(), streamIndex, err);
}

int AudioSession::readVideoPacket(uint8_t* dst, int capacity, int timeoutMs) {
    std::lock_guard<std::mutex> lock(videoMutex_);
    int vi = reader_->videoIndex();
    if (vi < 0) {
        setError("no video stream selected");
        return kReadError;
    }
    // A packet that didn't fit last time is still held; offer it again.
    if (videoPkt_->size == 0 && !videoPkt_->data) {
        int r = reader_->take(vi, videoPkt_, timeoutMs);
        if (r == AVERROR_EOF) return kReadEof;
        if (r == PacketReader::kTimeout) return kReadWouldBlock;
        if (r == PacketReader::kAborted) return kReadAborted;
        if (r < 0) {
            setError(reader_->lastError());
            return kReadError;
        }
    }
    if (videoPkt_->size > capacity) {
        setError("video packet of " + std::to_string(videoPkt_->size) + " bytes exceeds buffer of " +
                 std::to_string(capacity));
        return kReadNoSpace;
    }
    AVStream* st = demux_->stream(videoPkt_->stream_index);
    auto us = [&](int64_t ts) { return ts == AV_NOPTS_VALUE ? int64_t(-1) : av_rescale_q(ts, st->time_base, AV_TIME_BASE_Q); };
    memcpy(dst, videoPkt_->data, videoPkt_->size);
    int n = videoPkt_->size;
    lastVideo_ = VideoPacketInfo{us(videoPkt_->pts), us(videoPkt_->dts), (videoPkt_->flags & AV_PKT_FLAG_KEY) != 0};
    av_packet_unref(videoPkt_);
    videoPacketsOut_++;
    videoBytesOut_ += n;
    return n;
}

VideoPacketInfo AudioSession::lastVideoPacket() const {
    std::lock_guard<std::mutex> lock(videoMutex_);
    return lastVideo_;
}
