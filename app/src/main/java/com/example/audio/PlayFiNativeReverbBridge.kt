package com.example.audio

/**
 * JNI bridge for the native C++17 PlayFi-7 8-channel modulated FDN reverb engine
 * (`app/src/main/cpp/PlayFiReverbDsp.cpp` / `playfi_reverb_jni.cpp`).
 *
 * Loads `libplayfi_reverb_dsp.so` safely; when the native library is not bundled
 * (for example in JVM/Robolectric unit tests or builds without NDK), [isAvailable]
 * is `false` and the pure-Kotlin [PlayFiSmoothReverbProcessor] engine runs instead.
 */
object PlayFiNativeReverbBridge {
    val isAvailable: Boolean = runCatching {
        System.loadLibrary("playfi_reverb_dsp")
        true
    }.getOrDefault(false)

    @JvmStatic
    external fun nativeCreate(sampleRate: Double): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    external fun nativeReset(handle: Long)

    @JvmStatic
    external fun nativeSetAlgorithm(handle: Long, algorithmId: Int)

    @JvmStatic
    external fun nativeSetParams(
        handle: Long,
        enabled: Boolean,
        volumePercent: Float,
        distancePercent: Float,
        spreadPercent: Float,
    )

    @JvmStatic
    external fun nativeSetParamsWithAlgorithm(
        handle: Long,
        enabled: Boolean,
        volumePercent: Float,
        distancePercent: Float,
        spreadPercent: Float,
        algorithmId: Int,
    )

    @JvmStatic
    external fun nativeSetParamsWithPreset(
        handle: Long,
        enabled: Boolean,
        volumePercent: Float,
        distancePercent: Float,
        spreadPercent: Float,
        algorithmId: Int,
        depthPercent: Float,
        diffusionPercent: Float,
    )

    @JvmStatic
    external fun nativeProcessBlock(
        handle: Long,
        interleavedStereo: FloatArray,
        frameCount: Int,
    )

    @JvmStatic
    external fun nativeProcessBlockRange(
        handle: Long,
        interleavedStereo: FloatArray,
        offsetFrames: Int,
        frameCount: Int,
    )

    fun create(sampleRate: Double): Long {
        if (!isAvailable) return 0L
        return runCatching { nativeCreate(sampleRate) }.getOrDefault(0L)
    }

    fun destroy(handle: Long) {
        if (!isAvailable || handle == 0L) return
        nativeDestroy(handle)
    }

    fun reset(handle: Long) {
        if (!isAvailable || handle == 0L) return
        nativeReset(handle)
    }

    fun setAlgorithm(handle: Long, algorithmId: Int) {
        if (!isAvailable || handle == 0L) return
        nativeSetAlgorithm(handle, algorithmId)
    }

    fun setParams(
        handle: Long,
        enabled: Boolean,
        volumePercent: Float,
        distancePercent: Float,
        spreadPercent: Float,
    ) {
        if (!isAvailable || handle == 0L) return
        nativeSetParams(handle, enabled, volumePercent, distancePercent, spreadPercent)
    }

    fun setParamsWithAlgorithm(
        handle: Long,
        enabled: Boolean,
        volumePercent: Float,
        distancePercent: Float,
        spreadPercent: Float,
        algorithmId: Int,
    ) {
        if (!isAvailable || handle == 0L) return
        nativeSetParamsWithAlgorithm(
            handle,
            enabled,
            volumePercent,
            distancePercent,
            spreadPercent,
            algorithmId,
        )
    }

    fun setParamsWithPreset(
        handle: Long,
        enabled: Boolean,
        volumePercent: Float,
        distancePercent: Float,
        spreadPercent: Float,
        algorithmId: Int,
        depthPercent: Float,
        diffusionPercent: Float,
    ) {
        if (!isAvailable || handle == 0L) return
        nativeSetParamsWithPreset(
            handle,
            enabled,
            volumePercent,
            distancePercent,
            spreadPercent,
            algorithmId,
            depthPercent,
            diffusionPercent,
        )
    }

    fun processBlock(handle: Long, interleavedStereo: FloatArray, frameCount: Int) {
        if (!isAvailable || handle == 0L || frameCount <= 0) return
        nativeProcessBlock(handle, interleavedStereo, frameCount)
    }

    fun processBlockRange(
        handle: Long,
        interleavedStereo: FloatArray,
        offsetFrames: Int,
        frameCount: Int,
    ) {
        if (!isAvailable || handle == 0L || offsetFrames < 0 || frameCount <= 0) return
        nativeProcessBlockRange(handle, interleavedStereo, offsetFrames, frameCount)
    }
}
