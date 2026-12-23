#include "packet_reader.h"

#include <algorithm>
#include <chrono>

#include "json_writer.h"
#include "native_log.h"

int64_t PacketReader::Queue::firstPts() const {
    for (AVPacket* p : packets) {
        if (p->pts != AV_NOPTS_VALUE) return p->pts;
    }
    return AV_NOPTS_VALUE;
}

int64_t PacketReader::Queue::lastPts() const {
    for (auto it = packets.rbegin(); it != packets.rend(); ++it) {
        if ((*it)->pts != AV_NOPTS_VALUE) return (*it)->pts;
    }
    return AV_NOPTS_VALUE;
}

void PacketReader::Queue::clear() {
    for (AVPacket* p : packets) av_packet_free(&p);
    packets.clear();
    bytes = 0;
}

PacketReader::PacketReader(DemuxEngine& demux, JavaVM* vm) : demux_(demux), vm_(vm) {}

PacketReader::~PacketReader() {
    abort();
    std::string err;
    // After abort() the interrupt callback and the Kotlin source both fail fast, so the
    // thread exits promptly; join unconditionally because a std::thread must not be destroyed joinable.
    stop(30000, err);
    if (thread_.joinable()) thread_.join();
    std::lock_guard<std::mutex> lock(mutex_);
    clearLocked();
}

PacketReader::Queue* PacketReader::queueFor(int streamIndex) {
    if (streamIndex < 0) return nullptr;
    if (streamIndex == audio_) return &audioQ_;
    if (streamIndex == video_) return &videoQ_;
    return nullptr;
}

const PacketReader::Queue* PacketReader::queueFor(int streamIndex) const {
    return const_cast<PacketReader*>(this)->queueFor(streamIndex);
}

int64_t PacketReader::ptsUs(const AVPacket* p) const {
    AVStream* st = demux_.stream(p->stream_index);
    int64_t ts = p->pts != AV_NOPTS_VALUE ? p->pts : p->dts;
    if (!st || ts == AV_NOPTS_VALUE) return -1;
    return av_rescale_q(ts, st->time_base, AV_TIME_BASE_Q);
}

void PacketReader::clearLocked() {
    audioQ_.clear();
    videoQ_.clear();
    for (auto& [idx, q] : subQs_) q.clear();
    subBytes_ = 0;
    generation_++;
}

void PacketReader::pruneSubtitlesLocked() {
    // Packets well behind what audio (or video) has reached will never be needed again.
    int64_t pos = audio_ >= 0 && audioQ_.delivered > 0 ? audioQ_.lastDeliveredPtsUs
                : video_ >= 0 && videoQ_.delivered > 0 ? videoQ_.lastDeliveredPtsUs : -1;
    if (pos >= 0) {
        int64_t horizon = pos - kSubtitleKeepBehindUs;
        for (auto& [idx, q] : subQs_) {
            while (!q.packets.empty()) {
                int64_t us = ptsUs(q.packets.front());
                if (us < 0 || us >= horizon) break;
                AVPacket* old = q.packets.front();
                q.packets.pop_front();
                q.bytes -= old->size;
                subBytes_ -= old->size;
                av_packet_free(&old);
            }
        }
    }
    // Past the cap (a long read-ahead with many picture tracks), the oldest packets of the
    // largest queue go first; the chosen track is the last to lose any.
    while (subBytes_ > kSubtitleLimitBytes) {
        Queue* biggest = nullptr;  // the largest queue of a track not showing
        Queue* chosen = nullptr;
        for (auto& [idx, q] : subQs_) {
            if (q.packets.empty()) continue;
            if (idx == sub_) chosen = &q;
            else if (!biggest || q.bytes > biggest->bytes) biggest = &q;
        }
        if (!biggest) biggest = chosen;
        if (!biggest) break;
        AVPacket* old = biggest->packets.front();
        biggest->packets.pop_front();
        biggest->bytes -= old->size;
        subBytes_ -= old->size;
        av_packet_free(&old);
        subDropped_++;
    }
}

void PacketReader::applyDiscard() {
    AVFormatContext* fmt = demux_.fmt();
    for (unsigned i = 0; i < fmt->nb_streams; i++) {
        int idx = static_cast<int>(i);
        // Subtitle streams are always read (they are tiny), so switching subtitles never has to
        // change what the demuxer reads while the reader thread runs.
        bool sub = fmt->streams[i]->codecpar->codec_type == AVMEDIA_TYPE_SUBTITLE;
        fmt->streams[i]->discard = (idx == audio_ || idx == video_ || sub) ? AVDISCARD_DEFAULT : AVDISCARD_ALL;
    }
}

int64_t PacketReader::spanUsLocked(const Queue& q, int streamIndex) const {
    AVStream* st = streamIndex >= 0 ? demux_.stream(streamIndex) : nullptr;
    if (!st) return 0;
    int64_t a = q.firstPts(), b = q.lastPts();
    if (a == AV_NOPTS_VALUE || b == AV_NOPTS_VALUE || b < a) return 0;
    return av_rescale_q(b - a, st->time_base, AV_TIME_BASE_Q);
}

bool PacketReader::wantMoreLocked() const {
    int64_t total = audioQ_.bytes + videoQ_.bytes;
    // Each selected stream has 50 s queued (the smaller span): a file whose audio is sparse near
    // the start (Sintel: 9 audio packets in the first 52 s of video) still gets its audio.
    int64_t ahead = std::max(spanUsLocked(audioQ_, audio_), spanUsLocked(videoQ_, video_));
    if (audio_ >= 0 && video_ >= 0) ahead = std::min(spanUsLocked(audioQ_, audio_), spanUsLocked(videoQ_, video_));
    if (total < kSoftLimitBytes && ahead < kMaxAheadUs) return true;
    // Over a limit, read only for a stream that has nothing queued; the hard limit in run()
    // turns a pathological interleave into a reported error instead of unbounded memory.
    return (audio_ >= 0 && audioQ_.packets.empty()) || (video_ >= 0 && videoQ_.packets.empty());
}

void PacketReader::start() {
    // Called with mutex_ held.
    if (running_ || aborted_ || repositioning_ || (audio_ < 0 && video_ < 0)) return;
    eof_ = false;
    error_.clear();
    exited_ = false;
    stopRequested_ = false;
    running_ = true;
    restarts_++;
    state_ = "starting";
    thread_ = std::thread(&PacketReader::run, this);
}

bool PacketReader::stop(int timeoutMs, std::string& err) {
    std::unique_lock<std::mutex> lock(mutex_);
    if (!running_) return true;
    stopRequested_ = true;
    spaceCv_.notify_all();
    if (!spaceCv_.wait_for(lock, std::chrono::milliseconds(timeoutMs), [&] { return exited_; })) {
        err = "packet reader did not stop within " + std::to_string(timeoutMs) + " ms (state: " + state_ +
              "); it is blocked in a network read";
        return false;
    }
    lock.unlock();
    if (thread_.joinable()) thread_.join();
    lock.lock();
    running_ = false;
    stopRequested_ = false;
    return true;
}

void PacketReader::run() {
    JNIEnv* env = nullptr;
    bool attached = false;
    if (vm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
        JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("CinemaEngine-demux"), nullptr};
        attached = vm_->AttachCurrentThread(&env, &args) == JNI_OK;
    }
    AVPacket* pkt = av_packet_alloc();

    while (true) {
        {
            std::unique_lock<std::mutex> lock(mutex_);
            while (!stopRequested_ && !aborted_ && !wantMoreLocked()) {
                state_ = "buffer full";
                spaceCv_.wait_for(lock, std::chrono::milliseconds(200));
            }
            if (stopRequested_ || aborted_) break;
            state_ = "reading";
        }

        int64_t t0 = av_gettime_relative();
        int r = demux_.readAny(pkt);
        int64_t dt = av_gettime_relative() - t0;

        std::unique_lock<std::mutex> lock(mutex_);
        longestReadUs_ = std::max(longestReadUs_, dt);
        if (r == AVERROR_EOF) {
            eof_ = true;
            state_ = "end of file";
            dataCv_.notify_all();
            break;
        }
        if (r < 0) {
            if (aborted_ || demux_.interrupt().abort.load()) {
                aborted_ = true;
                state_ = "aborted";
            } else {
                std::string ioErr = demux_.io()->lastError();
                error_ = ioErr.empty() ? "demux: " + av_err_str(r) : "network: " + ioErr;
                state_ = "error";
                LOGE("packet reader: %s", error_.c_str());
            }
            dataCv_.notify_all();
            break;
        }
        AVStream* pst = demux_.stream(pkt->stream_index);
        if (pst && pst->codecpar->codec_type == AVMEDIA_TYPE_SUBTITLE) {
            AVPacket* owned = av_packet_alloc();
            av_packet_move_ref(owned, pkt);
            Queue& sq = subQs_[owned->stream_index];
            sq.packets.push_back(owned);
            sq.bytes += owned->size;
            subBytes_ += owned->size;
            pruneSubtitlesLocked();
            if (owned->stream_index == sub_) dataCv_.notify_all();
            continue;
        }
        Queue* q = queueFor(pkt->stream_index);
        if (!q) {
            discardedPackets_++;
            av_packet_unref(pkt);
            continue;
        }
        AVPacket* owned = av_packet_alloc();
        av_packet_move_ref(owned, pkt);
        q->packets.push_back(owned);
        q->bytes += owned->size;
        packetsRead_++;
        bytesRead_ += owned->size;
        int64_t total = audioQ_.bytes + videoQ_.bytes;
        peakBytes_ = std::max(peakBytes_, total);
        if (total > kSoftLimitBytes) overSoftLimitReads_++;
        if (total > kHardLimitBytes) {
            error_ = "demux: streams are interleaved too far apart (" + std::to_string(total / (1024 * 1024)) +
                     " MB queued while waiting for the other stream)";
            state_ = "error";
            LOGE("packet reader: %s", error_.c_str());
            dataCv_.notify_all();
            break;
        }
        dataCv_.notify_all();
    }

    av_packet_free(&pkt);
    {
        std::lock_guard<std::mutex> lock(mutex_);
        exited_ = true;
    }
    spaceCv_.notify_all();
    dataCv_.notify_all();
    if (attached) vm_->DetachCurrentThread();
}

bool PacketReader::select(int audioIndex, int videoIndex, std::string& err) {
    if (audioIndex == audio_ && videoIndex == video_) return true;

    // Where playback has got to, so a selection change doesn't skip ahead by the read-ahead amount.
    int64_t resumeUs = -1;
    int64_t keepAudioFrom = -1, keepVideoFrom = -1;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (audio_ >= 0 && audioQ_.delivered > 0) resumeUs = audioQ_.lastDeliveredPtsUs;
        else if (video_ >= 0 && videoQ_.delivered > 0) resumeUs = videoQ_.lastDeliveredPtsUs;
        if (audioIndex == audio_) keepAudioFrom = audioQ_.lastDeliveredPtsUs;
        if (videoIndex == video_) keepVideoFrom = videoQ_.lastDeliveredPtsUs;
        repositioning_ = true;
    }
    if (!stop(5000, err)) {
        endReposition();
        return false;
    }
    int ref;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        audio_ = audioIndex;
        video_ = videoIndex;
        applyDiscard();
        clearLocked();
        audioQ_.delivered = videoQ_.delivered = 0;
        eof_ = false;
        error_.clear();
        state_ = "idle";
        // A stream that stays selected must not replay what was already delivered.
        audioQ_.lastDeliveredPtsUs = skipAudioUntilUs_ = (resumeUs >= 0 ? keepAudioFrom : -1);
        videoQ_.lastDeliveredPtsUs = skipVideoUntilUs_ = (resumeUs >= 0 ? keepVideoFrom : -1);
        ref = video_ >= 0 ? video_ : audio_;
    }
    bool ok = true;
    if (resumeUs >= 0 && ref >= 0) {
        AVFormatContext* fmt = demux_.fmt();
        int64_t base = fmt->start_time != AV_NOPTS_VALUE ? fmt->start_time : 0;
        ok = demux_.seekUs(resumeUs - base, ref, err);  // network I/O: outside the lock
    }
    endReposition();
    LOGI("packet reader: audio stream %d, video stream %d%s", audioIndex, videoIndex,
         resumeUs >= 0 ? " (repositioned to the last delivered packet)" : "");
    return ok;
}

void PacketReader::setSubtitle(int streamIndex) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (streamIndex == sub_) return;
    sub_ = streamIndex;
    // The new track's queue is kept: it already holds the lines from just behind the playing
    // position onwards. Lines already shown or behind are decoded and simply not drawn.
    pruneSubtitlesLocked();
    generation_++;
    dataCv_.notify_all();
}

int PacketReader::takeSubtitle(AVPacket* out, int timeoutMs, int64_t& generation) {
    std::unique_lock<std::mutex> lock(mutex_);
    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    auto empty = [&] { return sub_ < 0 || subQs_[sub_].packets.empty(); };
    while (empty()) {
        if (aborted_) return kAborted;
        if (sub_ < 0) return kFailed;
        if (!repositioning_ && eof_) return AVERROR_EOF;
        if (dataCv_.wait_until(lock, deadline) == std::cv_status::timeout && empty()) {
            if (aborted_) return kAborted;
            if (sub_ < 0) return kFailed;
            return kTimeout;
        }
    }
    Queue& q = subQs_[sub_];
    AVPacket* p = q.packets.front();
    q.packets.pop_front();
    q.bytes -= p->size;
    subBytes_ -= p->size;
    q.delivered++;
    generation = generation_;
    av_packet_move_ref(out, p);
    av_packet_free(&p);
    return 0;
}

void PacketReader::endReposition() {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        repositioning_ = false;
    }
    dataCv_.notify_all();
}

int PacketReader::take(int streamIndex, AVPacket* out, int timeoutMs) {
    std::unique_lock<std::mutex> lock(mutex_);
    Queue* q = queueFor(streamIndex);
    if (!q) {
        error_ = "internal: stream " + std::to_string(streamIndex) + " is not selected";
        return kFailed;
    }
    int64_t& skipUntil = (q == &audioQ_) ? skipAudioUntilUs_ : skipVideoUntilUs_;
    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    while (true) {
        while (q->packets.empty()) {
            if (aborted_) return kAborted;
            if (!repositioning_) {
                if (!error_.empty()) return kFailed;
                if (eof_) return AVERROR_EOF;
                if (!running_) start();
            }
            if (dataCv_.wait_until(lock, deadline) == std::cv_status::timeout && q->packets.empty()) {
                if (aborted_) return kAborted;
                if (!repositioning_ && !error_.empty()) return kFailed;
                if (!repositioning_ && eof_) return AVERROR_EOF;
                consumerTimeouts_++;
                return kTimeout;
            }
        }
        AVPacket* p = q->packets.front();
        q->packets.pop_front();
        q->bytes -= p->size;
        spaceCv_.notify_all();
        int64_t us = ptsUs(p);
        if (skipUntil >= 0 && us >= 0 && us <= skipUntil) {
            av_packet_free(&p);  // already delivered before the reposition
            continue;
        }
        skipUntil = -1;
        q->delivered++;
        if (us >= 0) q->lastDeliveredPtsUs = us;
        av_packet_move_ref(out, p);
        av_packet_free(&p);
        return 0;
    }
}

bool PacketReader::seekUs(int64_t posUs, std::string& err) {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        repositioning_ = true;
    }
    if (!stop(5000, err)) {
        endReposition();
        return false;
    }
    int ref;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        ref = video_ >= 0 ? video_ : audio_;
        clearLocked();
        eof_ = false;
        error_.clear();
        skipAudioUntilUs_ = skipVideoUntilUs_ = -1;
        audioQ_.lastDeliveredPtsUs = videoQ_.lastDeliveredPtsUs = -1;
        state_ = "seeking";
    }
    bool ok = ref >= 0 && demux_.seekUs(posUs, ref, err);  // network I/O: outside the lock
    if (ref < 0) err = "no stream selected";
    {
        std::lock_guard<std::mutex> lock(mutex_);
        state_ = ok ? "idle" : "seek failed";
    }
    endReposition();
    return ok;
}

void PacketReader::abort() {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        aborted_ = true;
    }
    demux_.interrupt().abort = true;
    dataCv_.notify_all();
    spaceCv_.notify_all();
}

std::string PacketReader::lastError() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return error_;
}

std::string PacketReader::statsJson() const {
    std::lock_guard<std::mutex> lock(mutex_);
    auto spanSec = [&](const Queue& q, int idx) -> double {
        AVStream* st = demux_.stream(idx);
        int64_t a = q.firstPts(), b = q.lastPts();
        if (!st || a == AV_NOPTS_VALUE || b == AV_NOPTS_VALUE || b < a) return 0.0;
        return (b - a) * av_q2d(st->time_base);
    };
    JsonWriter j;
    j.beginObject();
    j.kv("state", state_);
    j.kv("error", error_);
    j.kv("audioStream", audio_);
    j.kv("videoStream", video_);
    j.kv("audioQueuedPackets", static_cast<int64_t>(audioQ_.packets.size()));
    j.kv("audioQueuedBytes", audioQ_.bytes);
    j.kv("audioQueuedSec", spanSec(audioQ_, audio_));
    j.kv("audioDelivered", audioQ_.delivered);
    j.kv("videoQueuedPackets", static_cast<int64_t>(videoQ_.packets.size()));
    j.kv("videoQueuedBytes", videoQ_.bytes);
    j.kv("videoQueuedSec", spanSec(videoQ_, video_));
    j.kv("videoDelivered", videoQ_.delivered);
    j.kv("subtitleStream", sub_);
    {
        int64_t queued = 0, delivered = 0;
        for (const auto& [idx, q] : subQs_) {
            queued += static_cast<int64_t>(q.packets.size());
            delivered += q.delivered;
        }
        j.kv("subtitleQueuedPackets", queued);
        j.kv("subtitleQueuedBytes", subBytes_);
        j.kv("subtitleDelivered", delivered);
    }
    j.kv("subtitleDropped", subDropped_);
    j.kv("packetsRead", packetsRead_);
    j.kv("bytesRead", bytesRead_);
    j.kv("discardedPackets", discardedPackets_);
    j.kv("peakQueuedBytes", peakBytes_);
    j.kv("softLimitBytes", kSoftLimitBytes);
    j.kv("maxAheadSec", static_cast<int64_t>(kMaxAheadUs / 1000000));
    j.kv("readsOverSoftLimit", overSoftLimitReads_);
    j.kv("longestReadMs", longestReadUs_ / 1000);
    j.kv("consumerTimeouts", consumerTimeouts_);
    j.kv("restarts", restarts_);
    j.endObject();
    return j.str();
}
