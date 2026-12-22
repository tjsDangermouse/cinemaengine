#pragma once
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#include "demux_engine.h"
#include "packet_reader.h"

// Decodes the selected subtitle stream's packets (from PacketReader's subtitle queue) with
// FFmpeg's own decoders into cues: text as the ASS event text (styling tags left for the app to
// read), pictures (PGS, DVD, DVB) as ARGB with their place on the canvas. Drawing is the app's.
class SubtitleDecoder {
public:
    SubtitleDecoder(DemuxEngine& demux, PacketReader& reader) : demux_(demux), reader_(reader) {}
    ~SubtitleDecoder();

    // Opens the decoder for streamIndex (-1 = subtitles off). JSON {ok, error?, codec, bitmap}.
    std::string select(int streamIndex);

    // Results besides kCue: PacketReader::kTimeout (nothing yet), kAborted, kFailed, AVERROR_EOF.
    // Waits for the packet without holding mutex_, so statsJson() (read by the audio thread)
    // never waits behind it. Only one thread may call read().
    static constexpr int kCue = 1;
    static constexpr int kNothing = 0;  // a packet that made no cue (decoder still collecting)
    int read(int timeoutMs);

    // The cue read() last made: JSON {generation, startUs, endUs (-1 = until the next cue),
    // canvasW, canvasH, rects: [{text} | {x, y, w, h}]}. A cue with no rects clears the screen.
    std::string lastCueJson() const;
    // Copies picture rect [rect] of the last cue as ARGB into out (w * h values).
    bool lastCueBitmap(int rect, uint32_t* out, int capacity) const;
    std::string statsJson() const;

private:
    struct Rect {
        std::string text;
        int x = 0, y = 0, w = 0, h = 0;
        std::vector<uint32_t> argb;
    };
    void closeLocked();

    DemuxEngine& demux_;
    PacketReader& reader_;
    mutable std::mutex mutex_;
    AVCodecContext* ctx_ = nullptr;
    AVPacket* pkt_ = nullptr;
    int stream_ = -1;
    std::string codec_;
    bool bitmap_ = false;

    int64_t generation_ = 0;
    int64_t startUs_ = -1;
    int64_t endUs_ = -1;
    std::vector<Rect> rects_;

    int64_t packets_ = 0;
    int64_t cues_ = 0;
    int64_t decodeErrors_ = 0;
    std::string lastDecodeError_;
};
