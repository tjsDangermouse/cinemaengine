// JNI surface for dev.cinemaengine.engine.nativebridge.NativeBridge.
#include <jni.h>

#include <memory>
#include <mutex>
#include <string>

#include "audio_session.h"
#include "json_writer.h"
#include "native_log.h"

namespace {
JavaVM* g_vm = nullptr;
std::mutex g_openErrMutex;
std::string g_lastOpenError;

AudioSession* fromHandle(jlong h) { return reinterpret_cast<AudioSession*>(static_cast<intptr_t>(h)); }

// Builds a java.lang.String from UTF-8 bytes via new String(byte[], "UTF-8"). Unlike
// NewStringUTF this tolerates 4-byte sequences and invalid bytes from media metadata.
jstring toJ(JNIEnv* env, const std::string& s) {
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(s.size()));
    env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte*>(s.data()));
    jclass strCls = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(strCls, "<init>", "([BLjava/lang/String;)V");
    jstring charset = env->NewStringUTF("UTF-8");
    auto out = static_cast<jstring>(env->NewObject(strCls, ctor, bytes, charset));
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(strCls);
    return out;
}

const char* failureName(OpenFailure f) {
    switch (f) {
        case OpenFailure::Network: return "NETWORK";
        case OpenFailure::Container: return "CONTAINER";
        case OpenFailure::Timeout: return "TIMEOUT";
        case OpenFailure::Aborted: return "ABORTED";
        case OpenFailure::NoAudio: return "UNSUPPORTED_MEDIA";
        default: return "NONE";
    }
}
}  // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    if (!JavaMediaIO::initJni(env)) return JNI_ERR;
    nlog::install();
    return JNI_VERSION_1_6;
}

#define FN(name) Java_dev_cinemaengine_engine_nativebridge_NativeBridge_##name

extern "C" {

JNIEXPORT jstring JNICALL FN(nativeVersionInfo)(JNIEnv* env, jobject) {
    JsonWriter j;
    j.beginObject();
    j.kv("ffmpeg", av_version_info());
    j.kv("avformat", static_cast<int64_t>(avformat_version()));
    j.kv("avcodec", static_cast<int64_t>(avcodec_version()));
    j.kv("license", avcodec_license());
    j.kv("configuration", avcodec_configuration());
    j.endObject();
    return toJ(env, j.str());
}

JNIEXPORT jlong JNICALL FN(openSession)(JNIEnv* env, jobject, jobject source, jint timeoutMs) {
    auto io = std::make_unique<JavaMediaIO>(g_vm, env, source);
    auto demux = std::make_unique<DemuxEngine>(std::move(io));
    OpenFailure failure;
    std::string err;
    if (!demux->open(timeoutMs, failure, err)) {
        JsonWriter j;
        j.beginObject().kv("category", failureName(failure)).kv("message", err).endObject();
        std::lock_guard<std::mutex> lock(g_openErrMutex);
        g_lastOpenError = j.str();
        LOGE("open failed [%s]: %s", failureName(failure), err.c_str());
        return 0;
    }
    auto* s = new AudioSession(std::move(demux), g_vm);
    return static_cast<jlong>(reinterpret_cast<intptr_t>(s));
}

JNIEXPORT jstring JNICALL FN(lastOpenError)(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(g_openErrMutex);
    return toJ(env, g_lastOpenError);
}

JNIEXPORT jstring JNICALL FN(mediaInfo)(JNIEnv* env, jobject, jlong h) {
    return toJ(env, fromHandle(h)->demux().mediaInfoJson());
}

JNIEXPORT jstring JNICALL FN(configure)(JNIEnv* env, jobject, jlong h, jint streamIndex, jint mode,
                                        jint truehdChunk, jboolean dtsCoreOnly, jint dtshdRate,
                                        jint pcmChannels, jboolean pcmFloat) {
    SessionConfig cfg;
    cfg.streamIndex = streamIndex;
    cfg.mode = static_cast<OutputMode>(mode);
    cfg.truehdChunk = truehdChunk;
    cfg.dtsCoreOnly = dtsCoreOnly == JNI_TRUE;
    cfg.dtshdRate = dtshdRate;
    cfg.pcmChannels = pcmChannels;
    cfg.pcmFloat = pcmFloat == JNI_TRUE;
    return toJ(env, fromHandle(h)->configure(cfg));
}

JNIEXPORT jint JNICALL FN(readChunk)(JNIEnv* env, jobject, jlong h, jobject buffer) {
    auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    jlong cap = env->GetDirectBufferCapacity(buffer);
    if (!dst || cap <= 0) return kReadError;
    return fromHandle(h)->readChunk(dst, static_cast<int>(cap));
}

JNIEXPORT jstring JNICALL FN(selectVideo)(JNIEnv* env, jobject, jlong h, jint streamIndex) {
    return toJ(env, fromHandle(h)->selectVideo(streamIndex));
}

JNIEXPORT jboolean JNICALL FN(setVideoDolbyVisionMode)(JNIEnv*, jobject, jlong h, jint mode) {
    return fromHandle(h)->setVideoDolbyVisionMode(mode) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL FN(readVideoPacket)(JNIEnv* env, jobject, jlong h, jobject buffer, jint timeoutMs) {
    auto* dst = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    jlong cap = env->GetDirectBufferCapacity(buffer);
    if (!dst || cap <= 0) return kReadError;
    return fromHandle(h)->readVideoPacket(dst, static_cast<int>(cap), timeoutMs);
}

// [ptsUs, dtsUs, keyframe(0/1)] of the packet readVideoPacket() last returned.
JNIEXPORT void JNICALL FN(lastVideoPacket)(JNIEnv* env, jobject, jlong h, jlongArray out) {
    VideoPacketInfo v = fromHandle(h)->lastVideoPacket();
    jlong vals[3] = {v.ptsUs, v.dtsUs, v.keyframe ? 1 : 0};
    env->SetLongArrayRegion(out, 0, 3, vals);
}

JNIEXPORT jlong JNICALL FN(lastChunkPtsUs)(JNIEnv*, jobject, jlong h) { return fromHandle(h)->lastPtsUs(); }

JNIEXPORT jboolean JNICALL FN(lastChunkIsPause)(JNIEnv*, jobject, jlong h) {
    return fromHandle(h)->lastChunkIsPause() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL FN(lastError)(JNIEnv* env, jobject, jlong h) {
    return toJ(env, fromHandle(h)->lastError());
}

JNIEXPORT jboolean JNICALL FN(seek)(JNIEnv*, jobject, jlong h, jlong posUs, jboolean accurate) {
    return fromHandle(h)->seekUs(posUs, accurate == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL FN(stats)(JNIEnv* env, jobject, jlong h) {
    return toJ(env, fromHandle(h)->statsJson());
}

JNIEXPORT jstring JNICALL FN(selectSubtitle)(JNIEnv* env, jobject, jlong h, jint streamIndex) {
    return toJ(env, fromHandle(h)->subtitles().select(streamIndex));
}

// 1 = a cue (see lastSubtitle), 0 = a packet that made none, else a READ_* code.
JNIEXPORT jint JNICALL FN(readSubtitle)(JNIEnv*, jobject, jlong h, jint timeoutMs) {
    int r = fromHandle(h)->subtitles().read(timeoutMs);
    if (r >= 0) return r;
    if (r == PacketReader::kTimeout) return kReadWouldBlock;
    if (r == PacketReader::kAborted) return kReadAborted;
    if (r == AVERROR_EOF) return kReadEof;
    return kReadError;
}

JNIEXPORT jstring JNICALL FN(lastSubtitle)(JNIEnv* env, jobject, jlong h) {
    return toJ(env, fromHandle(h)->subtitles().lastCueJson());
}

JNIEXPORT jboolean JNICALL FN(lastSubtitleBitmap)(JNIEnv* env, jobject, jlong h, jint rect, jintArray out) {
    jsize n = env->GetArrayLength(out);
    jint* dst = env->GetIntArrayElements(out, nullptr);
    if (!dst) return JNI_FALSE;
    bool ok = fromHandle(h)->subtitles().lastCueBitmap(rect, reinterpret_cast<uint32_t*>(dst), n);
    env->ReleaseIntArrayElements(out, dst, ok ? 0 : JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL FN(abort)(JNIEnv*, jobject, jlong h) { fromHandle(h)->abort(); }

JNIEXPORT void JNICALL FN(close)(JNIEnv*, jobject, jlong h) { delete fromHandle(h); }

JNIEXPORT jobjectArray JNICALL FN(drainLogs)(JNIEnv* env, jobject) {
    std::vector<std::string> lines = nlog::drain();
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(lines.size()), strCls, nullptr);
    for (size_t i = 0; i < lines.size(); i++) {
        jstring s = toJ(env, lines[i]);
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

}  // extern "C"
