#pragma once
#include <atomic>
#include <deque>
#include <memory>
#include <mutex>
#include <string>

#include "audio_packetizers.h"
#include "demux_engine.h"

enum class OutputMode : int { Raw = 0, Iec61937 = 1, Pcm = 2 };

struct SessionConfig {
    int streamIndex = -1;
    OutputMode mode = OutputMode::Raw;
    int truehdChunk = 16;
    bool dtsCoreOnly = false;
    int dtshdRate = 768000;
    int pcmChannels = 0;  // 0 = from decoder probe / stream
    bool pcmFloat = true;
};

// Read results returned to Kotlin.
enum ReadResult : int { kReadEof = -1, kReadError = -2, kReadAborted = -3, kReadNoSpace = -4 };

// One opened media source + one configured audio output strategy.
// Kotlin drives it from a single playback thread: readChunk() returns one complete unit.
class AudioSession {
public:
    explicit AudioSession(std::unique_ptr<DemuxEngine> demux);

    DemuxEngine& demux() { return *demux_; }
    std::string configure(const SessionConfig& cfg);  // JSON {ok, error?, output...}
    int readChunk(uint8_t* dst, int capacity);
    int64_t lastPtsUs() const { return lastPtsUs_.load(); }
    bool seekUs(int64_t posUs);
    std::string lastError() const;
    std::string statsJson() const;
    void abort() { demux_->interrupt().abort = true; }

private:
    void setError(const std::string& e);

    std::unique_ptr<DemuxEngine> demux_;
    std::unique_ptr<AudioPacketizer> packetizer_;
    SessionConfig cfg_;
    std::deque<OutputUnit> queue_;
    AVPacket* pkt_ = nullptr;
    bool eof_ = false;
    mutable std::mutex mutex_;
    mutable std::mutex errMutex_;
    std::string lastError_;

    std::atomic<int64_t> lastPtsUs_{-1};
    std::atomic<int64_t> packetsIn_{0};
    std::atomic<int64_t> bytesIn_{0};
    std::atomic<int64_t> unitsOut_{0};
    std::atomic<int64_t> bytesOut_{0};
    std::atomic<int64_t> demuxErrors_{0};
    std::atomic<int64_t> seeks_{0};
    int64_t dtshdFallbackBase_ = 0;
};
