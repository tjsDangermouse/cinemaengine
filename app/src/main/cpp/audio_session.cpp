#include "audio_session.h"

#include <algorithm>
#include <cstring>

#include "dovi_rpu.h"
#include "json_writer.h"
#include "native_log.h"

namespace {
constexpr int kAudioWaitMs = 250;
// An accurate seek drops at most this many audio packets (a 10 s GOP of TrueHD is ~12,000).
constexpr int64_t kMaxSeekSkipPackets = 20000;

bool st_is_truehd(DemuxEngine* d, int index) {
    AVStream* st = d->stream(index);
    return st && st->codecpar->codec_id == AV_CODEC_ID_TRUEHD;
}
}

AudioSession::AudioSession(std::unique_ptr<DemuxEngine> demux, JavaVM* vm) : demux_(std::move(demux)) {
    reader_ = std::make_unique<PacketReader>(*demux_, vm);
    subtitles_ = std::make_unique<SubtitleDecoder>(*demux_, *reader_);
    pkt_ = av_packet_alloc();
    videoPkt_ = av_packet_alloc();
}

AudioSession::~AudioSession() {
    subtitles_.reset();
    reader_.reset();  // joins the reader thread before the demuxer goes away
    av_bsf_free(&videoBsf_);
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
        if (audioSkipBeforeUs_ >= 0) {
            // Accurate seek: drop whole packets that end before the target. Every packetizer starts
            // afresh after a seek (TrueHD waits for the next major sync), so this is the same as
            // having seeked exactly there.
            // A packet without a timestamp (later packets of a Matroska lace) follows one that was
            // dropped, so it is before the target too. Bounded, in case a stream has no timestamps.
            AVStream* ast = demux_->stream(cfg_.streamIndex);
            int64_t ts = pkt_->pts != AV_NOPTS_VALUE ? pkt_->pts : pkt_->dts;
            bool before = ast && (ts == AV_NOPTS_VALUE ||
                av_rescale_q(ts + std::max<int64_t>(pkt_->duration, 0), ast->time_base, AV_TIME_BASE_Q) <= audioSkipBeforeUs_);
            if (before && ++skippedThisSeek_ <= kMaxSeekSkipPackets) {
                audioPacketsSkippedForSeek_++;
                av_packet_unref(pkt_);
                continue;
            }
            audioSkipBeforeUs_ = -1;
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
    lastIsPause_ = u.isPause;
    queue_.pop_front();
    unitsOut_++;
    bytesOut_ += n;
    return n;
}

bool AudioSession::seekUs(int64_t posUs, bool accurate) {
    std::lock_guard<std::mutex> lock(mutex_);
    std::string err;
    if (!reader_->seekUs(posUs, err)) {
        setError(err);
        return false;
    }
    queue_.clear();
    eof_ = false;
    {
        AVFormatContext* fmt = demux_->fmt();
        int64_t base = fmt->start_time != AV_NOPTS_VALUE ? fmt->start_time : 0;
        audioSkipBeforeUs_ = (accurate && posUs > 0) ? base + posUs : -1;
        skippedThisSeek_ = 0;
    }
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
    j.kv("audioPacketsSkippedForSeek", audioPacketsSkippedForSeek_.load());
    j.kv("lastPtsUs", lastPtsUs_.load());
    j.kv("ioBytesRead", demux_->io()->bytesRead());
    j.kv("ioReadCalls", demux_->io()->readCalls());
    j.kv("ioErrors", demux_->io()->ioErrors());
    j.kv("ioSeeks", demux_->io()->seeks());
    j.kv("dtshdCoreFallbackFrames", nlog::g_dtshdCoreFallbacks.load() - dtshdFallbackBase_);
    j.kv("videoPacketsOut", videoPacketsOut_.load());
    j.kv("videoBytesOut", videoBytesOut_.load());
    j.kv("dvNalsDropped", dvNalsDropped_.load());
    j.kv("dvBytesDropped", dvBytesDropped_.load());
    {
        std::lock_guard<std::mutex> vlock(videoMutex_);
        if (videoDvMode_ == DvMode::ToP81) {
            j.kv("dvRpusConvertedToP81", videoDvRpusConverted_);
            j.kv("dvRpuConversionErrors", videoDvRpuConversionErrors_);
            if (!videoDvLastConversionError_.empty()) j.kv("dvLastConversionError", videoDvLastConversionError_);
        }
        if (videoDvMode_ == DvMode::P7Auto) {
            j.kv("dvP7EnhancementLayer", videoDvElType_.empty() ? "not seen yet" : videoDvElType_);
            j.kv("dvP7Stripping", videoDvStripping_);
            j.kv("dvRpusChecked", videoDvRpusChecked_);
        }
    }
    j.kvRaw("reader", reader_->statsJson());
    j.kvRaw("subtitles", subtitles_->statsJson());
    // Packetizer-specific counters are read without the session mutex; they are
    // only written on the playback thread and read approximately for display.
    if (auto* raw = dynamic_cast<RawPacketizer*>(packetizer_.get())) {
        j.kv("truehdUnitsDroppedBeforeSync", raw->truehdUnitsDroppedBeforeSync());
    } else if (auto* iec = dynamic_cast<Iec61937Packetizer*>(packetizer_.get())) {
        j.kv("iecBursts", iec->bursts());
        if (st_is_truehd(demux_.get(), cfg_.streamIndex)) {
            j.kv("truehdUnitsDroppedBeforeSync", iec->truehdUnitsDroppedBeforeSync());
            j.kv("truehdRestarts", iec->truehdRestarts());
            j.kv("truehdParameterChanges", iec->truehdParameterChanges());
        }
    } else if (auto* pcm = dynamic_cast<PcmPacketizer*>(packetizer_.get())) {
        j.kv("pcmDecodeErrors", pcm->decodeErrors());
        j.kv("pcmInputLayout", pcm->inLayoutSeen());
        j.kv("pcmPrimingSamplesTrimmed", pcm->trimmedSamples());
    }
    j.endObject();
    return j.str();
}

std::string AudioSession::selectVideo(int streamIndex) {
    std::lock_guard<std::mutex> lock(mutex_);  // excludes audio reads and seeks during the change
    std::lock_guard<std::mutex> vlock(videoMutex_);
    JsonWriter j;
    j.beginObject();
    auto fail = [&](const std::string& e) {
        setError(e);
        j.kv("ok", false).kv("error", e).endObject();
        return j.str();
    };
    av_bsf_free(&videoBsf_);
    av_packet_unref(videoPkt_);
    AVStream* st = nullptr;
    if (streamIndex >= 0) {
        st = demux_->stream(streamIndex);
        if (!st || st->codecpar->codec_type != AVMEDIA_TYPE_VIDEO) {
            return fail("stream " + std::to_string(streamIndex) + " is not a video stream");
        }
    }
    std::string err;
    if (!reader_->select(reader_->audioIndex(), streamIndex, err)) return fail(err);
    if (!st) {
        j.kv("ok", true).endObject();
        return j.str();
    }

    const AVCodecParameters* par = st->codecpar;
    const char* mime = nullptr;
    const char* bsfName = nullptr;
    switch (par->codec_id) {
        case AV_CODEC_ID_H264: mime = "video/avc"; bsfName = "h264_mp4toannexb"; break;
        case AV_CODEC_ID_HEVC: mime = "video/hevc"; bsfName = "hevc_mp4toannexb"; break;
        default:
            return fail(std::string("video codec ") + avcodec_get_name(par->codec_id) +
                        " is not supported yet (H.264 and HEVC only)");
    }
    const AVBitStreamFilter* f = av_bsf_get_by_name(bsfName);
    if (!f) return fail(std::string(bsfName) + " is not compiled into FFmpeg; rebuild with build_ffmpeg.sh");
    int r = av_bsf_alloc(f, &videoBsf_);
    if (r >= 0) r = avcodec_parameters_copy(videoBsf_->par_in, par);
    if (r >= 0) {
        videoBsf_->time_base_in = st->time_base;
        r = av_bsf_init(videoBsf_);
    }
    if (r < 0) {
        av_bsf_free(&videoBsf_);
        return fail(std::string(bsfName) + " init failed: " + av_err_str(r));
    }
    videoBsfDrained_ = true;
    hevcLengthSize_ = 0;
    videoDvMode_ = DvMode::Pass;
    videoDvStripping_ = false;
    videoDvElType_.clear();
    videoDvRpusChecked_ = 0;
    videoDvRpusConverted_ = 0;
    videoDvRpuConversionErrors_ = 0;
    videoDvLastConversionError_.clear();
    // hvcC (version 1, at least 23 bytes): lengthSizeMinusOne is in byte 21. Annex-B extradata
    // means the packets are Annex-B already and pass through the filter unchanged.
    if (par->codec_id == AV_CODEC_ID_HEVC && par->extradata_size >= 23 && par->extradata[0] == 1) {
        hevcLengthSize_ = (par->extradata[21] & 3) + 1;
    }

    j.kv("ok", true);
    j.kv("stream", streamIndex);
    j.kv("mime", mime);
    j.kv("codec", avcodec_get_name(par->codec_id));
    j.kv("profile", par->profile);
    j.kv("level", par->level);
    j.kv("width", par->width);
    j.kv("height", par->height);
    AVRational fr = st->avg_frame_rate.num ? st->avg_frame_rate : st->r_frame_rate;
    j.kv("frameRate", fr.den ? av_q2d(fr) : 0.0);
    // Parameter sets after conversion (Annex-B), for csd-0/csd-1.
    const AVCodecParameters* out = videoBsf_->par_out;
    std::string hex;
    static const char* digits = "0123456789abcdef";
    for (int i = 0; i < out->extradata_size; i++) {
        hex += digits[out->extradata[i] >> 4];
        hex += digits[out->extradata[i] & 15];
    }
    j.kv("csdHex", hex);
    j.kv("colorPrimaries", static_cast<int>(par->color_primaries));
    j.kv("colorTransfer", static_cast<int>(par->color_trc));
    j.kv("colorSpace", static_cast<int>(par->color_space));
    j.kv("colorRange", static_cast<int>(par->color_range));
    const AVPacketSideData* md = av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data,
                                                         AV_PKT_DATA_MASTERING_DISPLAY_METADATA);
    if (md) {
        auto* m = reinterpret_cast<const AVMasteringDisplayMetadata*>(md->data);
        if (m->has_primaries && m->has_luminance) {
            j.beginObjectIn("mastering");
            const char* names[3] = {"r", "g", "b"};
            for (int c = 0; c < 3; c++) {
                j.kv((std::string(names[c]) + "x").c_str(), av_q2d(m->display_primaries[c][0]));
                j.kv((std::string(names[c]) + "y").c_str(), av_q2d(m->display_primaries[c][1]));
            }
            j.kv("wx", av_q2d(m->white_point[0]));
            j.kv("wy", av_q2d(m->white_point[1]));
            j.kv("maxLum", av_q2d(m->max_luminance));
            j.kv("minLum", av_q2d(m->min_luminance));
            j.endObject();
        }
    }
    // Not in the container: from the stream's SEI, read at open.
    hdrsei::StaticHdr sei = demux_->streamHdr(streamIndex);
    if (!md && sei.hasMastering) {
        j.beginObjectIn("mastering");
        const char* names[3] = {"r", "g", "b"};
        for (int c = 0; c < 3; c++) {
            j.kv((std::string(names[c]) + "x").c_str(), sei.primaries[c][0]);
            j.kv((std::string(names[c]) + "y").c_str(), sei.primaries[c][1]);
        }
        j.kv("wx", sei.whitePoint[0]);
        j.kv("wy", sei.whitePoint[1]);
        j.kv("maxLum", sei.maxLuminance);
        j.kv("minLum", sei.minLuminance);
        j.kv("source", "stream SEI");
        j.endObject();
    }
    const AVPacketSideData* cl = av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data,
                                                         AV_PKT_DATA_CONTENT_LIGHT_LEVEL);
    if (cl) {
        auto* c = reinterpret_cast<const AVContentLightMetadata*>(cl->data);
        j.kv("maxCll", static_cast<int64_t>(c->MaxCLL));
        j.kv("maxFall", static_cast<int64_t>(c->MaxFALL));
    } else if (sei.hasLightLevel) {
        j.kv("maxCll", static_cast<int64_t>(sei.maxCll));
        j.kv("maxFall", static_cast<int64_t>(sei.maxFall));
    }
    const AVPacketSideData* dv = av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data,
                                                         AV_PKT_DATA_DOVI_CONF);
    if (dv && dv->size >= sizeof(AVDOVIDecoderConfigurationRecord)) {
        auto* cfg = reinterpret_cast<const AVDOVIDecoderConfigurationRecord*>(dv->data);
        j.beginObjectIn("dolbyVision");
        j.kv("profile", static_cast<int>(cfg->dv_profile));
        j.kv("level", static_cast<int>(cfg->dv_level));
        j.kv("rpuPresent", cfg->rpu_present_flag != 0);
        j.kv("elPresent", cfg->el_present_flag != 0);
        j.kv("blPresent", cfg->bl_present_flag != 0);
        j.kv("blCompatibilityId", static_cast<int>(cfg->dv_bl_signal_compatibility_id));
        std::string el = demux_->dvP7EnhancementLayer(streamIndex);
        if (!el.empty()) j.kv("p7EnhancementLayer", el);
        j.endObject();
    }
    j.endObject();
    LOGI("video stream %d: %s %dx%d via %s", streamIndex, mime, par->width, par->height, bsfName);
    return j.str();
}

namespace {
// Unsigned Exp-Golomb from a NAL payload (emulation-prevention bytes are rare this early and ignored).
int readUe(const uint8_t* p, int size, int bitPos) {
    int zeros = 0;
    auto bit = [&](int i) { return (i / 8 < size) ? (p[i / 8] >> (7 - i % 8)) & 1 : 1; };
    while (bit(bitPos) == 0 && zeros < 31) { zeros++; bitPos++; }
    bitPos++;
    int v = 0;
    for (int i = 0; i < zeros; i++) v = (v << 1) | bit(bitPos++);
    return (1 << zeros) - 1 + v;
}
}  // namespace

std::string AudioSession::trackParameterSets(const uint8_t* d, int size, bool hevc) {
    std::string change;
    std::map<int, std::vector<uint8_t>> packetSets;
    auto nextStart = [&](int from) {
        for (int k = from; k + 3 <= size; k++)
            if (d[k] == 0 && d[k + 1] == 0 && d[k + 2] == 1) return k;
        return -1;
    };
    int s = nextStart(0);
    while (s >= 0) {
        int b = s + 3;
        int e = nextStart(b);
        int end = e < 0 ? size : e;
        while (end > b && d[end - 1] == 0) end--;  // trailing zero of a 4-byte start code
        if (end - b >= 3) {
            int type = hevc ? (d[b] >> 1) & 0x3f : d[b] & 0x1f;
            const uint8_t* pl = d + b + (hevc ? 2 : 1);
            int plSize = end - b - (hevc ? 2 : 1);
            int key = -1;
            if (hevc) {
                if (type == 32) key = (32 << 8) | (pl[0] >> 4);                   // vps_video_parameter_set_id
                else if (type == 33) key = 33 << 8;                                // sps id follows the PTL; one SPS is usual
                else if (type == 34) key = (34 << 8) | readUe(pl, plSize, 0);     // pps_pic_parameter_set_id
            } else {
                if (type == 7) key = 7 << 8;
                else if (type == 8) key = (8 << 8) | readUe(pl, plSize, 0);
            }
            // If a packet repeats a parameter set, the last one is what the following slices use.
            if (key >= 0) packetSets[key] = std::vector<uint8_t>(d + b, d + end);
        }
        s = e;
    }
    for (auto& [key, bytes] : packetSets) {
        auto it = videoParamSets_.find(key);
        if (it != videoParamSets_.end() && it->second != bytes) {
            int type = key >> 8;
            const char* name = hevc ? (type == 32 ? "VPS" : type == 33 ? "SPS" : "PPS") : (type == 7 ? "SPS" : "PPS");
            if (!change.empty()) change += ", ";
            change += std::string(name) + " " + std::to_string(key & 0xff);
        }
        videoParamSets_[key] = std::move(bytes);
    }
    return change;
}

// Length-prefixed HEVC -> Annex-B, in place. Parameter sets are added only to an IRAP packet that
// carries none, and then the latest ones seen (from the container, updated by in-band sets), placed
// right before the first IRAP NAL as hevc_mp4toannexb does. Called with videoMutex_ held.
int AudioSession::convertHevcLocked(AVPacket* pkt) {
    const uint8_t* p = pkt->data;
    int left = pkt->size;
    bool hasSets = false;
    hevcOut_.clear();
    hevcOut_.reserve(pkt->size + 64);
    // First pass: validate and look for in-band parameter sets.
    for (const uint8_t* q = p; left > 0;) {
        if (left < hevcLengthSize_) return AVERROR_INVALIDDATA;
        uint32_t n = 0;
        for (int i = 0; i < hevcLengthSize_; i++) n = (n << 8) | *q++;
        left -= hevcLengthSize_;
        if (n < 2 || n > static_cast<uint32_t>(left)) return AVERROR_INVALIDDATA;
        int t = (q[0] >> 1) & 0x3f;
        if (t >= 32 && t <= 34) hasSets = true;
        if (t == 62 && videoDvMode_ == DvMode::P7Auto && !videoDvStripping_) {
            dovi::RpuInfo info = dovi::classifyRpu(q, static_cast<int>(n));
            videoDvRpusChecked_++;
            std::string type = dovi::elTypeName(info.el);
            if (info.el == dovi::ElType::Fel || info.el == dovi::ElType::Unknown) {
                videoDvStripping_ = true;
                videoDvElType_ = info.error.empty() ? type : type + " (" + info.error + ")";
                LOGW("video: Dolby Vision P7 %s at pts %lld: RPU and EL dropped, HDR10 base layer from here on",
                     videoDvElType_.c_str(), static_cast<long long>(pkt->pts));
            } else if (videoDvElType_ != type) {
                videoDvElType_ = type;
                LOGI("video: Dolby Vision P7 %s: RPU and EL passed to the decoder", type.c_str());
            }
        }
        q += n;
        left -= static_cast<int>(n);
    }
    static const uint8_t kStart[4] = {0, 0, 0, 1};
    auto append = [&](const uint8_t* d, size_t n) {
        hevcOut_.insert(hevcOut_.end(), kStart, kStart + 4);
        hevcOut_.insert(hevcOut_.end(), d, d + n);
    };
    bool inserted = hasSets;
    left = pkt->size;
    while (left > 0) {
        uint32_t n = 0;
        for (int i = 0; i < hevcLengthSize_; i++) n = (n << 8) | *p++;
        left -= hevcLengthSize_;
        int t = (p[0] >> 1) & 0x3f;
        if (videoDvMode_ == DvMode::ToP81 && (t == 62 || t == 63)) {
            if (t == 62) {
                std::string err;
                if (dovi::convertToProfile81(p, static_cast<int>(n), rpuOut_, err)) {
                    videoDvRpusConverted_++;
                    hevcOut_.insert(hevcOut_.end(), kStart, kStart + 4);
                    hevcOut_.insert(hevcOut_.end(), rpuOut_.begin(), rpuOut_.end());
                } else {
                    if (videoDvRpuConversionErrors_++ < 5)
                        LOGW("video: RPU at pts %lld not converted to Profile 8.1 (%s); dropped",
                             static_cast<long long>(pkt->pts), err.c_str());
                    videoDvLastConversionError_ = err;
                }
            } else {
                dvNalsDropped_++;
                dvBytesDropped_ += n;
            }
            p += n;
            left -= static_cast<int>(n);
            continue;
        }
        bool strip = videoDvMode_ == DvMode::Strip || (videoDvMode_ == DvMode::P7Auto && videoDvStripping_);
        if (strip && (t == 62 || t == 63)) {  // Dolby Vision RPU / enhancement layer
            dvNalsDropped_++;
            dvBytesDropped_ += n;
            p += n;
            left -= static_cast<int>(n);
            continue;
        }
        if (!inserted && t >= 16 && t <= 23) {  // IRAP (BLA, IDR, CRA, reserved IRAP)
            for (auto& [key, bytes] : videoParamSets_) append(bytes.data(), bytes.size());  // VPS, SPS, PPS order
            inserted = true;
        }
        append(p, n);
        p += n;
        left -= static_cast<int>(n);
    }
    AVPacket* out = av_packet_alloc();
    if (!out) return AVERROR(ENOMEM);
    int r = av_new_packet(out, static_cast<int>(hevcOut_.size()));
    if (r >= 0) r = av_packet_copy_props(out, pkt);
    if (r < 0) {
        av_packet_free(&out);
        return r;
    }
    memcpy(out->data, hevcOut_.data(), hevcOut_.size());
    av_packet_unref(pkt);
    av_packet_move_ref(pkt, out);
    av_packet_free(&out);
    return 0;
}

bool AudioSession::setVideoDolbyVisionMode(int mode) {
    std::lock_guard<std::mutex> vlock(videoMutex_);
    if (mode < 0 || mode > 3) {
        setError("unknown Dolby Vision mode " + std::to_string(mode));
        return false;
    }
    auto m = static_cast<DvMode>(mode);
    if (m != DvMode::Pass && hevcLengthSize_ == 0) {
        setError("cannot separate the Dolby Vision layers: HEVC stream is not length-prefixed");
        return false;
    }
    videoDvMode_ = m;
    videoDvStripping_ = false;
    videoDvElType_.clear();
    LOGI("video: Dolby Vision units: %s",
         m == DvMode::Pass    ? "passed through"
         : m == DvMode::Strip ? "dropped (base layer only)"
         : m == DvMode::ToP81 ? "RPUs converted to Profile 8.1, enhancement layer dropped"
                              : "checked per RPU (minimal EL kept, full EL dropped)");
    return true;
}

// Pulls the next converted packet into videoPkt_. Called with videoMutex_ held.
int AudioSession::fetchVideoLocked(int timeoutMs) {
    while (true) {
        if (!videoBsfDrained_) {
            int r = av_bsf_receive_packet(videoBsf_, videoPkt_);
            if (r == 0) return 0;
            videoBsfDrained_ = true;
            if (r != AVERROR(EAGAIN)) {
                if (r == AVERROR_EOF) return kReadEof;
                setError("video bitstream conversion failed: " + av_err_str(r));
                return kReadError;
            }
        }
        int vi = reader_->videoIndex();
        int r = reader_->take(vi, videoPkt_, timeoutMs);
        if (hevcLengthSize_ > 0 && r == 0) {
            int cr = convertHevcLocked(videoPkt_);
            if (cr < 0) {
                av_packet_unref(videoPkt_);
                setError("video packet is not valid HEVC (length-prefixed NAL units): " + av_err_str(cr));
                return kReadError;
            }
            return 0;
        }
        if (hevcLengthSize_ > 0 && r == AVERROR_EOF) return kReadEof;
        if (r == AVERROR_EOF) {
            av_bsf_send_packet(videoBsf_, nullptr);  // flush
            videoBsfDrained_ = false;
            int rr = av_bsf_receive_packet(videoBsf_, videoPkt_);
            videoBsfDrained_ = true;
            return rr == 0 ? 0 : kReadEof;
        }
        if (r == PacketReader::kTimeout) return kReadWouldBlock;
        if (r == PacketReader::kAborted) return kReadAborted;
        if (r < 0) {
            setError(reader_->lastError());
            return kReadError;
        }
        int sr = av_bsf_send_packet(videoBsf_, videoPkt_);
        av_packet_unref(videoPkt_);
        if (sr < 0) {
            setError("video bitstream conversion rejected a packet: " + av_err_str(sr));
            return kReadError;
        }
        videoBsfDrained_ = false;
    }
}

int AudioSession::readVideoPacket(uint8_t* dst, int capacity, int timeoutMs) {
    std::lock_guard<std::mutex> lock(videoMutex_);
    if (reader_->videoIndex() < 0 || !videoBsf_) {
        setError("no video stream selected");
        return kReadError;
    }
    // After a seek the converter must not hold packets from before it. The decoder is flushed by
    // a seek too, so parameter sets after it are a fresh start, not a change.
    int64_t serial = seeks_.load();
    if (serial != videoSerialSeen_) {
        if (videoSerialSeen_ >= 0) {
            av_bsf_flush(videoBsf_);
            av_packet_unref(videoPkt_);
            videoBsfDrained_ = true;
        }
        videoSerialSeen_ = serial;
        videoParamSets_.clear();
        const AVCodecParameters* out = videoBsf_->par_out;
        trackParameterSets(out->extradata, out->extradata_size, out->codec_id == AV_CODEC_ID_HEVC);
    }
    // A packet that didn't fit last time is still held; offer it again.
    if (!videoPkt_->data) {
        int r = fetchVideoLocked(timeoutMs);
        if (r != 0) return r;
    }
    if (videoPkt_->size > capacity) {
        setError("video packet of " + std::to_string(videoPkt_->size) + " bytes exceeds buffer of " +
                 std::to_string(capacity));
        return kReadNoSpace;
    }
    AVStream* st = demux_->stream(reader_->videoIndex());
    AVRational tb = videoBsf_->time_base_out.num ? videoBsf_->time_base_out : st->time_base;
    auto us = [&](int64_t ts) { return ts == AV_NOPTS_VALUE ? int64_t(-1) : av_rescale_q(ts, tb, AV_TIME_BASE_Q); };
    memcpy(dst, videoPkt_->data, videoPkt_->size);
    int n = videoPkt_->size;
    std::string change = trackParameterSets(videoPkt_->data, videoPkt_->size, st->codecpar->codec_id == AV_CODEC_ID_HEVC);
    lastVideo_ = VideoPacketInfo{us(videoPkt_->pts), us(videoPkt_->dts), (videoPkt_->flags & AV_PKT_FLAG_KEY) != 0};
    if (!change.empty()) LOGW("video parameter sets change at %.3f s: %s", lastVideo_.ptsUs / 1e6, change.c_str());
    av_packet_unref(videoPkt_);
    videoPacketsOut_++;
    videoBytesOut_ += n;
    return n;
}

VideoPacketInfo AudioSession::lastVideoPacket() const {
    std::lock_guard<std::mutex> lock(videoMutex_);
    return lastVideo_;
}
