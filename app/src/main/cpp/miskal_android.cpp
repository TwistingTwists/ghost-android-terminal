#include <jni.h>
#include <lct.h>
#include <cstring>
#include <memory>
#include <new>

#define MISKAL_JNI(name) Java_dev_local_ghostterm_runtime_MiskalNative_##name

namespace {

void fail(JNIEnv *env, const char *message) {
    auto error = env->FindClass("java/lang/IllegalStateException");
    if (error) env->ThrowNew(error, message && *message ? message : "Miskal inference failed");
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
MISKAL_JNI(open)(JNIEnv *env, jobject, jstring model, jstring tokenizer, jstring options) {
    if (!model || !tokenizer || !options) {
        fail(env, "Missing Miskal EN-LM configuration");
        return 0;
    }
    const char *path = env->GetStringUTFChars(model, nullptr);
    if (!path) return 0;
    const char *spm = env->GetStringUTFChars(tokenizer, nullptr);
    const char *json = spm ? env->GetStringUTFChars(options, nullptr) : nullptr;
    auto *handle = json ? lct_load_json(path, spm, json) : nullptr;
    if (json) env->ReleaseStringUTFChars(options, json);
    if (spm) env->ReleaseStringUTFChars(tokenizer, spm);
    env->ReleaseStringUTFChars(model, path);
    if (!handle && !env->ExceptionCheck()) fail(env, lct_last_error());
    return reinterpret_cast<jlong>(handle);
}

extern "C" JNIEXPORT jbyteArray JNICALL
MISKAL_JNI(transcribe)(JNIEnv *env, jobject, jlong handle, jshortArray pcm, jint sample_rate) {
    if (!handle || !pcm || sample_rate <= 0) {
        fail(env, "Invalid Miskal handle or audio");
        return nullptr;
    }
    const jsize count = env->GetArrayLength(pcm);
    if (!count) return env->NewByteArray(0);
    std::unique_ptr<float[]> samples(new (std::nothrow) float[count]);
    if (!samples) {
        fail(env, "Insufficient memory for Miskal audio");
        return nullptr;
    }
    auto *input = env->GetShortArrayElements(pcm, nullptr);
    if (!input) return nullptr;
    for (jsize i = 0; i < count; ++i) samples[i] = input[i] / 32768.0f;
    env->ReleaseShortArrayElements(pcm, input, JNI_ABORT);

    auto *text = lct_transcribe_pcm(reinterpret_cast<LctHandle *>(handle), samples.get(), count, sample_rate);
    if (!text) {
        fail(env, lct_last_error());
        return nullptr;
    }
    const jsize size = static_cast<jsize>(std::strlen(text));
    auto bytes = env->NewByteArray(size);
    if (bytes && size) env->SetByteArrayRegion(bytes, 0, size, reinterpret_cast<const jbyte *>(text));
    lct_free_string(text);
    return bytes;
}

extern "C" JNIEXPORT void JNICALL
MISKAL_JNI(close)(JNIEnv *, jobject, jlong handle) {
    lct_free(reinterpret_cast<LctHandle *>(handle));
}
