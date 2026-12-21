#pragma once
#include <cstdint>

// HDR10 static metadata carried in the video stream's SEI messages (mastering display colour
// volume, payload 137; content light level, payload 144), for files whose container has none.
// FFmpeg on the device has no video decoders, so it never reads these; the container's own
// metadata, when present, is used instead.
namespace hdrsei {

struct StaticHdr {
    bool hasMastering = false;
    // Chromaticity (0..1) in R, G, B order, as AVMasteringDisplayMetadata; luminance in cd/m².
    double primaries[3][2] = {};
    double whitePoint[2] = {};
    double maxLuminance = 0, minLuminance = 0;
    bool hasLightLevel = false;
    int maxCll = 0, maxFall = 0;
};

// [nal] is one SEI NAL unit without start code: HEVC prefix SEI (type 39, 2-byte header) or H.264
// SEI (type 6, 1-byte header). Fills whatever of [out] the unit carries; returns true if anything.
bool parseSeiNal(const uint8_t* nal, int size, bool hevc, StaticHdr& out);

}  // namespace hdrsei
