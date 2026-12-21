#include "dovi_rpu.h"

#include <vector>

namespace dovi {
namespace {

class BitReader {
public:
    explicit BitReader(const std::vector<uint8_t>& d) : d_(d) {}
    bool overrun() const { return overrun_; }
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

private:
    uint32_t bit() {
        if (pos_ >= d_.size() * 8) { overrun_ = true; return 0; }
        uint32_t b = (d_[pos_ / 8] >> (7 - pos_ % 8)) & 1;
        pos_++;
        return b;
    }
    const std::vector<uint8_t>& d_;
    size_t pos_ = 0;
    bool overrun_ = false;
};

RpuInfo fail(RpuInfo r, const char* why) {
    r.el = ElType::Unknown;
    r.error = why;
    return r;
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
    // NAL header (2 bytes, type 62), then rpu_nal_prefix 0x19.
    if (size < 4 || ((nal[0] >> 1) & 0x3f) != 62) return fail(r, "not an RPU NAL unit");
    if (nal[2] != 0x19) return fail(r, "RPU prefix is not 0x19");
    std::vector<uint8_t> rbsp;  // emulation prevention removed
    rbsp.reserve(size);
    int zeros = 0;
    for (int i = 3; i < size; i++) {
        if (zeros >= 2 && nal[i] == 3) { zeros = 0; continue; }
        zeros = nal[i] == 0 ? zeros + 1 : 0;
        rbsp.push_back(nal[i]);
    }
    BitReader b(rbsp);

    // rpu_data_header
    uint32_t rpuType = b.u(6);
    uint32_t rpuFormat = b.u(11);
    if (rpuType != 2) return fail(r, "rpu_type is not 2");
    r.rpuProfile = static_cast<int>(b.u(4));
    b.u(4);  // vdr_rpu_level
    if (!b.u(1)) return fail(r, "no sequence info in this RPU");  // vdr_seq_info_present_flag
    b.u(1);  // chroma_resampling_explicit_filter_flag
    uint32_t coefType = b.u(2);
    if (coefType != 0) return fail(r, "floating-point RPU coefficients");
    uint32_t denom = b.ue();  // coefficient_log2_denom
    if (denom > 32) return fail(r, "coefficient_log2_denom out of range");
    b.u(2);  // vdr_rpu_normalized_idc
    b.u(1);  // bl_video_full_range_flag
    if ((rpuFormat & 0x700) != 0) return fail(r, "unsupported rpu_format");
    uint32_t blBits = b.ue() + 8;
    uint32_t elBits = (b.ue() & 0xff) + 8;  // upper bits: ext_mapping_idc
    b.ue();  // vdr_bit_depth_minus8
    b.u(1);  // spatial_resampling_filter_flag
    b.u(3);  // reserved_zero_3bits
    b.u(1);  // el_spatial_resampling_filter_flag
    bool disableResidual = b.u(1) != 0;
    b.u(1);  // vdr_dm_metadata_present_flag
    if (b.u(1)) return fail(r, "RPU reuses a previous one");  // use_prev_vdr_rpu_flag
    b.ue();  // vdr_rpu_id
    b.ue();  // mapping_color_space
    b.ue();  // mapping_chroma_format_idc
    if (blBits > 16 || elBits > 16) return fail(r, "bit depth out of range");
    uint32_t numPivots[3];
    for (auto& np : numPivots) {
        np = b.ue() + 2;  // num_pivots_minus2 + 2
        if (np > 9) return fail(r, "too many pivots");
        for (uint32_t p = 0; p < np; p++) b.u(static_cast<int>(blBits));  // pred_pivot_value
    }
    uint32_t nlqMethod = 0;
    if (!disableResidual) nlqMethod = b.u(3);
    b.ue();  // num_x_partitions_minus1
    b.ue();  // num_y_partitions_minus1
    if (b.overrun()) return fail(r, "RPU header truncated");

    // rpu_data_mapping
    for (int c = 0; c < 3; c++) {
        for (uint32_t p = 0; p + 1 < numPivots[c]; p++) {
            uint32_t mappingIdc = b.ue();
            if (mappingIdc == 0) {  // polynomial
                uint32_t orderMinus1 = b.ue();
                if (orderMinus1 > 2) return fail(r, "polynomial order out of range");
                if (orderMinus1 == 0 && b.u(1)) return fail(r, "linear interpolation mapping not supported");
                for (uint32_t i = 0; i <= orderMinus1 + 1; i++) { b.se(); b.u(static_cast<int>(denom)); }
            } else if (mappingIdc == 1) {  // MMR
                uint32_t mmrOrderMinus1 = b.u(2);
                if (mmrOrderMinus1 > 2) return fail(r, "MMR order out of range");
                b.se(); b.u(static_cast<int>(denom));  // mmr_constant
                for (uint32_t i = 0; i <= mmrOrderMinus1; i++)
                    for (int j = 0; j < 7; j++) { b.se(); b.u(static_cast<int>(denom)); }
            } else {
                return fail(r, "unknown mapping_idc");
            }
        }
    }
    if (b.overrun()) return fail(r, "RPU mapping truncated");

    if (disableResidual) {
        r.el = ElType::NoResidual;
        return r;
    }
    if (nlqMethod != 0) return fail(r, "NLQ method is not linear dead zone");
    // rpu_data_nlq (nlq_num_pivots_minus2 is 0: one pivot), per component.
    bool identity = true;
    for (int c = 0; c < 3; c++) {
        uint32_t offset = b.u(static_cast<int>(elBits));
        uint32_t inMaxInt = b.ue();
        uint32_t inMax = b.u(static_cast<int>(denom));
        uint32_t slopeInt = b.ue();
        uint32_t slope = b.u(static_cast<int>(denom));
        uint32_t thrInt = b.ue();
        uint32_t thr = b.u(static_cast<int>(denom));
        if (offset != 0 || inMaxInt != 1 || inMax != 0 || slopeInt != 0 || slope != 0 || thrInt != 0 || thr != 0)
            identity = false;
    }
    if (b.overrun()) return fail(r, "RPU NLQ data truncated");
    r.el = identity ? ElType::Mel : ElType::Fel;
    return r;
}

}  // namespace dovi
