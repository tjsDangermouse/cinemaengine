#pragma once
#include <atomic>
#include <map>
#include <memory>
#include <string>

#include "ffmpeg.h"
#include "hdr_sei.h"
#include "java_media_io.h"

// What a short decode of the first packets revealed about an audio stream.
// FFmpeg only sets the Atmos / DTS:X profiles while decoding, so container
// headers alone are not enough.
struct AudioProbe {
    bool attempted = false;
    bool decodedFrame = false;
    int profile = AV_PROFILE_UNKNOWN;
    int decodedChannels = 0;
    std::string decodedLayout;
    int decodedSampleRate = 0;
    std::string decodedSampleFormat;
    int bitsPerRawSample = 0;
    int64_t packets = 0;
    int64_t bytes = 0;
    int64_t firstPts = AV_NOPTS_VALUE;
    int64_t lastPts = AV_NOPTS_VALUE;
    std::string error;
};

struct InterruptState {
    std::atomic<bool> abort{false};
    std::atomic<int64_t> deadlineUs{0};  // av_gettime_relative() deadline, 0 = none
};

enum class OpenFailure { None, Network, Container, Timeout, Aborted, NoAudio };

class DemuxEngine {
public:
    explicit DemuxEngine(std::unique_ptr<JavaMediaIO> io);
    ~DemuxEngine();

    // Opens the container and probes streams. Fails with a classified reason.
    bool open(int64_t timeoutMs, OpenFailure& failure, std::string& err);

    AVFormatContext* fmt() const { return fmt_; }
    AVStream* stream(int index) const;
    const AudioProbe* probe(int index) const;
    JavaMediaIO* io() const { return io_.get(); }
    InterruptState& interrupt() { return interrupt_; }

    // Stream selection (AVStream::discard) is managed by PacketReader, the only caller of these
    // once playback starts.
    int readAny(AVPacket* pkt);  // av_read_frame; discarded streams never appear
    // Seeks to posUs (relative to the container start) on refStream's keyframes, backwards.
    bool seekUs(int64_t posUs, int refStream, std::string& err);

    std::string mediaInfoJson() const;

    // Effective audio profile: decoder probe first, then container value.
    int audioProfile(int index) const;
    static bool isAtmos(AVCodecID id, int profile);
    static bool isDtsX(AVCodecID id, int profile);

private:
    static int interruptCb(void* opaque);
    void deepProbeAudio();
    bool rewind();

    std::unique_ptr<JavaMediaIO> io_;
    AVFormatContext* fmt_ = nullptr;
    InterruptState interrupt_;
    std::map<int, AudioProbe> probes_;
    // Dolby Vision Profile 7 HEVC streams: what the first RPU read at open says about the
    // enhancement layer ("mel", "fel", "none", or "unknown: <why>"). Absent = not seen.
    std::map<int, std::string> dvP7El_;
    // HDR10 static metadata from the first packets' SEI (HEVC/H.264), for containers without it.
    std::map<int, hdrsei::StaticHdr> seiHdr_;
    struct VideoInspect {
        bool p7 = false;
        bool keyframeSeen = false;
        int packets = 0;
    };
    std::map<int, VideoInspect> inspect_;
    // Returns true when the stream needs no more packets.
    bool inspectVideoPacket(const AVPacket* pkt, VideoInspect& vi);

public:
    // Stream SEI metadata (all false if none was found in the first packets).
    hdrsei::StaticHdr streamHdr(int index) const {
        auto it = seiHdr_.find(index);
        return it == seiHdr_.end() ? hdrsei::StaticHdr{} : it->second;
    }
    std::string dvP7EnhancementLayer(int index) const {
        auto it = dvP7El_.find(index);
        return it == dvP7El_.end() ? "" : it->second;
    }
};
