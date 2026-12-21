#pragma once
#include <atomic>
#include <string>
#include <vector>

// Collects FFmpeg and engine log lines in a bounded ring that Kotlin drains periodically,
// and mirrors them to logcat. Also counts specific FFmpeg warnings that the
// diagnostics must surface (e.g. the spdif muxer silently stripping DTS-HD to core).
namespace nlog {

void install();                       // installs the av_log callback
void write(int level, const char* tag, const char* fmt, ...) __attribute__((format(printf, 3, 4)));
std::vector<std::string> drain();     // returns and clears pending lines

// Counter incremented each time FFmpeg's spdif muxer reports it sent DTS core only.
extern std::atomic<int64_t> g_dtshdCoreFallbacks;

}  // namespace nlog

#define LOGI(...) nlog::write(1, "engine", __VA_ARGS__)
#define LOGW(...) nlog::write(2, "engine", __VA_ARGS__)
#define LOGE(...) nlog::write(3, "engine", __VA_ARGS__)
