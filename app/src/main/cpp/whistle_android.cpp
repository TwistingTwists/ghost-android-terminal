#include <jni.h>

#include <string>

#include "whistle_engine.h"

namespace {

std::string characters(JNIEnv* env, jstring value) {
    const char* raw = env->GetStringUTFChars(value, nullptr);
    std::string result = raw ? raw : "";
    if (raw) env->ReleaseStringUTFChars(value, raw);
    return result;
}

void fail(JNIEnv* env, const std::string& message) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message.c_str());
}

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_dev_local_ghostterm_runtime_WhistleNative_open(JNIEnv* env, jobject, jstring path) {
    std::string error;
    if (!whistle_open(characters(env, path), &error)) fail(env, error);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_local_ghostterm_runtime_WhistleNative_transcribe(
    JNIEnv* env, jobject, jfloatArray pcm, jint samples
) {
    if (samples <= 0 || samples > env->GetArrayLength(pcm)) return env->NewByteArray(0);
    jfloat* raw = env->GetFloatArrayElements(pcm, nullptr);
    if (!raw) {
        fail(env, "Could not read the recording.");
        return nullptr;
    }
    std::string json;
    std::string error;
    const bool ok = whistle_transcribe(raw, samples, &json, &error);
    env->ReleaseFloatArrayElements(pcm, raw, JNI_ABORT);
    if (!ok) {
        fail(env, error);
        return nullptr;
    }
    auto bytes = env->NewByteArray(static_cast<jsize>(json.size()));
    if (bytes && !json.empty()) {
        env->SetByteArrayRegion(
            bytes, 0, static_cast<jsize>(json.size()),
            reinterpret_cast<const jbyte*>(json.data())
        );
    }
    return bytes;
}
