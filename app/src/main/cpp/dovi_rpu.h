#pragma once
#include <cstdint>
#include <string>
#include <vector>

// Dolby Vision Profile 7 comes with a minimal enhancement layer (MEL: the EL carries no picture
// detail, the RPU's NLQ parameters are the identity) or a full one (FEL: the RPU expects real EL
// residuals to be added). The Fire TV Stick's HEVC decoder renders a MEL stream's RPU as Dolby
// Vision by itself, but turns a FEL stream black (Hunger Games: Ballad of Songbirds & Snakes).
//
// The RPU syntax followed here is that of the Dolby Vision RPU as implemented by dovi_tool
// (rpu_data_header, rpu_data_mapping, rpu_data_nlq); the MEL test is dovi_tool's: every
// component has nlq_offset 0, vdr_in_max 1.0 and a zero linear dead zone.
namespace dovi {

enum class ElType { Unknown, Mel, Fel, NoResidual };

struct RpuInfo {
    ElType el = ElType::Unknown;
    int rpuProfile = -1;  // vdr_rpu_profile (1 for Profile 7/8 RPUs)
    std::string dmLevels; // DM extension block levels, e.g. "1 2 2 5 6 | 3 254" (CM v2.9 | v4.0)
    std::string error;    // why it is Unknown
};

// [nal] is one complete NAL unit of type 62 (2-byte NAL header included, no start code), as found
// in the HEVC track of a single-track Profile 7 file.
RpuInfo classifyRpu(const uint8_t* nal, int size);

// Rewrites a Profile 7 RPU NAL unit (as above) for Profile 8.1, like dovi_tool's conversion mode 2:
// residual disabled (no NLQ, so no enhancement layer is needed), identity mapping curves, and the
// DM metadata (the scene-by-scene L1/L2/... extension blocks) copied bit for bit. The CRC is
// recomputed and emulation prevention re-applied. [out] gets the new NAL unit, header included.
bool convertToProfile81(const uint8_t* nal, int size, std::vector<uint8_t>& out, std::string& err);

// One DM extension block (e.g. level 1 = per-shot min/avg/max PQ, level 2 = trims), for
// diagnostics: its payload bits (ext_block_length bytes' worth) copied out byte-aligned.
struct ExtBlock {
    int level = 0;
    bool cmV40 = false;
    std::vector<uint8_t> payload;
};
// The DM extension blocks and scene_refresh_flag of one RPU NAL unit (as classifyRpu takes).
bool readExtBlocks(const uint8_t* nal, int size, std::vector<ExtBlock>& blocks, int& sceneRefresh, std::string& err);

const char* elTypeName(ElType t);

}  // namespace dovi
