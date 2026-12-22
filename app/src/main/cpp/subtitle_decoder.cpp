#include "subtitle_decoder.h"

#include "json_writer.h"
#include "native_log.h"

SubtitleDecoder::~SubtitleDecoder() {
    std::lock_guard<std::mutex> lock(mutex_);
    closeLocked();
    av_packet_free(&pkt_);
}

void SubtitleDecoder::closeLocked() {
    avcodec_free_context(&ctx_);
    stream_ = -1;
    codec_.clear();
    bitmap_ = false;
    rects_.clear();
    startUs_ = endUs_ = -1;
}

std::string SubtitleDecoder::select(int streamIndex) {
    std::lock_guard<std::mutex> lock(mutex_);
    JsonWriter j;
    j.beginObject();
    auto fail = [&](const std::string& e) {
        LOGE("subtitles: %s", e.c_str());
        closeLocked();
        reader_.setSubtitle(-1);
        j.kv("ok", false).kv("error", e).endObject();
        return j.str();
    };
    closeLocked();
    reader_.setSubtitle(-1);
    if (!pkt_) pkt_ = av_packet_alloc();
    if (streamIndex < 0) {
        j.kv("ok", true).endObject();
        return j.str();
    }
    AVStream* st = demux_.stream(streamIndex);
    if (!st || st->codecpar->codec_type != AVMEDIA_TYPE_SUBTITLE) {
        return fail("stream " + std::to_string(streamIndex) + " is not a subtitle stream");
    }
    const char* name = avcodec_get_name(st->codecpar->codec_id);
    const AVCodec* dec = avcodec_find_decoder(st->codecpar->codec_id);
    if (!dec) return fail(std::string("no decoder for ") + name + " subtitles in this build");
    ctx_ = avcodec_alloc_context3(dec);
    if (!ctx_) return fail("out of memory");
    int r = avcodec_parameters_to_context(ctx_, st->codecpar);
    if (r < 0) return fail("decoder parameters: " + av_err_str(r));
    ctx_->pkt_timebase = st->time_base;
    r = avcodec_open2(ctx_, dec, nullptr);
    if (r < 0) return fail(std::string("opening the ") + name + " decoder: " + av_err_str(r));
    const AVCodecDescriptor* desc = avcodec_descriptor_get(st->codecpar->codec_id);
    stream_ = streamIndex;
    codec_ = name;
    bitmap_ = desc && (desc->props & AV_CODEC_PROP_BITMAP_SUB);
    reader_.setSubtitle(streamIndex);
    LOGI("subtitles: stream %d (%s, %s)", streamIndex, name, bitmap_ ? "pictures" : "text");
    j.kv("ok", true).kv("codec", codec_).kv("bitmap", bitmap_).endObject();
    return j.str();
}

int SubtitleDecoder::read(int timeoutMs) {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!ctx_) return PacketReader::kFailed;
    }
    // Wait for a packet without holding mutex_: subtitle packets come seconds apart, and the
    // audio thread reads statsJson() every 200 ms, so holding it here stalled the audio output
    // (and with it the picture) for up to timeoutMs at a time. pkt_ is only used by this thread.
    int64_t gen = 0;
    int r = reader_.takeSubtitle(pkt_, timeoutMs, gen);
    if (r != 0) return r;
    std::lock_guard<std::mutex> lock(mutex_);
    // The track changed or went off while waiting: this packet is not for the open decoder.
    if (!ctx_ || pkt_->stream_index != stream_) {
        av_packet_unref(pkt_);
        return kNothing;
    }
    packets_++;
    AVSubtitle sub{};
    int got = 0;
    int64_t pktUs = -1;
    AVStream* st = demux_.stream(stream_);
    if (pkt_->pts != AV_NOPTS_VALUE && st) pktUs = av_rescale_q(pkt_->pts, st->time_base, AV_TIME_BASE_Q);
    int64_t durUs = (pkt_->duration > 0 && st) ? av_rescale_q(pkt_->duration, st->time_base, AV_TIME_BASE_Q) : 0;
    int d = avcodec_decode_subtitle2(ctx_, &sub, &got, pkt_);
    av_packet_unref(pkt_);
    if (d < 0) {
        decodeErrors_++;
        lastDecodeError_ = av_err_str(d);
        return kNothing;
    }
    if (!got) return kNothing;

    int64_t base = sub.pts != AV_NOPTS_VALUE ? sub.pts : pktUs;
    if (base < 0) {
        avsubtitle_free(&sub);
        return kNothing;
    }
    generation_ = gen;
    startUs_ = base + static_cast<int64_t>(sub.start_display_time) * 1000;
    // An end of 0 or "forever" means the cue lasts until the next one (PGS, DVD); otherwise the
    // decoder's end, else the packet's duration.
    if (sub.end_display_time > sub.start_display_time && sub.end_display_time != UINT32_MAX) {
        endUs_ = base + static_cast<int64_t>(sub.end_display_time) * 1000;
    } else if (durUs > 0 && !bitmap_) {
        endUs_ = base + durUs;
    } else {
        endUs_ = -1;
    }
    rects_.clear();
    for (unsigned i = 0; i < sub.num_rects; i++) {
        const AVSubtitleRect* in = sub.rects[i];
        Rect out;
        if (in->type == SUBTITLE_BITMAP && in->w > 0 && in->h > 0 && in->data[0] && in->data[1]) {
            out.x = in->x;
            out.y = in->y;
            out.w = in->w;
            out.h = in->h;
            out.argb.resize(static_cast<size_t>(in->w) * in->h);
            // PAL8: indices in data[0], the palette in data[1] as native-endian ARGB, which is
            // Android's ARGB_8888 int layout.
            const auto* pal = reinterpret_cast<const uint32_t*>(in->data[1]);
            for (int y = 0; y < in->h; y++) {
                const uint8_t* row = in->data[0] + static_cast<ptrdiff_t>(y) * in->linesize[0];
                uint32_t* dst = out.argb.data() + static_cast<size_t>(y) * in->w;
                for (int x = 0; x < in->w; x++) {
                    uint8_t idx = row[x];
                    dst[x] = idx < in->nb_colors ? pal[idx] : 0;
                }
            }
        } else if (in->type == SUBTITLE_ASS && in->ass) {
            // "ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text": the text is
            // everything after the eighth comma.
            const char* p = in->ass;
            for (int commas = 0; *p && commas < 8; p++) {
                if (*p == ',') commas++;
            }
            out.text = p;
        } else if (in->type == SUBTITLE_TEXT && in->text) {
            out.text = in->text;
        } else {
            continue;
        }
        rects_.push_back(std::move(out));
    }
    avsubtitle_free(&sub);
    cues_++;
    return kCue;
}

std::string SubtitleDecoder::lastCueJson() const {
    std::lock_guard<std::mutex> lock(mutex_);
    JsonWriter j;
    j.beginObject();
    j.kv("generation", generation_);
    j.kv("startUs", startUs_);
    j.kv("endUs", endUs_);
    j.kv("canvasW", static_cast<int64_t>(ctx_ ? ctx_->width : 0));
    j.kv("canvasH", static_cast<int64_t>(ctx_ ? ctx_->height : 0));
    j.beginArray("rects");
    for (const Rect& r : rects_) {
        j.beginObject();
        if (r.argb.empty()) {
            j.kv("text", r.text);
        } else {
            j.kv("x", static_cast<int64_t>(r.x)).kv("y", static_cast<int64_t>(r.y));
            j.kv("w", static_cast<int64_t>(r.w)).kv("h", static_cast<int64_t>(r.h));
        }
        j.endObject();
    }
    j.endArray();
    j.endObject();
    return j.str();
}

bool SubtitleDecoder::lastCueBitmap(int rect, uint32_t* out, int capacity) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (rect < 0 || rect >= static_cast<int>(rects_.size())) return false;
    const Rect& r = rects_[rect];
    if (r.argb.empty() || static_cast<int>(r.argb.size()) > capacity) return false;
    std::copy(r.argb.begin(), r.argb.end(), out);
    return true;
}

std::string SubtitleDecoder::statsJson() const {
    std::lock_guard<std::mutex> lock(mutex_);
    JsonWriter j;
    j.beginObject();
    j.kv("stream", static_cast<int64_t>(stream_));
    j.kv("codec", codec_);
    j.kv("packets", packets_);
    j.kv("cues", cues_);
    j.kv("decodeErrors", decodeErrors_);
    j.kv("lastDecodeError", lastDecodeError_);
    j.endObject();
    return j.str();
}
