#include <jni.h>
#include <cstring>
#include <memory>
#include <new>

extern "C" {
#include "phonon25.h"
}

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

extern "C" JNIEXPORT jlong JNICALL
PHONON_JNI(openPhonon)(JNIEnv *env, jobject, jstring model_dir) {
    const char *path = env->GetStringUTFChars(model_dir, nullptr);
    if (!path) return 0;
    p25_verbose = 0;
    P25Engine *engine = p25_engine_open(path);
    env->ReleaseStringUTFChars(model_dir, path);
    return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT void JNICALL
PHONON_JNI(closePhonon)(JNIEnv *, jobject, jlong handle) {
    p25_engine_close(reinterpret_cast<P25Engine *>(handle));
}

extern "C" JNIEXPORT jbyteArray JNICALL
PHONON_JNI(transcribePcm)(
    JNIEnv *env, jobject, jlong handle, jshortArray pcm, jint sample_rate
) {
    auto *engine = reinterpret_cast<P25Engine *>(handle);
    if (!engine) return nullptr;
    const auto count = env->GetArrayLength(pcm);
    std::unique_ptr<float[]> samples(new (std::nothrow) float[count]);
    if (!samples) return nullptr;
    auto *raw = env->GetShortArrayElements(pcm, nullptr);
    if (!raw) return nullptr;
    for (jsize i = 0; i < count; ++i) samples[i] = raw[i] / 32768.0f;
    env->ReleaseShortArrayElements(pcm, raw, JNI_ABORT);

    P25Result result{};
    const int status = p25_transcribe(engine, samples.get(), count, sample_rate, &result);
    jbyteArray text = nullptr;
    if (status == 0) {
        const auto length = result.text ? static_cast<jsize>(std::strlen(result.text)) : 0;
        text = env->NewByteArray(length);
        if (text && length) {
            env->SetByteArrayRegion(text, 0, length, reinterpret_cast<const jbyte *>(result.text));
        }
    }
    p25_result_free(&result);
    return text;
}
