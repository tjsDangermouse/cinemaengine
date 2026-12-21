#include "native_log.h"

#include <android/log.h>

#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>

#include "ffmpeg.h"

namespace nlog {

std::atomic<int64_t> g_dtshdCoreFallbacks{0};

namespace {
std::mutex g_mutex;
std::deque<std::string> g_lines;
constexpr size_t kMaxLines = 2000;

void push(const std::string& line) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_lines.size() >= kMaxLines) g_lines.pop_front();
    g_lines.push_back(line);
}

const char* levelName(int level) {
    switch (level) {
        case 1: return "I";
        case 2: return "W";
        case 3: return "E";
        default: return "D";
    }
}

int androidPriority(int level) {
    switch (level) {
        case 1: return ANDROID_LOG_INFO;
        case 2: return ANDROID_LOG_WARN;
        case 3: return ANDROID_LOG_ERROR;
        default: return ANDROID_LOG_DEBUG;
    }
}

void avLogCallback(void* avcl, int level, const char* fmt, va_list vl) {
    if (level > AV_LOG_INFO) return;  // skip verbose/debug/trace
    char line[1024];
    int printPrefix = 1;
    av_log_format_line2(avcl, level, fmt, vl, line, sizeof(line), &printPrefix);
    size_t len = strlen(line);
    while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r')) line[--len] = 0;
    if (len == 0) return;

    if (strstr(line, "temporarily sending core only")) {
        g_dtshdCoreFallbacks.fetch_add(1);
    }

    int ourLevel = level <= AV_LOG_ERROR ? 3 : (level <= AV_LOG_WARNING ? 2 : 1);
    __android_log_print(androidPriority(ourLevel), "CinemaEngine/ffmpeg", "%s", line);
    push(std::string(levelName(ourLevel)) + " ffmpeg " + line);
}
}  // namespace

void install() {
    av_log_set_level(AV_LOG_INFO);
    av_log_set_callback(avLogCallback);
}

void write(int level, const char* tag, const char* fmt, ...) {
    char msg[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);
    __android_log_print(androidPriority(level), "CinemaEngine/native", "%s: %s", tag, msg);
    push(std::string(levelName(level)) + " " + tag + " " + msg);
}

std::vector<std::string> drain() {
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out(g_lines.begin(), g_lines.end());
    g_lines.clear();
    return out;
}

}  // namespace nlog
