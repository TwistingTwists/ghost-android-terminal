#include <jni.h>
#include <android/log.h>
#include <android/trace.h>
#include <time.h>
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
    const double begin = p25_now_sec();
    const auto count = env->GetArrayLength(pcm);
    std::unique_ptr<float[]> samples(new (std::nothrow) float[count]);
    if (!samples) return nullptr;
    auto *raw = env->GetShortArrayElements(pcm, nullptr);
    if (!raw) return nullptr;
    for (jsize i = 0; i < count; ++i) samples[i] = raw[i] / 32768.0f;
    env->ReleaseShortArrayElements(pcm, raw, JNI_ABORT);

    P25Result result{};
    const double prepared = p25_now_sec();
    ATrace_beginSection("Phonon 2.5 transcribe");
    const int status = p25_transcribe(engine, samples.get(), count, sample_rate, &result);
    ATrace_endSection();
    const double decoded = p25_now_sec();
    jbyteArray text = nullptr;
    if (status == 0) {
        const auto length = result.text ? static_cast<jsize>(std::strlen(result.text)) : 0;
        text = env->NewByteArray(length);
        if (text && length) {
            env->SetByteArrayRegion(text, 0, length, reinterpret_cast<const jbyte *>(result.text));
        }
    }
    static constexpr const char *kernel =
#ifdef GHOSTTERM_PHONON_DOTPROD
        "dotprod";
#else
        "baseline";
#endif
    timespec now{};
    clock_gettime(CLOCK_BOOTTIME, &now);
    __android_log_print(ANDROID_LOG_INFO, "GTLatency",
        "%lld native_phases code=%d kernel=%s samples=%d encoder_frames=%d segments=%d prep=%.3f asr=%.3f mel=%.3f encoder=%.3f decoder=%.3f",
        static_cast<long long>(now.tv_sec) * 1000000000LL + now.tv_nsec, status, kernel, count,
        result.encoder_frames, result.n_segments, (prepared - begin) * 1000, (decoded - prepared) * 1000,
        result.t_mel * 1000, result.t_encoder * 1000, result.t_decoder * 1000);
    p25_result_free(&result);
    return text;
}
