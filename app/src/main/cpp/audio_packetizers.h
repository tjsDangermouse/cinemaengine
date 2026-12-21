#pragma once
#include <atomic>
#include <cstdint>
#include <deque>
#include <string>
#include <vector>

#include "ffmpeg.h"

// One buffer ready for a single AudioTrack.write(). Units are never split.
struct OutputUnit {
    std::vector<uint8_t> data;
    int64_t ptsUs = -1;
    // IEC 61937 pause bursts inserted by the app: output time that isn't in the film, which the
    // audio clock must leave out to keep lip-sync.
    bool isPause = false;
};

// Turns demuxed packets of one audio stream into AudioTrack payloads.
// One implementation per output mode, so each can be tested independently.
class AudioPacketizer {
public:
    virtual ~AudioPacketizer() = default;
    virtual bool init(std::string& err) = 0;
    virtual int push(const AVPacket* pkt, std::deque<OutputUnit>& out, std::string& err) = 0;
    virtual void drain(std::deque<OutputUnit>& /*out*/) {}
    virtual void reset() = 0;  // after a seek
    virtual std::string describe() const = 0;
};

// Mode A: original compressed access units, unmodified, for AudioTrack ENCODING_AC3,
// E_AC3, E_AC3_JOC, DOLBY_TRUEHD, DTS, DTS_HD.
//  - TrueHD units are grouped (default 16 access units, like ExoPlayer's rechunker) and
//    output starts at a major-sync access unit.
//  - dtsCoreOnly runs FFmpeg's dca_core bitstream filter. Only used when the user
//    explicitly chooses DTS-core output; never as a silent fallback.
class RawPacketizer : public AudioPacketizer {
public:
    RawPacketizer(AVStream* st, int truehdChunk, bool dtsCoreOnly);
    ~RawPacketizer() override;
    bool init(std::string& err) override;
    int push(const AVPacket* pkt, std::deque<OutputUnit>& out, std::string& err) override;
    void drain(std::deque<OutputUnit>& out) override;
    void reset() override;
    std::string describe() const override;

    int64_t truehdUnitsDroppedBeforeSync() const { return droppedBeforeSync_; }

private:
    void appendTrueHd(const AVPacket* pkt, std::deque<OutputUnit>& out);
    AVStream* st_;
    int truehdChunk_;
    bool dtsCoreOnly_;
    AVBSFContext* bsf_ = nullptr;
    AVPacket* tmp_ = nullptr;
    // TrueHD rechunking
    bool seenMajorSync_ = false;
    int chunkCount_ = 0;
    OutputUnit chunk_;
    int64_t droppedBeforeSync_ = 0;
};

// Mode B: IEC 61937 bursts produced by FFmpeg's spdif muxer, for AudioTrack
// ENCODING_IEC61937. Burst sizes and carrier rates are format specific and come from
// the muxer: AC3 (6144-byte bursts at 48 kHz), E-AC3 (24576 at 192 kHz),
// TrueHD (MAT frames, 61440 bytes, 192 kHz x 8ch HBR), DTS core (type I-III),
// DTS-HD (type IV at dtshdRate).
class Iec61937Packetizer : public AudioPacketizer {
public:
    Iec61937Packetizer(AVStream* st, int dtshdRate);
    ~Iec61937Packetizer() override;
    bool init(std::string& err) override;
    int push(const AVPacket* pkt, std::deque<OutputUnit>& out, std::string& err) override;
    void reset() override;
    std::string describe() const override;
    int64_t bursts() const { return bursts_; }
    int64_t truehdUnitsDroppedBeforeSync() const { return droppedBeforeSync_; }
    int64_t truehdRestarts() const { return truehdRestarts_; }
    int64_t truehdParameterChanges() const { return truehdParameterChanges_; }

    // Length of the IEC 61937 pause sent when the TrueHD stream parameters change mid-stream
    // (e.g. two TrueHD streams joined in one file). The receiver keeps its decoder set up for
    // the first stream over an unbroken link and goes silent; a pause makes it start afresh.
    static constexpr int kTrueHdChangePauseMs = 100;

private:
    static int writeCb(void* opaque, const uint8_t* buf, int size);
    // TrueHD splices (e.g. seamless branching on the disc) start a new segment with a major sync
    // whose input timing jumps. FFmpeg's spdif muxer doesn't handle that ("Unusual frame timing")
    // and keeps packing as if the timing were continuous, after which the receiver goes silent.
    // At such a jump the MAT framing is restarted at the major sync, like after a seek.
    bool truehdDiscontinuity(const AVPacket* pkt);
    int truehdPrevTiming_ = -1;
    // Major-sync bytes 4..21 of the current TrueHD segment (sync, format info, signature, flags,
    // peak data rate, substream info). Kept across seeks: a seek into a different segment needs
    // the same pause.
    std::vector<uint8_t> truehdParams_;
    int64_t truehdParameterChanges_ = 0;
    void emitPause(std::deque<OutputUnit>& out, int ms);
    int truehdSamplesPerFrame_ = 0;
    int64_t truehdRestarts_ = 0;
    // FFmpeg's spdif muxer needs a TrueHD major sync before anything else (it carries the
    // timing for MAT framing); after a mid-stream start, units before the first one are skipped.
    bool seenMajorSync_ = false;
    int64_t droppedBeforeSync_ = 0;
    void teardown();
    AVStream* st_;
    int dtshdRate_;
    AVFormatContext* oc_ = nullptr;
    std::vector<uint8_t> pending_;
    int64_t pendingPtsUs_ = -1;
    int64_t bursts_ = 0;
    int64_t packetCounter_ = 0;
    AVPacket* tmp_ = nullptr;
};

// Mode C (and the normal path for AAC / LPCM): decode with FFmpeg and output interleaved
// PCM in Android channel order. No resampling. Float output (default) carries 24-bit
// sources exactly; Android 11 has no 24/32-bit integer AudioTrack encoding.
class PcmPacketizer : public AudioPacketizer {
public:
    PcmPacketizer(AVStream* st, int outChannels, bool floatOut);
    ~PcmPacketizer() override;
    bool init(std::string& err) override;
    int push(const AVPacket* pkt, std::deque<OutputUnit>& out, std::string& err) override;
    void drain(std::deque<OutputUnit>& out) override;
    void reset() override;
    std::string describe() const override;

    int outChannels() const { return outLayout_.nb_channels; }
    int outSampleRate() const { return outRate_; }
    std::string inLayoutSeen() const { return inLayoutSeen_; }
    int64_t decodeErrors() const { return decodeErrors_; }
    int64_t trimmedSamples() const { return trimmedSamples_; }

    // Maps a channel count to the output layout used (mono, stereo, 5.1, 7.1).
    static AVChannelLayout layoutForCount(int channels);

private:
    int receiveAll(std::deque<OutputUnit>& out, std::string& err);
    AVStream* st_;
    AVCodecContext* ctx_ = nullptr;
    SwrContext* swr_ = nullptr;
    AVFrame* frame_ = nullptr;
    AVChannelLayout outLayout_{};
    int outRate_ = 0;
    bool floatOut_ = true;
    int bytesPerSample() const { return floatOut_ ? 4 : 2; }
    std::string inLayoutSeen_;
    int64_t decodeErrors_ = 0;
    int64_t trimmedSamples_ = 0;
    bool sawFirstFrame_ = false;
};
