#include "hdr_sei.h"

#include <vector>

namespace hdrsei {
namespace {

uint32_t be(const uint8_t* p, int n) {
    uint32_t v = 0;
    for (int i = 0; i < n; i++) v = (v << 8) | p[i];
    return v;
}

}  // namespace

bool parseSeiNal(const uint8_t* nal, int size, bool hevc, StaticHdr& out) {
    int header = hevc ? 2 : 1;
    if (size <= header) return false;
    std::vector<uint8_t> rbsp;  // emulation prevention removed
    rbsp.reserve(size);
    int zeros = 0;
    for (int i = header; i < size; i++) {
        if (zeros >= 2 && nal[i] == 3) { zeros = 0; continue; }
        zeros = nal[i] == 0 ? zeros + 1 : 0;
        rbsp.push_back(nal[i]);
    }
    bool found = false;
    size_t pos = 0;
    // sei_message()s until rbsp_trailing_bits (0x80).
    while (pos < rbsp.size() && !(rbsp[pos] == 0x80 && pos + 1 == rbsp.size())) {
        uint32_t type = 0, len = 0;
        while (pos < rbsp.size() && rbsp[pos] == 0xFF) { type += 255; pos++; }
        if (pos >= rbsp.size()) break;
        type += rbsp[pos++];
        while (pos < rbsp.size() && rbsp[pos] == 0xFF) { len += 255; pos++; }
        if (pos >= rbsp.size()) break;
        len += rbsp[pos++];
        if (pos + len > rbsp.size()) break;
        const uint8_t* p = rbsp.data() + pos;
        if (type == 137 && len >= 24) {
            // display_primaries for c = 0..2 are green, blue, red (H.265 D.3.28 / H.264 D.2.29),
            // in units of 0.00002; luminance in units of 0.0001 cd/m².
            static const int toRgb[3] = {1, 2, 0};
            for (int c = 0; c < 3; c++) {
                out.primaries[toRgb[c]][0] = be(p + 4 * c, 2) * 0.00002;
                out.primaries[toRgb[c]][1] = be(p + 4 * c + 2, 2) * 0.00002;
            }
            out.whitePoint[0] = be(p + 12, 2) * 0.00002;
            out.whitePoint[1] = be(p + 14, 2) * 0.00002;
            out.maxLuminance = be(p + 16, 4) * 0.0001;
            out.minLuminance = be(p + 20, 4) * 0.0001;
            out.hasMastering = true;
            found = true;
        } else if (type == 144 && len >= 4) {
            out.maxCll = static_cast<int>(be(p, 2));
            out.maxFall = static_cast<int>(be(p + 2, 2));
            out.hasLightLevel = true;
            found = true;
        }
        pos += len;
    }
    return found;
}

}  // namespace hdrsei
