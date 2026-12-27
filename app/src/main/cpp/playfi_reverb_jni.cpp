#include "PlayFiReverbDsp.hpp"

#include <jni.h>
#include <cstdint>
#include <new>

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_example_audio_PlayFiNativeReverbBridge_nativeCreate(JNIEnv*, jclass, jdouble sampleRate) {
    auto* engine = new (std::nothrow) playfi::dsp::PlayFiReverbDsp(sampleRate);
    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT void JNICALL
Java_com_example_audio_PlayFiNativeReverbBridge_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    auto* engine = reinterpret_cast<playfi::dsp::PlayFiReverbDsp*>(handle);
    if (engine != nullptr) {
        engine->cleanup();
        delete engine;
    }
}

JNIEXPORT void JNICALL
Java_com_example_audio_PlayFiNativeReverbBridge_nativeReset(JNIEnv*, jclass, jlong handle) {
    auto* engine = reinterpret_cast<playfi::dsp::PlayFiReverbDsp*>(handle);
    if (engine != nullptr) {
        engine->reset();
    }
}

JNIEXPORT void JNICALL
Java_com_example_audio_PlayFiNativeReverbBridge_nativeSetAlgorithm(
    JNIEnv*,
    jclass,
    jlong handle,
    jint algorithmId) {
    auto* engine = reinterpret_cast<playfi::dsp::PlayFiReverbDsp*>(handle);
    if (engine != nullptr) {
        engine->setAlgorithm(static_cast<int>(algorithmId));
    }
}

JNIEXPORT void JNICALL
Java_com_example_audio_PlayFiNativeReverbBridge_nativeSetParams(
    JNIEnv*,
    jclass,
    jlong handle,
    jboolean enabled,
    jfloat volumePercent,
    jfloat distancePercent,
    jfloat spreadPercent) {
    auto* engine = reinterpret_cast<playfi::dsp::PlayFiReverbDsp*>(handle);
    if (engine != nullptr) {
        engine->updateUserControls(
            enabled == JNI_TRUE,
            volumePercent,
            distancePercent,
            spreadPercent);
    }
}

JNIEXPORT void JNICALL
Java_com_example_audio_PlayFiNativeReverbBridge_nativeSetParamsWithAlgorithm(
    JNIEnv*,
    jclass,
    jlong handle,
    jboolean enabled,
    jfloat volumePercent,
    jfloat distancePercent,
    jfloat spreadPercent,
    jint algorithmId) {
    auto* engine = reinterpret_cast<playfi::dsp::PlayFiReverbDsp*>(handle);
    if (engine != nullptr) {
        playfi::dsp::ReverbUserParams p;
        p.mechanismEnabled = (enabled == JNI_TRUE);
        p.volumePercent = volumePercent;
        p.distancePercent = distancePercent;
        p.spreadPercent = spreadPercent;
        p.algorithmId = static_cast<int>(algorithmId);
        engine->setUserParams(p);
    }
}

JNIEXPORT void JNICALL
Java_com_example_audio_PlayFiNativeReverbBridge_nativeSetParamsWithPreset(
    JNIEnv*,
    jclass,
    jlong handle,
    jboolean enabled,
    jfloat volumePercent,
    jfloat distancePercent,
    jfloat spreadPercent,
    jint algorithmId,
    jfloat depthPercent,
    jfloat diffusionPercent) {
    auto* engine = reinterpret_cast<playfi::dsp::PlayFiReverbDsp*>(handle);
    if (engine != nullptr) {
        engine->setPresetParams(
            enabled == JNI_TRUE,
            volumePercent,
            distancePercent,
            spreadPercent,
            static_cast<int>(algorithmId),
            depthPercent,
            diffusionPercent);
    }
}

JNIEXPORT void JNICALL
Java_com_example_audio_PlayFiNativeReverbBridge_nativeProcessBlock(
    JNIEnv* env,
    jclass,
    jlong handle,
    jfloatArray interleavedStereo,
    jint frameCount) {
    auto* engine = reinterpret_cast<playfi::dsp::PlayFiReverbDsp*>(handle);
    if (engine == nullptr || interleavedStereo == nullptr || frameCount <= 0) return;
    const jsize length = env->GetArrayLength(interleavedStereo);
    const jsize maxFrames = length / 2;
    if (maxFrames <= 0) return;
    const jint safeFrames = (frameCount < maxFrames) ? frameCount : static_cast<jint>(maxFrames);
    jfloat* ptr = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(interleavedStereo, nullptr));
    if (ptr != nullptr) {
        engine->processBlock(ptr, static_cast<std::size_t>(safeFrames));
        env->ReleasePrimitiveArrayCritical(interleavedStereo, ptr, 0);
    }
}

JNIEXPORT void JNICALL
Java_com_example_audio_PlayFiNativeReverbBridge_nativeProcessBlockRange(
    JNIEnv* env,
    jclass,
    jlong handle,
    jfloatArray interleavedStereo,
    jint offsetFrames,
    jint frameCount) {
    auto* engine = reinterpret_cast<playfi::dsp::PlayFiReverbDsp*>(handle);
    if (engine == nullptr || interleavedStereo == nullptr || offsetFrames < 0 || frameCount <= 0) return;
    const jsize length = env->GetArrayLength(interleavedStereo);
    const jsize maxFrames = length / 2;
    if (offsetFrames >= maxFrames) return;
    const jsize availFrames = maxFrames - offsetFrames;
    const jint safeFrames = (frameCount < availFrames) ? frameCount : static_cast<jint>(availFrames);
    jfloat* ptr = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(interleavedStereo, nullptr));
    if (ptr != nullptr) {
        engine->processBlock(ptr + static_cast<std::size_t>(offsetFrames) * 2u, static_cast<std::size_t>(safeFrames));
        env->ReleasePrimitiveArrayCritical(interleavedStereo, ptr, 0);
    }
}

} // extern "C"
