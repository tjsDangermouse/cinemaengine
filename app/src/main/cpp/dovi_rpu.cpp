#include "dovi_rpu.h"

#include <vector>

namespace dovi {
namespace {

class BitReader {
public:
    BitReader(const uint8_t* d, size_t bytes) : d_(d), bits_(bytes * 8) {}
    bool overrun() const { return overrun_; }
    size_t pos() const { return pos_; }
    uint32_t u(int n) {
        uint32_t v = 0;
        for (int i = 0; i < n; i++) v = (v << 1) | bit();
        return v;
    }
    uint32_t ue() {
        int zeros = 0;
        while (bit() == 0) {
            if (++zeros > 31 || overrun_) { overrun_ = true; return 0; }
        }
        return zeros ? ((1u << zeros) - 1 + u(zeros)) : 0;
    }
    int32_t se() {
        uint32_t k = ue();
        return (k & 1) ? static_cast<int32_t>((k + 1) / 2) : -static_cast<int32_t>(k / 2);
    }
    void skip(size_t n) {
        if (pos_ + n > bits_) { overrun_ = true; pos_ = bits_; return; }
        pos_ += n;
    }
    void alignZero() {
        while (pos_ % 8) {
            if (bit() != 0) bad_ = true;
        }
    }
    bool bad() const { return bad_; }

private:
    uint32_t bit() {
        if (pos_ >= bits_) { overrun_ = true; return 0; }
        uint32_t b = (d_[pos_ / 8] >> (7 - pos_ % 8)) & 1;
        pos_++;
        return b;
    }
    const uint8_t* d_;
    size_t bits_;
    size_t pos_ = 0;
    bool overrun_ = false;
    bool bad_ = false;
};

class BitWriter {
public:
    void u(uint32_t v, int n) {
        for (int i = n - 1; i >= 0; i--) bit((v >> i) & 1);
    }
    void ue(uint32_t v) {
        uint64_t x = static_cast<uint64_t>(v) + 1;
        int len = 0;
        while ((x >> len) > 1) len++;
        for (int i = 0; i < len; i++) bit(0);
        for (int i = len; i >= 0; i--) bit((x >> i) & 1);
    }
    void se(int32_t v) { ue(v > 0 ? static_cast<uint32_t>(2 * v - 1) : static_cast<uint32_t>(-2 * static_cast<int64_t>(v))); }
    void copy(const uint8_t* src, size_t startBit, size_t count) {
        for (size_t i = 0; i < count; i++) {
            size_t p = startBit + i;
            bit((src[p / 8] >> (7 - p % 8)) & 1);
        }
    }
    void alignZero() {
        while (n_ % 8) bit(0);
    }
    const std::vector<uint8_t>& bytes() const { return out_; }
    bool aligned() const { return n_ % 8 == 0; }

private:
    void bit(uint32_t b) {
        if (n_ % 8 == 0) out_.push_back(0);
        if (b) out_.back() |= static_cast<uint8_t>(0x80 >> (n_ % 8));
        n_++;
    }
    std::vector<uint8_t> out_;
    size_t n_ = 0;
};

// CRC-32/MPEG-2 (poly 0x04C11DB7, init 0xFFFFFFFF, no reflection, no final xor), as in the RPU.
uint32_t crc32Mpeg2(const uint8_t* d, size_t n) {
    uint32_t crc = 0xFFFFFFFFu;
    for (size_t i = 0; i < n; i++) {
        crc ^= static_cast<uint32_t>(d[i]) << 24;
        for (int k = 0; k < 8; k++) crc = (crc & 0x80000000u) ? (crc << 1) ^ 0x04C11DB7u : crc << 1;
    }
    return crc;
}

// Everything the converter needs from one RPU. Bit positions are into the RBSP that starts after
// the 0x19 prefix byte.
struct Parsed {
    uint32_t rpuFormat = 0, profile = 0, level = 0;
    uint32_t chromaFilter = 0, denom = 0, normalizedIdc = 0, blFullRange = 0;
    uint32_t blBits = 0, elRaw = 0, vdrRaw = 0, spatialFilter = 0;
    bool disableResidual = false, dmPresent = false;
    uint32_t rpuId = 0, mappingColorSpace = 0, mappingChromaIdc = 0;
    uint32_t nx = 0, ny = 0;
    bool nlqIdentity = true;
    size_t dmStart = 0;  // first bit of vdr_dm_data_payload
    size_t crcByte = 0;  // byte index of rpu_data_crc32
};

std::vector<uint8_t> unescape(const uint8_t* nal, int size, int from) {
    std::vector<uint8_t> rbsp;
    rbsp.reserve(size);
    int zeros = 0;
    for (int i = from; i < size; i++) {
        if (zeros >= 2 && nal[i] == 3) { zeros = 0; continue; }
        zeros = nal[i] == 0 ? zeros + 1 : 0;
        rbsp.push_back(nal[i]);
    }
    return rbsp;
}

// Parses header, mapping and NLQ. Returns an empty string on success, else the reason.
std::string parse(const std::vector<uint8_t>& rbsp, Parsed& p) {
    BitReader b(rbsp.data(), rbsp.size());
    uint32_t rpuType = b.u(6);
    p.rpuFormat = b.u(11);
    if (rpuType != 2) return "rpu_type is not 2";
    p.profile = b.u(4);
    p.level = b.u(4);
    if (!b.u(1)) return "no sequence info in this RPU";  // vdr_seq_info_present_flag
    p.chromaFilter = b.u(1);
    if (b.u(2) != 0) return "floating-point RPU coefficients";  // coefficient_data_type
    p.denom = b.ue();
    if (p.denom > 32) return "coefficient_log2_denom out of range";
    p.normalizedIdc = b.u(2);
    p.blFullRange = b.u(1);
    if ((p.rpuFormat & 0x700) != 0) return "unsupported rpu_format";
    p.blBits = b.ue() + 8;
    p.elRaw = b.ue();  // el_bit_depth_minus8, with ext_mapping_idc in the upper bits
    p.vdrRaw = b.ue();
    p.spatialFilter = b.u(1);
    if (b.u(3) != 0) return "reserved bits set";
    b.u(1);  // el_spatial_resampling_filter_flag
    p.disableResidual = b.u(1) != 0;
    p.dmPresent = b.u(1) != 0;
    if (b.u(1)) return "RPU reuses a previous one";  // use_prev_vdr_rpu_flag
    p.rpuId = b.ue();
    p.mappingColorSpace = b.ue();
    p.mappingChromaIdc = b.ue();
    uint32_t elBits = (p.elRaw & 0xff) + 8;
    if (p.blBits > 16 || elBits > 16) return "bit depth out of range";
    uint32_t numPivots[3];
    for (auto& np : numPivots) {
        np = b.ue() + 2;
        if (np > 9) return "too many pivots";
        for (uint32_t k = 0; k < np; k++) b.u(static_cast<int>(p.blBits));
    }
    uint32_t nlqMethod = 0;
    if (!p.disableResidual) {
        nlqMethod = b.u(3);
        b.u(static_cast<int>(p.blBits));  // nlq_pred_pivot_value[0]
        b.u(static_cast<int>(p.blBits));  // nlq_pred_pivot_value[1]
    }
    p.nx = b.ue();
    p.ny = b.ue();
    if (b.overrun()) return "RPU header truncated";

    for (int c = 0; c < 3; c++) {
        for (uint32_t k = 0; k + 1 < numPivots[c]; k++) {
            uint32_t mappingIdc = b.ue();
            if (mappingIdc == 0) {
                uint32_t orderMinus1 = b.ue();
                if (orderMinus1 > 2) return "polynomial order out of range";
                if (orderMinus1 == 0 && b.u(1)) return "linear interpolation mapping not supported";
                for (uint32_t i = 0; i <= orderMinus1 + 1; i++) { b.se(); b.u(static_cast<int>(p.denom)); }
            } else if (mappingIdc == 1) {
                uint32_t mmrOrderMinus1 = b.u(2);
                if (mmrOrderMinus1 > 2) return "MMR order out of range";
                b.se(); b.u(static_cast<int>(p.denom));
                for (uint32_t i = 0; i <= mmrOrderMinus1; i++)
                    for (int j = 0; j < 7; j++) { b.se(); b.u(static_cast<int>(p.denom)); }
            } else {
                return "unknown mapping_idc";
            }
        }
    }
    if (b.overrun()) return "RPU mapping truncated";

    if (!p.disableResidual) {
        if (nlqMethod != 0) return "NLQ method is not linear dead zone";
        for (int c = 0; c < 3; c++) {
            uint32_t offset = b.u(static_cast<int>(elBits));
            uint32_t inMaxInt = b.ue();
            uint32_t inMax = b.u(static_cast<int>(p.denom));
            uint32_t slopeInt = b.ue();
            uint32_t slope = b.u(static_cast<int>(p.denom));
            uint32_t thrInt = b.ue();
            uint32_t thr = b.u(static_cast<int>(p.denom));
            if (offset != 0 || inMaxInt != 1 || inMax != 0 || slopeInt != 0 || slope != 0 || thrInt != 0 || thr != 0)
                p.nlqIdentity = false;
        }
        if (b.overrun()) return "RPU NLQ data truncated";
    }
    p.dmStart = b.pos();
    // The RPU ends with rpu_alignment_zero_bits, rpu_data_crc32 and the 0x80 stop byte.
    if (rbsp.size() < 6 || rbsp.back() != 0x80) return "RPU does not end with 0x80";
    p.crcByte = rbsp.size() - 5;
    if (p.dmStart > p.crcByte * 8) return "RPU shorter than its header";
    uint32_t stored = (uint32_t(rbsp[p.crcByte]) << 24) | (uint32_t(rbsp[p.crcByte + 1]) << 16) |
                      (uint32_t(rbsp[p.crcByte + 2]) << 8) | rbsp[p.crcByte + 3];
    if (crc32Mpeg2(rbsp.data(), p.crcByte) != stored) return "RPU CRC mismatch";
    return "";
}

RpuInfo fail(RpuInfo r, const std::string& why) {
    r.el = ElType::Unknown;
    r.error = why;
    return r;
}

bool checkNal(const uint8_t* nal, int size, std::string& err) {
    if (size < 8 || ((nal[0] >> 1) & 0x3f) != 62) { err = "not an RPU NAL unit"; return false; }
    if (nal[2] != 0x19) { err = "RPU prefix is not 0x19"; return false; }
    return true;
}

// Copies vdr_dm_data_payload (CM v2.9 and, if present, CM v4.0 extension blocks) unchanged,
// re-emitting only the byte alignment that comes before each list of extension blocks.
std::string copyDm(const std::vector<uint8_t>& rbsp, const Parsed& p, BitWriter& w, std::string* levels = nullptr,
                   std::vector<ExtBlock>* blocks = nullptr, int* sceneRefresh = nullptr) {
    BitReader b(rbsp.data(), p.crcByte);
    b.skip(p.dmStart);
    size_t fixedStart = b.pos();
    b.ue(); b.ue();                        // affected/current dm_metadata_id
    uint32_t refresh = b.ue();             // scene_refresh_flag
    if (sceneRefresh) *sceneRefresh = static_cast<int>(refresh);
    b.skip(9 * 16 + 3 * 32 + 9 * 16);      // YCC->RGB coefficients and offsets, RGB->LMS
    b.skip(16 + 16 + 16 + 32);             // signal_eotf and its parameters
    b.skip(5 + 2 + 2 + 2 + 12 + 12 + 10);  // bit depth, colour space, chroma, range, source PQ, diagonal
    if (b.overrun()) return "DM data truncated";
    bool first = true;
    while (true) {
        size_t start = b.pos();
        if (!first && p.crcByte * 8 - start < 8) break;  // only alignment bits left: no CM v4.0 section
        uint32_t numBlocks = b.ue();
        if (b.overrun()) return "DM extension count truncated";
        // Copy what was read since the last aligned point (the fixed fields on the first pass).
        size_t copyFrom = first ? fixedStart : start;
        w.copy(rbsp.data(), copyFrom, b.pos() - copyFrom);
        if (numBlocks > 0) {
            b.alignZero();
            if (b.bad()) return "non-zero DM alignment bits";
            w.alignZero();
            size_t blocksStart = b.pos();
            for (uint32_t k = 0; k < numBlocks; k++) {
                uint32_t len = b.ue();
                uint32_t level = b.u(8);  // ext_block_level
                if (levels) *levels += (levels->empty() || levels->back() == ' ' ? "" : " ") + std::to_string(level);
                if (blocks) {
                    BitWriter pw;
                    if (b.pos() + static_cast<size_t>(len) * 8 <= p.crcByte * 8) pw.copy(rbsp.data(), b.pos(), static_cast<size_t>(len) * 8);
                    blocks->push_back(ExtBlock{static_cast<int>(level), !first, pw.bytes()});
                }
                b.skip(static_cast<size_t>(len) * 8);
                if (b.overrun()) return "DM extension block truncated";
            }
            w.copy(rbsp.data(), blocksStart, b.pos() - blocksStart);
        }
        if (!first) break;
        if (levels) *levels += " |";
        first = false;
    }
    // What follows must be alignment zeros only.
    BitReader tail(rbsp.data(), p.crcByte);
    tail.skip(b.pos());
    tail.alignZero();
    if (tail.bad() || tail.pos() != p.crcByte * 8) return "unexpected data after DM extension blocks";
    return "";
}

}  // namespace

const char* elTypeName(ElType t) {
    switch (t) {
        case ElType::Mel: return "minimal enhancement layer (MEL)";
        case ElType::Fel: return "full enhancement layer (FEL)";
        case ElType::NoResidual: return "no residual";
        default: return "unknown";
    }
}

RpuInfo classifyRpu(const uint8_t* nal, int size) {
    RpuInfo r;
    std::string err;
    if (!checkNal(nal, size, err)) return fail(r, err);
    std::vector<uint8_t> rbsp = unescape(nal, size, 3);
    Parsed p;
    err = parse(rbsp, p);
    if (!err.empty()) return fail(r, err);
    r.rpuProfile = static_cast<int>(p.profile);
    if (p.dmPresent) {
        BitWriter scratch;
        std::string dmErr = copyDm(rbsp, p, scratch, &r.dmLevels);
        if (!dmErr.empty()) return fail(r, dmErr);
    }
    r.el = p.disableResidual ? ElType::NoResidual : p.nlqIdentity ? ElType::Mel : ElType::Fel;
    return r;
}

bool readExtBlocks(const uint8_t* nal, int size, std::vector<ExtBlock>& blocks, int& sceneRefresh, std::string& err) {
    if (!checkNal(nal, size, err)) return false;
    std::vector<uint8_t> rbsp = unescape(nal, size, 3);
    Parsed p;
    err = parse(rbsp, p);
    if (!err.empty()) return false;
    if (!p.dmPresent) { err = "RPU has no DM data"; return false; }
    BitWriter scratch;
    blocks.clear();
    err = copyDm(rbsp, p, scratch, nullptr, &blocks, &sceneRefresh);
    return err.empty();
}

bool convertToProfile81(const uint8_t* nal, int size, std::vector<uint8_t>& out, std::string& err) {
    if (!checkNal(nal, size, err)) return false;
    std::vector<uint8_t> rbsp = unescape(nal, size, 3);
    Parsed p;
    err = parse(rbsp, p);
    if (!err.empty()) return false;
    if (!p.dmPresent) { err = "RPU has no DM data"; return false; }

    BitWriter w;
    // rpu_data_header, as dovi_tool's mode 2: no residual, no EL resampling, the rest unchanged.
    w.u(2, 6);
    w.u(p.rpuFormat, 11);
    w.u(p.profile, 4);
    w.u(p.level, 4);
    w.u(1, 1);  // vdr_seq_info_present_flag
    w.u(p.chromaFilter, 1);
    w.u(0, 2);  // coefficient_data_type: fixed point
    w.ue(p.denom);
    w.u(p.normalizedIdc, 2);
    w.u(p.blFullRange, 1);
    w.ue(p.blBits - 8);
    w.ue(p.elRaw);
    w.ue(p.vdrRaw);
    w.u(p.spatialFilter, 1);
    w.u(0, 3);  // reserved_zero_3bits
    w.u(0, 1);  // el_spatial_resampling_filter_flag
    w.u(1, 1);  // disable_residual_flag
    w.u(1, 1);  // vdr_dm_metadata_present_flag
    w.u(0, 1);  // use_prev_vdr_rpu_flag
    w.ue(p.rpuId);
    w.ue(p.mappingColorSpace);
    w.ue(p.mappingChromaIdc);
    // Identity ("no-op") mapping for each component: two pivots spanning the base layer's range.
    for (int c = 0; c < 3; c++) {
        w.ue(0);  // num_pivots_minus2
        w.u(0, static_cast<int>(p.blBits));
        w.u((1u << p.blBits) - 1, static_cast<int>(p.blBits));
    }
    w.ue(p.nx);
    w.ue(p.ny);
    // rpu_data_mapping: one linear polynomial y = 0 + 1.0 * x per component.
    for (int c = 0; c < 3; c++) {
        w.ue(0);  // mapping_idc: polynomial
        w.ue(0);  // poly_order_minus1
        w.u(0, 1);  // linear_interp_flag
        w.se(0); w.u(0, static_cast<int>(p.denom));  // coefficient 0
        w.se(1); w.u(0, static_cast<int>(p.denom));  // coefficient 1
    }
    // vdr_dm_data_payload: the scene-by-scene metadata, unchanged.
    err = copyDm(rbsp, p, w);
    if (!err.empty()) return false;
    w.alignZero();
    std::vector<uint8_t> body = w.bytes();
    uint32_t crc = crc32Mpeg2(body.data(), body.size());
    for (int s = 24; s >= 0; s -= 8) body.push_back(static_cast<uint8_t>(crc >> s));
    body.push_back(0x80);

    // NAL header (type 62) + prefix, then the payload with emulation prevention.
    out.clear();
    out.push_back(nal[0]);
    out.push_back(nal[1]);
    out.push_back(0x19);
    int zeros = 0;  // the prefix byte 0x19 is non-zero
    for (uint8_t v : body) {
        if (zeros >= 2 && v <= 3) { out.push_back(3); zeros = 0; }
        out.push_back(v);
        zeros = v == 0 ? zeros + 1 : 0;
    }
    return true;
}

}  // namespace dovi
