package com.example.audio

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Snapshot of the internal reverb engine parameters exposed alongside [ReverbState]
 * for presets, UI diagnostics, and DSP validation.
 */
data class ReverbInternalParams(
    val algorithmId: Int = PlayFiReverbAlgorithm.DEFAULT_ID,
    val decayTimeSeconds: Float = PlayFiReverbAlgorithm.CONCERT_STAGE.decaySeconds,
    val preDelayMs: Float = PlayFiSmoothReverbProcessor.PRE_DELAY_DEFAULT_MS,
    val diffusionPercent: Float = PlayFiSmoothReverbProcessor.DIFFUSION_DEFAULT_PCT,
    val depthPercent: Float = PlayFiReverbAlgorithm.CONCERT_STAGE.depthPercent,
    val sizePercent: Float = PlayFiReverbAlgorithm.CONCERT_STAGE.roomSizePercent,
    val dampingPercent: Float = PlayFiReverbAlgorithm.CONCERT_STAGE.dampingPercent,
    val stereoWidthPercent: Float = PlayFiSmoothReverbProcessor.STEREO_WIDTH_DEFAULT_PCT,
    val modulationDepthPercent: Float = PlayFiSmoothReverbProcessor.MOD_DEPTH_DEFAULT_PCT,
    val modulationRateHz: Float = PlayFiSmoothReverbProcessor.MOD_RATE_DEFAULT_HZ,
    val wetDryMixPercent: Float = ReverbState.DEFAULT_VOLUME_PERCENT,
)

/**
 * CleanReverb stereo reverb processor for PlayFi.
 *
 * Architecture (exact CleanReverb topology, post-EQ & post-Sub, dry left at unity):
 *  - 8 parallel damped Schroeder-Moorer combs per L/R channel (`damp = 0.2f`, `fb = room`)
 *  - 4 series all-pass diffusers per L/R channel (`g = 0.5f`, `out = buf[pos] - in`)
 *  - 1 kHz Direct Form II Transposed BandPass filter per L/R channel (Q controlled by Spread)
 *  - Exact 44.1 kHz delay lengths scaled linearly with `sr / 44100.0f`
 *  - 30 ms per-sample exponential smoothing for `wet`, `room`, and mechanism mix (zero zipper noise)
 *  - Lock-free atomic snapshot publishing, wait-free reset, strictly zero audio-thread allocations
 */
class PlayFiSmoothReverbProcessor(
    sampleRate: Float = 48_000f,
) {
    private val sr: Double = sampleRate.toDouble()
        .let { if (it.isFinite()) it else 48_000.0 }
        .coerceIn(8_000.0, 192_000.0)
    private val fs: Float = sr.toFloat()

    // Exact CleanReverb delay scaling relative to 44.1 kHz
    private val rateFactor: Float = fs / 44_100.0f
    private val smooth: Float = (1.0 - exp(-1.0 / (CLEAN_REVERB_SMOOTH_SEC * sr))).toFloat()
    private val qRampDenom: Float = CLEAN_REVERB_SMOOTH_SEC.toFloat() * fs
    private val bpOmega: Float = (CLEAN_REVERB_TWO_PI * CLEAN_REVERB_BANDPASS_HZ) / fs
    private val bpSinW: Float = sin(bpOmega)
    private val bpCosW: Float = cos(bpOmega)
    private val wetEnvHoldSamples: Int = (sr * 0.045).toInt().coerceAtLeast(1)
    private val wetEnvAttackCoef: Float = (1.0 - exp(-1.0 / (0.0012 * sr))).toFloat()
    private val wetEnvReleaseCoef: Float = (1.0 - exp(-1.0 / (0.220 * sr))).toFloat()
    private val sendEnvHoldSamples: Int = (sr * 0.040).toInt().coerceAtLeast(1)
    private val sendEnvAttackCoef: Float = (1.0 - exp(-1.0 / (0.0012 * sr))).toFloat()
    private val sendEnvReleaseCoef: Float = (1.0 - exp(-1.0 / (0.200 * sr))).toFloat()
    // 4th-order Butterworth high-pass strictly on reverb send (160 Hz, -24 dB/oct):
    // gives ~-46.5 dB rejection at 42 Hz and ~-39.1 dB at 52 Hz while keeping >=250 Hz at 0.0 dB.
    private val sendHpB01: Float
    private val sendHpB11: Float
    private val sendHpB21: Float
    private val sendHpA11: Float
    private val sendHpA21: Float
    private val sendHpB02: Float
    private val sendHpB12: Float
    private val sendHpB22: Float
    private val sendHpA12: Float
    private val sendHpA22: Float

    init {
        val w0 = (CLEAN_REVERB_TWO_PI.toDouble() * CLEAN_REVERB_SEND_HP_HZ.toDouble()) / sr
        val cosW0 = cos(w0)
        val sinW0 = kotlin.math.sin(w0)
        // 4th-order Butterworth section Q values: 1 / (2*cos(pi/8)), 1 / (2*cos(3*pi/8))
        val q1 = 0.5411961001461970
        val alpha1 = sinW0 / (2.0 * q1)
        val a01 = 1.0 + alpha1
        sendHpB01 = (((1.0 + cosW0) * 0.5) / a01).toFloat()
        sendHpB11 = (-(1.0 + cosW0) / a01).toFloat()
        sendHpB21 = sendHpB01
        sendHpA11 = ((-2.0 * cosW0) / a01).toFloat()
        sendHpA21 = ((1.0 - alpha1) / a01).toFloat()

        val q2 = 1.3065629648763764
        val alpha2 = sinW0 / (2.0 * q2)
        val a02 = 1.0 + alpha2
        sendHpB02 = (((1.0 + cosW0) * 0.5) / a02).toFloat()
        sendHpB12 = (-(1.0 + cosW0) / a02).toFloat()
        sendHpB22 = sendHpB02
        sendHpA12 = ((-2.0 * cosW0) / a02).toFloat()
        sendHpA22 = ((1.0 - alpha2) / a02).toFloat()
    }

    internal data class AlgorithmProfile(
        val id: Int,
        val name: String,
        val roomSizePercent: Float,
        val decaySeconds: Float,
        val dampingPercent: Float,
        val spreadPercent: Float,
        val distancePercent: Float,
        val defaultDepth: Float,
        val defaultDiffusion: Float,
        val preDelayBaseMs: Float,
        val preDelaySpanMs: Float,
    )

    private class ReverbTargetSnapshot(
        var mechanismEnabled: Boolean,
        var algorithmId: Int,
        var roomSizePercent: Float,
        var decaySeconds: Float,
        var dampingPercent: Float,
        var volumePercent: Float,
        var distancePercent: Float,
        var spreadPercent: Float,
        var depthPercentRaw: Float,
        var diffusionPercentRaw: Float,
        var overridePreDelayMs: Float,
        var overrideModDepthPercent: Float,
        var overrideModRateHz: Float,
    )

    private val initialAlgo = PlayFiReverbAlgorithm.CONCERT_STAGE
    private val directSnapshot = ReverbTargetSnapshot(
        mechanismEnabled = false,
        algorithmId = initialAlgo.id,
        roomSizePercent = initialAlgo.roomSizePercent,
        decaySeconds = initialAlgo.decaySeconds,
        dampingPercent = initialAlgo.dampingPercent,
        volumePercent = ReverbState.DEFAULT_VOLUME_PERCENT,
        distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
        depthPercentRaw = initialAlgo.depthPercent,
        diffusionPercentRaw = initialAlgo.diffusionPercent,
        overridePreDelayMs = -1f,
        overrideModDepthPercent = MOD_DEPTH_DEFAULT_PCT,
        overrideModRateHz = MOD_RATE_DEFAULT_HZ,
    )
    private val targetSnapshotRef = AtomicReference(
        ReverbTargetSnapshot(
            mechanismEnabled = false,
            algorithmId = initialAlgo.id,
            roomSizePercent = initialAlgo.roomSizePercent,
            decaySeconds = initialAlgo.decaySeconds,
            dampingPercent = initialAlgo.dampingPercent,
            volumePercent = ReverbState.DEFAULT_VOLUME_PERCENT,
            distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
            spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
            depthPercentRaw = initialAlgo.depthPercent,
            diffusionPercentRaw = initialAlgo.diffusionPercent,
            overridePreDelayMs = -1f,
            overrideModDepthPercent = MOD_DEPTH_DEFAULT_PCT,
            overrideModRateHz = MOD_RATE_DEFAULT_HZ,
        ),
    )
    private val paramVersion = AtomicLong(1L)
    private val pendingReset = AtomicBoolean(false)
    private val nativeLock = ReentrantReadWriteLock()
    private val nativeHandle = AtomicLong(
        if (PlayFiNativeReverbBridge.isAvailable) PlayFiNativeReverbBridge.create(sr) else 0L,
    )
    @Volatile private var nativeInitialized: Boolean = false
    @Volatile private var nativeLastEnabled: Boolean = false
    @Volatile private var nativeLastAlgoId: Int = initialAlgo.id
    @Volatile private var nativeLastVolume: Float = ReverbState.DEFAULT_VOLUME_PERCENT
    @Volatile private var nativeLastDistance: Float = ReverbState.DEFAULT_DISTANCE_PERCENT
    @Volatile private var nativeLastSpread: Float = ReverbState.DEFAULT_SPREAD_PERCENT
    private var lastAppliedVersion: Long = 0L

    // CleanReverb pre-allocated delay lines & filter state (zero heap allocation after init)
    private val combBufL = Array(CLEAN_COMB_COUNT) { i -> FloatArray(max((CLEAN_CL[i] * rateFactor).toInt(), 1)) }
    private val combBufR = Array(CLEAN_COMB_COUNT) { i -> FloatArray(max((CLEAN_CR[i] * rateFactor).toInt(), 1)) }
    private val combPosL = IntArray(CLEAN_COMB_COUNT)
    private val combPosR = IntArray(CLEAN_COMB_COUNT)
    private val combStoreL = FloatArray(CLEAN_COMB_COUNT)
    private val combStoreR = FloatArray(CLEAN_COMB_COUNT)

    private val apBufL = Array(CLEAN_ALLPASS_COUNT) { i -> FloatArray(max((CLEAN_AL[i] * rateFactor).toInt(), 1)) }
    private val apBufR = Array(CLEAN_ALLPASS_COUNT) { i -> FloatArray(max((CLEAN_AR[i] * rateFactor).toInt(), 1)) }
    private val apPosL = IntArray(CLEAN_ALLPASS_COUNT)
    private val apPosR = IntArray(CLEAN_ALLPASS_COUNT)

    private var bpZ1L: Float = 0.0f
    private var bpZ2L: Float = 0.0f
    private var bpZ1R: Float = 0.0f
    private var bpZ2R: Float = 0.0f

    private var sendHp1Z1: Float = 0.0f
    private var sendHp1Z2: Float = 0.0f
    private var sendHp2Z1: Float = 0.0f
    private var sendHp2Z2: Float = 0.0f
    private var sendEnvGain: Float = 1.0f
    private var sendEnvHold: Int = 0
    private var wetEnvGain: Float = 1.0f
    private var wetEnvHold: Int = 0

    private var b0: Float = 0.0f
    private var a1: Float = 0.0f
    private var a2: Float = 0.0f

    private var targetEnabledMix: Float = 0.0f
    private var targetWet: Float = mapVolumeToWet(ReverbState.DEFAULT_VOLUME_PERCENT)
    private var targetRoom: Float = mapDistanceToRoom(ReverbState.DEFAULT_DISTANCE_PERCENT)
    private var targetQ: Float = mapSpreadToQ(ReverbState.DEFAULT_SPREAD_PERCENT)
    private var targetSpreadWidth: Float = clamp01(ReverbState.DEFAULT_SPREAD_PERCENT * 0.01f)

    private var enabledMix: Float = 0.0f
    private var wet: Float = targetWet
    private var room: Float = targetRoom
    private var q: Float = targetQ
    private var spreadWidth: Float = targetSpreadWidth
    private var wasActive: Boolean = false

    private val monoSampleScratch = FloatArray(2)
    private val planarScratch = FloatArray(512)

    init {
        resetInternal()
    }

    /**
     * Releases the native C++17 reverb engine handle if one was created. Idempotent.
     */
    fun release() {
        val writeLock = nativeLock.writeLock()
        writeLock.lock()
        try {
            val handle = nativeHandle.getAndSet(0L)
            nativeInitialized = false
            if (handle != 0L) {
                runCatching { PlayFiNativeReverbBridge.destroy(handle) }
            }
        } finally {
            writeLock.unlock()
        }
    }

    internal fun isUsingNativeEngine(): Boolean = nativeHandle.get() != 0L

    private fun syncNativeControls(
        enabled: Boolean,
        algorithmId: Int,
        volumePercent: Float,
        distancePercent: Float,
        spreadPercent: Float,
        depthPercent: Float,
        diffusionPercent: Float,
        forceAlgorithm: Boolean = false,
    ) {
        val readLock = nativeLock.readLock()
        readLock.lock()
        try {
            val handle = nativeHandle.get()
            if (handle == 0L) return
            val needsAlgorithm = !nativeInitialized || forceAlgorithm || algorithmId != nativeLastAlgoId
            if (needsAlgorithm) {
                PlayFiNativeReverbBridge.setParamsWithPreset(
                    handle = handle,
                    enabled = enabled,
                    volumePercent = volumePercent,
                    distancePercent = distancePercent,
                    spreadPercent = spreadPercent,
                    algorithmId = algorithmId,
                    depthPercent = depthPercent,
                    diffusionPercent = diffusionPercent,
                )
                nativeInitialized = true
                nativeLastEnabled = enabled
                nativeLastAlgoId = algorithmId
                nativeLastVolume = volumePercent
                nativeLastDistance = distancePercent
                nativeLastSpread = spreadPercent
                return
            }
            if (enabled != nativeLastEnabled ||
                volumePercent != nativeLastVolume ||
                distancePercent != nativeLastDistance ||
                spreadPercent != nativeLastSpread
            ) {
                PlayFiNativeReverbBridge.setParams(
                    handle = handle,
                    enabled = enabled,
                    volumePercent = volumePercent,
                    distancePercent = distancePercent,
                    spreadPercent = spreadPercent,
                )
                nativeLastEnabled = enabled
                nativeLastVolume = volumePercent
                nativeLastDistance = distancePercent
                nativeLastSpread = spreadPercent
            }
        } finally {
            readLock.unlock()
        }
    }

    private inline fun updateSnapshot(transform: (ReverbTargetSnapshot) -> ReverbTargetSnapshot): ReverbTargetSnapshot {
        while (true) {
            val current = targetSnapshotRef.get()
            val next = transform(current)
            if (targetSnapshotRef.compareAndSet(current, next)) {
                paramVersion.incrementAndGet()
                return next
            }
        }
    }

    /**
     * Zero-allocation, lock-free state update for single-thread audio-engine owners.
     */
    internal fun applyStateDirect(state: ReverbState, masterEnabled: Boolean = true) {
        val algo = PlayFiReverbAlgorithm.fromId(state.algorithmId)
        val effectiveEnabled = masterEnabled && state.enabled
        val clampedVol = sanitizeClamp(state.volumePercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val clampedDist = sanitizeClamp(state.distancePercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val clampedSpread = sanitizeClamp(state.spreadPercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val d = directSnapshot
        d.mechanismEnabled = effectiveEnabled
        d.algorithmId = algo.id
        d.roomSizePercent = algo.roomSizePercent
        d.decaySeconds = algo.decaySeconds
        d.dampingPercent = algo.dampingPercent
        d.volumePercent = clampedVol
        d.distancePercent = clampedDist
        d.spreadPercent = clampedSpread
        d.depthPercentRaw = algo.depthPercent
        d.diffusionPercentRaw = algo.diffusionPercent
        d.overridePreDelayMs = -1f
        d.overrideModDepthPercent = MOD_DEPTH_DEFAULT_PCT
        d.overrideModRateHz = MOD_RATE_DEFAULT_HZ
        targetSnapshotRef.lazySet(d)
        paramVersion.incrementAndGet()
        syncNativeControls(
            enabled = effectiveEnabled,
            algorithmId = algo.id,
            volumePercent = clampedVol,
            distancePercent = clampedDist,
            spreadPercent = clampedSpread,
            depthPercent = algo.depthPercent,
            diffusionPercent = algo.diffusionPercent,
        )
    }

    fun applyState(state: ReverbState, masterEnabled: Boolean = true) {
        val algo = PlayFiReverbAlgorithm.fromId(state.algorithmId)
        val effectiveEnabled = masterEnabled && state.enabled
        val clampedVol = sanitizeClamp(state.volumePercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val clampedDist = sanitizeClamp(state.distancePercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val clampedSpread = sanitizeClamp(state.spreadPercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val next = updateSnapshot {
            ReverbTargetSnapshot(
                mechanismEnabled = effectiveEnabled,
                algorithmId = algo.id,
                roomSizePercent = algo.roomSizePercent,
                decaySeconds = algo.decaySeconds,
                dampingPercent = algo.dampingPercent,
                volumePercent = clampedVol,
                distancePercent = clampedDist,
                spreadPercent = clampedSpread,
                depthPercentRaw = algo.depthPercent,
                diffusionPercentRaw = algo.diffusionPercent,
                overridePreDelayMs = -1f,
                overrideModDepthPercent = MOD_DEPTH_DEFAULT_PCT,
                overrideModRateHz = MOD_RATE_DEFAULT_HZ,
            )
        }
        syncNativeControls(
            enabled = next.mechanismEnabled,
            algorithmId = next.algorithmId,
            volumePercent = next.volumePercent,
            distancePercent = next.distancePercent,
            spreadPercent = next.spreadPercent,
            depthPercent = next.depthPercentRaw,
            diffusionPercent = next.diffusionPercentRaw,
        )
    }

    fun setAlgorithm(algorithmId: Int) {
        val algo = PlayFiReverbAlgorithm.fromId(algorithmId)
        val next = updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = algo.id,
                roomSizePercent = algo.roomSizePercent,
                decaySeconds = algo.decaySeconds,
                dampingPercent = algo.dampingPercent,
                volumePercent = p.volumePercent,
                distancePercent = algo.distancePercent,
                spreadPercent = algo.spreadPercent,
                depthPercentRaw = algo.depthPercent,
                diffusionPercentRaw = algo.diffusionPercent,
                overridePreDelayMs = -1f,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
        syncNativeControls(
            enabled = next.mechanismEnabled,
            algorithmId = next.algorithmId,
            volumePercent = next.volumePercent,
            distancePercent = next.distancePercent,
            spreadPercent = next.spreadPercent,
            depthPercent = next.depthPercentRaw,
            diffusionPercent = next.diffusionPercentRaw,
            forceAlgorithm = true,
        )
    }

    fun getAlgorithmId(): Int = targetSnapshotRef.get().algorithmId

    fun setMechanismEnabled(enabled: Boolean) {
        val next = updateSnapshot { p -> copySnap(p, mechanismEnabled = enabled) }
        syncFromSnap(next)
    }

    fun setVolumePercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val next = updateSnapshot { p -> copySnap(p, volumePercent = clamped) }
        syncFromSnap(next)
    }

    fun setDistancePercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val next = updateSnapshot { p -> copySnap(p, distancePercent = clamped) }
        syncFromSnap(next)
    }

    fun setSpreadPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val next = updateSnapshot { p -> copySnap(p, spreadPercent = clamped) }
        syncFromSnap(next)
    }

    fun setDecayTimeSeconds(seconds: Float) {
        val clamped = sanitizeClamp(seconds, DECAY_TIME_MIN_SEC, DECAY_TIME_MAX_SEC)
        updateSnapshot { p -> copySnap(p, decaySeconds = clamped) }
    }

    fun setPreDelayMs(milliseconds: Float) {
        val clamped = sanitizeClamp(milliseconds, PRE_DELAY_MIN_MS, PRE_DELAY_MAX_MS)
        updateSnapshot { p -> copySnap(p, overridePreDelayMs = clamped) }
    }

    fun setDiffusionPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, DIFFUSION_MIN_PCT, DIFFUSION_MAX_PCT)
        updateSnapshot { p -> copySnap(p, diffusionPercentRaw = clamped) }
    }

    fun setDepthPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, 0f, 100f)
        updateSnapshot { p -> copySnap(p, depthPercentRaw = clamped) }
    }

    fun setSizePercent(percent: Float) {
        val clamped = sanitizeClamp(percent, SIZE_MIN_PCT, SIZE_MAX_PCT)
        updateSnapshot { p -> copySnap(p, roomSizePercent = clamped) }
    }

    fun setDampingPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, DAMPING_MIN_PCT, DAMPING_MAX_PCT)
        updateSnapshot { p -> copySnap(p, dampingPercent = clamped) }
    }

    fun setStereoWidthPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, STEREO_WIDTH_MIN_PCT, STEREO_WIDTH_MAX_PCT)
        setSpreadPercent(clamped * 0.5f)
    }

    fun setModulationDepthPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, MOD_DEPTH_MIN_PCT, MOD_DEPTH_MAX_PCT)
        updateSnapshot { p -> copySnap(p, overrideModDepthPercent = clamped) }
    }

    fun setModulationRateHz(hz: Float) {
        val clamped = sanitizeClamp(hz, MOD_RATE_MIN_HZ, MOD_RATE_MAX_HZ)
        updateSnapshot { p -> copySnap(p, overrideModRateHz = clamped) }
    }

    fun setWetDryMixPercent(percent: Float) {
        setVolumePercent(percent)
    }

    fun getUserState(): ReverbState {
        val p = targetSnapshotRef.get()
        return ReverbState(
            enabled = p.mechanismEnabled,
            volumePercent = p.volumePercent,
            distancePercent = p.distancePercent,
            spreadPercent = p.spreadPercent,
            algorithmId = p.algorithmId,
        )
    }

    fun getInternalParams(): ReverbInternalParams {
        val p = targetSnapshotRef.get()
        val profile = profileFor(p.algorithmId)
        val roomNorm = p.roomSizePercent * 0.01f
        val distNorm = p.distancePercent * 0.01f
        val computedPreDelayMs = if (p.overridePreDelayMs >= 0f) {
            p.overridePreDelayMs
        } else {
            profile.preDelayBaseMs + profile.preDelaySpanMs * (0.18f + 0.42f * roomNorm + 0.48f * distNorm)
        }
        val computedDiffPct = if (p.diffusionPercentRaw >= 0f) p.diffusionPercentRaw else profile.defaultDiffusion * 100f
        val computedDepthPct = if (p.depthPercentRaw >= 0f) p.depthPercentRaw else profile.defaultDepth * 100f
        return ReverbInternalParams(
            algorithmId = p.algorithmId,
            decayTimeSeconds = p.decaySeconds,
            preDelayMs = computedPreDelayMs,
            diffusionPercent = computedDiffPct,
            depthPercent = computedDepthPct,
            sizePercent = p.roomSizePercent,
            dampingPercent = p.dampingPercent,
            stereoWidthPercent = (p.spreadPercent * 2f).coerceIn(STEREO_WIDTH_MIN_PCT, STEREO_WIDTH_MAX_PCT),
            modulationDepthPercent = p.overrideModDepthPercent,
            modulationRateHz = p.overrideModRateHz,
            wetDryMixPercent = p.volumePercent,
        )
    }

    /**
     * Wait-free, lock-free reset request. Buffer clearing executes safely on the audio thread.
     */
    fun reset() {
        val readLock = nativeLock.readLock()
        readLock.lock()
        try {
            val handle = nativeHandle.get()
            if (handle != 0L) {
                PlayFiNativeReverbBridge.reset(handle)
            }
        } finally {
            readLock.unlock()
        }
        pendingReset.set(true)
    }

    private fun copySnap(
        p: ReverbTargetSnapshot,
        mechanismEnabled: Boolean = p.mechanismEnabled,
        roomSizePercent: Float = p.roomSizePercent,
        decaySeconds: Float = p.decaySeconds,
        dampingPercent: Float = p.dampingPercent,
        volumePercent: Float = p.volumePercent,
        distancePercent: Float = p.distancePercent,
        spreadPercent: Float = p.spreadPercent,
        depthPercentRaw: Float = p.depthPercentRaw,
        diffusionPercentRaw: Float = p.diffusionPercentRaw,
        overridePreDelayMs: Float = p.overridePreDelayMs,
        overrideModDepthPercent: Float = p.overrideModDepthPercent,
        overrideModRateHz: Float = p.overrideModRateHz,
    ): ReverbTargetSnapshot = ReverbTargetSnapshot(
        mechanismEnabled = mechanismEnabled,
        algorithmId = p.algorithmId,
        roomSizePercent = roomSizePercent,
        decaySeconds = decaySeconds,
        dampingPercent = dampingPercent,
        volumePercent = volumePercent,
        distancePercent = distancePercent,
        spreadPercent = spreadPercent,
        depthPercentRaw = depthPercentRaw,
        diffusionPercentRaw = diffusionPercentRaw,
        overridePreDelayMs = overridePreDelayMs,
        overrideModDepthPercent = overrideModDepthPercent,
        overrideModRateHz = overrideModRateHz,
    )

    private fun syncFromSnap(next: ReverbTargetSnapshot) {
        syncNativeControls(
            enabled = next.mechanismEnabled,
            algorithmId = next.algorithmId,
            volumePercent = next.volumePercent,
            distancePercent = next.distancePercent,
            spreadPercent = next.spreadPercent,
            depthPercent = next.depthPercentRaw,
            diffusionPercent = next.diffusionPercentRaw,
        )
    }

    private fun setBandPass() {
        val alpha = bpSinW / (2.0f * max(q, 0.01f))
        val a0 = 1.0f + alpha
        b0 = alpha / a0
        a1 = -2.0f * bpCosW / a0
        a2 = (1.0f - alpha) / a0
    }

    private fun resetDelayStates() {
        for (i in 0 until CLEAN_COMB_COUNT) {
            combBufL[i].fill(0.0f)
            combBufR[i].fill(0.0f)
            combPosL[i] = 0
            combPosR[i] = 0
            combStoreL[i] = 0.0f
            combStoreR[i] = 0.0f
        }
        for (i in 0 until CLEAN_ALLPASS_COUNT) {
            apBufL[i].fill(0.0f)
            apBufR[i].fill(0.0f)
            apPosL[i] = 0
            apPosR[i] = 0
        }
        bpZ1L = 0.0f
        bpZ2L = 0.0f
        bpZ1R = 0.0f
        bpZ2R = 0.0f
        sendHp1Z1 = 0.0f
        sendHp1Z2 = 0.0f
        sendHp2Z1 = 0.0f
        sendHp2Z2 = 0.0f
        sendEnvGain = 1.0f
        sendEnvHold = 0
        wetEnvGain = 1.0f
        wetEnvHold = 0
    }

    private fun syncParameters() {
        val ver = paramVersion.get()
        if (ver == lastAppliedVersion) return
        lastAppliedVersion = ver

        val snap = targetSnapshotRef.get()
        targetEnabledMix = if (snap.mechanismEnabled) 1.0f else 0.0f
        targetWet = mapVolumeToWet(snap.volumePercent)
        targetRoom = mapDistanceToRoom(snap.distancePercent)
        targetQ = mapSpreadToQ(snap.spreadPercent)
        targetSpreadWidth = clamp01(snap.spreadPercent * 0.01f)
    }

    private fun resetInternal() {
        resetDelayStates()
        wasActive = false
        lastAppliedVersion = 0L
        syncParameters()
        enabledMix = targetEnabledMix
        wet = targetWet
        room = targetRoom
        q = targetQ
        spreadWidth = targetSpreadWidth
        setBandPass()
    }

    fun processBlock(interleavedStereo: FloatArray, frameCount: Int) {
        processBlockRange(interleavedStereo, offsetFrames = 0, frameCount = frameCount)
    }

    fun processBlock(data: FloatArray, frameCount: Int, channels: Int) {
        if (channels < 1 || channels > 2) return
        processBlockRange(data, offsetFrames = 0, frameCount = frameCount, applyOutputCeiling = true, channels = channels)
    }

    internal fun processBlockRange(
        interleavedStereo: FloatArray,
        offsetFrames: Int,
        frameCount: Int,
        applyOutputCeiling: Boolean = true,
        channels: Int = 2,
    ) {
        if (offsetFrames < 0 || frameCount <= 0 || channels < 1 || channels > 2) return
        val maxFrames = interleavedStereo.size / channels
        if (offsetFrames >= maxFrames) return
        val safeFrames = min(frameCount, maxFrames - offsetFrames)
        if (safeFrames <= 0) return

        val readLock = nativeLock.readLock()
        readLock.lock()
        try {
            val handle = nativeHandle.get()
            if (handle != 0L && channels == 2) {
                PlayFiNativeReverbBridge.processBlockRange(handle, interleavedStereo, offsetFrames, safeFrames)
                return
            }
        } finally {
            readLock.unlock()
        }

        if (pendingReset.getAndSet(false)) {
            resetInternal()
        }

        val ver = paramVersion.get()
        if (ver != lastAppliedVersion) {
            syncParameters()
        }

        val offSettled = targetEnabledMix <= 1e-6f && enabledMix <= 1e-6f
        val zeroWetSettled = targetWet <= 1e-6f && wet <= 1e-6f
        if (offSettled || zeroWetSettled) {
            if (wasActive) {
                resetDelayStates()
                wasActive = false
            }
            enabledMix = targetEnabledMix
            wet = targetWet
            room = targetRoom
            q = targetQ
            spreadWidth = targetSpreadWidth
            setBandPass()
            return
        }

        val wetT = sanitizeClamp(targetWet, 0.0f, CLEAN_REVERB_MAX_WET)
        val roomT = sanitizeClamp(targetRoom, 0.0f, CLEAN_REVERB_MAX_ROOM)
        val qT = sanitizeClamp(targetQ, CLEAN_REVERB_MIN_Q, CLEAN_REVERB_MAX_Q)
        val spreadT = clamp01(targetSpreadWidth)
        val mixT = clamp01(targetEnabledMix)

        if (!wasActive) {
            wet = wetT
            room = roomT
            q = qT
            spreadWidth = spreadT
            enabledMix = 0.0f
            setBandPass()
            wasActive = true
        }

        processCleanReverbFrames(
            data = interleavedStereo,
            sampleOffset = offsetFrames * channels,
            frames = safeFrames,
            channels = channels,
            wetT = wetT,
            roomT = roomT,
            qT = qT,
            spreadT = spreadT,
            mixT = mixT,
            applyOutputCeiling = applyOutputCeiling,
        )
    }

    private fun processCleanReverbFrames(
        data: FloatArray,
        sampleOffset: Int,
        frames: Int,
        channels: Int,
        wetT: Float,
        roomT: Float,
        qT: Float,
        spreadT: Float,
        mixT: Float,
        applyOutputCeiling: Boolean,
    ) {
        val damp = CLEAN_REVERB_DAMP
        val oneMinusDamp = 1.0f - damp
        var coeffB0 = b0
        var coeffA1 = a1
        var coeffA2 = a2
        val cBufL = combBufL
        val cBufR = combBufR
        val cPosL = combPosL
        val cPosR = combPosR
        val cStoreL = combStoreL
        val cStoreR = combStoreR
        val aBufL = apBufL
        val aBufR = apBufR
        val aPosL = apPosL
        val aPosR = apPosR

        var curWet = sanitizeClamp(wet, 0.0f, CLEAN_REVERB_MAX_WET)
        var curRoom = sanitizeClamp(room, 0.0f, CLEAN_REVERB_MAX_ROOM)
        var curMix = clamp01(enabledMix)
        var curSpread = clamp01(spreadWidth)
        var curQ = sanitizeClamp(q, CLEAN_REVERB_MIN_Q, CLEAN_REVERB_MAX_Q)
        var qSlewing = abs(qT - curQ) > 0.0005f
        if (!qSlewing && curQ != qT) {
            curQ = qT
            q = qT
            setBandPass()
            coeffB0 = b0
            coeffA1 = a1
            coeffA2 = a2
        }
        var z1L = sanitizeFlush(bpZ1L)
        var z2L = sanitizeFlush(bpZ2L)
        var z1R = sanitizeFlush(bpZ1R)
        var z2R = sanitizeFlush(bpZ2R)
        var hp1Z1 = sanitizeFlush(sendHp1Z1)
        var hp1Z2 = sanitizeFlush(sendHp1Z2)
        var hp2Z1 = sanitizeFlush(sendHp2Z1)
        var hp2Z2 = sanitizeFlush(sendHp2Z2)
        val hpB01 = sendHpB01
        val hpB11 = sendHpB11
        val hpB21 = sendHpB21
        val hpA11 = sendHpA11
        val hpA21 = sendHpA21
        val hpB02 = sendHpB02
        val hpB12 = sendHpB12
        val hpB22 = sendHpB22
        val hpA12 = sendHpA12
        val hpA22 = sendHpA22
        val sm = smooth
        val qDenom = qRampDenom
        val sinW = bpSinW
        val cosW = bpCosW
        var idx = sampleOffset
        var n = 0

        while (n < frames) {
            val subFrames = if (qSlewing) min(CLEAN_REVERB_Q_SUBBLOCK, frames - n) else frames - n
            if (qSlewing) {
                val nextQ = curQ + (qT - curQ) * min(1.0f, subFrames.toFloat() / qDenom)
                curQ = sanitizeClamp(nextQ, CLEAN_REVERB_MIN_Q, CLEAN_REVERB_MAX_Q)
                if (abs(qT - curQ) <= 0.0005f) {
                    curQ = qT
                    qSlewing = false
                }
                val alpha = sinW / (2.0f * max(curQ, 0.01f))
                val a0 = 1.0f + alpha
                coeffB0 = alpha / a0
                coeffA1 = -2.0f * cosW / a0
                coeffA2 = (1.0f - alpha) / a0
            }

            val subEnd = n + subFrames
            while (n < subEnd) {
                curWet += (wetT - curWet) * sm
                curRoom += (roomT - curRoom) * sm
                curMix += (mixT - curMix) * sm
                curSpread += (spreadT - curSpread) * sm

                val rawL = data[idx]
                val rawR = if (channels == 2) data[idx + 1] else rawL
                val inL = if (rawL.isFinite()) rawL else 0.0f
                val inR = if (rawR.isFinite()) rawR else 0.0f

                // 4th-order Butterworth HPF @ 160 Hz strictly on reverb send; dry audio stays untouched.
                val monoSum = inL + inR
                val hp1 = sanitizeFlush(hpB01 * monoSum + hp1Z1)
                hp1Z1 = sanitizeFlush(hpB11 * monoSum - hpA11 * hp1 + hp1Z2)
                hp1Z2 = sanitizeFlush(hpB21 * monoSum - hpA21 * hp1)
                val hp2 = sanitizeFlush(hpB02 * hp1 + hp2Z1)
                hp2Z1 = sanitizeFlush(hpB12 * hp1 - hpA12 * hp2 + hp2Z2)
                hp2Z2 = sanitizeFlush(hpB22 * hp1 - hpA22 * hp2)
                val sendPeak = abs(hp2)
                val reqSendGain = if (sendPeak > CLEAN_REVERB_SEND_KNEE && sendPeak.isFinite()) {
                    val excess = sendPeak - CLEAN_REVERB_SEND_KNEE
                    (CLEAN_REVERB_SEND_KNEE + CLEAN_REVERB_SEND_SPAN * (excess / (CLEAN_REVERB_SEND_SPAN + excess))) / sendPeak
                } else {
                    1.0f
                }
                if (reqSendGain < sendEnvGain) {
                    sendEnvGain += (reqSendGain - sendEnvGain) * sendEnvAttackCoef
                    sendEnvHold = sendEnvHoldSamples
                } else if (sendEnvHold > 0) {
                    sendEnvHold = sendEnvHold - 1
                } else {
                    sendEnvGain += (reqSendGain - sendEnvGain) * sendEnvReleaseCoef
                    if (sendEnvGain > 0.9999f) sendEnvGain = 1.0f
                }
                val boundedSend = softLimitSend(hp2 * sendEnvGain)
                val x = boundedSend * CLEAN_REVERB_INPUT_SCALE

                var l = 0.0f
                var r = 0.0f
                for (i in 0 until CLEAN_COMB_COUNT) {
                    val bufL = cBufL[i]
                    var pL = cPosL[i]
                    val outL = bufL[pL]
                    val sL = sanitizeFlush(outL * oneMinusDamp + cStoreL[i] * damp)
                    cStoreL[i] = sL
                    bufL[pL] = sanitizeFlush(softLimitTankState(x + sL * curRoom))
                    if (++pL >= bufL.size) pL = 0
                    cPosL[i] = pL
                    l += outL

                    val bufR = cBufR[i]
                    var pR = cPosR[i]
                    val outR = bufR[pR]
                    val sR = sanitizeFlush(outR * oneMinusDamp + cStoreR[i] * damp)
                    cStoreR[i] = sR
                    bufR[pR] = sanitizeFlush(softLimitTankState(x + sR * curRoom))
                    if (++pR >= bufR.size) pR = 0
                    cPosR[i] = pR
                    r += outR
                }

                for (i in 0 until CLEAN_ALLPASS_COUNT) {
                    val bufL = aBufL[i]
                    var pL = aPosL[i]
                    val bL = bufL[pL]
                    bufL[pL] = sanitizeFlush(l + bL * 0.5f)
                    if (++pL >= bufL.size) pL = 0
                    aPosL[i] = pL
                    l = sanitizeFlush(bL - l)

                    val bufR = aBufR[i]
                    var pR = aPosR[i]
                    val bR = bufR[pR]
                    bufR[pR] = sanitizeFlush(r + bR * 0.5f)
                    if (++pR >= bufR.size) pR = 0
                    aPosR[i] = pR
                    r = sanitizeFlush(bR - r)
                }

                val yL = sanitizeFlush(coeffB0 * l + z1L)
                z1L = sanitizeFlush(z2L - coeffA1 * yL)
                z2L = sanitizeFlush(-coeffB0 * l - coeffA2 * yL)

                val yR = sanitizeFlush(coeffB0 * r + z1R)
                z1R = sanitizeFlush(z2R - coeffA1 * yR)
                z2R = sanitizeFlush(-coeffB0 * r - coeffA2 * yR)

                val wetGain = curWet * curMix
                // Apply real Mid/Side stereo width control driven by Spread (preserves dry unity & mono compatibility).
                val wetMid = 0.5f * (yL + yR)
                val wetSide = 0.5f * (yL - yR)
                val sideScale = CLEAN_REVERB_MIN_SIDE + CLEAN_REVERB_SIDE_SPAN * curSpread
                val midScale = CLEAN_REVERB_MIN_MID + CLEAN_REVERB_MID_SPAN * curSpread
                val shapedL = (wetMid * midScale + wetSide * sideScale) * wetGain
                val shapedR = (wetMid * midScale - wetSide * sideScale) * wetGain
                val wetPeak = max(abs(shapedL), abs(shapedR))
                val reqWetGain = if (wetPeak > CLEAN_REVERB_WET_KNEE && wetPeak.isFinite()) {
                    val excess = wetPeak - CLEAN_REVERB_WET_KNEE
                    (CLEAN_REVERB_WET_KNEE + CLEAN_REVERB_WET_SPAN * (excess / (CLEAN_REVERB_WET_SPAN + excess))) / wetPeak
                } else {
                    1.0f
                }
                if (reqWetGain < wetEnvGain) {
                    wetEnvGain += (reqWetGain - wetEnvGain) * wetEnvAttackCoef
                    wetEnvHold = wetEnvHoldSamples
                } else if (wetEnvHold > 0) {
                    wetEnvHold = wetEnvHold - 1
                } else {
                    wetEnvGain += (reqWetGain - wetEnvGain) * wetEnvReleaseCoef
                    if (wetEnvGain > 0.9999f) wetEnvGain = 1.0f
                }
                val wetL = softLimitWet(shapedL * wetEnvGain)
                val wetR = softLimitWet(shapedR * wetEnvGain)

                if (channels == 2) {
                    val outL = inL + wetL
                    val outR = inR + wetR
                    if (applyOutputCeiling) {
                        data[idx] = limit(outL)
                        data[idx + 1] = limit(outR)
                    } else {
                        data[idx] = if (outL.isFinite()) outL else inL
                        data[idx + 1] = if (outR.isFinite()) outR else inR
                    }
                } else {
                    val outM = inL + 0.5f * (wetL + wetR)
                    data[idx] = if (applyOutputCeiling) limit(outM) else if (outM.isFinite()) outM else inL
                }
                idx += channels
                n++
            }
        }

        wet = curWet
        room = curRoom
        enabledMix = curMix
        spreadWidth = curSpread
        q = curQ
        b0 = coeffB0
        a1 = coeffA1
        a2 = coeffA2
        bpZ1L = z1L
        bpZ2L = z2L
        bpZ1R = z1R
        bpZ2R = z2R
        sendHp1Z1 = hp1Z1
        sendHp1Z2 = hp1Z2
        sendHp2Z1 = hp2Z1
        sendHp2Z2 = hp2Z2
    }

    fun processStereo(inL: Float, inR: Float, outStereo: FloatArray) {
        if (outStereo.size < 2) return
        monoSampleScratch[0] = inL
        monoSampleScratch[1] = inR
        processBlockRange(monoSampleScratch, offsetFrames = 0, frameCount = 1)
        outStereo[0] = monoSampleScratch[0]
        outStereo[1] = monoSampleScratch[1]
    }

    fun processStereo(
        inLeft: FloatArray,
        inRight: FloatArray,
        outLeft: FloatArray,
        outRight: FloatArray,
        frameCount: Int,
    ) {
        val safeCount = minOf(frameCount, inLeft.size, inRight.size, outLeft.size, outRight.size)
        if (safeCount <= 0) return
        val scratch = planarScratch
        val maxChunk = scratch.size / 2
        var offset = 0
        while (offset < safeCount) {
            val chunk = min(maxChunk, safeCount - offset)
            var bi = 0
            for (i in 0 until chunk) {
                scratch[bi] = inLeft[offset + i]
                scratch[bi + 1] = inRight[offset + i]
                bi += 2
            }
            processBlockRange(scratch, offsetFrames = 0, frameCount = chunk)
            bi = 0
            for (i in 0 until chunk) {
                outLeft[offset + i] = scratch[bi]
                outRight[offset + i] = scratch[bi + 1]
                bi += 2
            }
            offset += chunk
        }
    }

    companion object {
        const val FDN_ORDER = 8
        const val NUM_ALGORITHMS = 6

        const val DECAY_TIME_MIN_SEC = 0.1f
        const val DECAY_TIME_MAX_SEC = 6.0f
        const val DECAY_TIME_DEFAULT_SEC = 2.10f

        const val PRE_DELAY_MIN_MS = 0f
        const val PRE_DELAY_MAX_MS = 100f
        const val PRE_DELAY_DEFAULT_MS = 22f

        const val DIFFUSION_MIN_PCT = 0f
        const val DIFFUSION_MAX_PCT = 100f
        const val DIFFUSION_DEFAULT_PCT = 80f

        const val SIZE_MIN_PCT = 0f
        const val SIZE_MAX_PCT = 100f
        const val SIZE_DEFAULT_PCT = 72f

        const val DAMPING_MIN_PCT = 0f
        const val DAMPING_MAX_PCT = 100f
        const val DAMPING_DEFAULT_PCT = 40f

        const val STEREO_WIDTH_MIN_PCT = 0f
        const val STEREO_WIDTH_MAX_PCT = 200f
        const val STEREO_WIDTH_DEFAULT_PCT = 138f

        const val MOD_DEPTH_MIN_PCT = 0f
        const val MOD_DEPTH_MAX_PCT = 100f
        const val MOD_DEPTH_DEFAULT_PCT = 40f

        const val MOD_RATE_MIN_HZ = 0.1f
        const val MOD_RATE_MAX_HZ = 2.0f
        const val MOD_RATE_DEFAULT_HZ = 0.67f

        internal const val CLEAN_COMB_COUNT = 8
        internal const val CLEAN_ALLPASS_COUNT = 4
        internal val CLEAN_CL = intArrayOf(1674, 1782, 1915, 2034, 2133, 2236, 2335, 2425)
        internal val CLEAN_CR = intArrayOf(1708, 1816, 1950, 2068, 2167, 2271, 2370, 2460)
        internal val CLEAN_AL = intArrayOf(834, 661, 511, 337)
        internal val CLEAN_AR = intArrayOf(868, 696, 546, 372)
        internal const val CLEAN_REVERB_DAMP = 0.2f
        internal const val CLEAN_REVERB_INPUT_SCALE = 0.015f
        internal const val CLEAN_REVERB_BANDPASS_HZ = 1000.0f
        private const val CLEAN_REVERB_SMOOTH_SEC = 0.03
        private const val CLEAN_REVERB_TWO_PI = 6.2831853f
        private const val CLEAN_REVERB_DENORMAL_EPS = 1e-15f
        private const val CLEAN_REVERB_SEND_HP_HZ = 160.0f
        private const val CLEAN_REVERB_SEND_KNEE = 1.2f
        private const val CLEAN_REVERB_SEND_SPAN = 0.8f
        private const val CLEAN_REVERB_TANK_KNEE = 6.0f
        private const val CLEAN_REVERB_TANK_SPAN = 5.5f
        private const val CLEAN_REVERB_STATE_LIMIT = 12.0f
        private const val CLEAN_REVERB_MAX_WET = 2.5f
        private const val CLEAN_REVERB_MAX_ROOM = 0.92f
        private const val CLEAN_REVERB_MIN_Q = 0.05f
        private const val CLEAN_REVERB_MAX_Q = 2.0f
        private const val CLEAN_REVERB_Q_SUBBLOCK = 32
        private const val CLEAN_REVERB_WET_KNEE = 0.48f
        private const val CLEAN_REVERB_WET_SPAN = 0.36f
        private const val CLEAN_REVERB_WET_SAFETY_KNEE = 0.84f
        private const val CLEAN_REVERB_WET_SAFETY_SPAN = 0.14f
        private const val CLEAN_REVERB_SEND_SAFETY_KNEE = 2.0f
        private const val CLEAN_REVERB_SEND_SAFETY_SPAN = 0.8f
        private const val CLEAN_REVERB_MIN_SIDE = 0.25f
        private const val CLEAN_REVERB_SIDE_SPAN = 0.67f
        private const val CLEAN_REVERB_MIN_MID = 1.00f
        private const val CLEAN_REVERB_MID_SPAN = 0.05f

        internal val K_ALGORITHM_PROFILES = arrayOf(
            AlgorithmProfile(0, "Intimate Studio", 36f, 0.85f, 50f, 76f, 20f, 0.38f, 0.66f, 5.5f, 18.0f),
            AlgorithmProfile(1, "Acoustic Wood", 54f, 1.40f, 54f, 86f, 34f, 0.50f, 0.74f, 7.0f, 24.0f),
            AlgorithmProfile(2, "Concert Stage", 72f, 2.10f, 40f, 94f, 48f, 0.64f, 0.80f, 9.0f, 30.0f),
            AlgorithmProfile(3, "Cathedral Air", 88f, 3.10f, 28f, 98f, 68f, 0.76f, 0.86f, 12.0f, 36.0f),
            AlgorithmProfile(4, "Cinematic Horizon", 92f, 3.85f, 32f, 100f, 76f, 0.84f, 0.90f, 14.0f, 38.0f),
            AlgorithmProfile(5, "Velvet Bloom", 76f, 2.75f, 34f, 100f, 58f, 0.90f, 0.94f, 10.0f, 32.0f),
        )

        internal fun profileFor(algorithmId: Int): AlgorithmProfile =
            K_ALGORITHM_PROFILES[algorithmId.coerceIn(0, K_ALGORITHM_PROFILES.lastIndex)]

        private fun clamp01(v: Float): Float = if (v.isFinite()) v.coerceIn(0.0f, 1.0f) else 0.0f
        private fun limit(v: Float): Float = if (v.isFinite()) v.coerceIn(-1.0f, 1.0f) else 0.0f
        private fun sanitizeFlush(v: Float): Float {
            // Fast IEEE check: NaN fails the range comparison, avoiding Float.isFinite bit extraction per tap.
            if (v >= -CLEAN_REVERB_STATE_LIMIT && v <= CLEAN_REVERB_STATE_LIMIT) {
                return if (v > -CLEAN_REVERB_DENORMAL_EPS && v < CLEAN_REVERB_DENORMAL_EPS) 0.0f else v
            }
            if (!v.isFinite()) return 0.0f
            return if (v < 0.0f) -CLEAN_REVERB_STATE_LIMIT else CLEAN_REVERB_STATE_LIMIT
        }
        // Emergency C1-smooth wet safety guardrail: completely linear across normal operating range (<= 0.84),
        // preventing unexpected 1-sample transients from exceeding ±0.98 without introducing harmonic buzz.
        private fun softLimitWet(v: Float): Float {
            if (v >= -CLEAN_REVERB_WET_SAFETY_KNEE && v <= CLEAN_REVERB_WET_SAFETY_KNEE) return v
            if (!v.isFinite()) return 0.0f
            val a = abs(v)
            val excess = a - CLEAN_REVERB_WET_SAFETY_KNEE
            val shaped = CLEAN_REVERB_WET_SAFETY_KNEE + CLEAN_REVERB_WET_SAFETY_SPAN * (excess / (CLEAN_REVERB_WET_SAFETY_SPAN + excess))
            return if (v < 0.0f) -shaped else shaped
        }
        // Emergency C1-smooth send safety guardrail: strictly linear for |v| <= 2.0, asymptotically bounded to 2.8.
        private fun softLimitSend(v: Float): Float {
            if (v >= -CLEAN_REVERB_SEND_SAFETY_KNEE && v <= CLEAN_REVERB_SEND_SAFETY_KNEE) return v
            if (!v.isFinite()) return 0.0f
            val a = abs(v)
            val excess = a - CLEAN_REVERB_SEND_SAFETY_KNEE
            val shaped = CLEAN_REVERB_SEND_SAFETY_KNEE + CLEAN_REVERB_SEND_SAFETY_SPAN * (excess / (CLEAN_REVERB_SEND_SAFETY_SPAN + excess))
            return if (v < 0.0f) -shaped else shaped
        }
        // C1-smooth internal comb feedback guard: linear for |v| <= 6.0, asymptotically bounded below ±11.5.
        private fun softLimitTankState(v: Float): Float {
            if (v >= -CLEAN_REVERB_TANK_KNEE && v <= CLEAN_REVERB_TANK_KNEE) return v
            if (!v.isFinite()) return 0.0f
            val a = abs(v)
            val excess = a - CLEAN_REVERB_TANK_KNEE
            val shaped = CLEAN_REVERB_TANK_KNEE + CLEAN_REVERB_TANK_SPAN * (excess / (CLEAN_REVERB_TANK_SPAN + excess))
            return if (v < 0.0f) -shaped else shaped
        }
        private fun sanitizeClamp(v: Float, lo: Float, hi: Float): Float = if (v.isFinite()) v.coerceIn(lo, hi) else lo

        internal fun mapVolumeToWet(percent: Float): Float = 1.95f * clamp01(percent * 0.01f)
        internal fun mapDistanceToRoom(percent: Float): Float = 0.56f + 0.36f * clamp01(percent * 0.01f)
        internal fun mapSpreadToQ(percent: Float): Float = 0.70f - 0.65f * clamp01(percent * 0.01f)
    }
}
