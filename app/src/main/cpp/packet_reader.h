#pragma once
#include <jni.h>

#include <condition_variable>
#include <deque>
#include <map>
#include <mutex>
#include <string>
#include <thread>

#include "demux_engine.h"

// One reader thread per session. It owns av_read_frame once started and sorts packets of the
// selected audio and video streams into two queues; every other stream is discarded by FFmpeg.
//
// Bounds: the reader pauses when both queues together hold kSoftLimitBytes, or every selected
// queue holds kMaxAheadUs of playing time, unless a selected
// stream's queue is empty (then it keeps reading, so a large interleave can never block the other
// stream), up to kHardLimitBytes, which is reported as an error rather than growing further.
class PacketReader {
public:
    // 128 MB is about 16 s of a 63 Mb/s UHD remux: Hunger Games over Wi-Fi had network stalls of
    // 4.5-6 s, which drained the earlier 48 MB (6 s) and froze playback. About 80 MB more native
    // memory; the Fire TV Stick 4K Plus had ~500 MB available during playback.
    static constexpr int64_t kSoftLimitBytes = 128LL * 1024 * 1024;
    static constexpr int64_t kHardLimitBytes = 224LL * 1024 * 1024;
    // And no more than 50 s ahead (as ExoPlayer's default): an 8 Mb/s film otherwise held 128 MB
    // (8 minutes) for the whole film, memory the Fire TV (1.7 GB, ~45 MB free) needed: system_server
    // stalled under memory pressure late in long films. A UHD remux still reaches the byte limit first.
    static constexpr int64_t kMaxAheadUs = 50LL * 1000 * 1000;

    // take() results besides 0 (packet delivered) and AVERROR_EOF.
    static constexpr int kTimeout = -1000;  // nothing arrived within the wait
    static constexpr int kAborted = -1001;
    static constexpr int kFailed = -1002;   // reader error; see lastError()

    PacketReader(DemuxEngine& demux, JavaVM* vm);
    ~PacketReader();

    // Sets the streams to deliver (-1 = none). If the selection changes after packets were
    // delivered, reading restarts at the last delivered position so nothing is skipped.
    // Returns false (with err) if the reader could not be stopped or the reposition failed.
    bool select(int audioIndex, int videoIndex, std::string& err);
    int audioIndex() const { return audio_; }

    // The subtitle stream whose packets takeSubtitle() returns (-1 = none). Every subtitle
    // stream's packets are kept in small queues of their own (never holding the reader back),
    // from a little behind the playing position up to the read-ahead, so a track chosen mid-film
    // shows its lines at once instead of after the read-ahead has played out.
    void setSubtitle(int streamIndex);
    // Waits up to timeoutMs for the next subtitle packet. Never starts the reader (audio and video
    // drive reading). generation: changes with every seek or reposition, so cues from before a
    // jump can be dropped.
    int takeSubtitle(AVPacket* out, int timeoutMs, int64_t& generation);
    static constexpr int64_t kSubtitleLimitBytes = 32LL * 1024 * 1024;  // all subtitle queues together
    static constexpr int64_t kSubtitleKeepBehindUs = 10LL * 1000 * 1000;
    int videoIndex() const { return video_; }

    // Waits up to timeoutMs for the next packet of streamIndex (which must be selected).
    int take(int streamIndex, AVPacket* out, int timeoutMs);

    // Stops the thread, seeks, clears both queues and restarts.
    bool seekUs(int64_t posUs, std::string& err);

    void abort();
    std::string lastError() const;
    std::string statsJson() const;

private:
    struct Queue {
        std::deque<AVPacket*> packets;
        int64_t bytes = 0;
        int64_t delivered = 0;
        int64_t lastDeliveredPtsUs = -1;
        int64_t firstPts() const;  // stream time base, for buffered-duration stats
        int64_t lastPts() const;
        void clear();
    };

    void start();  // with mutex_ held
    bool stop(int timeoutMs, std::string& err);  // false if the thread is stuck in a read
    void endReposition();
    void run();
    bool wantMoreLocked() const;
    int64_t spanUsLocked(const Queue& q, int streamIndex) const;  // playing time queued, 0 if unknown
    Queue* queueFor(int streamIndex);
    const Queue* queueFor(int streamIndex) const;
    int64_t ptsUs(const AVPacket* p) const;
    void clearLocked();
    void applyDiscard();

    DemuxEngine& demux_;
    JavaVM* vm_;
    int audio_ = -1;
    int video_ = -1;
    int sub_ = -1;
    int64_t generation_ = 0;
    std::map<int, Queue> subQs_;  // by stream index, every subtitle stream
    int64_t subBytes_ = 0;
    int64_t subDropped_ = 0;
    void pruneSubtitlesLocked();

    mutable std::mutex mutex_;
    std::condition_variable dataCv_;   // consumers wait for packets
    std::condition_variable spaceCv_;  // reader waits for room / stop
    std::thread thread_;
    bool running_ = false;  // thread started and not yet joined
    bool exited_ = true;    // thread function returned
    bool stopRequested_ = false;
    bool eof_ = false;
    bool aborted_ = false;
    bool repositioning_ = false;  // select()/seekUs() own the demuxer; take() waits, nothing restarts
    std::string error_;

    Queue audioQ_;
    Queue videoQ_;
    // After a reposition, packets at or before these times were already delivered and are skipped.
    int64_t skipAudioUntilUs_ = -1;
    int64_t skipVideoUntilUs_ = -1;

    // Stats
    std::string state_ = "idle";
    int64_t packetsRead_ = 0;
    int64_t bytesRead_ = 0;
    int64_t discardedPackets_ = 0;
    int64_t peakBytes_ = 0;
    int64_t overSoftLimitReads_ = 0;
    int64_t longestReadUs_ = 0;
    int64_t consumerTimeouts_ = 0;
    int64_t restarts_ = 0;
};
