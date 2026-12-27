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
        val buffer = FloatArray(capacity)
        var delaySamples: Int = 64.coerceAtMost(capacity - 2)
        var index: Int = 0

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
        var b0 = 1.0
        var b1 = 0.0
        var b2 = 0.0
        var a1 = 0.0
        var a2 = 0.0
        val z1 = DoubleArray(2)
        val z2 = DoubleArray(2)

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
        var b0 = 0.0
        var b2 = 0.0
        var a1 = 0.0
        var a2 = 0.0
        val z1 = DoubleArray(2)
        val z2 = DoubleArray(2)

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
    private val earlyTapOff0L = IntArray(K_NUM_EARLY_TAPS)
    private val earlyTapFracL = FloatArray(K_NUM_EARLY_TAPS)
    private val earlyTapOff0R = IntArray(K_NUM_EARLY_TAPS)
    private val earlyTapFracR = FloatArray(K_NUM_EARLY_TAPS)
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
        val maxEarlyDelay = (earlyCapacity - 4).toFloat()
        for (t in 0 until K_NUM_EARLY_TAPS) {
            val tl = targetEarlyTapsL[t]
            val tr = targetEarlyTapsR[t]
            currentEarlyTapsL[t] = tl
            currentEarlyTapsR[t] = tr
            currentEarlyGains[t] = targetEarlyGains[t]
            val safeL = tl.coerceIn(2.0f, maxEarlyDelay)
            val d0L = safeL.toInt()
            earlyTapOff0L[t] = (earlyCapacity - d0L) and earlyMask
            earlyTapFracL[t] = safeL - d0L.toFloat()
            val safeR = tr.coerceIn(2.0f, maxEarlyDelay)
            val d0R = safeR.toInt()
            earlyTapOff0R[t] = (earlyCapacity - d0R) and earlyMask
            earlyTapFracR[t] = safeR - d0R.toFloat()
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

    private fun isAllParamsSettled(): Boolean {
        if (pendingGeometrySwap || geometrySwapGain < 1.0f) return false
        if (abs(targetEnabledMix - currentEnabledMix) > 1.0e-5f) return false
        if (abs(targetWet - currentWet) > 1.0e-5f) return false
        if (abs(targetDry - currentDry) > 1.0e-5f) return false
        if (abs(targetSpread - currentSpread) > 1.0e-5f) return false
        if (abs(targetDamping - currentDamping) > 1.0e-5f) return false
        if (abs(targetDistance - currentDistance) > 1.0e-5f) return false
        if (abs(targetDepth - currentDepth) > 1.0e-5f) return false
        if (abs(targetDiffusion - currentDiffusion) > 1.0e-5f) return false
        if (abs(targetPreDelaySamples - currentPreDelaySamples) > 1.0e-3f) return false
        if (abs(targetHfDampScale - currentHfDampScale) > 1.0e-5f) return false
        if (abs(targetInputDiffCoeff - currentInputDiffCoeff) > 1.0e-5f) return false
        if (abs(targetTankDiffCoeff - currentTankDiffCoeff) > 1.0e-5f) return false
        if (abs(targetEarlyDiffCoeff - currentEarlyDiffCoeff) > 1.0e-5f) return false
        if (abs(targetGivensAngle - currentGivensAngle) > 1.0e-5f) return false
        if (abs(targetBloomMix - currentBloomMix) > 1.0e-5f) return false
        if (abs(targetEarlyLevel - currentEarlyLevel) > 1.0e-5f) return false
        if (abs(targetLateLevel - currentLateLevel) > 1.0e-5f) return false
        if (abs(targetCrossInject - currentCrossInject) > 1.0e-5f) return false
        if (abs(targetFdnModDepth - currentFdnModDepth) > 1.0e-5f) return false
        if (abs(targetTankDrive - currentTankDrive) > 1.0e-5f) return false
        for (c in 0 until K_FDN_ORDER) {
            if (abs(targetFdnFeedback[c] - currentFdnFeedback[c]) > 1.0e-5f) return false
        }
        return true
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

        if (targetEnabledMix >= 1.0f && isAllParamsSettled()) {
            processBlockSteady(interleavedStereo, offsetFrames, safeFrames)
        } else {
            processBlockRamping(interleavedStereo, offsetFrames, safeFrames)
        }
    }

    /**
     * Register-hoisted, fully inlined steady-state fast path.
     * Bit-for-bit faithful to the original PlayFi-7 8-channel modulated FDN reverb
     * while eliminating per-sample smoothing, redundant constant math, method-call
     * overhead, scratch-array traffic, and 2D array double-dereferencing.
     */
    private fun processBlockSteady(
        interleavedStereo: FloatArray,
        offsetFrames: Int,
        safeFrames: Int,
    ) {
        // Snap exact target values once per block
        currentEnabledMix = 1.0f
        val wet = targetWet; currentWet = wet
        val dry = targetDry; currentDry = dry
        val spread = targetSpread; currentSpread = spread
        val damping = targetDamping; currentDamping = damping
        val distance = targetDistance; currentDistance = distance
        val depth = targetDepth; currentDepth = depth
        val diffusion = targetDiffusion; currentDiffusion = diffusion
        val preDelay = targetPreDelaySamples; currentPreDelaySamples = preDelay
        val hfDampScale = targetHfDampScale; currentHfDampScale = hfDampScale
        val inputDiffCBase = targetInputDiffCoeff; currentInputDiffCoeff = inputDiffCBase
        val tankDiffC = targetTankDiffCoeff; currentTankDiffCoeff = tankDiffC
        val earlyDiffC = targetEarlyDiffCoeff; currentEarlyDiffCoeff = earlyDiffC
        val givensAngle = targetGivensAngle; currentGivensAngle = givensAngle
        if (cachedGivensAngle != givensAngle) {
            cachedGivensAngle = givensAngle
            cachedGivensCos = cos(givensAngle)
            cachedGivensSin = sin(givensAngle)
        }
        val bloomMix = targetBloomMix; currentBloomMix = bloomMix
        val earlyLevel = targetEarlyLevel; currentEarlyLevel = earlyLevel
        val lateLevel = targetLateLevel; currentLateLevel = lateLevel
        val crossInject = targetCrossInject; currentCrossInject = crossInject
        val modDepth = targetFdnModDepth; currentFdnModDepth = modDepth
        val tankDrive = targetTankDrive; currentTankDrive = tankDrive
        for (c in 0 until K_FDN_ORDER) {
            currentFdnFeedback[c] = targetFdnFeedback[c]
        }

        // Precompute loop-invariant block constants
        val pocketDip = 0.28f * depth
        val inputLpAlpha = (0.08f + 0.44f * distance + 0.20f * damping * hfDampScale).coerceIn(0.06f, 0.78f)
        val oneMinusLp = 1.0f - inputLpAlpha
        val sendWidth = 0.15f + 0.85f * spread
        val inputDiffC0 = (inputDiffCBase * K_INPUT_DIFFUSER_WEIGHTS[0]).coerceIn(0.12f, 0.72f)
        val inputDiffC1 = (inputDiffCBase * K_INPUT_DIFFUSER_WEIGHTS[1]).coerceIn(0.12f, 0.72f)
        val inputDiffC2 = (inputDiffCBase * K_INPUT_DIFFUSER_WEIGHTS[2]).coerceIn(0.12f, 0.72f)
        val inputDiffC3 = (inputDiffCBase * K_INPUT_DIFFUSER_WEIGHTS[3]).coerceIn(0.12f, 0.72f)
        val bloomDiffC0 = (0.38f + 0.24f * diffusion).coerceIn(0.30f, 0.64f)
        val bloomDiffC1 = (0.34f + 0.22f * diffusion).coerceIn(0.26f, 0.58f)
        val effBloomMix = (bloomMix * (0.30f + 1.05f * depth)).coerceIn(0.0f, 0.92f)
        val dampAlpha = tankDampAlpha
        val oneMinusDamp = oneMinusDampAlpha
        val baseDampMix = damping * hfDampScale
        val lineDamp0 = (baseDampMix * 0.820f).coerceIn(0.02f, 0.90f)
        val lineDamp1 = (baseDampMix * 0.865f).coerceIn(0.02f, 0.90f)
        val lineDamp2 = (baseDampMix * 0.910f).coerceIn(0.02f, 0.90f)
        val lineDamp3 = (baseDampMix * 0.955f).coerceIn(0.02f, 0.90f)
        val lineDamp4 = (baseDampMix * 1.000f).coerceIn(0.02f, 0.90f)
        val lineDamp5 = (baseDampMix * 1.045f).coerceIn(0.02f, 0.90f)
        val lineDamp6 = (baseDampMix * 1.090f).coerceIn(0.02f, 0.90f)
        val lineDamp7 = (baseDampMix * 1.135f).coerceIn(0.02f, 0.90f)
        val cosG = cachedGivensCos
        val sinG = cachedGivensSin
        val effCrossInject = (crossInject * (0.55f + 0.65f * depth)).coerceIn(0.0f, 0.55f)
        val depthErScale = 1.08f - 0.24f * depth
        val depthLateScale = 0.56f + 0.74f * depth
        val depthGain = 0.76f + 0.44f * depth
        val erWeight = earlyLevel * (1.26f - 0.60f * distance) * depthErScale
        val lateWeight = lateLevel * (0.68f + 0.62f * distance) * depthLateScale
        val wetSpreadFactor = 1.28f * spread

        // Precompute early reflection & pre-delay offsets
        val eBufL = earlyBufferL
        val eBufR = earlyBufferR
        val eCap = earlyCapacity
        val eMask = earlyMask
        val fCap = fdnCapacity
        val fMask = fdnMask
        val maxFdnDelay = (fCap - 4).toFloat()
        val safePre = preDelay.coerceIn(2.0f, (eCap - 4).toFloat())
        val preD0 = safePre.toInt()
        val preOff0 = (eCap - preD0) and eMask
        val preFrac = safePre - preD0.toFloat()

        val eOffL0 = earlyTapOff0L[0]; val eOffL1 = earlyTapOff0L[1]
        val eOffL2 = earlyTapOff0L[2]; val eOffL3 = earlyTapOff0L[3]
        val eOffL4 = earlyTapOff0L[4]; val eOffL5 = earlyTapOff0L[5]
        val eOffL6 = earlyTapOff0L[6]; val eOffL7 = earlyTapOff0L[7]
        val eFrL0 = earlyTapFracL[0]; val eFrL1 = earlyTapFracL[1]
        val eFrL2 = earlyTapFracL[2]; val eFrL3 = earlyTapFracL[3]
        val eFrL4 = earlyTapFracL[4]; val eFrL5 = earlyTapFracL[5]
        val eFrL6 = earlyTapFracL[6]; val eFrL7 = earlyTapFracL[7]

        val eOffR0 = earlyTapOff0R[0]; val eOffR1 = earlyTapOff0R[1]
        val eOffR2 = earlyTapOff0R[2]; val eOffR3 = earlyTapOff0R[3]
        val eOffR4 = earlyTapOff0R[4]; val eOffR5 = earlyTapOff0R[5]
        val eOffR6 = earlyTapOff0R[6]; val eOffR7 = earlyTapOff0R[7]
        val eFrR0 = earlyTapFracR[0]; val eFrR1 = earlyTapFracR[1]
        val eFrR2 = earlyTapFracR[2]; val eFrR3 = earlyTapFracR[3]
        val eFrR4 = earlyTapFracR[4]; val eFrR5 = earlyTapFracR[5]
        val eFrR6 = earlyTapFracR[6]; val eFrR7 = earlyTapFracR[7]

        val eg0 = currentEarlyGains[0]; val eg1 = currentEarlyGains[1]
        val eg2 = currentEarlyGains[2]; val eg3 = currentEarlyGains[3]
        val eg4 = currentEarlyGains[4]; val eg5 = currentEarlyGains[5]
        val eg6 = currentEarlyGains[6]; val eg7 = currentEarlyGains[7]

        // Hoist wet-send biquads & LPF states
        val hpfB0 = inputHpf.b0; val hpfB1 = inputHpf.b1; val hpfB2 = inputHpf.b2
        val hpfA1 = inputHpf.a1; val hpfA2 = inputHpf.a2
        var hpfZ1L = inputHpf.z1[0]; var hpfZ2L = inputHpf.z2[0]
        var hpfZ1R = inputHpf.z1[1]; var hpfZ2R = inputHpf.z2[1]

        val bpB0 = vocalPresenceTap.b0; val bpB2 = vocalPresenceTap.b2
        val bpA1 = vocalPresenceTap.a1; val bpA2 = vocalPresenceTap.a2
        var bpZ1L = vocalPresenceTap.z1[0]; var bpZ2L = vocalPresenceTap.z2[0]
        var bpZ1R = vocalPresenceTap.z1[1]; var bpZ2R = vocalPresenceTap.z2[1]

        var lpStL = inputLpState[0]
        var lpStR = inputLpState[1]
        var eWrite = earlyWriteIdx
        var bStL = bloomStateL
        var bStR = bloomStateR

        // Hoist 2-stage early diffusers
        val edL0 = earlyDiffusersL[0]; val edL0b = edL0.buffer; val edL0len = edL0.delaySamples; var edL0i = edL0.index
        val edL1 = earlyDiffusersL[1]; val edL1b = edL1.buffer; val edL1len = edL1.delaySamples; var edL1i = edL1.index
        val edR0 = earlyDiffusersR[0]; val edR0b = edR0.buffer; val edR0len = edR0.delaySamples; var edR0i = edR0.index
        val edR1 = earlyDiffusersR[1]; val edR1b = edR1.buffer; val edR1len = edR1.delaySamples; var edR1i = edR1.index

        // Hoist 4-stage input diffusers
        val idL0 = inputDiffusersL[0]; val idL0b = idL0.buffer; val idL0len = idL0.delaySamples; var idL0i = idL0.index
        val idL1 = inputDiffusersL[1]; val idL1b = idL1.buffer; val idL1len = idL1.delaySamples; var idL1i = idL1.index
        val idL2 = inputDiffusersL[2]; val idL2b = idL2.buffer; val idL2len = idL2.delaySamples; var idL2i = idL2.index
        val idL3 = inputDiffusersL[3]; val idL3b = idL3.buffer; val idL3len = idL3.delaySamples; var idL3i = idL3.index
        val idR0 = inputDiffusersR[0]; val idR0b = idR0.buffer; val idR0len = idR0.delaySamples; var idR0i = idR0.index
        val idR1 = inputDiffusersR[1]; val idR1b = idR1.buffer; val idR1len = idR1.delaySamples; var idR1i = idR1.index
        val idR2 = inputDiffusersR[2]; val idR2b = idR2.buffer; val idR2len = idR2.delaySamples; var idR2i = idR2.index
        val idR3 = inputDiffusersR[3]; val idR3b = idR3.buffer; val idR3len = idR3.delaySamples; var idR3i = idR3.index

        // Hoist 2-stage bloom diffusers
        val bdL0 = bloomDiffusersL[0]; val bdL0b = bdL0.buffer; val bdL0len = bdL0.delaySamples; var bdL0i = bdL0.index
        val bdL1 = bloomDiffusersL[1]; val bdL1b = bdL1.buffer; val bdL1len = bdL1.delaySamples; var bdL1i = bdL1.index
        val bdR0 = bloomDiffusersR[0]; val bdR0b = bdR0.buffer; val bdR0len = bdR0.delaySamples; var bdR0i = bdR0.index
        val bdR1 = bloomDiffusersR[1]; val bdR1b = bdR1.buffer; val bdR1len = bdR1.delaySamples; var bdR1i = bdR1.index

        // Hoist 8 nested tank diffusers
        val td0 = tankDiffusers[0]; val td0b = td0.buffer; val td0len = td0.delaySamples; var td0i = td0.index
        val td1 = tankDiffusers[1]; val td1b = td1.buffer; val td1len = td1.delaySamples; var td1i = td1.index
        val td2 = tankDiffusers[2]; val td2b = td2.buffer; val td2len = td2.delaySamples; var td2i = td2.index
        val td3 = tankDiffusers[3]; val td3b = td3.buffer; val td3len = td3.delaySamples; var td3i = td3.index
        val td4 = tankDiffusers[4]; val td4b = td4.buffer; val td4len = td4.delaySamples; var td4i = td4.index
        val td5 = tankDiffusers[5]; val td5b = td5.buffer; val td5len = td5.delaySamples; var td5i = td5.index
        val td6 = tankDiffusers[6]; val td6b = td6.buffer; val td6len = td6.delaySamples; var td6i = td6.index
        val td7 = tankDiffusers[7]; val td7b = td7.buffer; val td7len = td7.delaySamples; var td7i = td7.index

        // Hoist 8 FDN lines, write indices, lengths, feedbacks, filters, and LFO oscillators
        val fL0 = fdnLines[0]; val fL1 = fdnLines[1]; val fL2 = fdnLines[2]; val fL3 = fdnLines[3]
        val fL4 = fdnLines[4]; val fL5 = fdnLines[5]; val fL6 = fdnLines[6]; val fL7 = fdnLines[7]
        var fW0 = fdnWriteIdx[0]; var fW1 = fdnWriteIdx[1]; var fW2 = fdnWriteIdx[2]; var fW3 = fdnWriteIdx[3]
        var fW4 = fdnWriteIdx[4]; var fW5 = fdnWriteIdx[5]; var fW6 = fdnWriteIdx[6]; var fW7 = fdnWriteIdx[7]
        val len0 = currentFdnLengths[0]; val len1 = currentFdnLengths[1]
        val len2 = currentFdnLengths[2]; val len3 = currentFdnLengths[3]
        val len4 = currentFdnLengths[4]; val len5 = currentFdnLengths[5]
        val len6 = currentFdnLengths[6]; val len7 = currentFdnLengths[7]
        val fb0 = currentFdnFeedback[0]; val fb1 = currentFdnFeedback[1]
        val fb2 = currentFdnFeedback[2]; val fb3 = currentFdnFeedback[3]
        val fb4 = currentFdnFeedback[4]; val fb5 = currentFdnFeedback[5]
        val fb6 = currentFdnFeedback[6]; val fb7 = currentFdnFeedback[7]
        var dm0 = fdnDampState[0]; var dm1 = fdnDampState[1]; var dm2 = fdnDampState[2]; var dm3 = fdnDampState[3]
        var dm4 = fdnDampState[4]; var dm5 = fdnDampState[5]; var dm6 = fdnDampState[6]; var dm7 = fdnDampState[7]
        var dx0 = fdnDcStateX[0]; var dx1 = fdnDcStateX[1]; var dx2 = fdnDcStateX[2]; var dx3 = fdnDcStateX[3]
        var dx4 = fdnDcStateX[4]; var dx5 = fdnDcStateX[5]; var dx6 = fdnDcStateX[6]; var dx7 = fdnDcStateX[7]
        var dy0 = fdnDcStateY[0]; var dy1 = fdnDcStateY[1]; var dy2 = fdnDcStateY[2]; var dy3 = fdnDcStateY[3]
        var dy4 = fdnDcStateY[4]; var dy5 = fdnDcStateY[5]; var dy6 = fdnDcStateY[6]; var dy7 = fdnDcStateY[7]
        var lc0 = fdnLfoCos[0]; var lc1 = fdnLfoCos[1]; var lc2 = fdnLfoCos[2]; var lc3 = fdnLfoCos[3]
        var lc4 = fdnLfoCos[4]; var lc5 = fdnLfoCos[5]; var lc6 = fdnLfoCos[6]; var lc7 = fdnLfoCos[7]
        var ls0 = fdnLfoSin[0]; var ls1 = fdnLfoSin[1]; var ls2 = fdnLfoSin[2]; var ls3 = fdnLfoSin[3]
        var ls4 = fdnLfoSin[4]; var ls5 = fdnLfoSin[5]; var ls6 = fdnLfoSin[6]; var ls7 = fdnLfoSin[7]
        val sc0 = fdnLfoStepCos[0]; val sc1 = fdnLfoStepCos[1]; val sc2 = fdnLfoStepCos[2]; val sc3 = fdnLfoStepCos[3]
        val sc4 = fdnLfoStepCos[4]; val sc5 = fdnLfoStepCos[5]; val sc6 = fdnLfoStepCos[6]; val sc7 = fdnLfoStepCos[7]
        val ss0 = fdnLfoStepSin[0]; val ss1 = fdnLfoStepSin[1]; val ss2 = fdnLfoStepSin[2]; val ss3 = fdnLfoStepSin[3]
        val ss4 = fdnLfoStepSin[4]; val ss5 = fdnLfoStepSin[5]; val ss6 = fdnLfoStepSin[6]; val ss7 = fdnLfoStepSin[7]

        var idx = offsetFrames * 2
        var remaining = safeFrames
        var renormCtr = lfoRenormCounter

        while (remaining > 0) {
            // Renormalize LFO quadrature oscillators every 256 samples outside the inner loop
            if ((renormCtr and 255) == 0) {
                var n2 = lc0 * lc0 + ls0 * ls0
                if (n2 > 1.0e-6f && n2.isFinite()) { val inv = 1.0f / sqrt(n2); lc0 *= inv; ls0 *= inv } else { lc0 = 1f; ls0 = 0f }
                n2 = lc1 * lc1 + ls1 * ls1
                if (n2 > 1.0e-6f && n2.isFinite()) { val inv = 1.0f / sqrt(n2); lc1 *= inv; ls1 *= inv } else { lc1 = 1f; ls1 = 0f }
                n2 = lc2 * lc2 + ls2 * ls2
                if (n2 > 1.0e-6f && n2.isFinite()) { val inv = 1.0f / sqrt(n2); lc2 *= inv; ls2 *= inv } else { lc2 = 1f; ls2 = 0f }
                n2 = lc3 * lc3 + ls3 * ls3
                if (n2 > 1.0e-6f && n2.isFinite()) { val inv = 1.0f / sqrt(n2); lc3 *= inv; ls3 *= inv } else { lc3 = 1f; ls3 = 0f }
                n2 = lc4 * lc4 + ls4 * ls4
                if (n2 > 1.0e-6f && n2.isFinite()) { val inv = 1.0f / sqrt(n2); lc4 *= inv; ls4 *= inv } else { lc4 = 1f; ls4 = 0f }
                n2 = lc5 * lc5 + ls5 * ls5
                if (n2 > 1.0e-6f && n2.isFinite()) { val inv = 1.0f / sqrt(n2); lc5 *= inv; ls5 *= inv } else { lc5 = 1f; ls5 = 0f }
                n2 = lc6 * lc6 + ls6 * ls6
                if (n2 > 1.0e-6f && n2.isFinite()) { val inv = 1.0f / sqrt(n2); lc6 *= inv; ls6 *= inv } else { lc6 = 1f; ls6 = 0f }
                n2 = lc7 * lc7 + ls7 * ls7
                if (n2 > 1.0e-6f && n2.isFinite()) { val inv = 1.0f / sqrt(n2); lc7 *= inv; ls7 *= inv } else { lc7 = 1f; ls7 = 0f }
            }
            val chunk = min(remaining, 256 - (renormCtr and 255))
            renormCtr = (renormCtr + chunk) and 0x7FFF
            remaining -= chunk

            var n = 0
            while (n < chunk) {
                val rawL = interleavedStereo[idx]
                val rawR = interleavedStereo[idx + 1]
                val dryL = if (rawL.isFinite()) { if (abs(rawL) < K_DENORMAL_THRESHOLD) 0f else rawL } else 0f
                val dryR = if (rawR.isFinite()) { if (abs(rawR) < K_DENORMAL_THRESHOLD) 0f else rawR } else 0f

                // 1. Wet send conditioning: 220 Hz RBJ HPF -> 2.05 kHz vocal pocket -> soft bound -> air LPF
                val xL = dryL.toDouble()
                val hYL = hpfB0 * xL + hpfZ1L
                val hpL: Float
                if (hYL.isFinite()) {
                    var nz1 = hpfB1 * xL - hpfA1 * hYL + hpfZ2L
                    if (abs(nz1) < K_DENORMAL_THRESHOLD_D) nz1 = 0.0
                    hpfZ1L = nz1
                    var nz2 = hpfB2 * xL - hpfA2 * hYL
                    if (abs(nz2) < K_DENORMAL_THRESHOLD_D) nz2 = 0.0
                    hpfZ2L = nz2
                    val f = hYL.toFloat()
                    hpL = if (abs(f) < K_DENORMAL_THRESHOLD) 0f else f
                } else {
                    hpfZ1L = 0.0; hpfZ2L = 0.0; hpL = dryL
                }

                val xR = dryR.toDouble()
                val hYR = hpfB0 * xR + hpfZ1R
                val hpR: Float
                if (hYR.isFinite()) {
                    var nz1 = hpfB1 * xR - hpfA1 * hYR + hpfZ2R
                    if (abs(nz1) < K_DENORMAL_THRESHOLD_D) nz1 = 0.0
                    hpfZ1R = nz1
                    var nz2 = hpfB2 * xR - hpfA2 * hYR
                    if (abs(nz2) < K_DENORMAL_THRESHOLD_D) nz2 = 0.0
                    hpfZ2R = nz2
                    val f = hYR.toFloat()
                    hpR = if (abs(f) < K_DENORMAL_THRESHOLD) 0f else f
                } else {
                    hpfZ1R = 0.0; hpfZ2R = 0.0; hpR = dryR
                }

                val bxL = hpL.toDouble()
                val bYL = bpB0 * bxL + bpZ1L
                val bpL: Float
                if (bYL.isFinite()) {
                    var nz1 = -bpA1 * bYL + bpZ2L
                    if (abs(nz1) < K_DENORMAL_THRESHOLD_D) nz1 = 0.0
                    bpZ1L = nz1
                    var nz2 = bpB2 * bxL - bpA2 * bYL
                    if (abs(nz2) < K_DENORMAL_THRESHOLD_D) nz2 = 0.0
                    bpZ2L = nz2
                    val f = bYL.toFloat()
                    bpL = if (abs(f) < K_DENORMAL_THRESHOLD) 0f else f
                } else {
                    bpZ1L = 0.0; bpZ2L = 0.0; bpL = 0f
                }

                val bxR = hpR.toDouble()
                val bYR = bpB0 * bxR + bpZ1R
                val bpR: Float
                if (bYR.isFinite()) {
                    var nz1 = -bpA1 * bYR + bpZ2R
                    if (abs(nz1) < K_DENORMAL_THRESHOLD_D) nz1 = 0.0
                    bpZ1R = nz1
                    var nz2 = bpB2 * bxR - bpA2 * bYR
                    if (abs(nz2) < K_DENORMAL_THRESHOLD_D) nz2 = 0.0
                    bpZ2R = nz2
                    val f = bYR.toFloat()
                    bpR = if (abs(f) < K_DENORMAL_THRESHOLD) 0f else f
                } else {
                    bpZ1R = 0.0; bpZ2R = 0.0; bpR = 0f
                }

                val pL = hpL - bpL * pocketDip
                val apL = abs(pL)
                val safeHpL = if (apL <= 0.85f) pL else {
                    val ex = apL - 0.85f
                    val b = 0.85f + 0.35f * (ex / (0.35f + ex))
                    if (pL >= 0f) b else -b
                }
                val pR = hpR - bpR * pocketDip
                val apR = abs(pR)
                val safeHpR = if (apR <= 0.85f) pR else {
                    val ex = apR - 0.85f
                    val b = 0.85f + 0.35f * (ex / (0.35f + ex))
                    if (pR >= 0f) b else -b
                }

                var nl = safeHpL * oneMinusLp + lpStL * inputLpAlpha
                if (abs(nl) < K_DENORMAL_THRESHOLD) nl = 0f
                lpStL = nl
                var nr = safeHpR * oneMinusLp + lpStR * inputLpAlpha
                if (abs(nr) < K_DENORMAL_THRESHOLD) nr = 0f
                lpStR = nr

                val monoSend = 0.5f * (nl + nr)
                var sendL = monoSend + (nl - monoSend) * sendWidth
                if (abs(sendL) < K_DENORMAL_THRESHOLD) sendL = 0f
                var sendR = monoSend + (nr - monoSend) * sendWidth
                if (abs(sendR) < K_DENORMAL_THRESHOLD) sendR = 0f

                // 2. Write early reflection / pre-delay buffers
                eBufL[eWrite] = sendL
                eBufR[eWrite] = sendR

                // 3. 8-tap stereo early reflections (precomputed offsets) -> 2-stage early all-pass
                var k0 = (eWrite + eOffL0) and eMask; var s0 = eBufL[k0]
                var erRawL = (s0 + (eBufL[(k0 - 1) and eMask] - s0) * eFrL0) * eg0
                k0 = (eWrite + eOffL1) and eMask; s0 = eBufL[k0]
                erRawL += (s0 + (eBufL[(k0 - 1) and eMask] - s0) * eFrL1) * eg1
                k0 = (eWrite + eOffL2) and eMask; s0 = eBufL[k0]
                erRawL += (s0 + (eBufL[(k0 - 1) and eMask] - s0) * eFrL2) * eg2
                k0 = (eWrite + eOffL3) and eMask; s0 = eBufL[k0]
                erRawL += (s0 + (eBufL[(k0 - 1) and eMask] - s0) * eFrL3) * eg3
                k0 = (eWrite + eOffL4) and eMask; s0 = eBufL[k0]
                erRawL += (s0 + (eBufL[(k0 - 1) and eMask] - s0) * eFrL4) * eg4
                k0 = (eWrite + eOffL5) and eMask; s0 = eBufL[k0]
                erRawL += (s0 + (eBufL[(k0 - 1) and eMask] - s0) * eFrL5) * eg5
                k0 = (eWrite + eOffL6) and eMask; s0 = eBufL[k0]
                erRawL += (s0 + (eBufL[(k0 - 1) and eMask] - s0) * eFrL6) * eg6
                k0 = (eWrite + eOffL7) and eMask; s0 = eBufL[k0]
                erRawL += (s0 + (eBufL[(k0 - 1) and eMask] - s0) * eFrL7) * eg7

                k0 = (eWrite + eOffR0) and eMask; s0 = eBufR[k0]
                var erRawR = (s0 + (eBufR[(k0 - 1) and eMask] - s0) * eFrR0) * eg0
                k0 = (eWrite + eOffR1) and eMask; s0 = eBufR[k0]
                erRawR += (s0 + (eBufR[(k0 - 1) and eMask] - s0) * eFrR1) * eg1
                k0 = (eWrite + eOffR2) and eMask; s0 = eBufR[k0]
                erRawR += (s0 + (eBufR[(k0 - 1) and eMask] - s0) * eFrR2) * eg2
                k0 = (eWrite + eOffR3) and eMask; s0 = eBufR[k0]
                erRawR += (s0 + (eBufR[(k0 - 1) and eMask] - s0) * eFrR3) * eg3
                k0 = (eWrite + eOffR4) and eMask; s0 = eBufR[k0]
                erRawR += (s0 + (eBufR[(k0 - 1) and eMask] - s0) * eFrR4) * eg4
                k0 = (eWrite + eOffR5) and eMask; s0 = eBufR[k0]
                erRawR += (s0 + (eBufR[(k0 - 1) and eMask] - s0) * eFrR5) * eg5
                k0 = (eWrite + eOffR6) and eMask; s0 = eBufR[k0]
                erRawR += (s0 + (eBufR[(k0 - 1) and eMask] - s0) * eFrR6) * eg6
                k0 = (eWrite + eOffR7) and eMask; s0 = eBufR[k0]
                erRawR += (s0 + (eBufR[(k0 - 1) and eMask] - s0) * eFrR7) * eg7

                var erL = erRawL * K_EARLY_NORM_SCALE
                var erR = erRawR * K_EARLY_NORM_SCALE

                var dd = edL0b[edL0i]; var vn = erL + dd * earlyDiffC
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                edL0b[edL0i] = vn; if (++edL0i >= edL0len) edL0i = 0
                erL = dd - vn * earlyDiffC; if (abs(erL) < K_DENORMAL_THRESHOLD) erL = 0f

                dd = edL1b[edL1i]; vn = erL + dd * earlyDiffC
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                edL1b[edL1i] = vn; if (++edL1i >= edL1len) edL1i = 0
                erL = dd - vn * earlyDiffC; if (abs(erL) < K_DENORMAL_THRESHOLD) erL = 0f

                dd = edR0b[edR0i]; vn = erR + dd * earlyDiffC
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                edR0b[edR0i] = vn; if (++edR0i >= edR0len) edR0i = 0
                erR = dd - vn * earlyDiffC; if (abs(erR) < K_DENORMAL_THRESHOLD) erR = 0f

                dd = edR1b[edR1i]; vn = erR + dd * earlyDiffC
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                edR1b[edR1i] = vn; if (++edR1i >= edR1len) edR1i = 0
                erR = dd - vn * earlyDiffC; if (abs(erR) < K_DENORMAL_THRESHOLD) erR = 0f

                // 4. Pre-delayed feed -> 4-stage cascaded stereo input all-pass diffusers
                k0 = (eWrite + preOff0) and eMask
                val k1 = (k0 - 1) and eMask
                s0 = eBufL[k0]
                var diffL = (s0 + (eBufL[k1] - s0) * preFrac) * tankDrive
                s0 = eBufR[k0]
                var diffR = (s0 + (eBufR[k1] - s0) * preFrac) * tankDrive
                eWrite = (eWrite + 1) and eMask

                dd = idL0b[idL0i]; vn = diffL + dd * inputDiffC0
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                idL0b[idL0i] = vn; if (++idL0i >= idL0len) idL0i = 0
                diffL = dd - vn * inputDiffC0; if (abs(diffL) < K_DENORMAL_THRESHOLD) diffL = 0f

                dd = idL1b[idL1i]; vn = diffL + dd * inputDiffC1
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                idL1b[idL1i] = vn; if (++idL1i >= idL1len) idL1i = 0
                diffL = dd - vn * inputDiffC1; if (abs(diffL) < K_DENORMAL_THRESHOLD) diffL = 0f

                dd = idL2b[idL2i]; vn = diffL + dd * inputDiffC2
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                idL2b[idL2i] = vn; if (++idL2i >= idL2len) idL2i = 0
                diffL = dd - vn * inputDiffC2; if (abs(diffL) < K_DENORMAL_THRESHOLD) diffL = 0f

                dd = idL3b[idL3i]; vn = diffL + dd * inputDiffC3
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                idL3b[idL3i] = vn; if (++idL3i >= idL3len) idL3i = 0
                diffL = dd - vn * inputDiffC3; if (abs(diffL) < K_DENORMAL_THRESHOLD) diffL = 0f

                dd = idR0b[idR0i]; vn = diffR + dd * inputDiffC0
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                idR0b[idR0i] = vn; if (++idR0i >= idR0len) idR0i = 0
                diffR = dd - vn * inputDiffC0; if (abs(diffR) < K_DENORMAL_THRESHOLD) diffR = 0f

                dd = idR1b[idR1i]; vn = diffR + dd * inputDiffC1
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                idR1b[idR1i] = vn; if (++idR1i >= idR1len) idR1i = 0
                diffR = dd - vn * inputDiffC1; if (abs(diffR) < K_DENORMAL_THRESHOLD) diffR = 0f

                dd = idR2b[idR2i]; vn = diffR + dd * inputDiffC2
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                idR2b[idR2i] = vn; if (++idR2i >= idR2len) idR2i = 0
                diffR = dd - vn * inputDiffC2; if (abs(diffR) < K_DENORMAL_THRESHOLD) diffR = 0f

                dd = idR3b[idR3i]; vn = diffR + dd * inputDiffC3
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                idR3b[idR3i] = vn; if (++idR3i >= idR3len) idR3i = 0
                diffR = dd - vn * inputDiffC3; if (abs(diffR) < K_DENORMAL_THRESHOLD) diffR = 0f

                // Cross-coupled 2-stage bloom diffuser driven dynamically by Depth
                dd = bdL0b[bdL0i]; vn = (diffL + 0.30f * bStR) + dd * bloomDiffC0
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                bdL0b[bdL0i] = vn; if (++bdL0i >= bdL0len) bdL0i = 0
                var bloomL = dd - vn * bloomDiffC0; if (abs(bloomL) < K_DENORMAL_THRESHOLD) bloomL = 0f

                dd = bdL1b[bdL1i]; vn = bloomL + dd * bloomDiffC1
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                bdL1b[bdL1i] = vn; if (++bdL1i >= bdL1len) bdL1i = 0
                bloomL = dd - vn * bloomDiffC1; if (abs(bloomL) < K_DENORMAL_THRESHOLD) bloomL = 0f

                dd = bdR0b[bdR0i]; vn = (diffR - 0.30f * bStL) + dd * bloomDiffC0
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                bdR0b[bdR0i] = vn; if (++bdR0i >= bdR0len) bdR0i = 0
                var bloomR = dd - vn * bloomDiffC0; if (abs(bloomR) < K_DENORMAL_THRESHOLD) bloomR = 0f

                dd = bdR1b[bdR1i]; vn = bloomR + dd * bloomDiffC1
                if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                bdR1b[bdR1i] = vn; if (++bdR1i >= bdR1len) bdR1i = 0
                bloomR = dd - vn * bloomDiffC1; if (abs(bloomR) < K_DENORMAL_THRESHOLD) bloomR = 0f

                var nbL = bloomL * 0.28f + bStL * 0.72f
                if (abs(nbL) < K_DENORMAL_THRESHOLD) nbL = 0f
                bStL = nbL
                var nbR = bloomR * 0.28f + bStR * 0.72f
                if (abs(nbR) < K_DENORMAL_THRESHOLD) nbR = 0f
                bStR = nbR

                val tankInL = diffL + (bStL - diffL) * effBloomMix
                val tankInR = diffR + (bStR - diffR) * effBloomMix

                // 5. Read 8 Modulated FDN Lines -> Nested In-Tank Allpass -> Passive HF Damper -> DC Block
                var nc: Float; var ns: Float; var exD: Float; var iD: Int; var fr: Float
                var r0: Int; var rawT: Float; var dt: Float; var lp: Float; var dm: Float; var dcIn: Float; var dcOut: Float

                // Ch 0
                nc = lc0 * sc0 - ls0 * ss0; ns = ls0 * sc0 + lc0 * ss0; lc0 = nc; ls0 = ns
                exD = (len0 + ns * modDepth).coerceIn(32.0f, maxFdnDelay); iD = exD.toInt(); fr = exD - iD.toFloat()
                r0 = (fW0 + fCap - iD) and fMask; rawT = fL0[r0]; rawT += (fL0[(r0 - 1) and fMask] - rawT) * fr
                dd = td0b[td0i]; vn = rawT + dd * tankDiffC; if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                td0b[td0i] = vn; if (++td0i >= td0len) td0i = 0
                dt = dd - vn * tankDiffC; if (abs(dt) < K_DENORMAL_THRESHOLD) dt = 0f
                lp = dt * oneMinusDamp + dm0 * dampAlpha; if (abs(lp) < K_DENORMAL_THRESHOLD) lp = 0f; dm0 = lp
                dm = dt + (lp - dt) * lineDamp0; dcIn = dm * fb0
                dcOut = K_DC_BLOCK_NORM * (dcIn - dx0) + K_DC_BLOCK_COEFF * dy0; dx0 = dcIn
                dy0 = if (abs(dcOut) < K_DENORMAL_THRESHOLD) 0f else dcOut
                val t0 = if (dcOut.isFinite()) dcOut else 0f

                // Ch 1
                nc = lc1 * sc1 - ls1 * ss1; ns = ls1 * sc1 + lc1 * ss1; lc1 = nc; ls1 = ns
                exD = (len1 + ns * modDepth).coerceIn(32.0f, maxFdnDelay); iD = exD.toInt(); fr = exD - iD.toFloat()
                r0 = (fW1 + fCap - iD) and fMask; rawT = fL1[r0]; rawT += (fL1[(r0 - 1) and fMask] - rawT) * fr
                dd = td1b[td1i]; vn = rawT + dd * tankDiffC; if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                td1b[td1i] = vn; if (++td1i >= td1len) td1i = 0
                dt = dd - vn * tankDiffC; if (abs(dt) < K_DENORMAL_THRESHOLD) dt = 0f
                lp = dt * oneMinusDamp + dm1 * dampAlpha; if (abs(lp) < K_DENORMAL_THRESHOLD) lp = 0f; dm1 = lp
                dm = dt + (lp - dt) * lineDamp1; dcIn = dm * fb1
                dcOut = K_DC_BLOCK_NORM * (dcIn - dx1) + K_DC_BLOCK_COEFF * dy1; dx1 = dcIn
                dy1 = if (abs(dcOut) < K_DENORMAL_THRESHOLD) 0f else dcOut
                val t1 = if (dcOut.isFinite()) dcOut else 0f

                // Ch 2
                nc = lc2 * sc2 - ls2 * ss2; ns = ls2 * sc2 + lc2 * ss2; lc2 = nc; ls2 = ns
                exD = (len2 + ns * modDepth).coerceIn(32.0f, maxFdnDelay); iD = exD.toInt(); fr = exD - iD.toFloat()
                r0 = (fW2 + fCap - iD) and fMask; rawT = fL2[r0]; rawT += (fL2[(r0 - 1) and fMask] - rawT) * fr
                dd = td2b[td2i]; vn = rawT + dd * tankDiffC; if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                td2b[td2i] = vn; if (++td2i >= td2len) td2i = 0
                dt = dd - vn * tankDiffC; if (abs(dt) < K_DENORMAL_THRESHOLD) dt = 0f
                lp = dt * oneMinusDamp + dm2 * dampAlpha; if (abs(lp) < K_DENORMAL_THRESHOLD) lp = 0f; dm2 = lp
                dm = dt + (lp - dt) * lineDamp2; dcIn = dm * fb2
                dcOut = K_DC_BLOCK_NORM * (dcIn - dx2) + K_DC_BLOCK_COEFF * dy2; dx2 = dcIn
                dy2 = if (abs(dcOut) < K_DENORMAL_THRESHOLD) 0f else dcOut
                val t2 = if (dcOut.isFinite()) dcOut else 0f

                // Ch 3
                nc = lc3 * sc3 - ls3 * ss3; ns = ls3 * sc3 + lc3 * ss3; lc3 = nc; ls3 = ns
                exD = (len3 + ns * modDepth).coerceIn(32.0f, maxFdnDelay); iD = exD.toInt(); fr = exD - iD.toFloat()
                r0 = (fW3 + fCap - iD) and fMask; rawT = fL3[r0]; rawT += (fL3[(r0 - 1) and fMask] - rawT) * fr
                dd = td3b[td3i]; vn = rawT + dd * tankDiffC; if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                td3b[td3i] = vn; if (++td3i >= td3len) td3i = 0
                dt = dd - vn * tankDiffC; if (abs(dt) < K_DENORMAL_THRESHOLD) dt = 0f
                lp = dt * oneMinusDamp + dm3 * dampAlpha; if (abs(lp) < K_DENORMAL_THRESHOLD) lp = 0f; dm3 = lp
                dm = dt + (lp - dt) * lineDamp3; dcIn = dm * fb3
                dcOut = K_DC_BLOCK_NORM * (dcIn - dx3) + K_DC_BLOCK_COEFF * dy3; dx3 = dcIn
                dy3 = if (abs(dcOut) < K_DENORMAL_THRESHOLD) 0f else dcOut
                val t3 = if (dcOut.isFinite()) dcOut else 0f

                // Ch 4
                nc = lc4 * sc4 - ls4 * ss4; ns = ls4 * sc4 + lc4 * ss4; lc4 = nc; ls4 = ns
                exD = (len4 + ns * modDepth).coerceIn(32.0f, maxFdnDelay); iD = exD.toInt(); fr = exD - iD.toFloat()
                r0 = (fW4 + fCap - iD) and fMask; rawT = fL4[r0]; rawT += (fL4[(r0 - 1) and fMask] - rawT) * fr
                dd = td4b[td4i]; vn = rawT + dd * tankDiffC; if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                td4b[td4i] = vn; if (++td4i >= td4len) td4i = 0
                dt = dd - vn * tankDiffC; if (abs(dt) < K_DENORMAL_THRESHOLD) dt = 0f
                lp = dt * oneMinusDamp + dm4 * dampAlpha; if (abs(lp) < K_DENORMAL_THRESHOLD) lp = 0f; dm4 = lp
                dm = dt + (lp - dt) * lineDamp4; dcIn = dm * fb4
                dcOut = K_DC_BLOCK_NORM * (dcIn - dx4) + K_DC_BLOCK_COEFF * dy4; dx4 = dcIn
                dy4 = if (abs(dcOut) < K_DENORMAL_THRESHOLD) 0f else dcOut
                val t4 = if (dcOut.isFinite()) dcOut else 0f

                // Ch 5
                nc = lc5 * sc5 - ls5 * ss5; ns = ls5 * sc5 + lc5 * ss5; lc5 = nc; ls5 = ns
                exD = (len5 + ns * modDepth).coerceIn(32.0f, maxFdnDelay); iD = exD.toInt(); fr = exD - iD.toFloat()
                r0 = (fW5 + fCap - iD) and fMask; rawT = fL5[r0]; rawT += (fL5[(r0 - 1) and fMask] - rawT) * fr
                dd = td5b[td5i]; vn = rawT + dd * tankDiffC; if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                td5b[td5i] = vn; if (++td5i >= td5len) td5i = 0
                dt = dd - vn * tankDiffC; if (abs(dt) < K_DENORMAL_THRESHOLD) dt = 0f
                lp = dt * oneMinusDamp + dm5 * dampAlpha; if (abs(lp) < K_DENORMAL_THRESHOLD) lp = 0f; dm5 = lp
                dm = dt + (lp - dt) * lineDamp5; dcIn = dm * fb5
                dcOut = K_DC_BLOCK_NORM * (dcIn - dx5) + K_DC_BLOCK_COEFF * dy5; dx5 = dcIn
                dy5 = if (abs(dcOut) < K_DENORMAL_THRESHOLD) 0f else dcOut
                val t5 = if (dcOut.isFinite()) dcOut else 0f

                // Ch 6
                nc = lc6 * sc6 - ls6 * ss6; ns = ls6 * sc6 + lc6 * ss6; lc6 = nc; ls6 = ns
                exD = (len6 + ns * modDepth).coerceIn(32.0f, maxFdnDelay); iD = exD.toInt(); fr = exD - iD.toFloat()
                r0 = (fW6 + fCap - iD) and fMask; rawT = fL6[r0]; rawT += (fL6[(r0 - 1) and fMask] - rawT) * fr
                dd = td6b[td6i]; vn = rawT + dd * tankDiffC; if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                td6b[td6i] = vn; if (++td6i >= td6len) td6i = 0
                dt = dd - vn * tankDiffC; if (abs(dt) < K_DENORMAL_THRESHOLD) dt = 0f
                lp = dt * oneMinusDamp + dm6 * dampAlpha; if (abs(lp) < K_DENORMAL_THRESHOLD) lp = 0f; dm6 = lp
                dm = dt + (lp - dt) * lineDamp6; dcIn = dm * fb6
                dcOut = K_DC_BLOCK_NORM * (dcIn - dx6) + K_DC_BLOCK_COEFF * dy6; dx6 = dcIn
                dy6 = if (abs(dcOut) < K_DENORMAL_THRESHOLD) 0f else dcOut
                val t6 = if (dcOut.isFinite()) dcOut else 0f

                // Ch 7
                nc = lc7 * sc7 - ls7 * ss7; ns = ls7 * sc7 + lc7 * ss7; lc7 = nc; ls7 = ns
                exD = (len7 + ns * modDepth).coerceIn(32.0f, maxFdnDelay); iD = exD.toInt(); fr = exD - iD.toFloat()
                r0 = (fW7 + fCap - iD) and fMask; rawT = fL7[r0]; rawT += (fL7[(r0 - 1) and fMask] - rawT) * fr
                dd = td7b[td7i]; vn = rawT + dd * tankDiffC; if (abs(vn) < K_DENORMAL_THRESHOLD) vn = 0f
                td7b[td7i] = vn; if (++td7i >= td7len) td7i = 0
                dt = dd - vn * tankDiffC; if (abs(dt) < K_DENORMAL_THRESHOLD) dt = 0f
                lp = dt * oneMinusDamp + dm7 * dampAlpha; if (abs(lp) < K_DENORMAL_THRESHOLD) lp = 0f; dm7 = lp
                dm = dt + (lp - dt) * lineDamp7; dcIn = dm * fb7
                dcOut = K_DC_BLOCK_NORM * (dcIn - dx7) + K_DC_BLOCK_COEFF * dy7; dx7 = dcIn
                dy7 = if (abs(dcOut) < K_DENORMAL_THRESHOLD) 0f else dcOut
                val t7 = if (dcOut.isFinite()) dcOut else 0f

                // 6. Unitary 8x8 Fast Walsh-Hadamard Transform + Orthogonal Givens Rotation (all in registers)
                val s1_0 = t0 + t1; val s1_1 = t0 - t1
                val s1_2 = t2 + t3; val s1_3 = t2 - t3
                val s1_4 = t4 + t5; val s1_5 = t4 - t5
                val s1_6 = t6 + t7; val s1_7 = t6 - t7

                val s2_0 = s1_0 + s1_2; val s2_1 = s1_1 + s1_3
                val s2_2 = s1_0 - s1_2; val s2_3 = s1_1 - s1_3
                val s2_4 = s1_4 + s1_6; val s2_5 = s1_5 + s1_7
                val s2_6 = s1_4 - s1_6; val s2_7 = s1_5 - s1_7

                val h0 = (s2_0 + s2_4) * K_FDN_NORM; val h4 = (s2_0 - s2_4) * K_FDN_NORM
                val h1 = (s2_1 + s2_5) * K_FDN_NORM; val h5 = (s2_1 - s2_5) * K_FDN_NORM
                val h2 = (s2_2 + s2_6) * K_FDN_NORM; val h6 = (s2_2 - s2_6) * K_FDN_NORM
                val h3 = (s2_3 + s2_7) * K_FDN_NORM; val h7 = (s2_3 - s2_7) * K_FDN_NORM

                val injL = tankInL + effCrossInject * tankInR
                val injR = tankInR + effCrossInject * tankInL

                // Pairwise Givens + Walsh-flat sign injection (+, +, +, -, +, +, -, +) + soft bound (1.50, 2.20)
                var nv = (h0 * cosG - h1 * sinG) + injL
                var av = abs(nv)
                nv = if (nv.isFinite()) { if (av <= 1.50f) nv else { val e = av - 1.50f; val b = 1.50f + 0.70f * (e / (0.70f + e)); if (nv >= 0f) b else -b } } else 0f
                fL0[fW0] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fW0 = (fW0 + 1) and fMask

                nv = (h0 * sinG + h1 * cosG) + injR; av = abs(nv)
                nv = if (nv.isFinite()) { if (av <= 1.50f) nv else { val e = av - 1.50f; val b = 1.50f + 0.70f * (e / (0.70f + e)); if (nv >= 0f) b else -b } } else 0f
                fL1[fW1] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fW1 = (fW1 + 1) and fMask

                nv = (h2 * cosG - h3 * sinG) + injL; av = abs(nv)
                nv = if (nv.isFinite()) { if (av <= 1.50f) nv else { val e = av - 1.50f; val b = 1.50f + 0.70f * (e / (0.70f + e)); if (nv >= 0f) b else -b } } else 0f
                fL2[fW2] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fW2 = (fW2 + 1) and fMask

                nv = (h2 * sinG + h3 * cosG) - injR; av = abs(nv)
                nv = if (nv.isFinite()) { if (av <= 1.50f) nv else { val e = av - 1.50f; val b = 1.50f + 0.70f * (e / (0.70f + e)); if (nv >= 0f) b else -b } } else 0f
                fL3[fW3] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fW3 = (fW3 + 1) and fMask

                nv = (h4 * cosG - h5 * sinG) + injL; av = abs(nv)
                nv = if (nv.isFinite()) { if (av <= 1.50f) nv else { val e = av - 1.50f; val b = 1.50f + 0.70f * (e / (0.70f + e)); if (nv >= 0f) b else -b } } else 0f
                fL4[fW4] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fW4 = (fW4 + 1) and fMask

                nv = (h4 * sinG + h5 * cosG) + injR; av = abs(nv)
                nv = if (nv.isFinite()) { if (av <= 1.50f) nv else { val e = av - 1.50f; val b = 1.50f + 0.70f * (e / (0.70f + e)); if (nv >= 0f) b else -b } } else 0f
                fL5[fW5] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fW5 = (fW5 + 1) and fMask

                nv = (h6 * cosG - h7 * sinG) - injL; av = abs(nv)
                nv = if (nv.isFinite()) { if (av <= 1.50f) nv else { val e = av - 1.50f; val b = 1.50f + 0.70f * (e / (0.70f + e)); if (nv >= 0f) b else -b } } else 0f
                fL6[fW6] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fW6 = (fW6 + 1) and fMask

                nv = (h6 * sinG + h7 * cosG) + injR; av = abs(nv)
                nv = if (nv.isFinite()) { if (av <= 1.50f) nv else { val e = av - 1.50f; val b = 1.50f + 0.70f * (e / (0.70f + e)); if (nv >= 0f) b else -b } } else 0f
                fL7[fW7] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fW7 = (fW7 + 1) and fMask

                // 7. Decorrelated 8-channel stereo readout + Depth/Distance balance + Stereo Spread
                val fdnL = 0.55f * ((t0 - t2 + t4 - t6) + 0.25f * (t1 - t5))
                val fdnR = 0.55f * ((t1 - t3 + t5 - t7) + 0.25f * (t0 - t4))

                val rwL0 = (erL * erWeight + fdnL * lateWeight) * depthGain
                val arwL = abs(rwL0)
                val rawWetL = if (arwL <= 0.90f) rwL0 else {
                    val e = arwL - 0.90f; val b = 0.90f + 0.30f * (e / (0.30f + e)); if (rwL0 >= 0f) b else -b
                }
                val rwR0 = (erR * erWeight + fdnR * lateWeight) * depthGain
                val arwR = abs(rwR0)
                val rawWetR = if (arwR <= 0.90f) rwR0 else {
                    val e = arwR - 0.90f; val b = 0.90f + 0.30f * (e / (0.30f + e)); if (rwR0 >= 0f) b else -b
                }

                val wetMid = 0.5f * (rawWetL + rawWetR)
                val wetSide = 0.5f * (rawWetL - rawWetR) * wetSpreadFactor
                var finalL = dryL * dry + (wetMid + wetSide) * wet
                if (abs(finalL) < K_DENORMAL_THRESHOLD) finalL = 0f
                var finalR = dryR * dry + (wetMid - wetSide) * wet
                if (abs(finalR) < K_DENORMAL_THRESHOLD) finalR = 0f

                interleavedStereo[idx] = if (finalL.isFinite()) finalL else dryL
                interleavedStereo[idx + 1] = if (finalR.isFinite()) finalR else dryR
                idx += 2
                n++
            }
        }

        // Write back hoisted state once per block
        lfoRenormCounter = renormCtr
        inputHpf.z1[0] = hpfZ1L; inputHpf.z2[0] = hpfZ2L
        inputHpf.z1[1] = hpfZ1R; inputHpf.z2[1] = hpfZ2R
        vocalPresenceTap.z1[0] = bpZ1L; vocalPresenceTap.z2[0] = bpZ2L
        vocalPresenceTap.z1[1] = bpZ1R; vocalPresenceTap.z2[1] = bpZ2R
        inputLpState[0] = lpStL; inputLpState[1] = lpStR
        earlyWriteIdx = eWrite
        bloomStateL = bStL; bloomStateR = bStR

        edL0.index = edL0i; edL1.index = edL1i
        edR0.index = edR0i; edR1.index = edR1i
        idL0.index = idL0i; idL1.index = idL1i; idL2.index = idL2i; idL3.index = idL3i
        idR0.index = idR0i; idR1.index = idR1i; idR2.index = idR2i; idR3.index = idR3i
        bdL0.index = bdL0i; bdL1.index = bdL1i
        bdR0.index = bdR0i; bdR1.index = bdR1i
        td0.index = td0i; td1.index = td1i; td2.index = td2i; td3.index = td3i
        td4.index = td4i; td5.index = td5i; td6.index = td6i; td7.index = td7i

        fdnWriteIdx[0] = fW0; fdnWriteIdx[1] = fW1; fdnWriteIdx[2] = fW2; fdnWriteIdx[3] = fW3
        fdnWriteIdx[4] = fW4; fdnWriteIdx[5] = fW5; fdnWriteIdx[6] = fW6; fdnWriteIdx[7] = fW7
        fdnDampState[0] = dm0; fdnDampState[1] = dm1; fdnDampState[2] = dm2; fdnDampState[3] = dm3
        fdnDampState[4] = dm4; fdnDampState[5] = dm5; fdnDampState[6] = dm6; fdnDampState[7] = dm7
        fdnDcStateX[0] = dx0; fdnDcStateX[1] = dx1; fdnDcStateX[2] = dx2; fdnDcStateX[3] = dx3
        fdnDcStateX[4] = dx4; fdnDcStateX[5] = dx5; fdnDcStateX[6] = dx6; fdnDcStateX[7] = dx7
        fdnDcStateY[0] = dy0; fdnDcStateY[1] = dy1; fdnDcStateY[2] = dy2; fdnDcStateY[3] = dy3
        fdnDcStateY[4] = dy4; fdnDcStateY[5] = dy5; fdnDcStateY[6] = dy6; fdnDcStateY[7] = dy7
        fdnLfoCos[0] = lc0; fdnLfoCos[1] = lc1; fdnLfoCos[2] = lc2; fdnLfoCos[3] = lc3
        fdnLfoCos[4] = lc4; fdnLfoCos[5] = lc5; fdnLfoCos[6] = lc6; fdnLfoCos[7] = lc7
        fdnLfoSin[0] = ls0; fdnLfoSin[1] = ls1; fdnLfoSin[2] = ls2; fdnLfoSin[3] = ls3
        fdnLfoSin[4] = ls4; fdnLfoSin[5] = ls5; fdnLfoSin[6] = ls6; fdnLfoSin[7] = ls7
    }

    /**
     * Streamlined per-sample ramping and 12 ms click-free geometry-swap path.
     * Inlines early tap reads (precomputed offsets), diffusers, and register-based
     * 8x8 WHT + Givens rotation while preserving exact per-sample parameter smoothing.
     */
    private fun processBlockRamping(
        interleavedStereo: FloatArray,
        offsetFrames: Int,
        safeFrames: Int,
    ) {
        val eBufL = earlyBufferL
        val eBufR = earlyBufferR
        val eCap = earlyCapacity
        val eMask = earlyMask
        val maxEarlyDelay = (eCap - 4).toFloat()
        val fCap = fdnCapacity
        val fMask = fdnMask
        val maxFdnDelay = (fCap - 4).toFloat()
        val sCoeff = smoothCoeff
        val pCoeff = preDelaySmoothCoeff
        val dampAlpha = tankDampAlpha
        val oneMinusDamp = oneMinusDampAlpha
        val swapStep = swapRampStep

        val eOffL = earlyTapOff0L; val eFrL = earlyTapFracL
        val eOffR = earlyTapOff0R; val eFrR = earlyTapFracR
        val eGains = currentEarlyGains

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
                geometrySwapGain = max(0.0f, geometrySwapGain - swapStep)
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
                geometrySwapGain = min(1.0f, geometrySwapGain + swapStep)
            }

            val rawL = interleavedStereo[idx]
            val rawR = interleavedStereo[idx + 1]
            val dryL = if (rawL.isFinite()) { if (abs(rawL) < K_DENORMAL_THRESHOLD) 0f else rawL } else 0f
            val dryR = if (rawR.isFinite()) { if (abs(rawR) < K_DENORMAL_THRESHOLD) 0f else rawR } else 0f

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
            var nl = safeHpL * oneMinusLp + inputLpState[0] * inputLpAlpha
            if (abs(nl) < K_DENORMAL_THRESHOLD) nl = 0f
            inputLpState[0] = nl
            var nr = safeHpR * oneMinusLp + inputLpState[1] * inputLpAlpha
            if (abs(nr) < K_DENORMAL_THRESHOLD) nr = 0f
            inputLpState[1] = nr

            val monoSend = 0.5f * (nl + nr)
            val sendWidth = 0.15f + 0.85f * currentSpread
            var sendL = monoSend + (nl - monoSend) * sendWidth
            if (abs(sendL) < K_DENORMAL_THRESHOLD) sendL = 0f
            var sendR = monoSend + (nr - monoSend) * sendWidth
            if (abs(sendR) < K_DENORMAL_THRESHOLD) sendR = 0f

            // 2. Write early reflection / pre-delay buffers
            val eW = earlyWriteIdx
            eBufL[eW] = sendL
            eBufR[eW] = sendR

            // 3. 8-tap stereo early reflections (precomputed offsets) -> 2-stage stereo early all-pass
            var erRawL = 0f
            var erRawR = 0f
            for (t in 0 until K_NUM_EARLY_TAPS) {
                val g = eGains[t]
                val kl = (eW + eOffL[t]) and eMask
                val sl = eBufL[kl]
                erRawL += (sl + (eBufL[(kl - 1) and eMask] - sl) * eFrL[t]) * g
                val kr = (eW + eOffR[t]) and eMask
                val sr = eBufR[kr]
                erRawR += (sr + (eBufR[(kr - 1) and eMask] - sr) * eFrR[t]) * g
            }
            var erL = erRawL * K_EARLY_NORM_SCALE
            var erR = erRawR * K_EARLY_NORM_SCALE
            val earlyDiffC = currentEarlyDiffCoeff
            for (d in 0 until K_NUM_EARLY_DIFFUSERS) {
                erL = earlyDiffusersL[d].process(erL, earlyDiffC)
                erR = earlyDiffusersR[d].process(erR, earlyDiffC)
            }

            // 4. Pre-delayed feed -> 4-stage cascaded stereo input all-pass diffusers
            val safePre = currentPreDelaySamples.coerceIn(2.0f, maxEarlyDelay)
            val preD0 = safePre.toInt()
            val preFrac = safePre - preD0.toFloat()
            val pk0 = (eW + eCap - preD0) and eMask
            val pk1 = (pk0 - 1) and eMask
            val psl = eBufL[pk0]
            val psr = eBufR[pk0]
            var diffL = (psl + (eBufL[pk1] - psl) * preFrac) * currentTankDrive
            var diffR = (psr + (eBufR[pk1] - psr) * preFrac) * currentTankDrive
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
            var nbL = bloomL * 0.28f + bloomStateL * 0.72f
            if (abs(nbL) < K_DENORMAL_THRESHOLD) nbL = 0f
            bloomStateL = nbL
            var nbR = bloomR * 0.28f + bloomStateR * 0.72f
            if (abs(nbR) < K_DENORMAL_THRESHOLD) nbR = 0f
            bloomStateR = nbR

            val effBloomMix = (currentBloomMix * (0.30f + 1.05f * currentDepth)).coerceIn(0.0f, 0.92f)
            val tankInL = diffL + (bloomStateL - diffL) * effBloomMix
            val tankInR = diffR + (bloomStateR - diffR) * effBloomMix

            earlyWriteIdx = (eW + 1) and eMask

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

                val exactDelay = (currentFdnLengths[c] + nextSin * modDepth).coerceIn(32.0f, maxFdnDelay)
                val intDelay = exactDelay.toInt()
                val frac = exactDelay - intDelay.toFloat()

                val line = fdnLines[c]
                val wIdx = fdnWriteIdx[c]
                val r0 = (wIdx + fCap - intDelay) and fMask
                val s0 = line[r0]
                val rawTap = s0 + (line[(r0 - 1) and fMask] - s0) * frac

                val diffusedTap = tankDiffusers[c].process(rawTap, tankDiffC)

                var lp = diffusedTap * oneMinusDamp + fdnDampState[c] * dampAlpha
                if (abs(lp) < K_DENORMAL_THRESHOLD) lp = 0f
                fdnDampState[c] = lp
                val lineDampMix = (baseDampMix * (0.82f + 0.045f * c.toFloat())).coerceIn(0.02f, 0.90f)
                val damped = diffusedTap + (lp - diffusedTap) * lineDampMix

                val dcIn = damped * fb
                val dcOut = K_DC_BLOCK_NORM * (dcIn - fdnDcStateX[c]) + K_DC_BLOCK_COEFF * fdnDcStateY[c]
                fdnDcStateX[c] = dcIn
                fdnDcStateY[c] = if (abs(dcOut) < K_DENORMAL_THRESHOLD) 0f else dcOut

                tapOut[c] = if (dcOut.isFinite()) dcOut else 0f
            }

            // 6. Unitary 8x8 Fast Walsh-Hadamard Transform + Orthogonal Pairwise Givens Rotation (in registers)
            val t0 = tapOut[0]; val t1 = tapOut[1]; val t2 = tapOut[2]; val t3 = tapOut[3]
            val t4 = tapOut[4]; val t5 = tapOut[5]; val t6 = tapOut[6]; val t7 = tapOut[7]

            val s1_0 = t0 + t1; val s1_1 = t0 - t1
            val s1_2 = t2 + t3; val s1_3 = t2 - t3
            val s1_4 = t4 + t5; val s1_5 = t4 - t5
            val s1_6 = t6 + t7; val s1_7 = t6 - t7

            val s2_0 = s1_0 + s1_2; val s2_1 = s1_1 + s1_3
            val s2_2 = s1_0 - s1_2; val s2_3 = s1_1 - s1_3
            val s2_4 = s1_4 + s1_6; val s2_5 = s1_5 + s1_7
            val s2_6 = s1_4 - s1_6; val s2_7 = s1_5 - s1_7

            val h0 = (s2_0 + s2_4) * K_FDN_NORM; val h4 = (s2_0 - s2_4) * K_FDN_NORM
            val h1 = (s2_1 + s2_5) * K_FDN_NORM; val h5 = (s2_1 - s2_5) * K_FDN_NORM
            val h2 = (s2_2 + s2_6) * K_FDN_NORM; val h6 = (s2_2 - s2_6) * K_FDN_NORM
            val h3 = (s2_3 + s2_7) * K_FDN_NORM; val h7 = (s2_3 - s2_7) * K_FDN_NORM

            val cosG = cachedGivensCos
            val sinG = cachedGivensSin
            val effCrossInject = (currentCrossInject * (0.55f + 0.65f * currentDepth)).coerceIn(0.0f, 0.55f)
            val injL = tankInL + effCrossInject * tankInR
            val injR = tankInR + effCrossInject * tankInL

            var w: Int; var nv: Float
            w = fdnWriteIdx[0]; nv = (h0 * cosG - h1 * sinG) + injL
            nv = if (nv.isFinite()) fastSoftBound(nv, 1.50f, 2.20f) else 0f
            fdnLines[0][w] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fdnWriteIdx[0] = (w + 1) and fMask

            w = fdnWriteIdx[1]; nv = (h0 * sinG + h1 * cosG) + injR
            nv = if (nv.isFinite()) fastSoftBound(nv, 1.50f, 2.20f) else 0f
            fdnLines[1][w] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fdnWriteIdx[1] = (w + 1) and fMask

            w = fdnWriteIdx[2]; nv = (h2 * cosG - h3 * sinG) + injL
            nv = if (nv.isFinite()) fastSoftBound(nv, 1.50f, 2.20f) else 0f
            fdnLines[2][w] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fdnWriteIdx[2] = (w + 1) and fMask

            w = fdnWriteIdx[3]; nv = (h2 * sinG + h3 * cosG) - injR
            nv = if (nv.isFinite()) fastSoftBound(nv, 1.50f, 2.20f) else 0f
            fdnLines[3][w] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fdnWriteIdx[3] = (w + 1) and fMask

            w = fdnWriteIdx[4]; nv = (h4 * cosG - h5 * sinG) + injL
            nv = if (nv.isFinite()) fastSoftBound(nv, 1.50f, 2.20f) else 0f
            fdnLines[4][w] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fdnWriteIdx[4] = (w + 1) and fMask

            w = fdnWriteIdx[5]; nv = (h4 * sinG + h5 * cosG) + injR
            nv = if (nv.isFinite()) fastSoftBound(nv, 1.50f, 2.20f) else 0f
            fdnLines[5][w] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fdnWriteIdx[5] = (w + 1) and fMask

            w = fdnWriteIdx[6]; nv = (h6 * cosG - h7 * sinG) - injL
            nv = if (nv.isFinite()) fastSoftBound(nv, 1.50f, 2.20f) else 0f
            fdnLines[6][w] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fdnWriteIdx[6] = (w + 1) and fMask

            w = fdnWriteIdx[7]; nv = (h6 * sinG + h7 * cosG) + injR
            nv = if (nv.isFinite()) fastSoftBound(nv, 1.50f, 2.20f) else 0f
            fdnLines[7][w] = if (abs(nv) < K_DENORMAL_THRESHOLD) 0f else nv; fdnWriteIdx[7] = (w + 1) and fMask

            // 7. Decorrelated 8-channel stereo readout + Depth/Distance Early/Late balance + Stereo Spread
            val fdnL = 0.55f * ((t0 - t2 + t4 - t6) + 0.25f * (t1 - t5))
            val fdnR = 0.55f * ((t1 - t3 + t5 - t7) + 0.25f * (t0 - t4))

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

            var finalL = dryL + (outL - dryL) * currentEnabledMix
            if (abs(finalL) < K_DENORMAL_THRESHOLD) finalL = 0f
            var finalR = dryR + (outR - dryR) * currentEnabledMix
            if (abs(finalR) < K_DENORMAL_THRESHOLD) finalR = 0f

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
