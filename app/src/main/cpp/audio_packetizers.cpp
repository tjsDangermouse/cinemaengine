#include "audio_packetizers.h"

#include <algorithm>
#include <cstring>

#include "native_log.h"

namespace {
int64_t ptsUs(const AVPacket* pkt, AVRational tb) {
    if (pkt->pts == AV_NOPTS_VALUE) return -1;
    return av_rescale_q(pkt->pts, tb, AV_TIME_BASE_Q);
}

// TrueHD major sync: bytes 4..7 of an access unit are F8 72 6F BA (FBB = MLP).
bool isTrueHdMajorSync(const uint8_t* d, int size) {
    return size >= 8 && d[4] == 0xF8 && d[5] == 0x72 && d[6] == 0x6F && (d[7] == 0xBA || d[7] == 0xBB);
}
}  // namespace

// ---------------------------------------------------------------- Raw (Mode A)

RawPacketizer::RawPacketizer(AVStream* st, int truehdChunk, bool dtsCoreOnly)
    : st_(st), truehdChunk_(truehdChunk > 0 ? truehdChunk : 16), dtsCoreOnly_(dtsCoreOnly) {}

RawPacketizer::~RawPacketizer() {
    av_bsf_free(&bsf_);
    av_packet_free(&tmp_);
}

bool RawPacketizer::init(std::string& err) {
    tmp_ = av_packet_alloc();
    if (dtsCoreOnly_) {
        if (st_->codecpar->codec_id != AV_CODEC_ID_DTS) {
            err = "DTS core extraction requested for a non-DTS stream";
            return false;
        }
        const AVBitStreamFilter* f = av_bsf_get_by_name("dca_core");
        if (!f || av_bsf_alloc(f, &bsf_) < 0) {
            err = "dca_core bitstream filter unavailable";
            return false;
        }
        avcodec_parameters_copy(bsf_->par_in, st_->codecpar);
        bsf_->time_base_in = st_->time_base;
        int r = av_bsf_init(bsf_);
        if (r < 0) {
            err = "dca_core init failed: " + av_err_str(r);
            return false;
        }
        LOGW("DTS core-only output explicitly selected; DTS-HD extensions will be removed");
    }
    return true;
}

void RawPacketizer::appendTrueHd(const AVPacket* pkt, std::deque<OutputUnit>& out) {
    if (!seenMajorSync_) {
        if (!isTrueHdMajorSync(pkt->data, pkt->size)) {
            droppedBeforeSync_++;
            return;
        }
        seenMajorSync_ = true;
    }
    if (chunkCount_ == 0) chunk_.ptsUs = ptsUs(pkt, st_->time_base);
    chunk_.data.insert(chunk_.data.end(), pkt->data, pkt->data + pkt->size);
    if (++chunkCount_ >= truehdChunk_) {
        out.push_back(std::move(chunk_));
        chunk_ = OutputUnit{};
        chunkCount_ = 0;
    }
}

int RawPacketizer::push(const AVPacket* pkt, std::deque<OutputUnit>& out, std::string& err) {
    AVCodecID id = st_->codecpar->codec_id;
    if (id == AV_CODEC_ID_TRUEHD) {
        appendTrueHd(pkt, out);
        return 0;
    }
    if (bsf_) {
        av_packet_ref(tmp_, pkt);
        int r = av_bsf_send_packet(bsf_, tmp_);
        if (r < 0) {
            av_packet_unref(tmp_);
            err = "dca_core: " + av_err_str(r);
            return r;
        }
        while ((r = av_bsf_receive_packet(bsf_, tmp_)) >= 0) {
            OutputUnit u;
            u.ptsUs = ptsUs(tmp_, bsf_->time_base_out);
            u.data.assign(tmp_->data, tmp_->data + tmp_->size);
            out.push_back(std::move(u));
            av_packet_unref(tmp_);
        }
        return 0;
    }
    OutputUnit u;
    u.ptsUs = ptsUs(pkt, st_->time_base);
    u.data.assign(pkt->data, pkt->data + pkt->size);
    out.push_back(std::move(u));
    return 0;
}

void RawPacketizer::drain(std::deque<OutputUnit>& out) {
    if (chunkCount_ > 0) {
        out.push_back(std::move(chunk_));
        chunk_ = OutputUnit{};
        chunkCount_ = 0;
    }
}

void RawPacketizer::reset() {
    seenMajorSync_ = false;
    chunk_ = OutputUnit{};
    chunkCount_ = 0;
    if (bsf_) av_bsf_flush(bsf_);
}

std::string RawPacketizer::describe() const {
    std::string s = "raw compressed access units";
    if (st_->codecpar->codec_id == AV_CODEC_ID_TRUEHD) s += ", TrueHD grouped x" + std::to_string(truehdChunk_);
    if (dtsCoreOnly_) s += ", DTS core only (explicit)";
    return s;
}

// ------------------------------------------------------------- IEC 61937 (Mode B)

Iec61937Packetizer::Iec61937Packetizer(AVStream* st, int dtshdRate) : st_(st), dtshdRate_(dtshdRate) {}

Iec61937Packetizer::~Iec61937Packetizer() {
    teardown();
    av_packet_free(&tmp_);
}

void Iec61937Packetizer::teardown() {
    if (!oc_) return;
    if (oc_->pb) {
        av_freep(&oc_->pb->buffer);
        avio_context_free(&oc_->pb);
    }
    avformat_free_context(oc_);
    oc_ = nullptr;
}

int Iec61937Packetizer::writeCb(void* opaque, const uint8_t* buf, int size) {
    auto* self = static_cast<Iec61937Packetizer*>(opaque);
    self->pending_.insert(self->pending_.end(), buf, buf + size);
    return size;
}

bool Iec61937Packetizer::init(std::string& err) {
    if (!tmp_) tmp_ = av_packet_alloc();
    teardown();
    int r = avformat_alloc_output_context2(&oc_, nullptr, "spdif", nullptr);
    if (r < 0 || !oc_) {
        err = "spdif muxer unavailable: " + av_err_str(r);
        return false;
    }
    AVStream* os = avformat_new_stream(oc_, nullptr);
    avcodec_parameters_copy(os->codecpar, st_->codecpar);
    os->codecpar->codec_tag = 0;
    os->time_base = st_->time_base;

    constexpr int kBuf = 128 * 1024;
    auto* buf = static_cast<uint8_t*>(av_malloc(kBuf));
    oc_->pb = avio_alloc_context(buf, kBuf, 1, this, nullptr, &Iec61937Packetizer::writeCb, nullptr);
    oc_->flags |= AVFMT_FLAG_CUSTOM_IO;

    AVDictionary* opts = nullptr;
    if (st_->codecpar->codec_id == AV_CODEC_ID_DTS) {
        av_dict_set_int(&opts, "dtshd_rate", dtshdRate_, 0);
        // 0 = strip HD for a single frame only when it cannot fit. Each occurrence is
        // logged by FFmpeg and counted (nlog::g_dtshdCoreFallbacks) so it is never silent.
        av_dict_set_int(&opts, "dtshd_fallback_time", 0, 0);
    }
    r = avformat_write_header(oc_, &opts);
    av_dict_free(&opts);
    if (r < 0) {
        err = "spdif header failed: " + av_err_str(r);
        teardown();
        return false;
    }
    avio_flush(oc_->pb);
    pending_.clear();
    pendingPtsUs_ = -1;
    packetCounter_ = 0;
    return true;
}

int Iec61937Packetizer::push(const AVPacket* pkt, std::deque<OutputUnit>& out, std::string& err) {
    if (!oc_) {
        err = "spdif muxer not initialised";
        return AVERROR(EINVAL);
    }
    if (st_->codecpar->codec_id == AV_CODEC_ID_TRUEHD) {
        bool paramChange = false;
        if (pkt->size >= 22 && isTrueHdMajorSync(pkt->data, pkt->size)) {
            std::vector<uint8_t> params(pkt->data + 4, pkt->data + 22);
            if (!truehdParams_.empty() && params != truehdParams_) {
                paramChange = true;
                truehdParameterChanges_++;
                auto peakKbps = [](const std::vector<uint8_t>& p) {
                    int ratebits = p[3] == 0xba ? p[4] >> 4 : p[5] >> 4;
                    int64_t rate = ((ratebits & 8) ? 44100 : 48000) << (ratebits & 7);
                    int peak = ((p[14] & 0x7f) << 8) | p[15];  // bytes 18..19 of the unit
                    return peak * rate / 16 / 1000;
                };
                LOGW("TrueHD stream parameters change at %.3f s (peak %lld -> %lld kb/s): %d ms IEC 61937 pause so the receiver restarts",
                     ptsUs(pkt, st_->time_base) / 1e6, static_cast<long long>(peakKbps(truehdParams_)),
                     static_cast<long long>(peakKbps(params)), kTrueHdChangePauseMs);
                // The partly filled MAT frame is dropped with the old muxer; the pause follows
                // the last complete burst, and the new stream starts at this major sync.
                emitPause(out, kTrueHdChangePauseMs);
                std::string err2;
                if (!init(err2)) {
                    err = err2;
                    return AVERROR(EINVAL);
                }
                seenMajorSync_ = true;
                truehdPrevTiming_ = -1;
            }
            truehdParams_ = std::move(params);
        }
        if (!paramChange && seenMajorSync_ && truehdDiscontinuity(pkt)) {
            truehdRestarts_++;
            LOGW("TrueHD timing jumps at %.3f s (splice in the stream): restarting IEC 61937 MAT framing%s",
                 ptsUs(pkt, st_->time_base) / 1e6,
                 isTrueHdMajorSync(pkt->data, pkt->size) ? " at this major sync" : " at the next major sync");
            std::string err2;
            if (!init(err2)) {
                err = err2;
                return AVERROR(EINVAL);
            }
            seenMajorSync_ = false;
        }
        if (!seenMajorSync_) {
            if (!isTrueHdMajorSync(pkt->data, pkt->size)) {
                droppedBeforeSync_++;
                return 0;
            }
            seenMajorSync_ = true;
        }
        if (pkt->size >= 10) {
            if (isTrueHdMajorSync(pkt->data, pkt->size)) {
                // Same rule as FFmpeg's spdif_header_truehd: 40 << (ratebits & 3) samples per unit.
                int ratebits = pkt->data[7] == 0xba ? pkt->data[8] >> 4 : pkt->data[9] >> 4;
                truehdSamplesPerFrame_ = 40 << (ratebits & 3);
            }
            truehdPrevTiming_ = AV_RB16(pkt->data + 2);
        }
    }
    if (pendingPtsUs_ < 0) pendingPtsUs_ = ptsUs(pkt, st_->time_base);

    av_packet_ref(tmp_, pkt);
    tmp_->stream_index = 0;
    // spdif ignores timestamps (AVFMT_NOTIMESTAMPS) but libavformat warns if they are missing;
    // a simple counter keeps the log clean without affecting the output.
    tmp_->pts = tmp_->dts = packetCounter_++;
    tmp_->duration = 0;
    int r = av_write_frame(oc_, tmp_);
    av_packet_unref(tmp_);
    if (r < 0) {
        err = "spdif write failed: " + av_err_str(r);
        return r;
    }
    avio_flush(oc_->pb);
    if (!pending_.empty()) {
        OutputUnit u;
        u.ptsUs = pendingPtsUs_;
        u.data.swap(pending_);
        out.push_back(std::move(u));
        pending_.clear();
        pendingPtsUs_ = -1;
        bursts_++;
    }
    return 0;
}

void Iec61937Packetizer::emitPause(std::deque<OutputUnit>& out, int ms) {
    // IEC 61937-1 pause bursts (data type 3), one per 20 ms MAT repetition period: 61440 bytes =
    // 3840 frames of 8 x 16-bit at 192 kHz. Words are little-endian like the spdif muxer's output.
    constexpr int kPeriodBytes = 61440;
    constexpr uint16_t kGapFrames = kPeriodBytes / 4;  // in 768 kHz IEC 61937 frames
    const uint16_t words[6] = {0xF872, 0x4E1F, 0x0003, 32, kGapFrames, 0};
    for (int t = 0; t < ms; t += 20) {
        OutputUnit u;
        u.data.assign(kPeriodBytes, 0);
        for (int i = 0; i < 6; i++) {
            u.data[2 * i] = words[i] & 0xFF;
            u.data[2 * i + 1] = words[i] >> 8;
        }
        u.isPause = true;
        out.push_back(std::move(u));
    }
}

bool Iec61937Packetizer::truehdDiscontinuity(const AVPacket* pkt) {
    if (pkt->size < 10 || truehdPrevTiming_ < 0 || truehdSamplesPerFrame_ <= 0) return false;
    uint16_t delta = static_cast<uint16_t>(AV_RB16(pkt->data + 2) - truehdPrevTiming_);
    // FFmpeg gives up when the padding needed before a unit reaches half a MAT frame (30720 bytes,
    // 2560 bytes per 1/1200 s), i.e. a gap of more than 12 units; a zero or backwards step (which
    // wraps to a large uint16) is equally impossible in a continuous stream.
    int64_t deltaBytes = static_cast<int64_t>(delta) * 2560 / truehdSamplesPerFrame_;
    return delta == 0 || deltaBytes >= 30720;
}

void Iec61937Packetizer::reset() {
    seenMajorSync_ = false;
    truehdPrevTiming_ = -1;
    std::string err;
    if (!init(err)) LOGE("IEC61937 reset failed: %s", err.c_str());
}

std::string Iec61937Packetizer::describe() const {
    std::string s = "IEC 61937 via FFmpeg spdif muxer";
    if (st_->codecpar->codec_id == AV_CODEC_ID_DTS) {
        s += dtshdRate_ > 0 ? ", DTS-HD type IV at " + std::to_string(dtshdRate_) + " Hz"
                            : ", DTS core bursts only";
    }
    return s;
}

// ------------------------------------------------------------------- PCM (Mode C)

AVChannelLayout PcmPacketizer::layoutForCount(int channels) {
    // Android PCM channel order is the WAVE order, which matches FFmpeg's native order
    // for these masks: 5.1 = FL FR FC LFE BL BR, 7.1 = FL FR FC LFE BL BR SL SR.
    AVChannelLayout l{};
    if (channels <= 1) av_channel_layout_from_mask(&l, AV_CH_LAYOUT_MONO);
    else if (channels == 2) av_channel_layout_from_mask(&l, AV_CH_LAYOUT_STEREO);
    else if (channels <= 6) av_channel_layout_from_mask(&l, AV_CH_LAYOUT_5POINT1_BACK);
    else av_channel_layout_from_mask(&l, AV_CH_LAYOUT_7POINT1);
    return l;
}

PcmPacketizer::PcmPacketizer(AVStream* st, int outChannels, bool floatOut) : st_(st), floatOut_(floatOut) {
    outLayout_ = layoutForCount(outChannels);
    outRate_ = st->codecpar->sample_rate;
}

PcmPacketizer::~PcmPacketizer() {
    swr_free(&swr_);
    avcodec_free_context(&ctx_);
    av_frame_free(&frame_);
    av_channel_layout_uninit(&outLayout_);
}

bool PcmPacketizer::init(std::string& err) {
    const AVCodec* codec = avcodec_find_decoder(st_->codecpar->codec_id);
    if (!codec) {
        err = std::string("no decoder for ") + avcodec_get_name(st_->codecpar->codec_id);
        return false;
    }
    ctx_ = avcodec_alloc_context3(codec);
    avcodec_parameters_to_context(ctx_, st_->codecpar);
    ctx_->thread_count = 1;
    ctx_->pkt_timebase = st_->time_base;
    int r = avcodec_open2(ctx_, codec, nullptr);
    if (r < 0) {
        err = "decoder open failed: " + av_err_str(r);
        return false;
    }
    frame_ = av_frame_alloc();
    if (outRate_ <= 0) {
        err = "unknown sample rate";
        return false;
    }
    return true;
}

int PcmPacketizer::receiveAll(std::deque<OutputUnit>& out, std::string& err) {
    while (true) {
        int r = avcodec_receive_frame(ctx_, frame_);
        if (r == AVERROR(EAGAIN) || r == AVERROR_EOF) return 0;
        if (r < 0) {
            decodeErrors_++;
            err = "decode: " + av_err_str(r);
            return 0;  // keep going; errors are counted
        }
        if (frame_->sample_rate != outRate_) {
            err = "sample rate changed mid-stream (" + std::to_string(frame_->sample_rate) + " Hz)";
            av_frame_unref(frame_);
            return AVERROR(EINVAL);
        }
        if (!swr_) {
            AVChannelLayout in{};
            if (frame_->ch_layout.order == AV_CHANNEL_ORDER_UNSPEC) {
                av_channel_layout_default(&in, frame_->ch_layout.nb_channels);
            } else {
                av_channel_layout_copy(&in, &frame_->ch_layout);
            }
            char desc[128] = {0};
            av_channel_layout_describe(&in, desc, sizeof(desc));
            inLayoutSeen_ = desc;
            int sr = swr_alloc_set_opts2(&swr_, &outLayout_, floatOut_ ? AV_SAMPLE_FMT_FLT : AV_SAMPLE_FMT_S16, outRate_, &in,
                                         static_cast<AVSampleFormat>(frame_->format), frame_->sample_rate, 0,
                                         nullptr);
            av_channel_layout_uninit(&in);
            if (sr < 0 || swr_init(swr_) < 0) {
                err = "swresample init failed";
                av_frame_unref(frame_);
                return AVERROR(EINVAL);
            }
        }
        int maxOut = swr_get_out_samples(swr_, frame_->nb_samples);
        OutputUnit u;
        u.data.resize(static_cast<size_t>(maxOut) * outLayout_.nb_channels * bytesPerSample());
        uint8_t* dst = u.data.data();
        int n = swr_convert(swr_, &dst, maxOut, const_cast<const uint8_t**>(frame_->extended_data),
                            frame_->nb_samples);
        if (n > 0) {
            const size_t frameBytes = static_cast<size_t>(outLayout_.nb_channels) * bytesPerSample();
            u.data.resize(static_cast<size_t>(n) * frameBytes);
            u.ptsUs = frame_->pts != AV_NOPTS_VALUE ? av_rescale_q(frame_->pts, st_->time_base, AV_TIME_BASE_Q) : -1;
            // Encoder priming (e.g. AC3/E-AC3 256 samples, AAC 1024) is not presented.
            // Exact count: codecpar->initial_padding, applied to the first frame when decoding
            // starts at the stream's first timestamp. Fallback when that is not signalled: drop
            // samples with negative timestamps (millisecond-precision in MKV, so approximate).
            const bool firstFrame = !sawFirstFrame_;
            sawFirstFrame_ = true;
            const int padding = st_->codecpar->initial_padding;
            const bool atStreamStart = frame_->pts != AV_NOPTS_VALUE && st_->start_time != AV_NOPTS_VALUE &&
                                       frame_->pts <= st_->start_time;
            if (firstFrame && padding > 0 && atStreamStart) {
                int64_t skip = std::min<int64_t>(padding, n);
                trimmedSamples_ += skip;
                u.data.erase(u.data.begin(), u.data.begin() + static_cast<ptrdiff_t>(skip * frameBytes));
                u.ptsUs = 0;
            } else if (padding == 0 && frame_->pts != AV_NOPTS_VALUE && u.ptsUs < 0) {
                int64_t skip = av_rescale(-u.ptsUs, outRate_, AV_TIME_BASE);
                if (skip >= n) {
                    trimmedSamples_ += n;
                    u.data.clear();
                } else {
                    trimmedSamples_ += skip;
                    u.data.erase(u.data.begin(), u.data.begin() + static_cast<ptrdiff_t>(skip * frameBytes));
                    u.ptsUs = 0;
                }
            }
            if (!u.data.empty()) out.push_back(std::move(u));
        }
        av_frame_unref(frame_);
    }
}

int PcmPacketizer::push(const AVPacket* pkt, std::deque<OutputUnit>& out, std::string& err) {
    int r = avcodec_send_packet(ctx_, pkt);
    if (r < 0 && r != AVERROR(EAGAIN)) {
        decodeErrors_++;
        err = "decode send: " + av_err_str(r);
        return 0;
    }
    return receiveAll(out, err);
}

void PcmPacketizer::drain(std::deque<OutputUnit>& out) {
    std::string err;
    avcodec_send_packet(ctx_, nullptr);
    receiveAll(out, err);
}

void PcmPacketizer::reset() {
    avcodec_flush_buffers(ctx_);
    sawFirstFrame_ = false;
    if (swr_) swr_close(swr_), swr_init(swr_);
}

std::string PcmPacketizer::describe() const {
    char desc[128] = {0};
    av_channel_layout_describe(&outLayout_, desc, sizeof(desc));
    return std::string("FFmpeg decode -> PCM ") + (floatOut_ ? "float32 " : "s16 ") + desc + " @ " +
           std::to_string(outRate_) + " Hz";
}
