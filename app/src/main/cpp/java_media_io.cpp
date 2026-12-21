#include "java_media_io.h"

#include "native_log.h"

namespace {
jmethodID g_read = nullptr;   // int read(ByteBuffer dst, int length)
jmethodID g_seek = nullptr;   // boolean seek(long position)
jmethodID g_size = nullptr;   // long size()
jmethodID g_throwableToString = nullptr;
constexpr int kAvioBufferSize = 256 * 1024;
}  // namespace

bool JavaMediaIO::initJni(JNIEnv* env) {
    jclass cls = env->FindClass("dev/cinemaengine/engine/source/MediaSource");
    if (!cls) return false;
    g_read = env->GetMethodID(cls, "read", "(Ljava/nio/ByteBuffer;I)I");
    g_seek = env->GetMethodID(cls, "seek", "(J)Z");
    g_size = env->GetMethodID(cls, "size", "()J");
    env->DeleteLocalRef(cls);
    jclass thr = env->FindClass("java/lang/Throwable");
    g_throwableToString = env->GetMethodID(thr, "toString", "()Ljava/lang/String;");
    env->DeleteLocalRef(thr);
    return g_read && g_seek && g_size && g_throwableToString;
}

JavaMediaIO::JavaMediaIO(JavaVM* vm, JNIEnv* env, jobject source) : vm_(vm) {
    source_ = env->NewGlobalRef(source);
}

JavaMediaIO::~JavaMediaIO() {
    if (avio_) {
        av_freep(&avio_->buffer);
        avio_context_free(&avio_);
    }
    if (source_) {
        if (JNIEnv* e = env()) e->DeleteGlobalRef(source_);
    }
}

JNIEnv* JavaMediaIO::env() const {
    JNIEnv* e = nullptr;
    if (vm_->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_6) != JNI_OK) return nullptr;
    return e;
}

void JavaMediaIO::setError(const std::string& e) {
    std::lock_guard<std::mutex> lock(errMutex_);
    lastError_ = e;
}

std::string JavaMediaIO::lastError() const {
    std::lock_guard<std::mutex> lock(errMutex_);
    return lastError_;
}

bool JavaMediaIO::takeJavaException(JNIEnv* e, const char* what) {
    if (!e->ExceptionCheck()) return false;
    jthrowable ex = e->ExceptionOccurred();
    e->ExceptionClear();
    std::string msg = what;
    if (ex) {
        auto js = static_cast<jstring>(e->CallObjectMethod(ex, g_throwableToString));
        if (e->ExceptionCheck()) e->ExceptionClear();
        if (js) {
            const char* c = e->GetStringUTFChars(js, nullptr);
            msg += ": ";
            msg += c;
            e->ReleaseStringUTFChars(js, c);
            e->DeleteLocalRef(js);
        }
        e->DeleteLocalRef(ex);
    }
    setError(msg);
    ioErrors_.fetch_add(1);
    LOGE("%s", msg.c_str());
    return true;
}

bool JavaMediaIO::init(std::string& err) {
    JNIEnv* e = env();
    if (!e) {
        err = "JNI env unavailable on this thread";
        return false;
    }
    size_ = e->CallLongMethod(source_, g_size);
    if (takeJavaException(e, "MediaSource.size failed")) {
        err = lastError();
        return false;
    }
    auto* buf = static_cast<uint8_t*>(av_malloc(kAvioBufferSize));
    if (!buf) {
        err = "out of memory";
        return false;
    }
    avio_ = avio_alloc_context(buf, kAvioBufferSize, 0, this, &JavaMediaIO::readCb, nullptr,
                               &JavaMediaIO::seekCb);
    if (!avio_) {
        av_free(buf);
        err = "avio_alloc_context failed";
        return false;
    }
    avio_->seekable = AVIO_SEEKABLE_NORMAL;
    return true;
}

int JavaMediaIO::readCb(void* opaque, uint8_t* buf, int size) {
    auto* self = static_cast<JavaMediaIO*>(opaque);
    JNIEnv* e = self->env();
    if (!e) return AVERROR(EIO);
    self->readCalls_.fetch_add(1);
    jobject bb = e->NewDirectByteBuffer(buf, size);
    if (!bb) {
        e->ExceptionClear();
        return AVERROR(ENOMEM);
    }
    jint n = e->CallIntMethod(self->source_, g_read, bb, size);
    e->DeleteLocalRef(bb);
    if (self->takeJavaException(e, "MediaSource.read failed")) return AVERROR(EIO);
    if (n < 0) return AVERROR_EOF;
    if (n == 0) return AVERROR(EAGAIN);
    self->pos_ += n;
    self->bytesRead_.fetch_add(n);
    return n;
}

int64_t JavaMediaIO::seekCb(void* opaque, int64_t offset, int whence) {
    auto* self = static_cast<JavaMediaIO*>(opaque);
    whence &= ~AVSEEK_FORCE;
    if (whence == AVSEEK_SIZE) return self->size_ >= 0 ? self->size_ : AVERROR(ENOSYS);

    int64_t target;
    switch (whence) {
        case SEEK_SET: target = offset; break;
        case SEEK_CUR: target = self->pos_ + offset; break;
        case SEEK_END:
            if (self->size_ < 0) return AVERROR(ENOSYS);
            target = self->size_ + offset;
            break;
        default: return AVERROR(EINVAL);
    }
    if (target < 0) return AVERROR(EINVAL);

    JNIEnv* e = self->env();
    if (!e) return AVERROR(EIO);
    self->seeks_.fetch_add(1);
    jboolean ok = e->CallBooleanMethod(self->source_, g_seek, static_cast<jlong>(target));
    if (self->takeJavaException(e, "MediaSource.seek failed")) return AVERROR(EIO);
    if (!ok) return AVERROR(EIO);
    self->pos_ = target;
    return target;
}
