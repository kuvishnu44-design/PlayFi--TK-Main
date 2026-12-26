package com.example.audio

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Snapshot of the internal reverb engine parameters mapped from [ReverbState]
 * and the active [PlayFiReverbAlgorithm] (or set directly in DSP verification tests).
 */
data class ReverbInternalParams(
    val algorithmId: Int = PlayFiReverbAlgorithm.DEFAULT_ID,
    val decayTimeSeconds: Float = PlayFiReverbAlgorithm.CONCERT_STAGE.decaySeconds,
    val preDelayMs: Float = PlayFiSmoothReverbProcessor.PRE_DELAY_DEFAULT_MS,
    val diffusionPercent: Float = PlayFiSmoothReverbProcessor.DIFFUSION_DEFAULT_PCT,
    val sizePercent: Float = PlayFiReverbAlgorithm.CONCERT_STAGE.roomSizePercent,
    val dampingPercent: Float = PlayFiReverbAlgorithm.CONCERT_STAGE.dampingPercent,
    val stereoWidthPercent: Float = PlayFiSmoothReverbProcessor.STEREO_WIDTH_DEFAULT_PCT,
    val modulationDepthPercent: Float = PlayFiSmoothReverbProcessor.MOD_DEPTH_DEFAULT_PCT,
    val modulationRateHz: Float = PlayFiSmoothReverbProcessor.MOD_RATE_DEFAULT_HZ,
    val wetDryMixPercent: Float = ReverbState.DEFAULT_VOLUME_PERCENT,
)

/**
 * Exact Kotlin restoration of the original PlayFi-7 8-channel modulated FDN reverb
 * (`vis112/PlayFi-7`: AudiaDSP/include/Reverb.h, AudiaDSP/src/Reverb.cpp,
 * AudiaDSP/include/DSPParameters.h, AudiaDSP/src/BiquadFilter.cpp).
 *
 * Architecture:
 *  - 220 Hz 12 dB/oct RBJ High-Pass filter on wet send only (dry path untouched)
 *  - 2.05 kHz constant-0 dB peak BandPassTap vocal clarity pocket (depth-scaled)
 *  - Soft send containment (`fastSoftBound(..., 0.85f, 1.20f)`) + distance/damping air LPF
 *  - 8-tap stereo early reflections + 2-stage early reflection all-pass scatterers
 *  - Pre-delayed feed -> 4-stage cascaded stereo input all-pass diffusers
 *  - 2-stage cross-coupled stereo bloom diffusers (depth-scaled)
 *  - 8-channel modulated FDN with prime delay lines and 8 non-harmonic LFO rates
 *  - 8 nested in-tank all-pass diffusers (one per FDN channel)
 *  - Passive 1-pole HF shelving tank damper (3.6 kHz) + passivity-normalized DC blocker (0.995)
 *  - Unitary 8x8 Fast Walsh-Hadamard feedback matrix + orthogonal pairwise Givens rotation
 *  - Stereo cross-injection + Walsh-flat sign vector + `fastSoftBound` headroom guard
 *  - Decorrelated 8-channel stereo readout + depth/distance early/late balance + M/S spread
 *  - Click-free 12 ms wet crossfade-swap when switching algorithm or room size
 *  - Lock-free atomic snapshot publishing, wait-free reset, strictly zero audio-thread allocations
 */
class PlayFiSmoothReverbProcessor(
    sampleRate: Float = 48_000f,
) {
    private val sr: Double = sampleRate.toDouble()
        .let { if (it.isFinite()) it else 48_000.0 }
        .coerceIn(8_000.0, 192_000.0)
    private val fs: Float = sr.toFloat()
    private val rateScale: Float = fs / 48_000.0f

    // Exact PlayFi-7 capacities at <= 48 kHz; safely power-of-2 scaled above 48 kHz.
    private val capacityScale: Double = max(1.0, sr / 48_000.0)
    private val fdnCapacity: Int = nextPow2Cap(ceil(K_FDN_CAPACITY_48K * capacityScale).toInt())
    private val fdnMask: Int = fdnCapacity - 1
    private val earlyCapacity: Int = nextPow2Cap(ceil(K_EARLY_CAPACITY_48K * capacityScale).toInt())
    private val earlyMask: Int = earlyCapacity - 1
    private val inputDiffuserCapacity: Int = nextPow2Cap(ceil(K_DIFFUSER_CAPACITY_48K * capacityScale).toInt())
    private val earlyDiffuserCapacity: Int = nextPow2Cap(ceil(K_EARLY_DIFFUSER_CAPACITY_48K * capacityScale).toInt())
    private val tankDiffuserCapacity: Int = nextPow2Cap(ceil(K_TANK_DIFFUSER_CAPACITY_48K * capacityScale).toInt())

    // Smoothing coefficients (exact PlayFi-7 constants: 18 ms general, 45 ms pre-delay, 12 ms geometry swap)
    private val smoothCoeff: Float = computeSmoothingCoeff(sr, 18.0)
    private val preDelaySmoothCoeff: Float = computeSmoothingCoeff(sr, 45.0)
    private val swapRampStep: Float = 1.0f / max(1.0f, 0.012f * fs)
    private val tankDampAlpha: Float = exp(-K_TWO_PI * K_TANK_DAMP_FILTER_HZ / fs)
    private val oneMinusDampAlpha: Float = 1.0f - tankDampAlpha

    /**
     * Original PlayFi-7 algorithm profile definition (field order matches `kAlgorithmProfiles`).
     */
    internal data class AlgorithmProfile(
        val id: Int,
        val name: String,
        val roomSizePercent: Float,
        val decaySeconds: Float,
        val dampingPercent: Float,
        val fdnLengths48k: FloatArray,
        val earlyTimesMsL: FloatArray,
        val earlyTimesMsR: FloatArray,
        val earlyGains: FloatArray,
        val preDelayBaseMs: Float,
        val preDelaySpanMs: Float,
        val inputDiffCoeff: Float,
        val tankDiffCoeff: Float,
        val earlyDiffCoeff: Float,
        val givensAngle: Float,
        val hfDampScale: Float,
        val modDepthBase: Float,
        val bloomMix: Float,
        val earlyLevel: Float,
        val lateLevel: Float,
        val crossInject: Float,
        val defaultDepth: Float,
        val defaultDiffusion: Float,
    )

    private class AllPassDiffuser(capacity: Int) {
        private val buffer = FloatArray(capacity)
        private var delaySamples: Int = 64.coerceAtMost(capacity - 2)
        private var index: Int = 0

        fun clear() {
            buffer.fill(0f)
            index = 0
        }

        fun setDelay(newDelay: Int) {
            val maxDelay = buffer.size - 2
            delaySamples = when {
                newDelay < 4 -> 4
                newDelay >= maxDelay -> maxDelay
                else -> newDelay
            }
            if (index >= delaySamples) {
                index = 0
            }
        }

        fun process(input: Float, coeff: Float): Float {
            val delayed = buffer[index]
            val vn = flushDenormal(input + delayed * coeff)
            buffer[index] = vn
            var next = index + 1
            if (next >= delaySamples) next = 0
            index = next
            return flushDenormal(delayed - vn * coeff)
        }
    }

    /**
     * Exact double-precision RBJ 12 dB/oct HighPass Direct Form II Transposed filter
     * from `vis112/PlayFi-7` BiquadFilter.cpp (Q = 1/sqrt(2), fc = 220 Hz).
     */
    private class WetSendHighPass {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private val z1 = DoubleArray(2)
        private val z2 = DoubleArray(2)

        fun configure(sampleRate: Double, freqHz: Float, q: Float) {
            val safeFs = max(8_000.0, sampleRate)
            val safeFreq = freqHz.toDouble().coerceIn(20.0, 0.45 * safeFs)
            val safeQ = q.toDouble().coerceIn(0.1, 24.0)
            val w0 = TWO_PI_D * safeFreq / safeFs
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / (2.0 * safeQ)
            val onePlusCos = 1.0 + cosW0
            val a0 = 1.0 + alpha
            if (abs(a0) < 1.0e-15 || !a0.isFinite()) {
                b0 = 1.0; b1 = 0.0; b2 = 0.0; a1 = 0.0; a2 = 0.0
                return
            }
            val invA0 = 1.0 / a0
            b0 = (onePlusCos * 0.5) * invA0
            b1 = (-onePlusCos) * invA0
            b2 = (onePlusCos * 0.5) * invA0
            a1 = (-2.0 * cosW0) * invA0
            a2 = (1.0 - alpha) * invA0
        }

        fun reset() {
            z1[0] = 0.0; z1[1] = 0.0
            z2[0] = 0.0; z2[1] = 0.0
        }

        fun processSample(input: Float, channel: Int): Float {
            val x = sanitizeSample(input).toDouble()
            val y = b0 * x + z1[channel]
            z1[channel] = flushDenormalD(b1 * x - a1 * y + z2[channel])
            z2[channel] = flushDenormalD(b2 * x - a2 * y)
            if (!y.isFinite()) {
                z1[channel] = 0.0
                z2[channel] = 0.0
                return x.toFloat()
            }
            return flushDenormal(y.toFloat())
        }
    }

    /**
     * Exact double-precision constant 0 dB peak gain BandPassTap vocal presence pocket
     * from `vis112/PlayFi-7` Reverb.cpp (fc = 2050 Hz, Q = 1.05).
     */
    private class BandPassTap {
        private var b0 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private val z1 = DoubleArray(2)
        private val z2 = DoubleArray(2)

        fun configure(sampleRate: Double, centerHz: Float, q: Float) {
            val safeFs = max(8_000.0, sampleRate)
            val safeCenter = centerHz.toDouble().coerceIn(40.0, 0.45 * safeFs)
            val safeQ = q.toDouble().coerceIn(0.2, 8.0)
            val w0 = TWO_PI_D * safeCenter / safeFs
            val alpha = sin(w0) / (2.0 * safeQ)
            val cosW0 = cos(w0)
            val invA0 = 1.0 / (1.0 + alpha)
            b0 = alpha * invA0
            b2 = -alpha * invA0
            a1 = (-2.0 * cosW0) * invA0
            a2 = (1.0 - alpha) * invA0
        }

        fun reset() {
            z1[0] = 0.0; z1[1] = 0.0
            z2[0] = 0.0; z2[1] = 0.0
        }

        fun processSample(input: Float, channel: Int): Float {
            val x = sanitizeSample(input).toDouble()
            val y = b0 * x + z1[channel]
            z1[channel] = flushDenormalD(-a1 * y + z2[channel])
            z2[channel] = flushDenormalD(b2 * x - a2 * y)
            if (!y.isFinite()) {
                z1[channel] = 0.0
                z2[channel] = 0.0
                return 0f
            }
            return flushDenormal(y.toFloat())
        }
    }

    /**
     * Immutable control snapshot published atomically to the audio thread.
     */
    private class ReverbTargetSnapshot(
        val mechanismEnabled: Boolean,
        val algorithmId: Int,
        val roomSizePercent: Float,
        val decaySeconds: Float,
        val dampingPercent: Float,
        val volumePercent: Float,
        val dryPercent: Float,
        val distancePercent: Float,
        val spreadPercent: Float,
        val depthPercentRaw: Float, // < 0 uses algorithm profile default
        val diffusionPercentRaw: Float, // < 0 uses algorithm profile default
        val overridePreDelayMs: Float, // informational/test compatibility when >= 0
        val overrideModDepthPercent: Float, // informational/test compatibility
        val overrideModRateHz: Float, // informational/test compatibility
    )

    private val initialAlgo = PlayFiReverbAlgorithm.CONCERT_STAGE
    private val targetSnapshotRef = AtomicReference(
        ReverbTargetSnapshot(
            mechanismEnabled = false,
            algorithmId = initialAlgo.id,
            roomSizePercent = initialAlgo.roomSizePercent,
            decaySeconds = initialAlgo.decaySeconds,
            dampingPercent = initialAlgo.dampingPercent,
            volumePercent = ReverbState.DEFAULT_VOLUME_PERCENT,
            dryPercent = 100f,
            distancePercent = ReverbState.DEFAULT_DISTANCE_PERCENT,
            spreadPercent = ReverbState.DEFAULT_SPREAD_PERCENT,
            depthPercentRaw = -1f,
            diffusionPercentRaw = -1f,
            overridePreDelayMs = -1f,
            overrideModDepthPercent = MOD_DEPTH_DEFAULT_PCT,
            overrideModRateHz = MOD_RATE_DEFAULT_HZ,
        ),
    )
    private val paramVersion = AtomicLong(1L)
    private val pendingReset = AtomicBoolean(false)
    private var lastAppliedVersion: Long = 0L

    // Audio-thread DSP state
    private val inputHpf = WetSendHighPass()
    private val vocalPresenceTap = BandPassTap()
    private val inputLpState = FloatArray(2)

    private val earlyBufferL = FloatArray(earlyCapacity)
    private val earlyBufferR = FloatArray(earlyCapacity)
    private var earlyWriteIdx = 0

    private val earlyDiffusersL = Array(K_NUM_EARLY_DIFFUSERS) { AllPassDiffuser(earlyDiffuserCapacity) }
    private val earlyDiffusersR = Array(K_NUM_EARLY_DIFFUSERS) { AllPassDiffuser(earlyDiffuserCapacity) }
    private val inputDiffusersL = Array(K_NUM_INPUT_DIFFUSERS) { AllPassDiffuser(inputDiffuserCapacity) }
    private val inputDiffusersR = Array(K_NUM_INPUT_DIFFUSERS) { AllPassDiffuser(inputDiffuserCapacity) }
    private val bloomDiffusersL = Array(K_NUM_BLOOM_DIFFUSERS) { AllPassDiffuser(inputDiffuserCapacity) }
    private val bloomDiffusersR = Array(K_NUM_BLOOM_DIFFUSERS) { AllPassDiffuser(inputDiffuserCapacity) }
    private val tankDiffusers = Array(K_FDN_ORDER) { AllPassDiffuser(tankDiffuserCapacity) }

    private var bloomStateL = 0f
    private var bloomStateR = 0f

    private val fdnLines = Array(K_FDN_ORDER) { FloatArray(fdnCapacity) }
    private val fdnWriteIdx = IntArray(K_FDN_ORDER)
    private val fdnDampState = FloatArray(K_FDN_ORDER)
    private val fdnDcStateX = FloatArray(K_FDN_ORDER)
    private val fdnDcStateY = FloatArray(K_FDN_ORDER)

    private val fdnLfoCos = FloatArray(K_FDN_ORDER)
    private val fdnLfoSin = FloatArray(K_FDN_ORDER)
    private val fdnLfoStepCos = FloatArray(K_FDN_ORDER)
    private val fdnLfoStepSin = FloatArray(K_FDN_ORDER)

    // Pre-allocated per-sample scratch arrays (strictly zero heap allocation on audio thread)
    private val tapOut = FloatArray(K_FDN_ORDER)
    private val whtS1 = FloatArray(K_FDN_ORDER)
    private val whtS2 = FloatArray(K_FDN_ORDER)
    private val hadamard = FloatArray(K_FDN_ORDER)
    private val mixed = FloatArray(K_FDN_ORDER)

    // Algorithm & geometry state
    private var activeAlgorithmId = initialAlgo.id
    private var pendingAlgorithmId = initialAlgo.id
    private var roomSize = initialAlgo.roomSizePercent * 0.01f
    private var pendingRoomSize = initialAlgo.roomSizePercent * 0.01f
    private var decaySeconds = initialAlgo.decaySeconds
    private var wasActive = false
    private var pendingGeometrySwap = false
    private var geometrySwapGain = 1.0f
    private var lfoRenormCounter = 0

    // Target geometry & parameters
    private val targetEarlyTapsL = FloatArray(K_NUM_EARLY_TAPS)
    private val targetEarlyTapsR = FloatArray(K_NUM_EARLY_TAPS)
    private val targetEarlyGains = FloatArray(K_NUM_EARLY_TAPS)
    private val targetFdnLengths = FloatArray(K_FDN_ORDER)
    private val targetFdnFeedback = FloatArray(K_FDN_ORDER)

    private var targetEnabledMix = 0f
    private var targetWet = ReverbState.DEFAULT_VOLUME_PERCENT * 0.01f
    private var targetDry = 1.0f
    private var targetSpread = ReverbState.DEFAULT_SPREAD_PERCENT * 0.01f
    private var targetDamping = initialAlgo.dampingPercent * 0.0088f
    private var targetDistance = ReverbState.DEFAULT_DISTANCE_PERCENT * 0.01f
    private var targetDepth = 0.64f
    private var targetDiffusion = 0.80f
    private var targetPreDelaySamples = 0f
    private var targetHfDampScale = 1f
    private var targetInputDiffCoeff = 0.61f
    private var targetTankDiffCoeff = 0.46f
    private var targetEarlyDiffCoeff = 0.48f
    private var targetGivensAngle = 0.30f
    private var targetBloomMix = 0.24f
    private var targetEarlyLevel = 0.52f
    private var targetLateLevel = 0.78f
    private var targetCrossInject = 0.20f
    private var targetFdnModDepth = 4.4f
    private var targetTankDrive = 0.45f

    // Smoothed current geometry & parameters
    private val currentEarlyTapsL = FloatArray(K_NUM_EARLY_TAPS)
    private val currentEarlyTapsR = FloatArray(K_NUM_EARLY_TAPS)
    private val currentEarlyGains = FloatArray(K_NUM_EARLY_TAPS)
    private val currentFdnLengths = FloatArray(K_FDN_ORDER)
    private val currentFdnFeedback = FloatArray(K_FDN_ORDER)

    private var currentEnabledMix = 0f
    private var currentWet = targetWet
    private var currentDry = targetDry
    private var currentSpread = targetSpread
    private var currentDamping = targetDamping
    private var currentDistance = targetDistance
    private var currentDepth = targetDepth
    private var currentDiffusion = targetDiffusion
    private var currentPreDelaySamples = 0f
    private var currentHfDampScale = targetHfDampScale
    private var currentInputDiffCoeff = targetInputDiffCoeff
    private var currentTankDiffCoeff = targetTankDiffCoeff
    private var currentEarlyDiffCoeff = targetEarlyDiffCoeff
    private var currentGivensAngle = targetGivensAngle
    private var cachedGivensAngle = targetGivensAngle
    private var cachedGivensCos = cos(targetGivensAngle)
    private var cachedGivensSin = sin(targetGivensAngle)
    private var currentBloomMix = targetBloomMix
    private var currentEarlyLevel = targetEarlyLevel
    private var currentLateLevel = targetLateLevel
    private var currentCrossInject = targetCrossInject
    private var currentFdnModDepth = targetFdnModDepth
    private var currentTankDrive = targetTankDrive

    // Mono/stereo single-sample scratch
    private val monoSampleScratch = FloatArray(2)
    private val planarScratch = FloatArray(512)

    init {
        inputHpf.configure(sr, K_REVERB_SEND_HPF_HZ, K_INV_SQRT2)
        vocalPresenceTap.configure(sr, K_VOCAL_POCKET_HZ, K_VOCAL_POCKET_Q)

        for (c in 0 until K_FDN_ORDER) {
            val inc = K_TWO_PI * K_LFO_RATES_HZ[c] / fs
            fdnLfoStepCos[c] = cos(inc)
            fdnLfoStepSin[c] = sin(inc)
        }

        // Fixed prime diffuser lengths per sample rate (never jump mid-stream)
        for (d in 0 until K_NUM_EARLY_DIFFUSERS) {
            earlyDiffusersL[d].setDelay((K_EARLY_DIFFUSER_LENGTHS_L_48K[d] * rateScale).roundToInt())
            earlyDiffusersR[d].setDelay((K_EARLY_DIFFUSER_LENGTHS_R_48K[d] * rateScale).roundToInt())
        }
        for (d in 0 until K_NUM_INPUT_DIFFUSERS) {
            inputDiffusersL[d].setDelay((K_INPUT_DIFFUSER_LENGTHS_L_48K[d] * rateScale).roundToInt())
            inputDiffusersR[d].setDelay((K_INPUT_DIFFUSER_LENGTHS_R_48K[d] * rateScale).roundToInt())
        }
        for (d in 0 until K_NUM_BLOOM_DIFFUSERS) {
            bloomDiffusersL[d].setDelay((K_BLOOM_DIFFUSER_LENGTHS_L_48K[d] * rateScale).roundToInt())
            bloomDiffusersR[d].setDelay((K_BLOOM_DIFFUSER_LENGTHS_R_48K[d] * rateScale).roundToInt())
        }
        for (c in 0 until K_FDN_ORDER) {
            tankDiffusers[c].setDelay((K_TANK_DIFFUSER_LENGTHS_48K[c] * rateScale).roundToInt())
        }

        updateAlgorithmGeometry(targetSnapshotRef.get())
        computeFdnFeedbacks()
        copyTargetsToCurrentGeometry()
        resetInternal()
    }

    private inline fun updateSnapshot(transform: (ReverbTargetSnapshot) -> ReverbTargetSnapshot) {
        while (true) {
            val current = targetSnapshotRef.get()
            val next = transform(current)
            if (targetSnapshotRef.compareAndSet(current, next)) {
                paramVersion.incrementAndGet()
                return
            }
        }
    }

    /**
     * Applies PlayFi user state using the exact PlayFi-7 control mapping:
     *  - enabled -> mechanism ON/OFF
     *  - volumePercent -> wet signal (0..100%)
     *  - dryPercent -> 100% (preserved cleanly)
     *  - distancePercent -> distance parameter (0..100%)
     *  - spreadPercent -> stereo spread parameter (0..100%)
     *  - algorithmId -> original PlayFi-7 algorithm profile (roomSize, decay, damping,
     *                   FDN lengths, ER taps, diffusion coeffs, mod depth, bloom, levels,
     *                   defaultDepth, defaultDiffusion)
     */
    fun applyState(state: ReverbState, masterEnabled: Boolean = true) {
        val algo = PlayFiReverbAlgorithm.fromId(state.algorithmId)
        val effectiveEnabled = masterEnabled && state.enabled
        val clampedVol = sanitizeClamp(state.volumePercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val clampedDist = sanitizeClamp(state.distancePercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val clampedSpread = sanitizeClamp(state.spreadPercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        updateSnapshot {
            ReverbTargetSnapshot(
                mechanismEnabled = effectiveEnabled,
                algorithmId = algo.id,
                roomSizePercent = algo.roomSizePercent,
                decaySeconds = algo.decaySeconds,
                dampingPercent = algo.dampingPercent,
                volumePercent = clampedVol,
                dryPercent = 100f,
                distancePercent = clampedDist,
                spreadPercent = clampedSpread,
                depthPercentRaw = -1f, // use exact PlayFi-7 profile defaultDepth
                diffusionPercentRaw = -1f, // use exact PlayFi-7 profile defaultDiffusion
                overridePreDelayMs = -1f,
                overrideModDepthPercent = MOD_DEPTH_DEFAULT_PCT,
                overrideModRateHz = MOD_RATE_DEFAULT_HZ,
            )
        }
    }

    fun setAlgorithm(algorithmId: Int) {
        val algo = PlayFiReverbAlgorithm.fromId(algorithmId)
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = algo.id,
                roomSizePercent = algo.roomSizePercent,
                decaySeconds = algo.decaySeconds,
                dampingPercent = algo.dampingPercent,
                volumePercent = p.volumePercent,
                dryPercent = p.dryPercent,
                distancePercent = p.distancePercent,
                spreadPercent = p.spreadPercent,
                depthPercentRaw = -1f,
                diffusionPercentRaw = -1f,
                overridePreDelayMs = -1f,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
    }

    fun getAlgorithmId(): Int = targetSnapshotRef.get().algorithmId

    fun setMechanismEnabled(enabled: Boolean) {
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = enabled,
                algorithmId = p.algorithmId,
                roomSizePercent = p.roomSizePercent,
                decaySeconds = p.decaySeconds,
                dampingPercent = p.dampingPercent,
                volumePercent = p.volumePercent,
                dryPercent = p.dryPercent,
                distancePercent = p.distancePercent,
                spreadPercent = p.spreadPercent,
                depthPercentRaw = p.depthPercentRaw,
                diffusionPercentRaw = p.diffusionPercentRaw,
                overridePreDelayMs = p.overridePreDelayMs,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
    }

    fun setVolumePercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = p.algorithmId,
                roomSizePercent = p.roomSizePercent,
                decaySeconds = p.decaySeconds,
                dampingPercent = p.dampingPercent,
                volumePercent = clamped,
                dryPercent = p.dryPercent,
                distancePercent = p.distancePercent,
                spreadPercent = p.spreadPercent,
                depthPercentRaw = p.depthPercentRaw,
                diffusionPercentRaw = p.diffusionPercentRaw,
                overridePreDelayMs = p.overridePreDelayMs,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
    }

    fun setDistancePercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = p.algorithmId,
                roomSizePercent = p.roomSizePercent,
                decaySeconds = p.decaySeconds,
                dampingPercent = p.dampingPercent,
                volumePercent = p.volumePercent,
                dryPercent = p.dryPercent,
                distancePercent = clamped,
                spreadPercent = p.spreadPercent,
                depthPercentRaw = p.depthPercentRaw,
                diffusionPercentRaw = p.diffusionPercentRaw,
                overridePreDelayMs = p.overridePreDelayMs,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
    }

    fun setSpreadPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = p.algorithmId,
                roomSizePercent = p.roomSizePercent,
                decaySeconds = p.decaySeconds,
                dampingPercent = p.dampingPercent,
                volumePercent = p.volumePercent,
                dryPercent = p.dryPercent,
                distancePercent = p.distancePercent,
                spreadPercent = clamped,
                depthPercentRaw = p.depthPercentRaw,
                diffusionPercentRaw = p.diffusionPercentRaw,
                overridePreDelayMs = p.overridePreDelayMs,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
    }

    fun setDecayTimeSeconds(seconds: Float) {
        val clamped = sanitizeClamp(seconds, DECAY_TIME_MIN_SEC, DECAY_TIME_MAX_SEC)
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = p.algorithmId,
                roomSizePercent = p.roomSizePercent,
                decaySeconds = clamped,
                dampingPercent = p.dampingPercent,
                volumePercent = p.volumePercent,
                dryPercent = p.dryPercent,
                distancePercent = p.distancePercent,
                spreadPercent = p.spreadPercent,
                depthPercentRaw = p.depthPercentRaw,
                diffusionPercentRaw = p.diffusionPercentRaw,
                overridePreDelayMs = p.overridePreDelayMs,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
    }

    fun setPreDelayMs(milliseconds: Float) {
        val clamped = sanitizeClamp(milliseconds, PRE_DELAY_MIN_MS, PRE_DELAY_MAX_MS)
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = p.algorithmId,
                roomSizePercent = p.roomSizePercent,
                decaySeconds = p.decaySeconds,
                dampingPercent = p.dampingPercent,
                volumePercent = p.volumePercent,
                dryPercent = p.dryPercent,
                distancePercent = p.distancePercent,
                spreadPercent = p.spreadPercent,
                depthPercentRaw = p.depthPercentRaw,
                diffusionPercentRaw = p.diffusionPercentRaw,
                overridePreDelayMs = clamped,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
    }

    fun setDiffusionPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, DIFFUSION_MIN_PCT, DIFFUSION_MAX_PCT)
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = p.algorithmId,
                roomSizePercent = p.roomSizePercent,
                decaySeconds = p.decaySeconds,
                dampingPercent = p.dampingPercent,
                volumePercent = p.volumePercent,
                dryPercent = p.dryPercent,
                distancePercent = p.distancePercent,
                spreadPercent = p.spreadPercent,
                depthPercentRaw = p.depthPercentRaw,
                diffusionPercentRaw = clamped,
                overridePreDelayMs = p.overridePreDelayMs,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
    }

    fun setSizePercent(percent: Float) {
        val clamped = sanitizeClamp(percent, SIZE_MIN_PCT, SIZE_MAX_PCT)
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = p.algorithmId,
                roomSizePercent = clamped,
                decaySeconds = p.decaySeconds,
                dampingPercent = p.dampingPercent,
                volumePercent = p.volumePercent,
                dryPercent = p.dryPercent,
                distancePercent = p.distancePercent,
                spreadPercent = p.spreadPercent,
                depthPercentRaw = p.depthPercentRaw,
                diffusionPercentRaw = p.diffusionPercentRaw,
                overridePreDelayMs = p.overridePreDelayMs,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
    }

    fun setDampingPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, DAMPING_MIN_PCT, DAMPING_MAX_PCT)
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = p.algorithmId,
                roomSizePercent = p.roomSizePercent,
                decaySeconds = p.decaySeconds,
                dampingPercent = clamped,
                volumePercent = p.volumePercent,
                dryPercent = p.dryPercent,
                distancePercent = p.distancePercent,
                spreadPercent = p.spreadPercent,
                depthPercentRaw = p.depthPercentRaw,
                diffusionPercentRaw = p.diffusionPercentRaw,
                overridePreDelayMs = p.overridePreDelayMs,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
    }

    fun setStereoWidthPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, STEREO_WIDTH_MIN_PCT, STEREO_WIDTH_MAX_PCT)
        setSpreadPercent(clamped * 0.5f)
    }

    fun setModulationDepthPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, MOD_DEPTH_MIN_PCT, MOD_DEPTH_MAX_PCT)
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = p.algorithmId,
                roomSizePercent = p.roomSizePercent,
                decaySeconds = p.decaySeconds,
                dampingPercent = p.dampingPercent,
                volumePercent = p.volumePercent,
                dryPercent = p.dryPercent,
                distancePercent = p.distancePercent,
                spreadPercent = p.spreadPercent,
                depthPercentRaw = p.depthPercentRaw,
                diffusionPercentRaw = p.diffusionPercentRaw,
                overridePreDelayMs = p.overridePreDelayMs,
                overrideModDepthPercent = clamped,
                overrideModRateHz = p.overrideModRateHz,
            )
        }
    }

    fun setModulationRateHz(hz: Float) {
        val clamped = sanitizeClamp(hz, MOD_RATE_MIN_HZ, MOD_RATE_MAX_HZ)
        updateSnapshot { p ->
            ReverbTargetSnapshot(
                mechanismEnabled = p.mechanismEnabled,
                algorithmId = p.algorithmId,
                roomSizePercent = p.roomSizePercent,
                decaySeconds = p.decaySeconds,
                dampingPercent = p.dampingPercent,
                volumePercent = p.volumePercent,
                dryPercent = p.dryPercent,
                distancePercent = p.distancePercent,
                spreadPercent = p.spreadPercent,
                depthPercentRaw = p.depthPercentRaw,
                diffusionPercentRaw = p.diffusionPercentRaw,
                overridePreDelayMs = p.overridePreDelayMs,
                overrideModDepthPercent = p.overrideModDepthPercent,
                overrideModRateHz = clamped,
            )
        }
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
        val computedDiffPct = if (p.diffusionPercentRaw >= 0f) {
            p.diffusionPercentRaw
        } else {
            profile.defaultDiffusion * 100f
        }
        return ReverbInternalParams(
            algorithmId = p.algorithmId,
            decayTimeSeconds = p.decaySeconds,
            preDelayMs = computedPreDelayMs,
            diffusionPercent = computedDiffPct,
            sizePercent = p.roomSizePercent,
            dampingPercent = p.dampingPercent,
            stereoWidthPercent = (p.spreadPercent * 2f).coerceIn(STEREO_WIDTH_MIN_PCT, STEREO_WIDTH_MAX_PCT),
            modulationDepthPercent = p.overrideModDepthPercent,
            modulationRateHz = p.overrideModRateHz,
            wetDryMixPercent = p.volumePercent,
        )
    }

    /**
     * Wait-free, lock-free reset request.
     * Buffer clearing executes safely on the audio thread at the start of the next block.
     */
    fun reset() {
        pendingReset.set(true)
    }

    private fun resetDelayStates() {
        inputHpf.reset()
        vocalPresenceTap.reset()
        inputLpState[0] = 0f
        inputLpState[1] = 0f

        earlyBufferL.fill(0f)
        earlyBufferR.fill(0f)
        earlyWriteIdx = 0

        for (d in 0 until K_NUM_EARLY_DIFFUSERS) {
            earlyDiffusersL[d].clear()
            earlyDiffusersR[d].clear()
        }
        for (d in 0 until K_NUM_INPUT_DIFFUSERS) {
            inputDiffusersL[d].clear()
            inputDiffusersR[d].clear()
        }
        for (d in 0 until K_NUM_BLOOM_DIFFUSERS) {
            bloomDiffusersL[d].clear()
            bloomDiffusersR[d].clear()
        }
        bloomStateL = 0f
        bloomStateR = 0f

        for (c in 0 until K_FDN_ORDER) {
            fdnLines[c].fill(0f)
            tankDiffusers[c].clear()
            fdnWriteIdx[c] = 0
            fdnDampState[c] = 0f
            fdnDcStateX[c] = 0f
            fdnDcStateY[c] = 0f
            val phase = K_TWO_PI * (c.toFloat() / K_FDN_ORDER.toFloat())
            fdnLfoCos[c] = cos(phase)
            fdnLfoSin[c] = sin(phase)
        }
        lfoRenormCounter = 0
    }

    private fun resetInternal() {
        resetDelayStates()
        wasActive = false
        pendingGeometrySwap = false
        geometrySwapGain = 1.0f
        lastAppliedVersion = 0L
        syncParameters()

        if (pendingGeometrySwap) {
            activeAlgorithmId = pendingAlgorithmId
            roomSize = pendingRoomSize
            pendingGeometrySwap = false
            updateAlgorithmGeometry(targetSnapshotRef.get())
            computeFdnFeedbacks()
        }

        currentEnabledMix = targetEnabledMix
        currentWet = targetWet
        currentDry = targetDry
        currentSpread = targetSpread
        currentDamping = targetDamping
        currentDistance = targetDistance
        currentDepth = targetDepth
        currentDiffusion = targetDiffusion

        currentHfDampScale = targetHfDampScale
        currentInputDiffCoeff = targetInputDiffCoeff
        currentTankDiffCoeff = targetTankDiffCoeff
        currentEarlyDiffCoeff = targetEarlyDiffCoeff
        currentGivensAngle = targetGivensAngle
        cachedGivensAngle = currentGivensAngle
        cachedGivensCos = cos(currentGivensAngle)
        cachedGivensSin = sin(currentGivensAngle)
        currentBloomMix = targetBloomMix
        currentEarlyLevel = targetEarlyLevel
        currentLateLevel = targetLateLevel
        currentCrossInject = targetCrossInject

        copyTargetsToCurrentGeometry()
        currentFdnModDepth = targetFdnModDepth
        currentTankDrive = targetTankDrive
    }

    private fun copyTargetsToCurrentGeometry() {
        currentPreDelaySamples = targetPreDelaySamples
        for (t in 0 until K_NUM_EARLY_TAPS) {
            currentEarlyTapsL[t] = targetEarlyTapsL[t]
            currentEarlyTapsR[t] = targetEarlyTapsR[t]
            currentEarlyGains[t] = targetEarlyGains[t]
        }
        for (c in 0 until K_FDN_ORDER) {
            currentFdnLengths[c] = targetFdnLengths[c]
            currentFdnFeedback[c] = targetFdnFeedback[c]
        }
    }

    private fun renormLfoOscillators() {
        for (c in 0 until K_FDN_ORDER) {
            val cc = fdnLfoCos[c]
            val ss = fdnLfoSin[c]
            val n2 = cc * cc + ss * ss
            if (n2 > 1.0e-6f && n2.isFinite()) {
                val inv = 1.0f / sqrt(n2)
                fdnLfoCos[c] = cc * inv
                fdnLfoSin[c] = ss * inv
            } else {
                fdnLfoCos[c] = 1.0f
                fdnLfoSin[c] = 0.0f
            }
        }
    }

    private fun updateAlgorithmGeometry(snap: ReverbTargetSnapshot) {
        val roomScale = 0.62f + 0.63f * roomSize // [0.62 .. 1.25]
        val profile = profileFor(activeAlgorithmId)

        val resolvedDepth = if (snap.depthPercentRaw >= 0f) {
            (snap.depthPercentRaw * 0.01f).coerceIn(0f, 1f)
        } else {
            (profile.defaultDepth + (roomSize - 0.5f) * 0.16f).coerceIn(0.15f, 0.95f)
        }
        targetDepth = resolvedDepth

        val resolvedDiffusion = if (snap.diffusionPercentRaw >= 0f) {
            (snap.diffusionPercentRaw * 0.01f).coerceIn(0f, 1f)
        } else {
            profile.defaultDiffusion
        }
        targetDiffusion = resolvedDiffusion

        val preDelayMs = if (snap.overridePreDelayMs >= 0f) {
            snap.overridePreDelayMs
        } else {
            profile.preDelayBaseMs +
                profile.preDelaySpanMs * (0.18f + 0.42f * roomSize + 0.48f * targetDistance)
        }
        targetPreDelaySamples = (preDelayMs * 0.001f * fs).coerceIn(16.0f, (earlyCapacity - 16).toFloat())

        val erScale = 0.55f + 0.75f * roomSize
        val maxEarlyTap = (earlyCapacity - 8).toFloat()
        for (t in 0 until K_NUM_EARLY_TAPS) {
            targetEarlyTapsL[t] = (profile.earlyTimesMsL[t] * erScale * 0.001f * fs).coerceIn(8.0f, maxEarlyTap)
            targetEarlyTapsR[t] = (profile.earlyTimesMsR[t] * erScale * 0.001f * fs).coerceIn(8.0f, maxEarlyTap)
            targetEarlyGains[t] = profile.earlyGains[t]
        }

        val maxFdnLen = (fdnCapacity - 16).toFloat()
        for (c in 0 until K_FDN_ORDER) {
            targetFdnLengths[c] = (profile.fdnLengths48k[c] * rateScale * roomScale).coerceIn(128.0f, maxFdnLen)
        }

        targetFdnModDepth = profile.modDepthBase * (0.65f + 0.55f * roomSize) * rateScale

        val diffScale = 0.25f + 0.95f * resolvedDiffusion
        targetInputDiffCoeff = (profile.inputDiffCoeff * diffScale).coerceIn(0.12f, 0.70f)
        targetTankDiffCoeff = (profile.tankDiffCoeff * diffScale).coerceIn(0.12f, 0.66f)
        targetEarlyDiffCoeff = (profile.earlyDiffCoeff * diffScale).coerceIn(0.12f, 0.68f)
        targetGivensAngle = (profile.givensAngle * (0.35f + 0.85f * resolvedDiffusion)).coerceIn(0.06f, 0.60f)

        targetHfDampScale = profile.hfDampScale
        targetBloomMix = profile.bloomMix
        targetEarlyLevel = profile.earlyLevel
        targetLateLevel = profile.lateLevel
        targetCrossInject = profile.crossInject
    }

    private fun computeFdnFeedbacks() {
        val effectiveT60 = (decaySeconds * (0.72f + 0.30f * roomSize)).coerceIn(0.1f, 6.5f)
        val denom = effectiveT60 * fs
        for (c in 0 until K_FDN_ORDER) {
            val lenSamples = targetFdnLengths[c]
            val g = 10.0f.pow(-3.0f * lenSamples / denom)
            targetFdnFeedback[c] = g.coerceIn(0f, K_MAX_SAFE_FEEDBACK)
        }
        targetTankDrive = (0.62f / sqrt(0.45f + 0.55f * decaySeconds)).coerceIn(0.30f, 0.65f)
    }

    private fun syncParameters() {
        val ver = paramVersion.get()
        if (ver == lastAppliedVersion) return
        lastAppliedVersion = ver

        val snap = targetSnapshotRef.get()
        targetEnabledMix = if (snap.mechanismEnabled) 1.0f else 0.0f

        val newAlgorithmId = snap.algorithmId.coerceIn(0, K_ALGORITHM_PROFILES.lastIndex)
        val newRoomSize = snap.roomSizePercent * 0.01f
        val newDecay = snap.decaySeconds
        val newDistance = snap.distancePercent * 0.01f

        val algorithmChanged = newAlgorithmId != activeAlgorithmId
        val roomChanged = abs(newRoomSize - roomSize) > 0.005f
        val decayChanged = algorithmChanged || roomChanged || abs(newDecay - decaySeconds) > 1.0e-3f

        decaySeconds = newDecay
        targetDistance = newDistance

        if (algorithmChanged || roomChanged) {
            if (!wasActive || currentEnabledMix < 1.0e-4f) {
                activeAlgorithmId = newAlgorithmId
                roomSize = newRoomSize
                pendingAlgorithmId = newAlgorithmId
                pendingRoomSize = newRoomSize
                pendingGeometrySwap = false
                geometrySwapGain = 1.0f
                updateAlgorithmGeometry(snap)
                computeFdnFeedbacks()
                copyTargetsToCurrentGeometry()
            } else {
                // Click-free, zero-Doppler 12 ms wet fade-swap while dry audio passes untouched
                pendingAlgorithmId = newAlgorithmId
                pendingRoomSize = newRoomSize
                pendingGeometrySwap = true
            }
        } else {
            if (pendingGeometrySwap) {
                pendingAlgorithmId = activeAlgorithmId
                pendingRoomSize = roomSize
                pendingGeometrySwap = false
            }
            updateAlgorithmGeometry(snap)
            if (decayChanged) {
                computeFdnFeedbacks()
            }
        }

        targetDamping = (snap.dampingPercent * 0.0088f).coerceIn(0.02f, 0.88f)
        targetWet = snap.volumePercent * 0.01f
        targetDry = snap.dryPercent * 0.01f
        targetSpread = snap.spreadPercent * 0.01f

        if (!wasActive || currentEnabledMix < 1.0e-4f) {
            currentWet = targetWet
            currentDry = targetDry
            currentSpread = targetSpread
            currentDamping = targetDamping
            currentDistance = targetDistance
            currentDepth = targetDepth
            currentDiffusion = targetDiffusion
            currentHfDampScale = targetHfDampScale
            currentInputDiffCoeff = targetInputDiffCoeff
            currentTankDiffCoeff = targetTankDiffCoeff
            currentEarlyDiffCoeff = targetEarlyDiffCoeff
            currentGivensAngle = targetGivensAngle
            cachedGivensAngle = currentGivensAngle
            cachedGivensCos = cos(currentGivensAngle)
            cachedGivensSin = sin(currentGivensAngle)
            currentBloomMix = targetBloomMix
            currentEarlyLevel = targetEarlyLevel
            currentLateLevel = targetLateLevel
            currentCrossInject = targetCrossInject
            currentFdnModDepth = targetFdnModDepth
            currentTankDrive = targetTankDrive
            currentPreDelaySamples = targetPreDelaySamples
        }
    }

    private fun readEarlyLinear(buffer: FloatArray, delaySamples: Float): Float {
        val safeDelay = delaySamples.coerceIn(2.0f, (earlyCapacity - 4).toFloat())
        val d0 = safeDelay.toInt()
        val frac = safeDelay - d0.toFloat()
        val idx0 = (earlyWriteIdx + earlyCapacity - d0) and earlyMask
        val idx1 = (idx0 + earlyCapacity - 1) and earlyMask
        return buffer[idx0] * (1.0f - frac) + buffer[idx1] * frac
    }

    /**
     * Processes [frameCount] interleaved stereo frames in place starting at frame 0.
     * Strictly zero heap allocations.
     */
    fun processBlock(interleavedStereo: FloatArray, frameCount: Int) {
        processBlockRange(interleavedStereo, offsetFrames = 0, frameCount = frameCount)
    }

    /**
     * Processes [frameCount] interleaved stereo frames in place starting at [offsetFrames].
     * Strictly zero heap allocations.
     */
    internal fun processBlockRange(
        interleavedStereo: FloatArray,
        offsetFrames: Int,
        frameCount: Int,
        @Suppress("UNUSED_PARAMETER") applyOutputCeiling: Boolean = true,
    ) {
        if (offsetFrames < 0 || frameCount <= 0) return
        val maxFrames = interleavedStereo.size / 2
        if (offsetFrames >= maxFrames) return
        val safeFrames = min(frameCount, maxFrames - offsetFrames)
        if (safeFrames <= 0) return

        if (pendingReset.getAndSet(false)) {
            resetInternal()
        }

        syncParameters()

        val fullyOff = (currentEnabledMix < 1.0e-5f) && (targetEnabledMix < 1.0e-5f)
        if (fullyOff) {
            if (wasActive) {
                resetDelayStates()
                wasActive = false
                pendingGeometrySwap = false
                geometrySwapGain = 1.0f
                currentEnabledMix = 0f
                // Sanitize pending state cleanly without dropping current targets
                if (activeAlgorithmId != pendingAlgorithmId || abs(roomSize - pendingRoomSize) > 0.005f) {
                    activeAlgorithmId = pendingAlgorithmId
                    roomSize = pendingRoomSize
                    updateAlgorithmGeometry(targetSnapshotRef.get())
                    computeFdnFeedbacks()
                    copyTargetsToCurrentGeometry()
                }
            }
            return
        }
        wasActive = true

        val maxFdnDelay = (fdnCapacity - 4).toFloat()
        val sCoeff = smoothCoeff
        val pCoeff = preDelaySmoothCoeff
        val dampAlpha = tankDampAlpha
        val oneMinusDamp = oneMinusDampAlpha

        var idx = offsetFrames * 2
        for (i in 0 until safeFrames) {
            if ((lfoRenormCounter and 255) == 0) {
                renormLfoOscillators()
            }
            lfoRenormCounter = (lfoRenormCounter + 1) and 0x7FFF

            currentEnabledMix += (targetEnabledMix - currentEnabledMix) * sCoeff
            currentWet += (targetWet - currentWet) * sCoeff
            currentDry += (targetDry - currentDry) * sCoeff
            currentSpread += (targetSpread - currentSpread) * sCoeff
            currentDamping += (targetDamping - currentDamping) * sCoeff
            currentDistance += (targetDistance - currentDistance) * sCoeff
            currentDepth += (targetDepth - currentDepth) * sCoeff
            currentDiffusion += (targetDiffusion - currentDiffusion) * sCoeff
            currentPreDelaySamples += (targetPreDelaySamples - currentPreDelaySamples) * pCoeff

            currentHfDampScale += (targetHfDampScale - currentHfDampScale) * sCoeff
            currentInputDiffCoeff += (targetInputDiffCoeff - currentInputDiffCoeff) * sCoeff
            currentTankDiffCoeff += (targetTankDiffCoeff - currentTankDiffCoeff) * sCoeff
            currentEarlyDiffCoeff += (targetEarlyDiffCoeff - currentEarlyDiffCoeff) * sCoeff
            currentGivensAngle += (targetGivensAngle - currentGivensAngle) * sCoeff
            currentBloomMix += (targetBloomMix - currentBloomMix) * sCoeff
            currentEarlyLevel += (targetEarlyLevel - currentEarlyLevel) * sCoeff
            currentLateLevel += (targetLateLevel - currentLateLevel) * sCoeff
            currentCrossInject += (targetCrossInject - currentCrossInject) * sCoeff
            currentFdnModDepth += (targetFdnModDepth - currentFdnModDepth) * sCoeff
            currentTankDrive += (targetTankDrive - currentTankDrive) * sCoeff

            if (abs(currentGivensAngle - cachedGivensAngle) > 5.0e-4f) {
                cachedGivensAngle = currentGivensAngle
                cachedGivensCos = cos(currentGivensAngle)
                cachedGivensSin = sin(currentGivensAngle)
            }

            if (pendingGeometrySwap) {
                geometrySwapGain = max(0.0f, geometrySwapGain - swapRampStep)
                if (geometrySwapGain <= 1.0e-4f) {
                    geometrySwapGain = 0.0f
                    resetDelayStates()
                    activeAlgorithmId = pendingAlgorithmId
                    roomSize = pendingRoomSize
                    pendingGeometrySwap = false
                    updateAlgorithmGeometry(targetSnapshotRef.get())
                    computeFdnFeedbacks()
                    copyTargetsToCurrentGeometry()
                }
            } else if (geometrySwapGain < 1.0f) {
                geometrySwapGain = min(1.0f, geometrySwapGain + swapRampStep)
            }

            val dryL = sanitizeSample(interleavedStereo[idx])
            val dryR = sanitizeSample(interleavedStereo[idx + 1])

            // 1. Wet send conditioning: 220 Hz RBJ HPF -> 2.05 kHz vocal pocket -> soft bound -> air LPF
            val hpL = inputHpf.processSample(dryL, 0)
            val hpR = inputHpf.processSample(dryR, 1)

            val pocketDip = 0.28f * currentDepth
            val bpL = vocalPresenceTap.processSample(hpL, 0)
            val bpR = vocalPresenceTap.processSample(hpR, 1)

            val safeHpL = fastSoftBound(hpL - bpL * pocketDip, 0.85f, 1.20f)
            val safeHpR = fastSoftBound(hpR - bpR * pocketDip, 0.85f, 1.20f)

            val inputLpAlpha = (0.08f + 0.44f * currentDistance + 0.20f * currentDamping * currentHfDampScale)
                .coerceIn(0.06f, 0.78f)
            val oneMinusLp = 1.0f - inputLpAlpha
            inputLpState[0] = flushDenormal(safeHpL * oneMinusLp + inputLpState[0] * inputLpAlpha)
            inputLpState[1] = flushDenormal(safeHpR * oneMinusLp + inputLpState[1] * inputLpAlpha)

            val monoSend = 0.5f * (inputLpState[0] + inputLpState[1])
            val sendWidth = 0.15f + 0.85f * currentSpread
            val sendL = monoSend + (inputLpState[0] - monoSend) * sendWidth
            val sendR = monoSend + (inputLpState[1] - monoSend) * sendWidth

            // 2. Write early reflection / pre-delay buffers
            earlyBufferL[earlyWriteIdx] = flushDenormal(sendL)
            earlyBufferR[earlyWriteIdx] = flushDenormal(sendR)

            // 3. 8-tap stereo early reflections -> 2-stage stereo early all-pass scatterers
            var erRawL = 0f
            var erRawR = 0f
            for (t in 0 until K_NUM_EARLY_TAPS) {
                val g = currentEarlyGains[t]
                erRawL += readEarlyLinear(earlyBufferL, currentEarlyTapsL[t]) * g
                erRawR += readEarlyLinear(earlyBufferR, currentEarlyTapsR[t]) * g
            }
            var erL = erRawL * K_EARLY_NORM_SCALE
            var erR = erRawR * K_EARLY_NORM_SCALE
            val earlyDiffC = currentEarlyDiffCoeff
            for (d in 0 until K_NUM_EARLY_DIFFUSERS) {
                erL = earlyDiffusersL[d].process(erL, earlyDiffC)
                erR = earlyDiffusersR[d].process(erR, earlyDiffC)
            }

            // 4. Pre-delayed feed -> 4-stage cascaded stereo input all-pass diffusers
            var diffL = readEarlyLinear(earlyBufferL, currentPreDelaySamples) * currentTankDrive
            var diffR = readEarlyLinear(earlyBufferR, currentPreDelaySamples) * currentTankDrive
            val inputDiffCBase = currentInputDiffCoeff
            for (d in 0 until K_NUM_INPUT_DIFFUSERS) {
                val c = (inputDiffCBase * K_INPUT_DIFFUSER_WEIGHTS[d]).coerceIn(0.12f, 0.72f)
                diffL = inputDiffusersL[d].process(diffL, c)
                diffR = inputDiffusersR[d].process(diffR, c)
            }

            // Cross-coupled 2-stage bloom diffuser driven dynamically by Depth
            val bloomDiffCoeff0 = (0.38f + 0.24f * currentDiffusion).coerceIn(0.30f, 0.64f)
            val bloomDiffCoeff1 = (0.34f + 0.22f * currentDiffusion).coerceIn(0.26f, 0.58f)
            var bloomL = bloomDiffusersL[0].process(diffL + 0.30f * bloomStateR, bloomDiffCoeff0)
            bloomL = bloomDiffusersL[1].process(bloomL, bloomDiffCoeff1)
            var bloomR = bloomDiffusersR[0].process(diffR - 0.30f * bloomStateL, bloomDiffCoeff0)
            bloomR = bloomDiffusersR[1].process(bloomR, bloomDiffCoeff1)
            bloomStateL = flushDenormal(bloomL * 0.28f + bloomStateL * 0.72f)
            bloomStateR = flushDenormal(bloomR * 0.28f + bloomStateR * 0.72f)

            val effBloomMix = (currentBloomMix * (0.30f + 1.05f * currentDepth)).coerceIn(0.0f, 0.92f)
            val tankInL = diffL + (bloomStateL - diffL) * effBloomMix
            val tankInR = diffR + (bloomStateR - diffR) * effBloomMix

            earlyWriteIdx = (earlyWriteIdx + 1) and earlyMask

            // 5. Read 8 Modulated FDN Lines -> Nested In-Tank Allpass -> Passive HF Shelving Damper -> DC Block
            val baseDampMix = currentDamping * currentHfDampScale
            val tankDiffC = currentTankDiffCoeff
            val modDepth = currentFdnModDepth
            for (c in 0 until K_FDN_ORDER) {
                val fb = currentFdnFeedback[c] + (targetFdnFeedback[c] - currentFdnFeedback[c]) * sCoeff
                currentFdnFeedback[c] = fb

                val curCos = fdnLfoCos[c]
                val curSin = fdnLfoSin[c]
                val stepCos = fdnLfoStepCos[c]
                val stepSin = fdnLfoStepSin[c]
                val nextCos = curCos * stepCos - curSin * stepSin
                val nextSin = curSin * stepCos + curCos * stepSin
                fdnLfoCos[c] = nextCos
                fdnLfoSin[c] = nextSin

                val modOffset = nextSin * modDepth
                val exactDelay = (currentFdnLengths[c] + modOffset).coerceIn(32.0f, maxFdnDelay)
                val intDelay = exactDelay.toInt()
                val frac = exactDelay - intDelay.toFloat()

                val line = fdnLines[c]
                val wIdx = fdnWriteIdx[c]
                val r0 = (wIdx + fdnCapacity - intDelay) and fdnMask
                val r1 = (r0 + fdnCapacity - 1) and fdnMask
                val rawTap = line[r0] * (1.0f - frac) + line[r1] * frac

                val diffusedTap = tankDiffusers[c].process(rawTap, tankDiffC)

                val lp = flushDenormal(diffusedTap * oneMinusDamp + fdnDampState[c] * dampAlpha)
                fdnDampState[c] = lp
                val lineDampMix = (baseDampMix * (0.82f + 0.045f * c.toFloat())).coerceIn(0.02f, 0.90f)
                val damped = diffusedTap + (lp - diffusedTap) * lineDampMix

                val dcIn = damped * fb
                val dcOut = K_DC_BLOCK_NORM * (dcIn - fdnDcStateX[c]) + K_DC_BLOCK_COEFF * fdnDcStateY[c]
                fdnDcStateX[c] = dcIn
                fdnDcStateY[c] = flushDenormal(dcOut)

                tapOut[c] = if (dcOut.isFinite()) dcOut else 0f
            }

            // 6. Unitary 8x8 Fast Walsh-Hadamard Transform + Orthogonal Pairwise Givens Rotation
            var k = 0
            while (k < K_FDN_ORDER) {
                val a = tapOut[k]
                val b = tapOut[k + 1]
                whtS1[k] = a + b
                whtS1[k + 1] = a - b
                k += 2
            }
            k = 0
            while (k < K_FDN_ORDER) {
                val a = whtS1[k]
                val b = whtS1[k + 1]
                val c = whtS1[k + 2]
                val d = whtS1[k + 3]
                whtS2[k] = a + c
                whtS2[k + 1] = b + d
                whtS2[k + 2] = a - c
                whtS2[k + 3] = b - d
                k += 4
            }
            for (j in 0 until 4) {
                val a = whtS2[j]
                val b = whtS2[j + 4]
                hadamard[j] = (a + b) * K_FDN_NORM
                hadamard[j + 4] = (a - b) * K_FDN_NORM
            }

            val cosG = cachedGivensCos
            val sinG = cachedGivensSin
            k = 0
            while (k < K_FDN_ORDER) {
                val a = hadamard[k]
                val b = hadamard[k + 1]
                mixed[k] = a * cosG - b * sinG
                mixed[k + 1] = a * sinG + b * cosG
                k += 2
            }

            val effCrossInject = (currentCrossInject * (0.55f + 0.65f * currentDepth)).coerceIn(0.0f, 0.55f)
            val injL = tankInL + effCrossInject * tankInR
            val injR = tankInR + effCrossInject * tankInL
            for (c in 0 until K_FDN_ORDER) {
                val stereoFeed = if ((c and 1) == 0) injL else injR
                val nextVal = mixed[c] + K_WALSH_FLAT_SIGNS[c] * stereoFeed
                val bounded = if (nextVal.isFinite()) fastSoftBound(nextVal, 1.50f, 2.20f) else 0f
                val wIdx = fdnWriteIdx[c]
                fdnLines[c][wIdx] = flushDenormal(bounded)
                fdnWriteIdx[c] = (wIdx + 1) and fdnMask
            }

            // 7. Decorrelated 8-channel stereo readout + Depth/Distance Early/Late balance + Stereo Spread
            val sumL = tapOut[0] - tapOut[2] + tapOut[4] - tapOut[6]
            val sumR = tapOut[1] - tapOut[3] + tapOut[5] - tapOut[7]
            val fdnL = 0.55f * (sumL + 0.25f * (tapOut[1] - tapOut[5]))
            val fdnR = 0.55f * (sumR + 0.25f * (tapOut[0] - tapOut[4]))

            val depthErScale = 1.08f - 0.24f * currentDepth
            val depthLateScale = 0.56f + 0.74f * currentDepth
            val depthGain = 0.76f + 0.44f * currentDepth

            val erWeight = currentEarlyLevel * (1.26f - 0.60f * currentDistance) * depthErScale
            val lateWeight = currentLateLevel * (0.68f + 0.62f * currentDistance) * depthLateScale

            val rawWetL = fastSoftBound((erL * erWeight + fdnL * lateWeight) * depthGain, 0.90f, 1.20f) * geometrySwapGain
            val rawWetR = fastSoftBound((erR * erWeight + fdnR * lateWeight) * depthGain, 0.90f, 1.20f) * geometrySwapGain

            val wetMid = 0.5f * (rawWetL + rawWetR)
            val wetSide = 0.5f * (rawWetL - rawWetR) * (1.28f * currentSpread)
            val spreadWetL = (wetMid + wetSide) * currentWet
            val spreadWetR = (wetMid - wetSide) * currentWet

            val outL = dryL * currentDry + spreadWetL
            val outR = dryR * currentDry + spreadWetR

            val finalL = flushDenormal(dryL + (outL - dryL) * currentEnabledMix)
            val finalR = flushDenormal(dryR + (outR - dryR) * currentEnabledMix)

            interleavedStereo[idx] = if (finalL.isFinite()) finalL else dryL
            interleavedStereo[idx + 1] = if (finalR.isFinite()) finalR else dryR
            idx += 2
        }
    }

    /**
     * Convenience single-frame stereo processor writing result to [outStereo] (length >= 2).
     * Strictly zero heap allocations.
     */
    fun processStereo(inL: Float, inR: Float, outStereo: FloatArray) {
        if (outStereo.size < 2) return
        monoSampleScratch[0] = inL
        monoSampleScratch[1] = inR
        processBlockRange(monoSampleScratch, offsetFrames = 0, frameCount = 1)
        outStereo[0] = monoSampleScratch[0]
        outStereo[1] = monoSampleScratch[1]
    }

    /**
     * Planar stereo block overload (zero heap allocations via pre-allocated scratch chunking).
     */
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
        const val STEREO_WIDTH_DEFAULT_PCT = 130f

        const val MOD_DEPTH_MIN_PCT = 0f
        const val MOD_DEPTH_MAX_PCT = 100f
        const val MOD_DEPTH_DEFAULT_PCT = 40f

        const val MOD_RATE_MIN_HZ = 0.1f
        const val MOD_RATE_MAX_HZ = 2.0f
        const val MOD_RATE_DEFAULT_HZ = 0.67f

        private const val K_FDN_ORDER = 8
        private const val K_NUM_INPUT_DIFFUSERS = 4
        private const val K_NUM_EARLY_DIFFUSERS = 2
        private const val K_NUM_BLOOM_DIFFUSERS = 2
        private const val K_NUM_EARLY_TAPS = 8

        private const val K_FDN_CAPACITY_48K = 4096
        private const val K_DIFFUSER_CAPACITY_48K = 512
        private const val K_EARLY_DIFFUSER_CAPACITY_48K = 256
        private const val K_TANK_DIFFUSER_CAPACITY_48K = 512
        private const val K_EARLY_CAPACITY_48K = 8192

        private const val TWO_PI_D = 2.0 * PI
        private const val K_TWO_PI = 6.28318530717958647692f
        private const val K_INV_SQRT2 = 0.70710678118654752440f
        private const val K_FDN_NORM = 0.35355339f // 1 / sqrt(8)
        private const val K_MAX_SAFE_FEEDBACK = 0.962f
        private const val K_EARLY_NORM_SCALE = 0.56f
        private const val K_REVERB_SEND_HPF_HZ = 220.0f
        private const val K_VOCAL_POCKET_HZ = 2050.0f
        private const val K_VOCAL_POCKET_Q = 1.05f
        private const val K_TANK_DAMP_FILTER_HZ = 3600.0f
        private const val K_DC_BLOCK_COEFF = 0.995f
        private const val K_DC_BLOCK_NORM = 0.5f * (1.0f + K_DC_BLOCK_COEFF)
        private const val K_DENORMAL_THRESHOLD = 1.0e-20f
        private const val K_DENORMAL_THRESHOLD_D = 1.0e-24

        // Walsh-flat 8-channel bent sign vector
        private val K_WALSH_FLAT_SIGNS = floatArrayOf(
            1.0f, 1.0f, 1.0f, -1.0f,
            1.0f, 1.0f, -1.0f, 1.0f,
        )

        // 4-stage cascaded stereo input diffuser prime delays @ 48 kHz
        private val K_INPUT_DIFFUSER_LENGTHS_L_48K = floatArrayOf(89.0f, 137.0f, 211.0f, 317.0f)
        private val K_INPUT_DIFFUSER_LENGTHS_R_48K = floatArrayOf(97.0f, 149.0f, 227.0f, 331.0f)
        private val K_INPUT_DIFFUSER_WEIGHTS = floatArrayOf(1.05f, 1.00f, 0.94f, 0.86f)

        // 2-stage early reflection stereo scatterers @ 48 kHz
        private val K_EARLY_DIFFUSER_LENGTHS_L_48K = floatArrayOf(37.0f, 83.0f)
        private val K_EARLY_DIFFUSER_LENGTHS_R_48K = floatArrayOf(43.0f, 97.0f)

        // 2-stage bloom cross-cloud diffusers @ 48 kHz
        private val K_BLOOM_DIFFUSER_LENGTHS_L_48K = floatArrayOf(263.0f, 397.0f)
        private val K_BLOOM_DIFFUSER_LENGTHS_R_48K = floatArrayOf(281.0f, 419.0f)

        // 8 nested in-tank allpass diffuser lengths @ 48 kHz
        private val K_TANK_DIFFUSER_LENGTHS_48K = floatArrayOf(
            59.0f, 79.0f, 101.0f, 127.0f, 151.0f, 181.0f, 211.0f, 241.0f,
        )

        // 8 non-harmonic LFO rates (Hz)
        private val K_LFO_RATES_HZ = floatArrayOf(
            0.31f, 0.41f, 0.53f, 0.67f, 0.79f, 0.94f, 1.09f, 1.27f,
        )

        // Exact kAlgorithmProfiles copied verbatim from vis112/PlayFi-7 AudiaDSP/src/Reverb.cpp
        internal val K_ALGORITHM_PROFILES = arrayOf(
            // 0: StudioChamber ("Intimate Studio") - Room 36%, Decay 0.85 s, Damping 50%
            AlgorithmProfile(
                id = 0,
                name = "Intimate Studio",
                roomSizePercent = 36f,
                decaySeconds = 0.85f,
                dampingPercent = 50f,
                fdnLengths48k = floatArrayOf(673.0f, 797.0f, 929.0f, 1061.0f, 1201.0f, 1361.0f, 1511.0f, 1699.0f),
                earlyTimesMsL = floatArrayOf(4.7f, 8.1f, 11.9f, 15.8f, 19.7f, 23.9f, 28.1f, 32.7f),
                earlyTimesMsR = floatArrayOf(5.3f, 9.1f, 13.1f, 17.2f, 21.1f, 25.4f, 29.7f, 34.9f),
                earlyGains = floatArrayOf(0.34f, -0.28f, 0.24f, -0.21f, 0.18f, -0.15f, 0.12f, -0.09f),
                preDelayBaseMs = 5.5f,
                preDelaySpanMs = 18.0f,
                inputDiffCoeff = 0.54f,
                tankDiffCoeff = 0.36f,
                earlyDiffCoeff = 0.40f,
                givensAngle = 0.18f,
                hfDampScale = 1.00f,
                modDepthBase = 1.8f,
                bloomMix = 0.08f,
                earlyLevel = 0.64f,
                lateLevel = 0.60f,
                crossInject = 0.12f,
                defaultDepth = 0.38f,
                defaultDiffusion = 0.66f,
            ),
            // 1: AcousticWood ("Acoustic Wood") - Room 54%, Decay 1.40 s, Damping 54%
            AlgorithmProfile(
                id = 1,
                name = "Acoustic Wood",
                roomSizePercent = 54f,
                decaySeconds = 1.40f,
                dampingPercent = 54f,
                fdnLengths48k = floatArrayOf(821.0f, 967.0f, 1123.0f, 1297.0f, 1471.0f, 1663.0f, 1861.0f, 2179.0f),
                earlyTimesMsL = floatArrayOf(5.9f, 10.3f, 15.1f, 20.1f, 25.1f, 30.2f, 35.4f, 42.1f),
                earlyTimesMsR = floatArrayOf(6.7f, 11.5f, 16.3f, 21.6f, 26.8f, 31.9f, 37.3f, 44.5f),
                earlyGains = floatArrayOf(0.32f, -0.27f, 0.23f, -0.20f, 0.17f, -0.14f, 0.11f, -0.08f),
                preDelayBaseMs = 7.0f,
                preDelaySpanMs = 24.0f,
                inputDiffCoeff = 0.58f,
                tankDiffCoeff = 0.42f,
                earlyDiffCoeff = 0.44f,
                givensAngle = 0.26f,
                hfDampScale = 1.12f,
                modDepthBase = 3.2f,
                bloomMix = 0.16f,
                earlyLevel = 0.58f,
                lateLevel = 0.70f,
                crossInject = 0.16f,
                defaultDepth = 0.50f,
                defaultDiffusion = 0.74f,
            ),
            // 2: ConcertSanctuary ("Concert Stage") - Room 72%, Decay 2.10 s, Damping 40%
            AlgorithmProfile(
                id = 2,
                name = "Concert Stage",
                roomSizePercent = 72f,
                decaySeconds = 2.10f,
                dampingPercent = 40f,
                fdnLengths48k = floatArrayOf(1031.0f, 1217.0f, 1409.0f, 1627.0f, 1867.0f, 2111.0f, 2357.0f, 2741.0f),
                earlyTimesMsL = floatArrayOf(7.1f, 12.9f, 19.3f, 26.0f, 32.8f, 39.4f, 46.1f, 55.1f),
                earlyTimesMsR = floatArrayOf(8.3f, 14.4f, 21.0f, 27.8f, 34.6f, 41.5f, 48.3f, 57.7f),
                earlyGains = floatArrayOf(0.30f, -0.26f, 0.22f, -0.19f, 0.17f, -0.14f, 0.12f, -0.09f),
                preDelayBaseMs = 9.0f,
                preDelaySpanMs = 30.0f,
                inputDiffCoeff = 0.61f,
                tankDiffCoeff = 0.46f,
                earlyDiffCoeff = 0.48f,
                givensAngle = 0.30f,
                hfDampScale = 0.92f,
                modDepthBase = 4.4f,
                bloomMix = 0.24f,
                earlyLevel = 0.52f,
                lateLevel = 0.78f,
                crossInject = 0.20f,
                defaultDepth = 0.64f,
                defaultDiffusion = 0.80f,
            ),
            // 3: CathedralAir ("Cathedral Air") - Room 88%, Decay 3.10 s, Damping 28%
            AlgorithmProfile(
                id = 3,
                name = "Cathedral Air",
                roomSizePercent = 88f,
                decaySeconds = 3.10f,
                dampingPercent = 28f,
                fdnLengths48k = floatArrayOf(1279.0f, 1511.0f, 1777.0f, 2039.0f, 2293.0f, 2557.0f, 2833.0f, 3251.0f),
                earlyTimesMsL = floatArrayOf(9.1f, 16.3f, 24.1f, 31.8f, 39.7f, 47.9f, 55.7f, 66.3f),
                earlyTimesMsR = floatArrayOf(10.3f, 18.0f, 26.0f, 34.1f, 42.3f, 50.4f, 58.3f, 69.5f),
                earlyGains = floatArrayOf(0.25f, -0.23f, 0.20f, -0.18f, 0.16f, -0.14f, 0.11f, -0.09f),
                preDelayBaseMs = 12.0f,
                preDelaySpanMs = 36.0f,
                inputDiffCoeff = 0.64f,
                tankDiffCoeff = 0.50f,
                earlyDiffCoeff = 0.52f,
                givensAngle = 0.34f,
                hfDampScale = 0.72f,
                modDepthBase = 5.6f,
                bloomMix = 0.38f,
                earlyLevel = 0.42f,
                lateLevel = 0.86f,
                crossInject = 0.26f,
                defaultDepth = 0.76f,
                defaultDiffusion = 0.86f,
            ),
            // 4: CinematicHorizon ("Cinematic Horizon") - Room 92%, Decay 3.85 s, Damping 32%
            AlgorithmProfile(
                id = 4,
                name = "Cinematic Horizon",
                roomSizePercent = 92f,
                decaySeconds = 3.85f,
                dampingPercent = 32f,
                fdnLengths48k = floatArrayOf(1151.0f, 1409.0f, 1693.0f, 1951.0f, 2221.0f, 2503.0f, 2791.0f, 3229.0f),
                earlyTimesMsL = floatArrayOf(7.9f, 14.3f, 21.5f, 28.7f, 36.1f, 43.4f, 50.8f, 60.1f),
                earlyTimesMsR = floatArrayOf(9.1f, 15.8f, 23.2f, 30.5f, 37.9f, 45.3f, 52.6f, 62.5f),
                earlyGains = floatArrayOf(0.20f, -0.19f, 0.18f, -0.17f, 0.15f, -0.14f, 0.12f, -0.10f),
                preDelayBaseMs = 14.0f,
                preDelaySpanMs = 38.0f,
                inputDiffCoeff = 0.65f,
                tankDiffCoeff = 0.52f,
                earlyDiffCoeff = 0.55f,
                givensAngle = 0.40f,
                hfDampScale = 0.78f,
                modDepthBase = 6.8f,
                bloomMix = 0.58f,
                earlyLevel = 0.34f,
                lateLevel = 0.92f,
                crossInject = 0.32f,
                defaultDepth = 0.84f,
                defaultDiffusion = 0.90f,
            ),
            // 5: VelvetBloom ("Velvet Bloom") - Room 76%, Decay 2.75 s, Damping 34%
            AlgorithmProfile(
                id = 5,
                name = "Velvet Bloom",
                roomSizePercent = 76f,
                decaySeconds = 2.75f,
                dampingPercent = 34f,
                fdnLengths48k = floatArrayOf(977.0f, 1213.0f, 1453.0f, 1721.0f, 1999.0f, 2287.0f, 2593.0f, 3089.0f),
                earlyTimesMsL = floatArrayOf(6.7f, 12.1f, 18.5f, 25.2f, 32.3f, 39.5f, 46.9f, 57.1f),
                earlyTimesMsR = floatArrayOf(7.7f, 13.3f, 20.0f, 26.9f, 34.1f, 41.4f, 49.0f, 59.3f),
                earlyGains = floatArrayOf(0.15f, -0.15f, 0.15f, -0.15f, 0.14f, -0.13f, 0.12f, -0.10f),
                preDelayBaseMs = 10.0f,
                preDelaySpanMs = 32.0f,
                inputDiffCoeff = 0.68f,
                tankDiffCoeff = 0.54f,
                earlyDiffCoeff = 0.58f,
                givensAngle = 0.44f,
                hfDampScale = 0.80f,
                modDepthBase = 8.2f,
                bloomMix = 0.78f,
                earlyLevel = 0.24f,
                lateLevel = 0.96f,
                crossInject = 0.38f,
                defaultDepth = 0.90f,
                defaultDiffusion = 0.94f,
            ),
        )

        internal fun profileFor(algorithmId: Int): AlgorithmProfile =
            K_ALGORITHM_PROFILES[algorithmId.coerceIn(0, K_ALGORITHM_PROFILES.lastIndex)]

        private fun computeSmoothingCoeff(sampleRate: Double, timeMs: Double): Float {
            val safeRate = max(sampleRate, 1.0)
            val safeMs = max(timeMs, 0.1)
            val samples = (safeMs * 0.001) * safeRate
            return (1.0 - exp(-1.0 / samples)).toFloat()
        }

        private fun fastSoftBound(x: Float, knee: Float, ceiling: Float): Float {
            val absVal = abs(x)
            if (absVal <= knee) return x
            val sign = if (x >= 0.0f) 1.0f else -1.0f
            val span = max(ceiling - knee, 0.05f)
            val excess = absVal - knee
            return sign * (knee + span * (excess / (span + excess)))
        }

        private fun flushDenormal(x: Float): Float =
            if (abs(x) < K_DENORMAL_THRESHOLD) 0.0f else x

        private fun flushDenormalD(x: Double): Double =
            if (abs(x) < K_DENORMAL_THRESHOLD_D) 0.0 else x

        private fun sanitizeSample(x: Float): Float =
            if (x.isFinite()) flushDenormal(x) else 0.0f

        private fun sanitizeClamp(v: Float, lo: Float, hi: Float): Float =
            if (v.isFinite()) v.coerceIn(lo, hi) else lo

        private fun nextPow2Cap(minSamples: Int): Int {
            var cap = 1
            while (cap < minSamples) cap = cap shl 1
            return cap
        }
    }
}
