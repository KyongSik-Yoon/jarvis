#include <jni.h>

#include <algorithm>
#include <new>
#include <vector>

#include "gtcrn.h"

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_ksyoon_jarvis_NativeSpeechCleaner_nativeCreate(JNIEnv* env, jclass /*clazz*/, jbyteArray weights) {
    if (!weights) return 0;
    const jsize bytes = env->GetArrayLength(weights);
    std::vector<float> values(bytes / sizeof(float));
    env->GetByteArrayRegion(weights, 0, static_cast<jsize>(values.size() * sizeof(float)), reinterpret_cast<jbyte*>(values.data()));
    auto* cleaner = new (std::nothrow) SpeechCleaner();
    if (cleaner && !cleaner->Load(values.data(), values.size())) {
        delete cleaner;
        return 0;
    }
    return reinterpret_cast<jlong>(cleaner);
}

JNIEXPORT void JNICALL
Java_com_ksyoon_jarvis_NativeSpeechCleaner_nativeReset(JNIEnv* /*env*/, jclass /*clazz*/, jlong ptr) {
    if (auto* cleaner = reinterpret_cast<SpeechCleaner*>(ptr)) cleaner->Reset();
}

JNIEXPORT void JNICALL
Java_com_ksyoon_jarvis_NativeSpeechCleaner_nativeDestroy(JNIEnv* /*env*/, jclass /*clazz*/, jlong ptr) {
    delete reinterpret_cast<SpeechCleaner*>(ptr);
}

JNIEXPORT void JNICALL
Java_com_ksyoon_jarvis_NativeSpeechCleaner_nativeProcess(
    JNIEnv* env, jclass /*clazz*/, jlong ptr, jshortArray in, jshortArray out) {
    auto* cleaner = reinterpret_cast<SpeechCleaner*>(ptr);
    if (!cleaner || !in || !out) return;
    const jsize total = std::min(env->GetArrayLength(in), env->GetArrayLength(out));
    jshort chunk[SpeechCleaner::kMaxChunk];
    for (jsize at = 0; at < total; at += SpeechCleaner::kMaxChunk) {
        const jsize n = std::min<jsize>(total - at, SpeechCleaner::kMaxChunk);
        env->GetShortArrayRegion(in, at, n, chunk);
        cleaner->Process(chunk, n, chunk);
        env->SetShortArrayRegion(out, at, n, chunk);
    }
}

}  // extern "C"
