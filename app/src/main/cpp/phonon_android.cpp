#include <jni.h>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>
#include <string>

#include "phonon_english.h"

#ifdef GHOSTTERM_PHONON_DOTPROD
#define PHONON_JNI(name) Java_dev_local_ghostterm_runtime_Native_##name##Dotprod
#else
#include <asm/hwcap.h>
#include <sys/auxv.h>

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_local_ghostterm_runtime_Native_supportsPhononDotprod(JNIEnv *, jobject) {
    return (getauxval(AT_HWCAP) & HWCAP_ASIMDDP) != 0 ? JNI_TRUE : JNI_FALSE;
}

#define PHONON_JNI(name) Java_dev_local_ghostterm_runtime_Native_##name##Baseline
#endif

namespace {

struct PhononHandle {
    P25Engine *engine;
    uint8_t english_mask[P25_VOCAB];
};

jbyteArray toByteArray(JNIEnv *env, const char *data, size_t length) {
    const auto size = static_cast<jsize>(length);
    jbyteArray out = env->NewByteArray(size);
    if (out && size) {
        env->SetByteArrayRegion(out, 0, size, reinterpret_cast<const jbyte *>(data));
    }
    return out;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
PHONON_JNI(openPhonon)(JNIEnv *env, jobject, jstring model_dir) {
    if (!model_dir) return 0;
    const char *path = env->GetStringUTFChars(model_dir, nullptr);
    if (!path) return 0;
    p25_verbose = 0;
    P25Engine *engine = p25_engine_open(path);
    env->ReleaseStringUTFChars(model_dir, path);
    if (!engine) return 0;
    auto *handle = new (std::nothrow) PhononHandle{engine, {}};
    if (!handle) {
        p25_engine_close(engine);
        return 0;
    }
    ghostterm::buildEnglishPhononMask(p25_engine_tokens(engine), handle->english_mask);
    return reinterpret_cast<jlong>(handle);
}

extern "C" JNIEXPORT void JNICALL
PHONON_JNI(closePhonon)(JNIEnv *, jobject, jlong raw_handle) {
    auto *handle = reinterpret_cast<PhononHandle *>(raw_handle);
    if (!handle) return;
    p25_engine_close(handle->engine);
    delete handle;
}

extern "C" JNIEXPORT jbyteArray JNICALL
PHONON_JNI(transcribePcm)(
    JNIEnv *env, jobject, jlong raw_handle, jshortArray pcm, jint sample_rate, jboolean english_only
) {
    auto *handle = reinterpret_cast<PhononHandle *>(raw_handle);
    if (!handle || !handle->engine || !pcm) return nullptr;
    const auto count = env->GetArrayLength(pcm);
    if (count < 0) return nullptr;
    std::unique_ptr<float[]> samples(new (std::nothrow) float[count]);
    if (!samples) return nullptr;
    auto *raw = env->GetShortArrayElements(pcm, nullptr);
    if (!raw) return nullptr;
    for (jsize i = 0; i < count; ++i) samples[i] = raw[i] / 32768.0f;
    env->ReleaseShortArrayElements(pcm, raw, JNI_ABORT);

    if (english_only == JNI_TRUE) {
        std::string text;
        const int status = ghostterm::transcribeMasked(
            handle->engine, samples.get(), count, sample_rate, handle->english_mask, &text
        );
        return status == 0 ? toByteArray(env, text.data(), text.size()) : nullptr;
    }

    P25Result result{};
    const int status = p25_transcribe(handle->engine, samples.get(), count, sample_rate, &result);
    jbyteArray text = nullptr;
    if (status == 0) {
        const size_t length = result.text ? std::strlen(result.text) : 0;
        text = toByteArray(env, result.text ? result.text : "", length);
    }
    p25_result_free(&result);
    return text;
}
