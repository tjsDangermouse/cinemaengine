#pragma once
#include <atomic>
#include <deque>
#include <memory>
#include <map>
#include <mutex>
#include <vector>
#include <string>

#include "audio_packetizers.h"
#include "demux_engine.h"
#include "packet_reader.h"
#include "subtitle_decoder.h"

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
// kReadWouldBlock: nothing arrived within the wait; the caller tracks how long it has been starved.
enum ReadResult : int { kReadEof = -1, kReadError = -2, kReadAborted = -3, kReadNoSpace = -4, kReadWouldBlock = -5 };

// The video packet most recently returned by readVideoPacket().
struct VideoPacketInfo {
    int64_t ptsUs = -1;
    int64_t dtsUs = -1;
    bool keyframe = false;
};

// One opened media source + one configured audio output strategy, plus (optionally) the
// selected video stream's packets. A PacketReader thread does all network reads; the audio
// playback thread calls readChunk() and the video thread calls readVideoPacket().
class AudioSession {
public:
    AudioSession(std::unique_ptr<DemuxEngine> demux, JavaVM* vm);
    ~AudioSession();

    DemuxEngine& demux() { return *demux_; }
    std::string configure(const SessionConfig& cfg);  // JSON {ok, error?, output...}
    int readChunk(uint8_t* dst, int capacity);
    // Selects the video stream whose packets readVideoPacket() returns (-1 = none) and prepares
    // the bitstream conversion MediaCodec needs. Returns JSON {ok, error?, mime, csd, hdr, dv...}.
    std::string selectVideo(int streamIndex);
    int readVideoPacket(uint8_t* dst, int capacity, int timeoutMs);
    // What to do with Dolby Vision RPU (NAL 62) and enhancement-layer (NAL 63) units for a plain
    // HEVC decoder. Pass: leave them. Strip: drop both (base layer only). P7Auto: leave them while
    // the RPUs say the EL is minimal (the Fire TV's HEVC decoder then renders Dolby Vision itself),
    // and drop both from the first RPU that says full EL or can't be read (that decoder turns a FEL
    // stream black). False if the stream can't be filtered (HEVC not length-prefixed).
    // ToP81: rewrite every RPU for Profile 8.1 (dovi::convertToProfile81) and drop the EL, for a
    // Dolby Vision Profile 8 decoder. An RPU that can't be converted is dropped and counted.
    enum class DvMode { Pass = 0, Strip = 1, P7Auto = 2, ToP81 = 3 };
    bool setVideoDolbyVisionMode(int mode);
    VideoPacketInfo lastVideoPacket() const;
    int64_t lastPtsUs() const { return lastPtsUs_.load(); }
    bool lastChunkIsPause() const { return lastIsPause_.load(); }
    // Repositions to posUs (relative to the container's start time) at the keyframe at or before
    // it. accurate: audio packets that end before the target are dropped, so audio (and with it
    // the clock) starts at the target rather than at the keyframe; the video side drops the
    // decoded frames before it (ExoPlayer skips them).
    bool seekUs(int64_t posUs, bool accurate);
    std::string lastError() const;
    std::string statsJson() const;
    void abort() { reader_->abort(); }
    SubtitleDecoder& subtitles() { return *subtitles_; }

private:
    void setError(const std::string& e);

    std::unique_ptr<DemuxEngine> demux_;
    std::unique_ptr<PacketReader> reader_;
    std::unique_ptr<SubtitleDecoder> subtitles_;
    AVPacket* videoPkt_ = nullptr;
    AVBSFContext* videoBsf_ = nullptr;  // h264/hevc_mp4toannexb: length-prefixed (MKV/MP4) -> Annex-B
    // HEVC packets are converted here, not by hevc_mp4toannexb (which still provides the csd).
    // FFmpeg 7.1's filter inserts the container's parameter sets right before every IRAP picture,
    // i.e. after any newer in-band ones, so a file that changes its PPS mid-stream (Avengers:
    // Endgame at 1:57.8 changes the tile layout) has every later keyframe decoded with the stale
    // PPS: black or green picture. 0 = not converting (H.264, or HEVC already in Annex-B).
    int hevcLengthSize_ = 0;
    std::vector<uint8_t> hevcOut_;
    DvMode videoDvMode_ = DvMode::Pass;
    bool videoDvStripping_ = false;     // P7Auto: a FEL (or unreadable) RPU was seen
    std::string videoDvElType_;         // P7Auto: what the RPUs say, for stats and the log
    int64_t videoDvRpusChecked_ = 0;
    int64_t videoDvRpusConverted_ = 0;
    int64_t videoDvRpuConversionErrors_ = 0;
    std::string videoDvLastConversionError_;
    std::vector<uint8_t> rpuOut_;
    std::atomic<int64_t> dvNalsDropped_{0};
    std::atomic<int64_t> dvBytesDropped_{0};
    int convertHevcLocked(AVPacket* pkt);
    bool videoBsfDrained_ = true;       // the BSF has no more output for the last input
    int64_t videoSerialSeen_ = -1;
    int fetchVideoLocked(int timeoutMs);
    // Last seen parameter sets by (NAL type << 8 | id), NAL bytes without start code. For HEVC,
    // these are inserted before a keyframe that carries none of its own (as the filter would).
    std::map<int, std::vector<uint8_t>> videoParamSets_;
    // Returns a description of any parameter set in [data] that changes an existing one.
    std::string trackParameterSets(const uint8_t* data, int size, bool hevc);
    mutable std::mutex videoMutex_;
    VideoPacketInfo lastVideo_;
    std::atomic<int64_t> videoPacketsOut_{0};
    std::atomic<int64_t> videoBytesOut_{0};
    std::unique_ptr<AudioPacketizer> packetizer_;
    SessionConfig cfg_;
    std::deque<OutputUnit> queue_;
    AVPacket* pkt_ = nullptr;
    bool eof_ = false;
    mutable std::mutex mutex_;
    mutable std::mutex errMutex_;
    std::string lastError_;

    std::atomic<int64_t> lastPtsUs_{-1};
    std::atomic<bool> lastIsPause_{false};
    std::atomic<int64_t> packetsIn_{0};
    std::atomic<int64_t> bytesIn_{0};
    std::atomic<int64_t> unitsOut_{0};
    std::atomic<int64_t> bytesOut_{0};
    std::atomic<int64_t> demuxErrors_{0};
    std::atomic<int64_t> seeks_{0};
    int64_t audioSkipBeforeUs_ = -1;
    int64_t skippedThisSeek_ = 0;  // packet time (stream clock); -1 = deliver everything
    std::atomic<int64_t> audioPacketsSkippedForSeek_{0};
    int64_t dtshdFallbackBase_ = 0;
};
