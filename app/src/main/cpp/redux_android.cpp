#include "redux.h"
#include <cstdint>
#include <exception>
#include <jni.h>
#include <vector>

namespace {

void throwIllegalState(JNIEnv *env, const char *message) {
    if (jclass cls = env->FindClass("java/lang/IllegalStateException")) {
        env->ThrowNew(cls, message);
    }
}

jintArray toIntArray(JNIEnv *env, const std::vector<int> &tokens) {
    jintArray output = env->NewIntArray(static_cast<jsize>(tokens.size()));
    if (output && !tokens.empty()) {
        env->SetIntArrayRegion(output, 0, static_cast<jsize>(tokens.size()), tokens.data());
    }
    return output;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL Java_dev_local_ghostterm_runtime_ReduxNative_open(
    JNIEnv *env, jobject, jstring path) {
    if (!path) {
        throwIllegalState(env, "Cohere Nano Redux model path is null.");
        return 0;
    }
    const char *file = env->GetStringUTFChars(path, nullptr);
    if (!file) {
        return 0;
    }
    jlong handle = 0;
    try {
        handle = static_cast<jlong>(reinterpret_cast<uintptr_t>(redux::open(file)));
    } catch (const std::exception &error) {
        throwIllegalState(env, error.what());
    }
    env->ReleaseStringUTFChars(path, file);
    return handle;
}

extern "C" JNIEXPORT void JNICALL Java_dev_local_ghostterm_runtime_ReduxNative_close(
    JNIEnv *, jobject, jlong rawHandle) {
    auto *model = reinterpret_cast<redux::Model *>(static_cast<uintptr_t>(rawHandle));
    redux::close(model);
}

extern "C" JNIEXPORT jintArray JNICALL Java_dev_local_ghostterm_runtime_ReduxNative_transcribe(
    JNIEnv *env, jobject, jlong rawHandle, jfloatArray pcm) {
    auto *model = reinterpret_cast<redux::Model *>(static_cast<uintptr_t>(rawHandle));
    if (!model || !pcm) {
        throwIllegalState(env, "Cohere Nano Redux handle or audio buffer is invalid.");
        return nullptr;
    }
    jintArray output = nullptr;
    try {
        std::vector<float> samples(env->GetArrayLength(pcm));
        if (!samples.empty()) {
            env->GetFloatArrayRegion(pcm, 0, static_cast<jsize>(samples.size()), samples.data());
        }
        if (!env->ExceptionCheck()) {
            output = toIntArray(env, redux::transcribe(model, samples));
        }
    } catch (const std::exception &error) {
        throwIllegalState(env, error.what());
    }
    return output;
}
