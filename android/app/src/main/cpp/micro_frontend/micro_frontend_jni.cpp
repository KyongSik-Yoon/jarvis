#include <jni.h>
#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <new>

extern "C" {
#include "tensorflow/lite/experimental/microfrontend/lib/frontend.h"
#include "tensorflow/lite/experimental/microfrontend/lib/frontend_util.h"
}

namespace {

// ESPHome micro_wake_word / pymicro-features 공식 전처리 상수(학습 시와 비트 단위 동일해야 한다).
constexpr uint16_t kSampleRateHz = 16000;
constexpr uint8_t kFeatureDurationMs = 30;
constexpr uint8_t kFeatureStepMs = 10;
constexpr uint8_t kFeatureSize = 40;

constexpr float kFilterbankLowerBandHz = 125.0f;
constexpr float kFilterbankUpperBandHz = 7500.0f;

constexpr uint8_t kNoiseReductionSmoothingBits = 10;
constexpr float kNoiseReductionEvenSmoothing = 0.025f;
constexpr float kNoiseReductionOddSmoothing = 0.06f;
constexpr float kNoiseReductionMinSignalRemaining = 0.05f;

constexpr uint8_t kPcanEnable = 1;
constexpr float kPcanStrength = 0.95f;
constexpr float kPcanOffset = 80.0f;
constexpr uint8_t kPcanGainBits = 21;

constexpr uint8_t kLogScaleEnable = 1;
constexpr uint8_t kLogScaleShift = 6;

// ESPHome generate_features_ 공식 INT8 양자화 스케일:
//   input = ((feature * 256 + 333) / 666) - 128, clamp[-128, 127]
//   (666 = round(25.6 * 26.0))
constexpr int32_t kQuantScale = 256;
constexpr int32_t kQuantDiv = 666;

struct MicroFrontendHandle {
    FrontendConfig config{};
    FrontendState state{};
    bool initialized = false;
};

void fillDefaultConfig(FrontendConfig* cfg) {
    FrontendFillConfigWithDefaults(cfg);
    cfg->window.size_ms = kFeatureDurationMs;
    cfg->window.step_size_ms = kFeatureStepMs;

    cfg->filterbank.num_channels = kFeatureSize;
    cfg->filterbank.lower_band_limit = kFilterbankLowerBandHz;
    cfg->filterbank.upper_band_limit = kFilterbankUpperBandHz;

    cfg->noise_reduction.smoothing_bits = kNoiseReductionSmoothingBits;
    cfg->noise_reduction.even_smoothing = kNoiseReductionEvenSmoothing;
    cfg->noise_reduction.odd_smoothing = kNoiseReductionOddSmoothing;
    cfg->noise_reduction.min_signal_remaining = kNoiseReductionMinSignalRemaining;

    cfg->pcan_gain_control.enable_pcan = kPcanEnable;
    cfg->pcan_gain_control.strength = kPcanStrength;
    cfg->pcan_gain_control.offset = kPcanOffset;
    cfg->pcan_gain_control.gain_bits = kPcanGainBits;

    cfg->log_scale.enable_log = kLogScaleEnable;
    cfg->log_scale.scale_shift = kLogScaleShift;
}

inline int8_t quantizeFeature(uint16_t raw) {
    int32_t value = ((static_cast<int32_t>(raw) * kQuantScale) + (kQuantDiv / 2)) / kQuantDiv;
    value -= 128;
    return static_cast<int8_t>(std::clamp<int32_t>(value, -128, 127));
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_ksyoon_jarvis_NativeMicroFrontend_nativeCreate(JNIEnv* /*env*/, jclass /*clazz*/) {
    auto* handle = new (std::nothrow) MicroFrontendHandle();
    if (!handle) {
        return 0;
    }
    fillDefaultConfig(&handle->config);
    if (!FrontendPopulateState(&handle->config, &handle->state, kSampleRateHz)) {
        delete handle;
        return 0;
    }
    handle->initialized = true;
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT void JNICALL
Java_com_ksyoon_jarvis_NativeMicroFrontend_nativeReset(JNIEnv* /*env*/, jclass /*clazz*/, jlong ptr) {
    auto* handle = reinterpret_cast<MicroFrontendHandle*>(ptr);
    if (!handle) {
        return;
    }
    if (handle->initialized) {
        FrontendFreeStateContents(&handle->state);
        handle->initialized = false;
    }
    handle->state = {};
    if (FrontendPopulateState(&handle->config, &handle->state, kSampleRateHz)) {
        handle->initialized = true;
    }
}

JNIEXPORT void JNICALL
Java_com_ksyoon_jarvis_NativeMicroFrontend_nativeDestroy(JNIEnv* /*env*/, jclass /*clazz*/, jlong ptr) {
    auto* handle = reinterpret_cast<MicroFrontendHandle*>(ptr);
    if (!handle) {
        return;
    }
    if (handle->initialized) {
        FrontendFreeStateContents(&handle->state);
        handle->initialized = false;
    }
    delete handle;
}

JNIEXPORT jint JNICALL
Java_com_ksyoon_jarvis_NativeMicroFrontend_nativeProcessChunk(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong ptr,
    jshortArray pcmArray,
    jint length,
    jbyteArray outFeaturesArray
) {
    auto* handle = reinterpret_cast<MicroFrontendHandle*>(ptr);
    if (!handle || !handle->initialized || pcmArray == nullptr || outFeaturesArray == nullptr || length <= 0) {
        return 0;
    }

    const jsize pcmCap = env->GetArrayLength(pcmArray);
    const jsize outCap = env->GetArrayLength(outFeaturesArray);
    const jint sampleCount = std::min<jint>(length, pcmCap);
    const jint maxFrames = outCap / kFeatureSize;
    if (sampleCount <= 0 || maxFrames <= 0) {
        return 0;
    }

    jshort* pcm = env->GetShortArrayElements(pcmArray, nullptr);
    if (!pcm) {
        return 0;
    }
    jbyte* out = env->GetByteArrayElements(outFeaturesArray, nullptr);
    if (!out) {
        env->ReleaseShortArrayElements(pcmArray, pcm, JNI_ABORT);
        return 0;
    }

    jint framesProduced = 0;
    size_t offset = 0;
    const size_t total = static_cast<size_t>(sampleCount);
    while (offset < total && framesProduced < maxFrames) {
        size_t consumed = 0;
        FrontendOutput fo = FrontendProcessSamples(
            &handle->state,
            reinterpret_cast<const int16_t*>(pcm + offset),
            total - offset,
            &consumed
        );
        if (fo.size == kFeatureSize) {
            jbyte* dst = out + (static_cast<size_t>(framesProduced) * kFeatureSize);
            for (size_t i = 0; i < kFeatureSize; ++i) {
                dst[i] = static_cast<jbyte>(quantizeFeature(fo.values[i]));
            }
            ++framesProduced;
        }
        if (consumed == 0) {
            break;
        }
        offset += consumed;
    }

    env->ReleaseShortArrayElements(pcmArray, pcm, JNI_ABORT);
    env->ReleaseByteArrayElements(outFeaturesArray, out, 0);
    return framesProduced;
}

}  // extern "C"
