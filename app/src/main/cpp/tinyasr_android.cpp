#include <jni.h>
#include <tinyasr.h>
#include <algorithm>
#include <cstring>
#include <memory>
#include <string>
#include <string_view>

#define TINYASR_JNI(name) Java_dev_local_ghostterm_runtime_TinyAsrNative_##name

namespace {

void fail(JNIEnv *env, const char *message) {
    auto error = env->FindClass("java/lang/IllegalStateException");
    if (error) env->ThrowNew(error, *message ? message : "TinyASR inference failed");
}

// TinyASR returns ordinary UTF-8, while NewStringUTF expects modified UTF-8.
jbyteArray bytes(JNIEnv *env, std::string_view json) {
    const auto size = static_cast<jsize>(json.size());
    auto result = env->NewByteArray(size);
    if (result) env->SetByteArrayRegion(result, 0, size, reinterpret_cast<const jbyte *>(json.data()));
    return result;
}

// Each borrowed piece is a JSON array, valid only until the next call.
void drain(tinyasr_file *file, std::string &words) {
    while (const char *piece = tinyasr_file_next(file)) {
        const size_t size = std::strlen(piece);
        if (size <= 2) continue;
        if (words.size() > 1) words.push_back(',');
        words.append(piece + 1, size - 2);
    }
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
TINYASR_JNI(open)(JNIEnv *env, jobject, jstring asr, jstring vad) {
    const char *asrPath = env->GetStringUTFChars(asr, nullptr);
    if (!asrPath) return 0;
    const char *vadPath = env->GetStringUTFChars(vad, nullptr);
    char error[512] = {};
    auto *model = vadPath ? tinyasr_load_file(asrPath, vadPath, error, sizeof(error)) : nullptr;
    if (vadPath) env->ReleaseStringUTFChars(vad, vadPath);
    env->ReleaseStringUTFChars(asr, asrPath);
    if (!model && !env->ExceptionCheck()) fail(env, error);
    return reinterpret_cast<jlong>(model);
}

extern "C" JNIEXPORT void JNICALL
TINYASR_JNI(close)(JNIEnv *, jobject, jlong model) {
    tinyasr_free(reinterpret_cast<tinyasr_models *>(model));
}

extern "C" JNIEXPORT jlong JNICALL
TINYASR_JNI(start)(JNIEnv *env, jobject, jlong model) {
    char error[512] = {};
    auto *session = tinyasr_session_new(reinterpret_cast<tinyasr_models *>(model),
                                        "en", nullptr, 0, 0, error, sizeof(error));
    if (!session) fail(env, error);
    return reinterpret_cast<jlong>(session);
}

extern "C" JNIEXPORT jbyteArray JNICALL
TINYASR_JNI(push)(JNIEnv *env, jobject, jlong session, jfloatArray pcm) {
    const jsize count = env->GetArrayLength(pcm);
    auto *samples = env->GetFloatArrayElements(pcm, nullptr);
    if (!samples) return nullptr;
    const char *events = tinyasr_session_push(reinterpret_cast<tinyasr_session *>(session), samples, count);
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    if (events) return bytes(env, events);
    fail(env, "TinyASR session is closed");
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
TINYASR_JNI(stop)(JNIEnv *, jobject, jlong session) {
    tinyasr_session_free(reinterpret_cast<tinyasr_session *>(session));
}

extern "C" JNIEXPORT jbyteArray JNICALL
TINYASR_JNI(finalPass)(JNIEnv *env, jobject, jlong model, jfloatArray pcm) {
    char error[512] = {};
    std::unique_ptr<tinyasr_file, decltype(&tinyasr_file_free)> file(
        tinyasr_file_new(reinterpret_cast<tinyasr_models *>(model), "en", 0, error, sizeof(error)),
        tinyasr_file_free);
    if (!file) {
        fail(env, error);
        return nullptr;
    }

    // Replay in small blocks without pinning the entire recording during inference.
    const jsize count = env->GetArrayLength(pcm);
    constexpr jsize block = 4096;
    float samples[block];
    try {
        std::string words = "[";
        for (jsize offset = 0; offset < count; offset += block) {
            const jsize size = std::min(block, count - offset);
            env->GetFloatArrayRegion(pcm, offset, size, samples);
            if (env->ExceptionCheck()) return nullptr;
            tinyasr_file_push(file.get(), samples, size);
            drain(file.get(), words);
        }
        tinyasr_file_finish(file.get());
        drain(file.get(), words);
        words.push_back(']');
        return bytes(env, words);
    } catch (const std::bad_alloc &) {
        fail(env, "Insufficient memory for TinyASR transcript");
        return nullptr;
    }
}
