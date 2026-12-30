#include <jni.h>
#include <unistd.h>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>
#include <string>

#include "phonon_english.h"

extern "C" {
#include "threadpool.h"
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

namespace {

constexpr int kMaxPhononThreads = 4;

int choosePhononThreadCount() {
    const long ncpu = sysconf(_SC_NPROCESSORS_ONLN);
    if (ncpu < 1) return 1;
    return ncpu > kMaxPhononThreads ? kMaxPhononThreads : static_cast<int>(ncpu);
}

class ScopedPhononPool {
  public:
    explicit ScopedPhononPool(ThreadPool *pool) noexcept : active_(pool != nullptr) {
        if (active_) p25_set_pool(pool);
    }
    ~ScopedPhononPool() {
        if (active_) p25_set_pool(nullptr);
    }
    ScopedPhononPool(const ScopedPhononPool &) = delete;
    ScopedPhononPool &operator=(const ScopedPhononPool &) = delete;

  private:
    bool active_;
};

struct PhononHandle {
    P25Engine *engine = nullptr;
    ThreadPool *pool = nullptr;
    uint8_t english_mask[P25_VOCAB]{};
    ghostterm::CompactJointHead english_joint;
    bool has_english_joint = false;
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

    ThreadPool *pool = p25_pool_create(choosePhononThreadCount());
    P25Engine *engine = nullptr;
    {
        ScopedPhononPool scoped_pool(pool);
        engine = p25_engine_open(path);
    }
    env->ReleaseStringUTFChars(model_dir, path);
    if (!engine) {
        p25_pool_destroy(pool);
        return 0;
    }

    auto *handle = new (std::nothrow) PhononHandle{};
    if (!handle) {
        p25_engine_close(engine);
        p25_pool_destroy(pool);
        return 0;
    }
    handle->engine = engine;
    handle->pool = pool;
    ghostterm::buildEnglishPhononMask(p25_engine_tokens(engine), handle->english_mask);
    handle->has_english_joint = ghostterm::buildCompactJointHead(
        p25_engine_model(engine), handle->english_mask, &handle->english_joint
    );
    return reinterpret_cast<jlong>(handle);
}

extern "C" JNIEXPORT void JNICALL
PHONON_JNI(closePhonon)(JNIEnv *, jobject, jlong raw_handle) {
    auto *handle = reinterpret_cast<PhononHandle *>(raw_handle);
    if (!handle) return;
    p25_engine_close(handle->engine);
    p25_pool_destroy(handle->pool);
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

    ScopedPhononPool scoped_pool(handle->pool);
    if (english_only == JNI_TRUE) {
        std::string text;
        const ghostterm::CompactJointHead *compact_joint =
            handle->has_english_joint ? &handle->english_joint : nullptr;
        const int status = ghostterm::transcribeMasked(
            handle->engine, samples.get(), count, sample_rate, handle->english_mask, &text, compact_joint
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
