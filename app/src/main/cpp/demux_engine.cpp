#include "demux_engine.h"

#include "dovi_rpu.h"

#include <algorithm>
#include <cctype>
#include <vector>

#include "json_writer.h"
#include "native_log.h"

namespace {

// Deep-probe limits: enough to decode a few frames of every audio stream in a
// 4K remux without reading excessive data over the network.
constexpr int64_t kProbeMaxBytes = 48LL * 1024 * 1024;
constexpr int kProbeMaxPackets = 4000;
constexpr int kProbePacketsPerStream = 12;

std::string lower(std::string s) {
    std::transform(s.begin(), s.end(), s.begin(), [](unsigned char c) { return std::tolower(c); });
    return s;
}

std::string tag(AVDictionary* md, const char* key) {
    AVDictionaryEntry* e = av_dict_get(md, key, nullptr, 0);
    return e && e->value ? std::string(e->value) : std::string();
}

// mkvmerge writes per-track statistics tags such as "BPS" / "BPS-eng".
int64_t bpsTag(AVDictionary* md) {
    for (const char* k : {"BPS", "BPS-eng"}) {
        std::string v = tag(md, k);
        if (!v.empty()) return strtoll(v.c_str(), nullptr, 10);
    }
    return 0;
}

const char* mediaTypeName(AVMediaType t) {
    const char* n = av_get_media_type_string(t);
    return n ? n : "unknown";
}

std::string layoutString(const AVChannelLayout& l) {
    char buf[128] = {0};
    if (l.nb_channels <= 0) return {};
    av_channel_layout_describe(&l, buf, sizeof(buf));
    return buf;
}

}  // namespace

DemuxEngine::DemuxEngine(std::unique_ptr<JavaMediaIO> io) : io_(std::move(io)) {}

DemuxEngine::~DemuxEngine() {
    if (fmt_) avformat_close_input(&fmt_);
}

int DemuxEngine::interruptCb(void* opaque) {
    auto* st = static_cast<InterruptState*>(opaque);
    if (st->abort.load()) return 1;
    int64_t dl = st->deadlineUs.load();
    return (dl > 0 && av_gettime_relative() > dl) ? 1 : 0;
}

AVStream* DemuxEngine::stream(int index) const {
    if (!fmt_ || index < 0 || index >= static_cast<int>(fmt_->nb_streams)) return nullptr;
    return fmt_->streams[index];
}

const AudioProbe* DemuxEngine::probe(int index) const {
    auto it = probes_.find(index);
    return it == probes_.end() ? nullptr : &it->second;
}

bool DemuxEngine::open(int64_t timeoutMs, OpenFailure& failure, std::string& err) {
    failure = OpenFailure::None;
    if (!io_->init(err)) {
        failure = OpenFailure::Network;
        return false;
    }
    fmt_ = avformat_alloc_context();
    fmt_->pb = io_->avio();
    fmt_->flags |= AVFMT_FLAG_CUSTOM_IO;
    fmt_->interrupt_callback.callback = &DemuxEngine::interruptCb;
    fmt_->interrupt_callback.opaque = &interrupt_;
    // Bounded stream analysis. Video pixel format and attached pictures can never be resolved
    // here (no video/image decoders are compiled in), so avformat_find_stream_info would always
    // read to its limits; keep them small. Audio details come from deepProbeAudio() instead.
    fmt_->probesize = 8LL * 1024 * 1024;
    fmt_->max_analyze_duration = 3LL * AV_TIME_BASE;

    interrupt_.deadlineUs = timeoutMs > 0 ? av_gettime_relative() + timeoutMs * 1000 : 0;

    int ret = avformat_open_input(&fmt_, nullptr, nullptr, nullptr);
    auto classify = [&](int r, const char* stage) {
        if (interrupt_.abort.load()) {
            failure = OpenFailure::Aborted;
            err = std::string(stage) + ": aborted";
        } else if (r == AVERROR_EXIT || r == AVERROR(ETIMEDOUT)) {
            failure = OpenFailure::Timeout;
            err = std::string(stage) + ": timed out after " + std::to_string(timeoutMs) + " ms";
        } else if (!io_->lastError().empty()) {
            failure = OpenFailure::Network;
            err = std::string(stage) + ": " + io_->lastError();
        } else {
            failure = OpenFailure::Container;
            err = std::string(stage) + ": " + av_err_str(r);
        }
    };
    if (ret < 0) {
        classify(ret, "avformat_open_input");
        // avformat_open_input frees fmt_ on failure.
        fmt_ = nullptr;
        return false;
    }

    // Attachments (cover art, fonts) and subtitles are never needed for audio validation.
    for (unsigned i = 0; i < fmt_->nb_streams; i++) {
        AVStream* st = fmt_->streams[i];
        if (st->codecpar->codec_type == AVMEDIA_TYPE_ATTACHMENT ||
            (st->disposition & AV_DISPOSITION_ATTACHED_PIC)) {
            st->discard = AVDISCARD_ALL;
        }
    }

    ret = avformat_find_stream_info(fmt_, nullptr);
    if (ret < 0) {
        classify(ret, "avformat_find_stream_info");
        return false;
    }

    bool hasAudio = false;
    for (unsigned i = 0; i < fmt_->nb_streams; i++) {
        if (fmt_->streams[i]->codecpar->codec_type == AVMEDIA_TYPE_AUDIO) hasAudio = true;
    }
    if (!hasAudio) {
        failure = OpenFailure::NoAudio;
        err = "no audio streams in container";
        return false;
    }

    deepProbeAudio();
    interrupt_.deadlineUs = 0;  // playback reads have no global deadline
    LOGI("opened %s, %u streams, duration %.1fs", fmt_->iformat->name, fmt_->nb_streams,
         fmt_->duration > 0 ? fmt_->duration / 1e6 : -1.0);
    return true;
}

void DemuxEngine::deepProbeAudio() {
    struct Dec {
        AVCodecContext* ctx = nullptr;
        int fed = 0;
    };
    std::map<int, Dec> decs;

    // Profile 7 HEVC video stays readable until its first RPU has been classified (see
    // inspectDvP7Packet); the player chooses between the HEVC decoder and Profile 8.1 conversion by it.
    auto isDvP7 = [](const AVStream* st) {
        if (st->codecpar->codec_id != AV_CODEC_ID_HEVC || (st->disposition & AV_DISPOSITION_ATTACHED_PIC)) return false;
        const AVPacketSideData* sd = av_packet_side_data_get(st->codecpar->coded_side_data, st->codecpar->nb_coded_side_data,
                                                             AV_PKT_DATA_DOVI_CONF);
        return sd && sd->size >= sizeof(AVDOVIDecoderConfigurationRecord) &&
               reinterpret_cast<const AVDOVIDecoderConfigurationRecord*>(sd->data)->dv_profile == 7;
    };
    for (unsigned i = 0; i < fmt_->nb_streams; i++) {
        AVStream* st = fmt_->streams[i];
        if (st->codecpar->codec_type != AVMEDIA_TYPE_AUDIO) {
            st->discard = isDvP7(st) ? AVDISCARD_DEFAULT : AVDISCARD_ALL;
            continue;
        }
        AudioProbe& p = probes_[i];
        p.attempted = true;
        const AVCodec* codec = avcodec_find_decoder(st->codecpar->codec_id);
        if (!codec) {
            p.error = "no FFmpeg decoder compiled in for this codec";
            continue;
        }
        AVCodecContext* ctx = avcodec_alloc_context3(codec);
        avcodec_parameters_to_context(ctx, st->codecpar);
        ctx->thread_count = 1;
        ctx->pkt_timebase = st->time_base;
        int r = avcodec_open2(ctx, codec, nullptr);
        if (r < 0) {
            p.error = "decoder open failed: " + av_err_str(r);
            avcodec_free_context(&ctx);
            continue;
        }
        decs[i].ctx = ctx;
    }

    AVPacket* pkt = av_packet_alloc();
    AVFrame* frame = av_frame_alloc();
    int64_t startBytes = io_->bytesRead();
    int packets = 0;

    auto allDone = [&]() {
        for (auto& [idx, d] : decs) {
            if (!probes_[idx].decodedFrame || d.fed < kProbePacketsPerStream) return false;
        }
        return true;
    };

    while (!decs.empty() && !allDone()) {
        if (io_->bytesRead() - startBytes > kProbeMaxBytes || packets > kProbeMaxPackets) break;
        int r = av_read_frame(fmt_, pkt);
        if (r < 0) break;
        packets++;
        if (fmt_->streams[pkt->stream_index]->codecpar->codec_type == AVMEDIA_TYPE_VIDEO) {
            // Attached pictures arrive even when discarded; only Profile 7 streams are inspected, once.
            if (isDvP7(fmt_->streams[pkt->stream_index]) && !dvP7El_.count(pkt->stream_index)) inspectDvP7Packet(pkt);
            av_packet_unref(pkt);
            continue;
        }
        auto it = decs.find(pkt->stream_index);
        if (it != decs.end()) {
            AudioProbe& p = probes_[pkt->stream_index];
            p.packets++;
            p.bytes += pkt->size;
            if (pkt->pts != AV_NOPTS_VALUE) {
                if (p.firstPts == AV_NOPTS_VALUE) p.firstPts = pkt->pts;
                p.lastPts = pkt->pts;
            }
            if (it->second.fed < kProbePacketsPerStream) {
                AVCodecContext* ctx = it->second.ctx;
                it->second.fed++;
                if (avcodec_send_packet(ctx, pkt) >= 0) {
                    while (avcodec_receive_frame(ctx, frame) >= 0) {
                        p.decodedFrame = true;
                        p.decodedChannels = frame->ch_layout.nb_channels;
                        p.decodedLayout = layoutString(frame->ch_layout);
                        p.decodedSampleRate = frame->sample_rate;
                        const char* sf = av_get_sample_fmt_name(static_cast<AVSampleFormat>(frame->format));
                        p.decodedSampleFormat = sf ? sf : "";
                        av_frame_unref(frame);
                    }
                }
                if (ctx->profile != AV_PROFILE_UNKNOWN) p.profile = ctx->profile;
                if (ctx->bits_per_raw_sample > 0) p.bitsPerRawSample = ctx->bits_per_raw_sample;
            }
        }
        av_packet_unref(pkt);
    }

    for (auto& [idx, d] : decs) {
        AudioProbe& p = probes_[idx];
        if (!p.decodedFrame && p.error.empty()) {
            p.error = p.packets ? "no frame decoded from first packets" : "no packets within probe window";
        }
        avcodec_free_context(&d.ctx);
    }
    av_frame_free(&frame);
    av_packet_free(&pkt);

    for (unsigned i = 0; i < fmt_->nb_streams; i++) {
        AVStream* st = fmt_->streams[i];
        if (st->codecpar->codec_type != AVMEDIA_TYPE_ATTACHMENT) st->discard = AVDISCARD_DEFAULT;
    }
    if (!rewind()) LOGW("could not seek back to start after probe; playback will start slightly later");
}

void DemuxEngine::inspectDvP7Packet(const AVPacket* pkt) {
    AVStream* st = fmt_->streams[pkt->stream_index];
    const AVCodecParameters* par = st->codecpar;
    auto done = [&](const std::string& v) {
        dvP7El_[pkt->stream_index] = v;
        st->discard = AVDISCARD_ALL;  // no more video needed for the probe
        LOGI("Dolby Vision P7 stream %d: enhancement layer %s", pkt->stream_index, v.c_str());
    };
    if (par->extradata_size < 23 || par->extradata[0] != 1) return done("unknown: HEVC stream is not length-prefixed");
    int lengthSize = (par->extradata[21] & 3) + 1;
    const uint8_t* q = pkt->data;
    int left = pkt->size;
    while (left >= lengthSize) {
        uint32_t n = 0;
        for (int i = 0; i < lengthSize; i++) n = (n << 8) | *q++;
        left -= lengthSize;
        if (n < 2 || n > static_cast<uint32_t>(left)) return done("unknown: malformed packet");
        if (((q[0] >> 1) & 0x3f) == 62) {
            dovi::RpuInfo r = dovi::classifyRpu(q, static_cast<int>(n));
            switch (r.el) {
                case dovi::ElType::Mel: return done("mel");
                case dovi::ElType::Fel: return done("fel");
                case dovi::ElType::NoResidual: return done("none");
                default: return done("unknown: " + r.error);
            }
        }
        q += n;
        left -= static_cast<int>(n);
    }
    // No RPU in this packet: keep looking in the next one.
}

bool DemuxEngine::rewind() {
    int64_t ts = fmt_->start_time != AV_NOPTS_VALUE ? fmt_->start_time : 0;
    int r = av_seek_frame(fmt_, -1, ts, AVSEEK_FLAG_BACKWARD);
    if (r < 0) r = avformat_seek_file(fmt_, -1, INT64_MIN, ts, ts, 0);
    return r >= 0;
}

int DemuxEngine::readAny(AVPacket* pkt) { return av_read_frame(fmt_, pkt); }

bool DemuxEngine::seekUs(int64_t posUs, int refStream, std::string& err) {
    AVStream* st = stream(refStream);
    if (!st) {
        err = "no stream selected";
        return false;
    }
    int64_t base = fmt_->start_time != AV_NOPTS_VALUE ? fmt_->start_time : 0;
    int64_t ts = av_rescale_q(base + posUs, AV_TIME_BASE_Q, st->time_base);
    int r = av_seek_frame(fmt_, refStream, ts, AVSEEK_FLAG_BACKWARD);
    if (r < 0) {
        err = "seek failed: " + av_err_str(r);
        return false;
    }
    return true;
}

int DemuxEngine::audioProfile(int index) const {
    const AudioProbe* p = probe(index);
    if (p && p->profile != AV_PROFILE_UNKNOWN) return p->profile;
    AVStream* st = stream(index);
    return st ? st->codecpar->profile : AV_PROFILE_UNKNOWN;
}

bool DemuxEngine::isAtmos(AVCodecID id, int profile) {
    return (id == AV_CODEC_ID_EAC3 && profile == AV_PROFILE_EAC3_DDP_ATMOS) ||
           (id == AV_CODEC_ID_TRUEHD && profile == AV_PROFILE_TRUEHD_ATMOS);
}

bool DemuxEngine::isDtsX(AVCodecID id, int profile) {
    return id == AV_CODEC_ID_DTS &&
           (profile == AV_PROFILE_DTS_HD_MA_X || profile == AV_PROFILE_DTS_HD_MA_X_IMAX);
}

std::string DemuxEngine::mediaInfoJson() const {
    JsonWriter j;
    j.beginObject();
    if (!fmt_) {
        j.kv("error", "not open").endObject();
        return j.str();
    }
    j.kv("container", fmt_->iformat->name);
    j.kv("containerLongName", fmt_->iformat->long_name ? fmt_->iformat->long_name : "");
    j.kv("durationUs", fmt_->duration != AV_NOPTS_VALUE ? fmt_->duration : int64_t(-1));
    j.kv("startTimeUs", fmt_->start_time != AV_NOPTS_VALUE ? fmt_->start_time : int64_t(0));
    j.kv("bitRate", fmt_->bit_rate);
    j.kv("chapterCount", static_cast<int64_t>(fmt_->nb_chapters));
    j.kv("title", tag(fmt_->metadata, "title"));

    j.beginArray("chapters");
    for (unsigned c = 0; c < fmt_->nb_chapters && c < 200; c++) {
        AVChapter* ch = fmt_->chapters[c];
        j.beginObject();
        j.kv("startUs", av_rescale_q(ch->start, ch->time_base, AV_TIME_BASE_Q));
        j.kv("title", tag(ch->metadata, "title"));
        j.endObject();
    }
    j.endArray();

    j.beginArray("streams");
    for (unsigned i = 0; i < fmt_->nb_streams; i++) {
        AVStream* st = fmt_->streams[i];
        AVCodecParameters* par = st->codecpar;
        j.beginObject();
        j.kv("index", static_cast<int64_t>(i));
        j.kv("type", mediaTypeName(par->codec_type));
        j.kv("codec", avcodec_get_name(par->codec_id));
        const AVCodecDescriptor* desc = avcodec_descriptor_get(par->codec_id);
        j.kv("codecLongName", desc && desc->long_name ? desc->long_name : "");
        j.kv("language", tag(st->metadata, "language"));
        j.kv("title", tag(st->metadata, "title"));
        j.kv("default", (st->disposition & AV_DISPOSITION_DEFAULT) != 0);
        j.kv("forced", (st->disposition & AV_DISPOSITION_FORCED) != 0);
        j.kv("bitRate", par->bit_rate);
        j.kv("bpsTag", bpsTag(st->metadata));

        if (par->codec_type == AVMEDIA_TYPE_AUDIO) {
            int profile = audioProfile(static_cast<int>(i));
            const char* pname = avcodec_profile_name(par->codec_id, profile);
            j.kv("profile", static_cast<int64_t>(profile));
            j.kv("profileName", pname ? pname : "");
            j.kv("channels", static_cast<int64_t>(par->ch_layout.nb_channels));
            j.kv("channelLayout", layoutString(par->ch_layout));
            j.kv("sampleRate", static_cast<int64_t>(par->sample_rate));
            j.kv("bitsPerRawSample", static_cast<int64_t>(par->bits_per_raw_sample));
            j.kv("atmos", isAtmos(par->codec_id, profile));
            j.kv("dtsX", isDtsX(par->codec_id, profile));
            std::string t = lower(tag(st->metadata, "title"));
            j.kv("titleMentionsAtmos", t.find("atmos") != std::string::npos);
            j.kv("titleMentionsDtsX", t.find("dts:x") != std::string::npos ||
                                          t.find("dts-x") != std::string::npos ||
                                          t.find("dtsx") != std::string::npos);
            if (const AudioProbe* p = probe(static_cast<int>(i))) {
                j.beginObjectIn("probe");
                j.kv("decodedFrame", p->decodedFrame);
                j.kv("decodedChannels", static_cast<int64_t>(p->decodedChannels));
                j.kv("decodedLayout", p->decodedLayout);
                j.kv("decodedSampleRate", static_cast<int64_t>(p->decodedSampleRate));
                j.kv("decodedSampleFormat", p->decodedSampleFormat);
                j.kv("bitsPerRawSample", static_cast<int64_t>(p->bitsPerRawSample));
                j.kv("packets", p->packets);
                j.kv("bytes", p->bytes);
                double spanSec = 0;
                if (p->firstPts != AV_NOPTS_VALUE && p->lastPts > p->firstPts) {
                    spanSec = (p->lastPts - p->firstPts) * av_q2d(st->time_base);
                }
                j.kv("approxKbps", spanSec > 0.2 ? (p->bytes * 8.0 / spanSec / 1000.0) : 0.0);
                j.kv("error", p->error);
                j.endObject();
            }
        } else if (par->codec_type == AVMEDIA_TYPE_VIDEO) {
            const char* pname = avcodec_profile_name(par->codec_id, par->profile);
            j.kv("profileName", pname ? pname : "");
            j.kv("width", static_cast<int64_t>(par->width));
            j.kv("height", static_cast<int64_t>(par->height));
            AVRational fr = st->avg_frame_rate.num ? st->avg_frame_rate : st->r_frame_rate;
            j.kv("frameRate", fr.den ? av_q2d(fr) : 0.0);
            const char* pix = av_get_pix_fmt_name(static_cast<AVPixelFormat>(par->format));
            j.kv("pixelFormat", pix ? pix : "");
            j.kv("colorTransfer", av_color_transfer_name(par->color_trc) ? av_color_transfer_name(par->color_trc) : "");
            j.kv("colorPrimaries", av_color_primaries_name(par->color_primaries) ? av_color_primaries_name(par->color_primaries) : "");
            j.kv("attachedPicture", (st->disposition & AV_DISPOSITION_ATTACHED_PIC) != 0);
            const AVPacketSideData* dv = av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data,
                                                                 AV_PKT_DATA_DOVI_CONF);
            if (dv && dv->size >= sizeof(AVDOVIDecoderConfigurationRecord)) {
                auto* cfg = reinterpret_cast<const AVDOVIDecoderConfigurationRecord*>(dv->data);
                j.beginObjectIn("dolbyVision");
                j.kv("profile", static_cast<int64_t>(cfg->dv_profile));
                j.kv("level", static_cast<int64_t>(cfg->dv_level));
                j.kv("rpuPresent", cfg->rpu_present_flag != 0);
                j.kv("elPresent", cfg->el_present_flag != 0);
                j.kv("blPresent", cfg->bl_present_flag != 0);
                j.kv("blCompatibilityId", static_cast<int64_t>(cfg->dv_bl_signal_compatibility_id));
                j.endObject();
            }
            j.kv("masteringDisplayMetadata",
                 av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data,
                                         AV_PKT_DATA_MASTERING_DISPLAY_METADATA) != nullptr);
            j.kv("contentLightLevel",
                 av_packet_side_data_get(par->coded_side_data, par->nb_coded_side_data,
                                         AV_PKT_DATA_CONTENT_LIGHT_LEVEL) != nullptr);
        } else if (par->codec_type == AVMEDIA_TYPE_ATTACHMENT) {
            j.kv("filename", tag(st->metadata, "filename"));
            j.kv("mimetype", tag(st->metadata, "mimetype"));
        }
        j.endObject();
    }
    j.endArray();
    j.endObject();
    return j.str();
}
