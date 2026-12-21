#pragma once
#include <jni.h>

#include <atomic>
#include <mutex>
#include <string>

#include "ffmpeg.h"

// Bridges FFmpeg's AVIOContext to a Kotlin dev.cinemaengine.engine.source.MediaSource.
// All reads happen on the calling Java thread (the playback/probe thread), so the
// JNIEnv is fetched per call from the JavaVM.
class JavaMediaIO {
public:
    static bool initJni(JNIEnv* env);

    JavaMediaIO(JavaVM* vm, JNIEnv* env, jobject source);
    ~JavaMediaIO();

    bool init(std::string& err);
    AVIOContext* avio() const { return avio_; }

    std::string lastError() const;
    int64_t bytesRead() const { return bytesRead_.load(); }
    int64_t readCalls() const { return readCalls_.load(); }
    int64_t ioErrors() const { return ioErrors_.load(); }
    int64_t seeks() const { return seeks_.load(); }

private:
    static int readCb(void* opaque, uint8_t* buf, int size);
    static int64_t seekCb(void* opaque, int64_t offset, int whence);
    JNIEnv* env() const;
    bool takeJavaException(JNIEnv* env, const char* what);
    void setError(const std::string& e);

    JavaVM* vm_;
    jobject source_ = nullptr;  // global ref
    AVIOContext* avio_ = nullptr;
    int64_t pos_ = 0;
    int64_t size_ = -1;

    mutable std::mutex errMutex_;
    std::string lastError_;
    std::atomic<int64_t> bytesRead_{0};
    std::atomic<int64_t> readCalls_{0};
    std::atomic<int64_t> ioErrors_{0};
    std::atomic<int64_t> seeks_{0};
};
