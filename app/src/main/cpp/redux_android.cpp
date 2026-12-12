#include "redux.h"
#include <exception>
#include <jni.h>

extern "C" JNIEXPORT jintArray JNICALL Java_dev_local_ghostterm_runtime_ReduxNative_transcribe(
    JNIEnv *env, jobject, jstring path, jfloatArray pcm) {
    const char *file = env->GetStringUTFChars(path, nullptr);
    if (!file) {
        return nullptr;
    }
    jintArray output = nullptr;
    try {
        std::vector<float> samples(env->GetArrayLength(pcm));
        if (!samples.empty()) {
            env->GetFloatArrayRegion(pcm, 0, samples.size(), samples.data());
        }
        if (!env->ExceptionCheck()) {
            auto tokens = redux::transcribe(file, samples);
            output = env->NewIntArray(tokens.size());
            if (output && !tokens.empty()) {
                env->SetIntArrayRegion(output, 0, tokens.size(), tokens.data());
            }
        }
    } catch (const std::exception &error) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
    }
    env->ReleaseStringUTFChars(path, file);
    return output;
}
