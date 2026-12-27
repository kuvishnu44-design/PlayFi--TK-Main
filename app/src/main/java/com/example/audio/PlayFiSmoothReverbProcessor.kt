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
    val depthPercent: Float = PlayFiReverbAlgorithm.CONCERT_STAGE.depthPercent,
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
 *  - Click-free 65 ms dual-tank equal-power tail-preserving crossfade when switching algorithm or room size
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

    // Smoothing coefficients (exact PlayFi-7 constants: 18 ms general, 45 ms pre-delay; 65 ms tail crossfade)
    private val smoothCoeff: Float = computeSmoothingCoeff(sr, 18.0)
    private val preDelaySmoothCoeff: Float = computeSmoothingCoeff(sr, 45.0)
    private val smoothCoeff16: Float = computeBlockSmoothingCoeff(sr, 18.0, K_RAMP_SUB_BLOCK_FRAMES)
    private val preDelaySmoothCoeff16: Float = computeBlockSmoothingCoeff(sr, 45.0, K_RAMP_SUB_BLOCK_FRAMES)
    private val tailCrossfadeTotalFrames: Int = max(64, (0.065 * sr).roundToInt())
    private val tankDampAlpha: Float = exp(-K_TWO_PI * K_TANK_DAMP_FILTER_HZ / fs)
    private val oneMinusDampAlpha: Float = 1.0f - tankDampAlpha
    private val airLpExponent: Float = 48_000.0f / fs
    private val isNative48k: Boolean = abs(airLpExponent - 1.0f) < 1.0e-4f
    private var cachedAirLpAlpha48k: Float = -1.0f
    private var cachedAirLpAlpha: Float = 0.0f
    private val bloomLpKeep: Float = if (isNative48k) 0.72f else 0.72f.pow(airLpExponent)
    private val bloomLpMix: Float = 1.0f - bloomLpKeep

    private fun scaleAlphaFrom48k(alpha48k: Float): Float {
        if (isNative48k) return alpha48k
        if (abs(alpha48k - cachedAirLpAlpha48k) < 1.0e-4f) return cachedAirLpAlpha
        val scaled = alpha48k.pow(airLpExponent)
        cachedAirLpAlpha48k = alpha48k
        cachedAirLpAlpha = scaled
        return scaled
    }

    /**
     * PlayFi reverb algorithm profile definition.
     * Exact PlayFi-7 acoustic arrays/coefficients are preserved verbatim; Part 2 adds
     * per-algorithm starting [spreadPercent] and [distancePercent] defaults.
     */
    internal data class AlgorithmProfile(
        val id: Int,
        val name: String,
        val roomSizePercent: Float,
        val decaySeconds: Float,
        val dampingPercent: Float,
        val spreadPercent: Float,
        val distancePercent: Float,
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
     * Control snapshot published to the audio thread (immutable instances via [updateSnapshot],
     * or single-writer reused [directSnapshot] via [applyStateDirect]).
     */
    private class ReverbTargetSnapshot(
        var mechanismEnabled: Boolean,
        var algorithmId: Int,
        var roomSizePercent: Float,
        var decaySeconds: Float,
        var dampingPercent: Float,
        var volumePercent: Float,
        var dryPercent: Float,
        var distancePercent: Float,
        var spreadPercent: Float,
        var depthPercentRaw: Float, // < 0 uses algorithm profile default
        var diffusionPercentRaw: Float, // < 0 uses algorithm profile default
        var overridePreDelayMs: Float, // informational/test compatibility when >= 0
        var overrideModDepthPercent: Float, // informational/test compatibility
        var overrideModRateHz: Float, // informational/test compatibility
    )

    private val initialAlgo = PlayFiReverbAlgorithm.CONCERT_STAGE
    private val directSnapshot = ReverbTargetSnapshot(
        mechanismEnabled = false,
        algorithmId = initialAlgo.id,
        roomSizePercent = initialAlgo.roomSizePercent,
        decaySeconds = initialAlgo.decaySeconds,
        dampingPercent = initialAlgo.dampingPercent,
        volumePercent = ReverbState.DEFAULT_VOLUME_PERCENT,
        dryPercent = 100f,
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
            dryPercent = 100f,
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
    private var paramsSettledCached: Boolean = false
    private var steadyConstantsDirty: Boolean = true

    // Cached steady-state sub-block constants (recomputed only when settled params change)
    private var cachedPocketDip = 0f
    private var cachedInputLpAlpha = 0f
    private var cachedOneMinusLp = 1f
    private var cachedSendWidth = 1f
    private var cachedBloomDiffC0 = 0.48f
    private var cachedBloomDiffC1 = 0.44f
    private var cachedEffBloomMix = 0.24f
    private var cachedBaseDampMix = 0.35f
    private var cachedEffCrossInject = 0.20f
    private var cachedErWeight = 0.50f
    private var cachedLateWeight = 0.78f
    private var cachedDepthGain = 1.0f
    private var cachedWetSpreadFactor = 1.0f
    private var cachedPreOff0 = 0
    private var cachedPreFrac = 0f
    private var cachedChunkCap = K_SUB_BLOCK_FRAMES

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
    private var tankDiffusers = Array(K_FDN_ORDER) { AllPassDiffuser(tankDiffuserCapacity) }

    private var bloomStateL = 0f
    private var bloomStateR = 0f

    private var fdnLines = Array(K_FDN_ORDER) { FloatArray(fdnCapacity) }
    private var fdnWriteIdx = IntArray(K_FDN_ORDER)
    private var fdnDampState = FloatArray(K_FDN_ORDER)
    private var fdnDcStateX = FloatArray(K_FDN_ORDER)
    private var fdnDcStateY = FloatArray(K_FDN_ORDER)

    private var fdnLfoCos = FloatArray(K_FDN_ORDER)
    private var fdnLfoSin = FloatArray(K_FDN_ORDER)
    private val fdnLfoStepCos = FloatArray(K_FDN_ORDER)
    private val fdnLfoStepSin = FloatArray(K_FDN_ORDER)

    // Pre-allocated secondary free-decay FDN tank for tail-preserving algorithm crossfades
    // (O(1) reference swap on switch, zero allocation on audio thread, zero steady-state overhead).
    private var fadeTankDiffusers = Array(K_FDN_ORDER) { AllPassDiffuser(tankDiffuserCapacity) }
    private var fadeFdnLines = Array(K_FDN_ORDER) { FloatArray(fdnCapacity) }
    private var fadeFdnWriteIdx = IntArray(K_FDN_ORDER)
    private var fadeFdnDampState = FloatArray(K_FDN_ORDER)
    private var fadeFdnDcStateX = FloatArray(K_FDN_ORDER)
    private var fadeFdnDcStateY = FloatArray(K_FDN_ORDER)
    private var fadeFdnLfoCos = FloatArray(K_FDN_ORDER)
    private var fadeFdnLfoSin = FloatArray(K_FDN_ORDER)
    private val fadeFdnLengths = FloatArray(K_FDN_ORDER)
    private val fadeFdnFeedback = FloatArray(K_FDN_ORDER)
    private var fadeTankDiffCoeff = 0.46f
    private var fadeBaseDampMix = 0.35f
    private var fadeGivensCos = cos(0.30f)
    private var fadeGivensSin = sin(0.30f)
    private var fadeFdnModDepth = 4.4f
    private var fadeLateWeight = 0.78f
    private var fadeDepthGain = 1.0f
    private var fadeSpreadFactor = 1.0f
    private var fadeWet = 0.30f
    private var fadeEnabledMix = 0.0f
    private var tailCrossfadeRemaining = 0

    // Pre-allocated per-sample & L1-cache-resident sub-block scratch arrays (strictly zero heap allocation)
    private val tapOut = FloatArray(K_FDN_ORDER)
    private val whtS1 = FloatArray(K_FDN_ORDER)
    private val whtS2 = FloatArray(K_FDN_ORDER)
    private val hadamard = FloatArray(K_FDN_ORDER)
    private val mixed = FloatArray(K_FDN_ORDER)
    private val subDryL = FloatArray(K_SUB_BLOCK_FRAMES)
    private val subDryR = FloatArray(K_SUB_BLOCK_FRAMES)
    private val subWorkL = FloatArray(K_SUB_BLOCK_FRAMES)
    private val subWorkR = FloatArray(K_SUB_BLOCK_FRAMES)
    private val subErL = FloatArray(K_SUB_BLOCK_FRAMES)
    private val subErR = FloatArray(K_SUB_BLOCK_FRAMES)
    private val subBloomL = FloatArray(K_SUB_BLOCK_FRAMES)
    private val subBloomR = FloatArray(K_SUB_BLOCK_FRAMES)
    private val subFdnOutL = FloatArray(K_SUB_BLOCK_FRAMES)
    private val subFdnOutR = FloatArray(K_SUB_BLOCK_FRAMES)
    private val subFadeOutL = FloatArray(K_RAMP_SUB_BLOCK_FRAMES)
    private val subFadeOutR = FloatArray(K_RAMP_SUB_BLOCK_FRAMES)
    private val subFdnBuf = Array(K_FDN_ORDER) { FloatArray(K_SUB_BLOCK_FRAMES) }
    private val subFadeBuf = Array(K_FDN_ORDER) { FloatArray(K_RAMP_SUB_BLOCK_FRAMES) }

    // Algorithm & geometry state
    private var activeAlgorithmId = initialAlgo.id
    private var roomSize = initialAlgo.roomSizePercent * 0.01f
    private var decaySeconds = initialAlgo.decaySeconds
    private var wasActive = false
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
            val len = (K_TANK_DIFFUSER_LENGTHS_48K[c] * rateScale).roundToInt()
            tankDiffusers[c].setDelay(len)
            fadeTankDiffusers[c].setDelay(len)
        }

        updateAlgorithmGeometry(targetSnapshotRef.get())
        computeFdnFeedbacks()
        copyTargetsToCurrentGeometry()
        resetInternal()
    }

    /**
     * Releases the native C++17 reverb engine handle if one was created. Idempotent.
     */
    fun release() {
        val handle = nativeHandle.getAndSet(0L)
        if (handle != 0L) {
            nativeInitialized = false
            PlayFiNativeReverbBridge.destroy(handle)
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
        val controlsChanged =
            enabled != nativeLastEnabled ||
                volumePercent != nativeLastVolume ||
                distancePercent != nativeLastDistance ||
                spreadPercent != nativeLastSpread
        if (controlsChanged) {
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
     * Zero-allocation, lock-free state update for single-thread audio-engine owners
     * (e.g., [PlayFiDspProcessor] running on the audio thread). Must NOT race with
     * external concurrent [applyState]/[set*] calls.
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
        d.dryPercent = 100f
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

    /**
     * Applies PlayFi user state using the exact PlayFi-7 control mapping:
     *  - enabled -> mechanism ON/OFF
     *  - volumePercent -> wet signal (0..100%)
     *  - dryPercent -> 100% (preserved cleanly)
     *  - distancePercent -> distance parameter (0..100%)
     *  - spreadPercent -> stereo spread parameter (0..100%)
     *  - algorithmId -> original PlayFi-7 algorithm profile (roomSize, decay, damping,
     *                   FDN lengths, ER taps, diffusion coeffs, mod depth, bloom, levels,
     *                   exact Depth and Diffusion)
     */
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
                dryPercent = 100f,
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
                dryPercent = p.dryPercent,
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
        val next = updateSnapshot { p ->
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

    fun setVolumePercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val next = updateSnapshot { p ->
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

    fun setDistancePercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val next = updateSnapshot { p ->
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

    fun setSpreadPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val next = updateSnapshot { p ->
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

    fun setDepthPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, 0f, 100f)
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
                depthPercentRaw = clamped,
                diffusionPercentRaw = p.diffusionPercentRaw,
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
        val computedDepthPct = if (p.depthPercentRaw >= 0f) {
            p.depthPercentRaw
        } else {
            profile.defaultDepth * 100f
        }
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
     * Wait-free, lock-free reset request.
     * Buffer clearing executes safely on the audio thread at the start of the next block.
     */
    fun reset() {
        val handle = nativeHandle.get()
        if (handle != 0L) {
            PlayFiNativeReverbBridge.reset(handle)
        }
        pendingReset.set(true)
    }

    private fun clearPrimaryTank() {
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
    }

    private fun clearFadeTank() {
        for (c in 0 until K_FDN_ORDER) {
            fadeFdnLines[c].fill(0f)
            fadeTankDiffusers[c].clear()
            fadeFdnWriteIdx[c] = 0
            fadeFdnDampState[c] = 0f
            fadeFdnDcStateX[c] = 0f
            fadeFdnDcStateY[c] = 0f
            fadeFdnLfoCos[c] = 1f
            fadeFdnLfoSin[c] = 0f
        }
        tailCrossfadeRemaining = 0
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

        clearPrimaryTank()
        clearFadeTank()
        lfoRenormCounter = 0
    }

    private fun startTailCrossfade(snap: ReverbTargetSnapshot, newAlgorithmId: Int, newRoomSize: Float) {
        // Snapshot outgoing primary tank acoustic parameters for smooth free-decay tail.
        for (c in 0 until K_FDN_ORDER) {
            fadeFdnLengths[c] = currentFdnLengths[c]
            fadeFdnFeedback[c] = currentFdnFeedback[c]
        }
        fadeTankDiffCoeff = currentTankDiffCoeff
        fadeBaseDampMix = currentDamping * currentHfDampScale
        fadeGivensCos = cachedGivensCos
        fadeGivensSin = cachedGivensSin
        fadeFdnModDepth = currentFdnModDepth
        val depthErScale = 1.08f - 0.24f * currentDepth // kept for readability symmetry
        @Suppress("UNUSED_VARIABLE") val unusedErScale = depthErScale
        val depthLateScale = 0.56f + 0.74f * currentDepth
        fadeDepthGain = 0.76f + 0.44f * currentDepth
        fadeLateWeight = currentLateLevel * (0.68f + 0.62f * currentDistance) * depthLateScale
        fadeSpreadFactor = 1.28f * currentSpread
        fadeWet = currentWet
        fadeEnabledMix = currentEnabledMix

        // O(1) swap of active primary tank arrays into the secondary free-decay fade tank.
        val tmpDiff = tankDiffusers; tankDiffusers = fadeTankDiffusers; fadeTankDiffusers = tmpDiff
        val tmpLines = fdnLines; fdnLines = fadeFdnLines; fadeFdnLines = tmpLines
        val tmpWrite = fdnWriteIdx; fdnWriteIdx = fadeFdnWriteIdx; fadeFdnWriteIdx = tmpWrite
        val tmpDamp = fdnDampState; fdnDampState = fadeFdnDampState; fadeFdnDampState = tmpDamp
        val tmpDcX = fdnDcStateX; fdnDcStateX = fadeFdnDcStateX; fadeFdnDcStateX = tmpDcX
        val tmpDcY = fdnDcStateY; fdnDcStateY = fadeFdnDcStateY; fadeFdnDcStateY = tmpDcY
        val tmpCos = fdnLfoCos; fdnLfoCos = fadeFdnLfoCos; fadeFdnLfoCos = tmpCos
        val tmpSin = fdnLfoSin; fdnLfoSin = fadeFdnLfoSin; fadeFdnLfoSin = tmpSin

        // Prepare fresh primary tank on the target algorithm immediately (zero Doppler chirp).
        clearPrimaryTank()
        activeAlgorithmId = newAlgorithmId
        roomSize = newRoomSize
        updateAlgorithmGeometry(snap)
        computeFdnFeedbacks()
        copyTargetsToCurrentGeometry()
        tailCrossfadeRemaining = tailCrossfadeTotalFrames
    }

    private fun resetInternal() {
        resetDelayStates()
        wasActive = false
        lastAppliedVersion = 0L
        syncParameters()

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
        paramsSettledCached = false
        steadyConstantsDirty = true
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
        if (tailCrossfadeRemaining > 0) {
            for (c in 0 until K_FDN_ORDER) {
                val cc = fadeFdnLfoCos[c]
                val ss = fadeFdnLfoSin[c]
                val n2 = cc * cc + ss * ss
                if (n2 > 1.0e-6f && n2.isFinite()) {
                    val inv = 1.0f / sqrt(n2)
                    fadeFdnLfoCos[c] = cc * inv
                    fadeFdnLfoSin[c] = ss * inv
                } else {
                    fadeFdnLfoCos[c] = 1.0f
                    fadeFdnLfoSin[c] = 0.0f
                }
            }
        }
    }

    private fun updateAlgorithmGeometry(snap: ReverbTargetSnapshot) {
        val roomScale = 0.62f + 0.63f * roomSize // [0.62 .. 1.25]
        val profile = profileFor(activeAlgorithmId)

        val resolvedDepth = if (snap.depthPercentRaw >= 0f) {
            (snap.depthPercentRaw * 0.01f).coerceIn(0f, 1f)
        } else {
            profile.defaultDepth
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
                tailCrossfadeRemaining = 0
                updateAlgorithmGeometry(snap)
                computeFdnFeedbacks()
                copyTargetsToCurrentGeometry()
            } else {
                // Click-free, zero-Doppler 65 ms equal-power dual-tank crossfade preserving the old reverb tail.
                startTailCrossfade(snap, newAlgorithmId, newRoomSize)
            }
        } else {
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
        paramsSettledCached = false
        steadyConstantsDirty = true
    }

    private fun readEarlyLinear(buffer: FloatArray, delaySamples: Float): Float {
        val safeDelay = delaySamples.coerceIn(2.0f, (earlyCapacity - 4).toFloat())
        val d0 = safeDelay.toInt()
        val frac = safeDelay - d0.toFloat()
        val idx0 = (earlyWriteIdx + earlyCapacity - d0) and earlyMask
        val idx1 = (idx0 + earlyCapacity - 1) and earlyMask
        return buffer[idx0] * (1.0f - frac) + buffer[idx1] * frac
    }

    private fun settleEps(target: Float, coeff: Float, minEps: Float = 1.0e-5f): Float {
        // Account for Float32 exponential smoothing quantization floor where
        // |target - current| * coeff <= 0.5 * ulp(target) would otherwise stall forever.
        val scale = max(1.0f, abs(target))
        val floatFloor = (scale * 2.5e-7f) / max(coeff, 1.0e-5f)
        return max(minEps, floatFloor)
    }

    private fun isAllParamsSettled(): Boolean {
        if (tailCrossfadeRemaining > 0) return false
        val sC = smoothCoeff
        val pC = preDelaySmoothCoeff
        val sEps = settleEps(1.0f, sC, 2.0e-5f)
        if (abs(targetEnabledMix - currentEnabledMix) > sEps) return false
        if (abs(targetWet - currentWet) > sEps) return false
        if (abs(targetDry - currentDry) > sEps) return false
        if (abs(targetSpread - currentSpread) > sEps) return false
        if (abs(targetDamping - currentDamping) > sEps) return false
        if (abs(targetDistance - currentDistance) > sEps) return false
        if (abs(targetDepth - currentDepth) > sEps) return false
        if (abs(targetDiffusion - currentDiffusion) > sEps) return false
        if (abs(targetPreDelaySamples - currentPreDelaySamples) > settleEps(targetPreDelaySamples, pC, 1.0e-2f)) return false
        if (abs(targetHfDampScale - currentHfDampScale) > sEps) return false
        if (abs(targetInputDiffCoeff - currentInputDiffCoeff) > sEps) return false
        if (abs(targetTankDiffCoeff - currentTankDiffCoeff) > sEps) return false
        if (abs(targetEarlyDiffCoeff - currentEarlyDiffCoeff) > sEps) return false
        if (abs(targetGivensAngle - currentGivensAngle) > sEps) return false
        if (abs(targetBloomMix - currentBloomMix) > sEps) return false
        if (abs(targetEarlyLevel - currentEarlyLevel) > sEps) return false
        if (abs(targetLateLevel - currentLateLevel) > sEps) return false
        if (abs(targetCrossInject - currentCrossInject) > sEps) return false
        if (abs(targetFdnModDepth - currentFdnModDepth) > settleEps(targetFdnModDepth, sC, 1.0e-4f)) return false
        if (abs(targetTankDrive - currentTankDrive) > sEps) return false
        for (c in 0 until K_FDN_ORDER) {
            if (abs(targetFdnFeedback[c] - currentFdnFeedback[c]) > sEps) return false
        }
        return true
    }

    private fun maxSafeSubBlockFrames(): Int {
        var maxLen = K_SUB_BLOCK_FRAMES
        val preMax = (targetPreDelaySamples - 2.0f).toInt()
        if (preMax < maxLen) maxLen = preMax
        for (t in 0 until K_NUM_EARLY_TAPS) {
            val lMax = (currentEarlyTapsL[t] - 2.0f).toInt()
            if (lMax < maxLen) maxLen = lMax
            val rMax = (currentEarlyTapsR[t] - 2.0f).toInt()
            if (rMax < maxLen) maxLen = rMax
        }
        val modDepth = abs(targetFdnModDepth)
        for (c in 0 until K_FDN_ORDER) {
            val fMax = (currentFdnLengths[c] - modDepth - 2.0f).toInt()
            if (fMax < maxLen) maxLen = fMax
        }
        if (tailCrossfadeRemaining > 0) {
            val fadeMod = abs(fadeFdnModDepth)
            for (c in 0 until K_FDN_ORDER) {
                val fMax = (fadeFdnLengths[c] - fadeMod - 2.0f).toInt()
                if (fMax < maxLen) maxLen = fMax
            }
        }
        return maxLen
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
        applyOutputCeiling: Boolean = true,
    ) {
        if (offsetFrames < 0 || frameCount <= 0) return
        val maxFrames = interleavedStereo.size / 2
        if (offsetFrames >= maxFrames) return
        val safeFrames = min(frameCount, maxFrames - offsetFrames)
        if (safeFrames <= 0) return

        val handle = nativeHandle.get()
        if (handle != 0L) {
            PlayFiNativeReverbBridge.processBlockRange(handle, interleavedStereo, offsetFrames, safeFrames)
            return
        }

        if (pendingReset.getAndSet(false)) {
            resetInternal()
        }

        val ver = paramVersion.get()
        if (ver != lastAppliedVersion) {
            syncParameters()
        }

        val fullyOff = (currentEnabledMix < 1.0e-5f) && (targetEnabledMix < 1.0e-5f)
        if (fullyOff) {
            if (wasActive) {
                resetDelayStates()
                wasActive = false
                currentEnabledMix = 0f
                paramsSettledCached = false
                steadyConstantsDirty = true
            }
            return
        }
        wasActive = true

        if (!paramsSettledCached) {
            paramsSettledCached = isAllParamsSettled()
            if (paramsSettledCached) {
                steadyConstantsDirty = true
            }
        }

        if (targetEnabledMix >= 1.0f && paramsSettledCached) {
            if (steadyConstantsDirty) {
                refreshSteadyBlockConstants()
            }
            processBlockSteady(interleavedStereo, offsetFrames, safeFrames, applyOutputCeiling)
        } else {
            processBlockRamping(interleavedStereo, offsetFrames, safeFrames, applyOutputCeiling)
        }
        flushScalarDenormals()
    }

    private fun refreshSteadyBlockConstants() {
        currentEnabledMix = 1.0f
        currentWet = targetWet
        currentDry = targetDry
        val spread = targetSpread; currentSpread = spread
        val damping = targetDamping; currentDamping = damping
        val distance = targetDistance; currentDistance = distance
        val depth = targetDepth; currentDepth = depth
        val diffusion = targetDiffusion; currentDiffusion = diffusion
        val preDelay = targetPreDelaySamples; currentPreDelaySamples = preDelay
        val hfDampScale = targetHfDampScale; currentHfDampScale = hfDampScale
        currentInputDiffCoeff = targetInputDiffCoeff
        currentTankDiffCoeff = targetTankDiffCoeff
        currentEarlyDiffCoeff = targetEarlyDiffCoeff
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
        currentFdnModDepth = targetFdnModDepth
        currentTankDrive = targetTankDrive
        for (c in 0 until K_FDN_ORDER) {
            currentFdnFeedback[c] = targetFdnFeedback[c]
        }

        cachedPocketDip = 0.28f * depth
        val inputLpAlpha48k = (0.08f + 0.44f * distance + 0.20f * damping * hfDampScale).coerceIn(0.06f, 0.78f)
        val inputLpAlpha = scaleAlphaFrom48k(inputLpAlpha48k)
        cachedInputLpAlpha = inputLpAlpha
        cachedOneMinusLp = 1.0f - inputLpAlpha
        cachedSendWidth = 0.15f + 0.85f * spread
        cachedBloomDiffC0 = (0.38f + 0.24f * diffusion).coerceIn(0.30f, 0.64f)
        cachedBloomDiffC1 = (0.34f + 0.22f * diffusion).coerceIn(0.26f, 0.58f)
        cachedEffBloomMix = (bloomMix * (0.30f + 1.05f * depth)).coerceIn(0.0f, 0.92f)
        cachedBaseDampMix = damping * hfDampScale
        cachedEffCrossInject = (crossInject * (0.55f + 0.65f * depth)).coerceIn(0.0f, 0.55f)
        val depthErScale = 1.08f - 0.24f * depth
        val depthLateScale = 0.56f + 0.74f * depth
        cachedDepthGain = 0.76f + 0.44f * depth
        cachedErWeight = earlyLevel * (1.26f - 0.60f * distance) * depthErScale
        cachedLateWeight = lateLevel * (0.68f + 0.62f * distance) * depthLateScale
        cachedWetSpreadFactor = 1.28f * spread

        val safePre = preDelay.coerceIn(2.0f, (earlyCapacity - 4).toFloat())
        val preD0 = safePre.toInt()
        cachedPreOff0 = (earlyCapacity - preD0) and earlyMask
        cachedPreFrac = safePre - preD0.toFloat()
        cachedChunkCap = maxSafeSubBlockFrames().coerceIn(1, K_SUB_BLOCK_FRAMES)
        steadyConstantsDirty = false
    }

    private fun flushScalarDenormals() {
        if (abs(inputHpf.z1[0]) < K_DENORMAL_THRESHOLD_D || !inputHpf.z1[0].isFinite()) inputHpf.z1[0] = 0.0
        if (abs(inputHpf.z2[0]) < K_DENORMAL_THRESHOLD_D || !inputHpf.z2[0].isFinite()) inputHpf.z2[0] = 0.0
        if (abs(inputHpf.z1[1]) < K_DENORMAL_THRESHOLD_D || !inputHpf.z1[1].isFinite()) inputHpf.z1[1] = 0.0
        if (abs(inputHpf.z2[1]) < K_DENORMAL_THRESHOLD_D || !inputHpf.z2[1].isFinite()) inputHpf.z2[1] = 0.0
        if (abs(vocalPresenceTap.z1[0]) < K_DENORMAL_THRESHOLD_D || !vocalPresenceTap.z1[0].isFinite()) vocalPresenceTap.z1[0] = 0.0
        if (abs(vocalPresenceTap.z2[0]) < K_DENORMAL_THRESHOLD_D || !vocalPresenceTap.z2[0].isFinite()) vocalPresenceTap.z2[0] = 0.0
        if (abs(vocalPresenceTap.z1[1]) < K_DENORMAL_THRESHOLD_D || !vocalPresenceTap.z1[1].isFinite()) vocalPresenceTap.z1[1] = 0.0
        if (abs(vocalPresenceTap.z2[1]) < K_DENORMAL_THRESHOLD_D || !vocalPresenceTap.z2[1].isFinite()) vocalPresenceTap.z2[1] = 0.0
        inputLpState[0] = cleanFloatBitwise(inputLpState[0])
        inputLpState[1] = cleanFloatBitwise(inputLpState[1])
        bloomStateL = cleanFloatBitwise(bloomStateL)
        bloomStateR = cleanFloatBitwise(bloomStateR)
        for (c in 0 until K_FDN_ORDER) {
            fdnDampState[c] = cleanFloatBitwise(fdnDampState[c])
            fdnDcStateX[c] = cleanFloatBitwise(fdnDcStateX[c])
            fdnDcStateY[c] = cleanFloatBitwise(fdnDcStateY[c])
        }
    }

    /**
     * Compact, L1-cache-resident sub-block steady-state fast path (64 frames per chunk).
     * Every stage helper stays well under 800 bytes of bytecode and ~20 locals so both
     * JVM HotSpot C2 and Android ART (including 32-bit ARM Cortex-A53) keep hot state
     * in hardware registers with zero spills and zero heap allocations.
     * Mathematically identical to the original PlayFi-7 8-channel modulated FDN reverb.
     */
    private fun processBlockSteady(
        interleavedStereo: FloatArray,
        offsetFrames: Int,
        safeFrames: Int,
        applyOutputCeiling: Boolean,
    ) {
        val wet = currentWet
        val dry = currentDry
        val inputDiffCBase = currentInputDiffCoeff
        val tankDiffC = currentTankDiffCoeff
        val earlyDiffC = currentEarlyDiffCoeff
        val modDepth = currentFdnModDepth
        val tankDrive = currentTankDrive

        val pocketDip = cachedPocketDip
        val inputLpAlpha = cachedInputLpAlpha
        val oneMinusLp = cachedOneMinusLp
        val sendWidth = cachedSendWidth
        val bloomDiffC0 = cachedBloomDiffC0
        val bloomDiffC1 = cachedBloomDiffC1
        val effBloomMix = cachedEffBloomMix
        val baseDampMix = cachedBaseDampMix
        val effCrossInject = cachedEffCrossInject
        val erWeight = cachedErWeight
        val lateWeight = cachedLateWeight
        val depthGain = cachedDepthGain
        val wetSpreadFactor = cachedWetSpreadFactor
        val cosG = cachedGivensCos
        val sinG = cachedGivensSin
        val preOff0 = cachedPreOff0
        val preFrac = cachedPreFrac
        val chunkCap = cachedChunkCap

        var framePos = offsetFrames
        var remaining = safeFrames
        while (remaining > 0) {
            if ((lfoRenormCounter and 255) == 0) {
                renormLfoOscillators()
            }
            val renormDist = 256 - (lfoRenormCounter and 255)
            val chunk = min(min(remaining, chunkCap), renormDist)
            lfoRenormCounter = (lfoRenormCounter + chunk) and 0x7FFF
            remaining -= chunk

            val startEarlyWrite = earlyWriteIdx
            // 1. Wet send conditioning (HPF -> Vocal BP -> soft bound -> Air LPF -> M/S -> earlyBuffer write)
            stageSendConditioningSubBlock(
                interleavedStereo = interleavedStereo,
                sampleOffset = framePos * 2,
                count = chunk,
                startEarlyWrite = startEarlyWrite,
                pocketDip = pocketDip,
                inputLpAlpha = inputLpAlpha,
                oneMinusLp = oneMinusLp,
                sendWidth = sendWidth,
            )
            earlyWriteIdx = (startEarlyWrite + chunk) and earlyMask

            // 2. Early reflections (8-tap stereo + 2-stage all-pass diffusers)
            stageEarlyReflectionsSubBlock(startEarlyWrite, chunk, earlyDiffC)

            // 3. Pre-delayed feed -> 4-stage input diffusers -> 2-stage cross-coupled bloom
            stageInputAndBloomSubBlock(
                startEarlyWrite = startEarlyWrite,
                count = chunk,
                preOff0 = preOff0,
                preFrac = preFrac,
                tankDrive = tankDrive,
                inputDiffCBase = inputDiffCBase,
                bloomDiffC0 = bloomDiffC0,
                bloomDiffC1 = bloomDiffC1,
                effBloomMix = effBloomMix,
            )

            // 4. 8 modulated FDN reads -> 8 nested tank diffusers -> HF damper -> DC block
            for (c in 0 until K_FDN_ORDER) {
                val outBuf = subFdnBuf[c]
                readModulatedFdnSubBlock(
                    line = fdnLines[c],
                    startWrite = fdnWriteIdx[c],
                    baseLen = currentFdnLengths[c],
                    modDepth = modDepth,
                    ch = c,
                    out = outBuf,
                    count = chunk,
                )
                val td = tankDiffusers[c]
                td.index = processAllPassSubBlock(td.buffer, td.delaySamples, td.index, outBuf, chunk, tankDiffC)
                val lineDampMix = (baseDampMix * (0.82f + 0.045f * c.toFloat())).coerceIn(0.02f, 0.90f)
                processTankDampDcSubBlock(
                    data = outBuf,
                    count = chunk,
                    dampAlpha = tankDampAlpha,
                    oneMinusDamp = oneMinusDampAlpha,
                    lineDampMix = lineDampMix,
                    feedback = currentFdnFeedback[c],
                    ch = c,
                )
            }

            // 5. Readout (before overwriting subFdnBuf) + 8x8 WHT + Givens rotation + feedback write
            stageWhtGivensAndWriteFdnSubBlock(chunk, cosG, sinG, effCrossInject)

            // 6. Combine early + late + soft bound + M/S spread + dry/wet output
            stageOutputMixSubBlock(
                interleavedStereo = interleavedStereo,
                sampleOffset = framePos * 2,
                count = chunk,
                erWeight = erWeight,
                lateWeight = lateWeight,
                depthGain = depthGain,
                wetSpreadFactor = wetSpreadFactor,
                dry = dry,
                wet = wet,
                applyOutputCeiling = applyOutputCeiling,
            )

            framePos += chunk
        }
    }

    private fun processAllPassSubBlock(
        buf: FloatArray,
        delayLen: Int,
        startIdx: Int,
        data: FloatArray,
        count: Int,
        coeff: Float,
    ): Int {
        var idx = startIdx
        var i = 0
        while (i < count) {
            val avail = delayLen - idx
            val run = if (avail < count - i) avail else (count - i)
            val end = i + run
            while (i < end) {
                val x = data[i]
                val dd = buf[idx]
                val vn = cleanFloatBitwise(x + dd * coeff)
                buf[idx] = vn
                idx++
                data[i] = cleanFloatBitwise(dd - vn * coeff)
                i++
            }
            if (idx >= delayLen) idx = 0
        }
        return idx
    }

    private fun processBiquadHpfSubBlock(data: FloatArray, count: Int, ch: Int) {
        val b0 = inputHpf.b0
        val b1 = inputHpf.b1
        val b2 = inputHpf.b2
        val a1 = inputHpf.a1
        val a2 = inputHpf.a2
        var z1 = inputHpf.z1[ch]
        var z2 = inputHpf.z2[ch]
        for (i in 0 until count) {
            val x = data[i].toDouble()
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            data[i] = cleanFloatBitwise(y.toFloat())
        }
        if (z1.isFinite() && z2.isFinite()) {
            inputHpf.z1[ch] = z1
            inputHpf.z2[ch] = z2
        } else {
            inputHpf.z1[ch] = 0.0
            inputHpf.z2[ch] = 0.0
        }
    }

    private fun processBiquadBpSubBlock(
        input: FloatArray,
        out: FloatArray,
        count: Int,
        ch: Int,
        pocketDip: Float,
    ) {
        val b0 = vocalPresenceTap.b0
        val b2 = vocalPresenceTap.b2
        val a1 = vocalPresenceTap.a1
        val a2 = vocalPresenceTap.a2
        var z1 = vocalPresenceTap.z1[ch]
        var z2 = vocalPresenceTap.z2[ch]
        for (i in 0 until count) {
            val hp = input[i]
            val x = hp.toDouble()
            val y = b0 * x + z1
            z1 = -a1 * y + z2
            z2 = b2 * x - a2 * y
            val p = hp - y.toFloat() * pocketDip
            val ap = abs(p)
            out[i] = if (ap <= 0.85f) {
                p
            } else {
                val ex = ap - 0.85f
                val b = 0.85f + 0.35f * (ex / (0.35f + ex))
                if (p >= 0f) b else -b
            }
        }
        if (z1.isFinite() && z2.isFinite()) {
            vocalPresenceTap.z1[ch] = z1
            vocalPresenceTap.z2[ch] = z2
        } else {
            vocalPresenceTap.z1[ch] = 0.0
            vocalPresenceTap.z2[ch] = 0.0
        }
    }

    private fun stageSendConditioningSubBlock(
        interleavedStereo: FloatArray,
        sampleOffset: Int,
        count: Int,
        startEarlyWrite: Int,
        pocketDip: Float,
        inputLpAlpha: Float,
        oneMinusLp: Float,
        sendWidth: Float,
    ) {
        val dL = subDryL
        val dR = subDryR
        val wL = subWorkL
        val wR = subWorkR
        var bi = sampleOffset
        for (i in 0 until count) {
            val l = cleanFloatBitwise(interleavedStereo[bi])
            val r = cleanFloatBitwise(interleavedStereo[bi + 1])
            dL[i] = l
            dR[i] = r
            wL[i] = l
            wR[i] = r
            bi += 2
        }

        processBiquadHpfSubBlock(wL, count, 0)
        processBiquadHpfSubBlock(wR, count, 1)
        processBiquadBpSubBlock(wL, wL, count, 0, pocketDip)
        processBiquadBpSubBlock(wR, wR, count, 1, pocketDip)

        val eBufL = earlyBufferL
        val eBufR = earlyBufferR
        val eMask = earlyMask
        var lpL = inputLpState[0]
        var lpR = inputLpState[1]
        var eW = startEarlyWrite
        for (i in 0 until count) {
            val nl = wL[i] * oneMinusLp + lpL * inputLpAlpha
            lpL = nl
            val nr = wR[i] * oneMinusLp + lpR * inputLpAlpha
            lpR = nr
            val mono = 0.5f * (nl + nr)
            eBufL[eW] = cleanFloatBitwise(mono + (nl - mono) * sendWidth)
            eBufR[eW] = cleanFloatBitwise(mono + (nr - mono) * sendWidth)
            eW = (eW + 1) and eMask
        }
        inputLpState[0] = cleanFloatBitwise(lpL)
        inputLpState[1] = cleanFloatBitwise(lpR)
    }

    private fun accumulateEarlyTapsSubBlock(
        eBuf: FloatArray,
        offs: IntArray,
        fracs: FloatArray,
        startEarlyWrite: Int,
        out: FloatArray,
        count: Int,
    ) {
        val eMask = earlyMask
        val gains = currentEarlyGains
        // Tap 0 initializes output buffer
        run {
            val off = offs[0]
            val fr = fracs[0]
            val g = gains[0] * K_EARLY_NORM_SCALE
            var w = startEarlyWrite
            for (i in 0 until count) {
                val k0 = (w + off) and eMask
                val s0 = eBuf[k0]
                out[i] = (s0 + (eBuf[(k0 - 1) and eMask] - s0) * fr) * g
                w++
            }
        }
        // Taps 1..7 accumulate with sequential L1-friendly passes
        for (t in 1 until K_NUM_EARLY_TAPS) {
            val off = offs[t]
            val fr = fracs[t]
            val g = gains[t] * K_EARLY_NORM_SCALE
            var w = startEarlyWrite
            for (i in 0 until count) {
                val k0 = (w + off) and eMask
                val s0 = eBuf[k0]
                out[i] += (s0 + (eBuf[(k0 - 1) and eMask] - s0) * fr) * g
                w++
            }
        }
    }

    private fun stageEarlyReflectionsSubBlock(startEarlyWrite: Int, count: Int, earlyDiffC: Float) {
        val erL = subErL
        val erR = subErR
        accumulateEarlyTapsSubBlock(earlyBufferL, earlyTapOff0L, earlyTapFracL, startEarlyWrite, erL, count)
        accumulateEarlyTapsSubBlock(earlyBufferR, earlyTapOff0R, earlyTapFracR, startEarlyWrite, erR, count)
        for (d in 0 until K_NUM_EARLY_DIFFUSERS) {
            val dl = earlyDiffusersL[d]
            dl.index = processAllPassSubBlock(dl.buffer, dl.delaySamples, dl.index, erL, count, earlyDiffC)
            val dr = earlyDiffusersR[d]
            dr.index = processAllPassSubBlock(dr.buffer, dr.delaySamples, dr.index, erR, count, earlyDiffC)
        }
    }

    private fun stageInputAndBloomSubBlock(
        startEarlyWrite: Int,
        count: Int,
        preOff0: Int,
        preFrac: Float,
        tankDrive: Float,
        inputDiffCBase: Float,
        bloomDiffC0: Float,
        bloomDiffC1: Float,
        effBloomMix: Float,
    ) {
        val eBufL = earlyBufferL
        val eBufR = earlyBufferR
        val eMask = earlyMask
        val diffL = subWorkL
        val diffR = subWorkR
        var w = startEarlyWrite
        for (i in 0 until count) {
            val k0 = (w + preOff0) and eMask
            val k1 = (k0 - 1) and eMask
            val sL = eBufL[k0]
            val sR = eBufR[k0]
            diffL[i] = (sL + (eBufL[k1] - sL) * preFrac) * tankDrive
            diffR[i] = (sR + (eBufR[k1] - sR) * preFrac) * tankDrive
            w++
        }

        val weights = K_INPUT_DIFFUSER_WEIGHTS
        for (d in 0 until K_NUM_INPUT_DIFFUSERS) {
            val c = (inputDiffCBase * weights[d]).coerceIn(0.12f, 0.72f)
            val dl = inputDiffusersL[d]
            dl.index = processAllPassSubBlock(dl.buffer, dl.delaySamples, dl.index, diffL, count, c)
            val dr = inputDiffusersR[d]
            dr.index = processAllPassSubBlock(dr.buffer, dr.delaySamples, dr.index, diffR, count, c)
        }

        // Cross-coupled 2-stage bloom diffuser driven dynamically by Depth
        val bdL0 = bloomDiffusersL[0]; val bdL0b = bdL0.buffer; val bdL0len = bdL0.delaySamples; var bdL0i = bdL0.index
        val bdL1 = bloomDiffusersL[1]; val bdL1b = bdL1.buffer; val bdL1len = bdL1.delaySamples; var bdL1i = bdL1.index
        val bdR0 = bloomDiffusersR[0]; val bdR0b = bdR0.buffer; val bdR0len = bdR0.delaySamples; var bdR0i = bdR0.index
        val bdR1 = bloomDiffusersR[1]; val bdR1b = bdR1.buffer; val bdR1len = bdR1.delaySamples; var bdR1i = bdR1.index
        val outL = subBloomL
        val outR = subBloomR
        var bStL = bloomStateL
        var bStR = bloomStateR
        for (i in 0 until count) {
            val inL = diffL[i]
            val inR = diffR[i]

            var dd = bdL0b[bdL0i]
            var vn = cleanFloatBitwise((inL + 0.30f * bStR) + dd * bloomDiffC0)
            bdL0b[bdL0i] = vn; if (++bdL0i >= bdL0len) bdL0i = 0
            var blL = dd - vn * bloomDiffC0

            dd = bdL1b[bdL1i]
            vn = cleanFloatBitwise(blL + dd * bloomDiffC1)
            bdL1b[bdL1i] = vn; if (++bdL1i >= bdL1len) bdL1i = 0
            blL = dd - vn * bloomDiffC1

            dd = bdR0b[bdR0i]
            vn = cleanFloatBitwise((inR - 0.30f * bStL) + dd * bloomDiffC0)
            bdR0b[bdR0i] = vn; if (++bdR0i >= bdR0len) bdR0i = 0
            var blR = dd - vn * bloomDiffC0

            dd = bdR1b[bdR1i]
            vn = cleanFloatBitwise(blR + dd * bloomDiffC1)
            bdR1b[bdR1i] = vn; if (++bdR1i >= bdR1len) bdR1i = 0
            blR = dd - vn * bloomDiffC1

            bStL = cleanFloatBitwise(blL * bloomLpMix + bStL * bloomLpKeep)
            bStR = cleanFloatBitwise(blR * bloomLpMix + bStR * bloomLpKeep)

            outL[i] = inL + (bStL - inL) * effBloomMix
            outR[i] = inR + (bStR - inR) * effBloomMix
        }
        bdL0.index = bdL0i; bdL1.index = bdL1i
        bdR0.index = bdR0i; bdR1.index = bdR1i
        bloomStateL = bStL; bloomStateR = bStR
    }

    private fun readModulatedFdnSubBlock(
        line: FloatArray,
        startWrite: Int,
        baseLen: Float,
        modDepth: Float,
        ch: Int,
        out: FloatArray,
        count: Int,
    ) {
        val fCap = fdnCapacity
        val fMask = fdnMask
        val maxFdnDelay = (fCap - 4).toFloat()
        var lc = fdnLfoCos[ch]
        var ls = fdnLfoSin[ch]
        val sc = fdnLfoStepCos[ch]
        val ss = fdnLfoStepSin[ch]
        var w = startWrite
        for (i in 0 until count) {
            val nc = lc * sc - ls * ss
            val ns = ls * sc + lc * ss
            lc = nc
            ls = ns
            val exD = (baseLen + ns * modDepth).coerceIn(32.0f, maxFdnDelay)
            val iD = exD.toInt()
            val fr = exD - iD.toFloat()
            val r0 = (w + fCap - iD) and fMask
            val s0 = line[r0]
            out[i] = s0 + (line[(r0 - 1) and fMask] - s0) * fr
            w = (w + 1) and fMask
        }
        fdnLfoCos[ch] = lc
        fdnLfoSin[ch] = ls
    }

    private fun processTankDampDcSubBlock(
        data: FloatArray,
        count: Int,
        dampAlpha: Float,
        oneMinusDamp: Float,
        lineDampMix: Float,
        feedback: Float,
        ch: Int,
    ) {
        var dmState = fdnDampState[ch]
        var dxState = fdnDcStateX[ch]
        var dyState = fdnDcStateY[ch]
        for (i in 0 until count) {
            val dt = data[i]
            val lp = dt * oneMinusDamp + dmState * dampAlpha
            dmState = lp
            val dm = dt + (lp - dt) * lineDampMix
            val dcIn = dm * feedback
            val dcOut = cleanFloatBitwise(K_DC_BLOCK_NORM * (dcIn - dxState) + K_DC_BLOCK_COEFF * dyState)
            dxState = dcIn
            dyState = dcOut
            data[i] = dcOut
        }
        fdnDampState[ch] = cleanFloatBitwise(dmState)
        fdnDcStateX[ch] = cleanFloatBitwise(dxState)
        fdnDcStateY[ch] = cleanFloatBitwise(dyState)
    }

    private fun writeFdnChannelBounded(
        line: FloatArray,
        startWrite: Int,
        src: FloatArray,
        count: Int,
    ): Int {
        val fMask = fdnMask
        var w = startWrite
        for (i in 0 until count) {
            var nv = src[i]
            val av = abs(nv)
            if (av > 1.50f) {
                val e = av - 1.50f
                val b = 1.50f + 0.70f * (e / (0.70f + e))
                nv = if (nv >= 0f) b else -b
            }
            line[w] = cleanFloatBitwise(nv)
            w = (w + 1) and fMask
        }
        return w
    }

    private fun stageWhtGivensAndWriteFdnSubBlock(
        count: Int,
        cosG: Float,
        sinG: Float,
        effCrossInject: Float,
    ) {
        val b0 = subFdnBuf[0]; val b1 = subFdnBuf[1]; val b2 = subFdnBuf[2]; val b3 = subFdnBuf[3]
        val b4 = subFdnBuf[4]; val b5 = subFdnBuf[5]; val b6 = subFdnBuf[6]; val b7 = subFdnBuf[7]
        val inL = subBloomL
        val inR = subBloomR
        val outL = subFdnOutL
        val outR = subFdnOutR
        for (i in 0 until count) {
            val t0 = b0[i]; val t1 = b1[i]; val t2 = b2[i]; val t3 = b3[i]
            val t4 = b4[i]; val t5 = b5[i]; val t6 = b6[i]; val t7 = b7[i]

            // 7. Decorrelated stereo readout computed from tap outputs before in-place WHT overwrite
            outL[i] = 0.55f * ((t0 - t2 + t4 - t6) + 0.25f * (t1 - t5))
            outR[i] = 0.55f * ((t1 - t3 + t5 - t7) + 0.25f * (t0 - t4))

            // 6. Unitary 8x8 Fast Walsh-Hadamard Transform + pairwise Givens rotation + Walsh-flat injection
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

            val tiL = inL[i]
            val tiR = inR[i]
            val injL = tiL + effCrossInject * tiR
            val injR = tiR + effCrossInject * tiL

            b0[i] = (h0 * cosG - h1 * sinG) + injL
            b1[i] = (h0 * sinG + h1 * cosG) + injR
            b2[i] = (h2 * cosG - h3 * sinG) + injL
            b3[i] = (h2 * sinG + h3 * cosG) - injR
            b4[i] = (h4 * cosG - h5 * sinG) + injL
            b5[i] = (h4 * sinG + h5 * cosG) + injR
            b6[i] = (h6 * cosG - h7 * sinG) - injL
            b7[i] = (h6 * sinG + h7 * cosG) + injR
        }
        for (c in 0 until K_FDN_ORDER) {
            fdnWriteIdx[c] = writeFdnChannelBounded(fdnLines[c], fdnWriteIdx[c], subFdnBuf[c], count)
        }
    }

    private fun stageOutputMixSubBlock(
        interleavedStereo: FloatArray,
        sampleOffset: Int,
        count: Int,
        erWeight: Float,
        lateWeight: Float,
        depthGain: Float,
        wetSpreadFactor: Float,
        dry: Float,
        wet: Float,
        applyOutputCeiling: Boolean,
    ) {
        val dL = subDryL
        val dR = subDryR
        val erL = subErL
        val erR = subErR
        val fdnL = subFdnOutL
        val fdnR = subFdnOutR
        var bi = sampleOffset
        if (applyOutputCeiling) {
            for (i in 0 until count) {
                val rwL0 = (erL[i] * erWeight + fdnL[i] * lateWeight) * depthGain
                val arwL = abs(rwL0)
                val rawWetL = if (arwL <= 0.90f) rwL0 else {
                    val e = arwL - 0.90f
                    val b = 0.90f + 0.30f * (e / (0.30f + e))
                    if (rwL0 >= 0f) b else -b
                }
                val rwR0 = (erR[i] * erWeight + fdnR[i] * lateWeight) * depthGain
                val arwR = abs(rwR0)
                val rawWetR = if (arwR <= 0.90f) rwR0 else {
                    val e = arwR - 0.90f
                    val b = 0.90f + 0.30f * (e / (0.30f + e))
                    if (rwR0 >= 0f) b else -b
                }
                val wetMid = 0.5f * (rawWetL + rawWetR)
                val wetSide = 0.5f * (rawWetL - rawWetR) * wetSpreadFactor
                val outL = dL[i] * dry + (wetMid + wetSide) * wet
                val outR = dR[i] * dry + (wetMid - wetSide) * wet
                val aol = abs(outL)
                val boundedL = if (aol <= 0.85f) outL else {
                    val e = aol - 0.85f
                    val b = 0.85f + 0.145f * (e / (0.145f + e))
                    if (outL >= 0f) b else -b
                }
                val aor = abs(outR)
                val boundedR = if (aor <= 0.85f) outR else {
                    val e = aor - 0.85f
                    val b = 0.85f + 0.145f * (e / (0.145f + e))
                    if (outR >= 0f) b else -b
                }
                interleavedStereo[bi] = cleanFloatBitwise(boundedL)
                interleavedStereo[bi + 1] = cleanFloatBitwise(boundedR)
                bi += 2
            }
        } else {
            for (i in 0 until count) {
                val rwL0 = (erL[i] * erWeight + fdnL[i] * lateWeight) * depthGain
                val arwL = abs(rwL0)
                val rawWetL = if (arwL <= 0.90f) rwL0 else {
                    val e = arwL - 0.90f
                    val b = 0.90f + 0.30f * (e / (0.30f + e))
                    if (rwL0 >= 0f) b else -b
                }
                val rwR0 = (erR[i] * erWeight + fdnR[i] * lateWeight) * depthGain
                val arwR = abs(rwR0)
                val rawWetR = if (arwR <= 0.90f) rwR0 else {
                    val e = arwR - 0.90f
                    val b = 0.90f + 0.30f * (e / (0.30f + e))
                    if (rwR0 >= 0f) b else -b
                }
                val wetMid = 0.5f * (rawWetL + rawWetR)
                val wetSide = 0.5f * (rawWetL - rawWetR) * wetSpreadFactor
                interleavedStereo[bi] = cleanFloatBitwise(dL[i] * dry + (wetMid + wetSide) * wet)
                interleavedStereo[bi + 1] = cleanFloatBitwise(dR[i] * dry + (wetMid - wetSide) * wet)
                bi += 2
            }
        }
    }

    private fun stageFadeTankFreeDecaySubBlock(count: Int) {
        val fCap = fdnCapacity
        val fMask = fdnMask
        val maxFdnDelay = (fCap - 4).toFloat()
        val tankDiffC = fadeTankDiffCoeff
        val baseDampMix = fadeBaseDampMix
        val modDepth = fadeFdnModDepth

        for (c in 0 until K_FDN_ORDER) {
            val line = fadeFdnLines[c]
            val outBuf = subFadeBuf[c]
            val baseLen = fadeFdnLengths[c]
            var lc = fadeFdnLfoCos[c]
            var ls = fadeFdnLfoSin[c]
            val sc = fdnLfoStepCos[c]
            val ss = fdnLfoStepSin[c]
            var w = fadeFdnWriteIdx[c]
            for (i in 0 until count) {
                val nc = lc * sc - ls * ss
                val ns = ls * sc + lc * ss
                lc = nc
                ls = ns
                val exD = (baseLen + ns * modDepth).coerceIn(32.0f, maxFdnDelay)
                val iD = exD.toInt()
                val fr = exD - iD.toFloat()
                val r0 = (w + fCap - iD) and fMask
                val s0 = line[r0]
                outBuf[i] = s0 + (line[(r0 - 1) and fMask] - s0) * fr
                w = (w + 1) and fMask
            }
            fadeFdnLfoCos[c] = lc
            fadeFdnLfoSin[c] = ls

            val td = fadeTankDiffusers[c]
            td.index = processAllPassSubBlock(td.buffer, td.delaySamples, td.index, outBuf, count, tankDiffC)

            val lineDampMix = (baseDampMix * (0.82f + 0.045f * c.toFloat())).coerceIn(0.02f, 0.90f)
            val fb = fadeFdnFeedback[c]
            var dmState = fadeFdnDampState[c]
            var dxState = fadeFdnDcStateX[c]
            var dyState = fadeFdnDcStateY[c]
            for (i in 0 until count) {
                val dt = outBuf[i]
                val lp = dt * oneMinusDampAlpha + dmState * tankDampAlpha
                dmState = lp
                val dm = dt + (lp - dt) * lineDampMix
                val dcIn = dm * fb
                val dcOut = cleanFloatBitwise(K_DC_BLOCK_NORM * (dcIn - dxState) + K_DC_BLOCK_COEFF * dyState)
                dxState = dcIn
                dyState = dcOut
                outBuf[i] = dcOut
            }
            fadeFdnDampState[c] = cleanFloatBitwise(dmState)
            fadeFdnDcStateX[c] = cleanFloatBitwise(dxState)
            fadeFdnDcStateY[c] = cleanFloatBitwise(dyState)
        }

        val b0 = subFadeBuf[0]; val b1 = subFadeBuf[1]; val b2 = subFadeBuf[2]; val b3 = subFadeBuf[3]
        val b4 = subFadeBuf[4]; val b5 = subFadeBuf[5]; val b6 = subFadeBuf[6]; val b7 = subFadeBuf[7]
        val outL = subFadeOutL
        val outR = subFadeOutR
        val cosG = fadeGivensCos
        val sinG = fadeGivensSin
        for (i in 0 until count) {
            val t0 = b0[i]; val t1 = b1[i]; val t2 = b2[i]; val t3 = b3[i]
            val t4 = b4[i]; val t5 = b5[i]; val t6 = b6[i]; val t7 = b7[i]

            outL[i] = 0.55f * ((t0 - t2 + t4 - t6) + 0.25f * (t1 - t5))
            outR[i] = 0.55f * ((t1 - t3 + t5 - t7) + 0.25f * (t0 - t4))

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

            // Free decay only: zero new input injected into outgoing tank.
            b0[i] = h0 * cosG - h1 * sinG
            b1[i] = h0 * sinG + h1 * cosG
            b2[i] = h2 * cosG - h3 * sinG
            b3[i] = h2 * sinG + h3 * cosG
            b4[i] = h4 * cosG - h5 * sinG
            b5[i] = h4 * sinG + h5 * cosG
            b6[i] = h6 * cosG - h7 * sinG
            b7[i] = h6 * sinG + h7 * cosG
        }
        for (c in 0 until K_FDN_ORDER) {
            fadeFdnWriteIdx[c] = writeFdnChannelBounded(fadeFdnLines[c], fadeFdnWriteIdx[c], subFadeBuf[c], count)
        }
    }

    private fun stageOutputMixSubBlockRamped(
        interleavedStereo: FloatArray,
        sampleOffset: Int,
        count: Int,
        erWeight: Float,
        lateWeight: Float,
        depthGain: Float,
        startSpreadFactor: Float,
        stepSpreadFactor: Float,
        startDry: Float,
        stepDry: Float,
        startWet: Float,
        stepWet: Float,
        startMix: Float,
        stepMix: Float,
        hasFadeTail: Boolean,
        startFadeOutGain: Float,
        stepFadeOutGain: Float,
        startFadeInGain: Float,
        stepFadeInGain: Float,
        applyOutputCeiling: Boolean,
    ) {
        val dL = subDryL
        val dR = subDryR
        val erL = subErL
        val erR = subErR
        val fdnL = subFdnOutL
        val fdnR = subFdnOutR
        val oldL = subFadeOutL
        val oldR = subFadeOutR
        val oldScale = fadeLateWeight * fadeDepthGain
        val oldSpread = fadeSpreadFactor
        val oldWetMix = fadeWet * fadeEnabledMix
        var bi = sampleOffset
        var spreadF = startSpreadFactor
        var dry = startDry
        var wet = startWet
        var mix = startMix
        var fOut = startFadeOutGain
        var fIn = startFadeInGain
        for (i in 0 until count) {
            val rwL0 = (erL[i] * erWeight + fdnL[i] * lateWeight) * depthGain
            val arwL = abs(rwL0)
            val boundedL = if (arwL <= 0.90f) rwL0 else {
                val e = arwL - 0.90f
                val b = 0.90f + 0.30f * (e / (0.30f + e))
                if (rwL0 >= 0f) b else -b
            }
            val rwR0 = (erR[i] * erWeight + fdnR[i] * lateWeight) * depthGain
            val arwR = abs(rwR0)
            val boundedR = if (arwR <= 0.90f) rwR0 else {
                val e = arwR - 0.90f
                val b = 0.90f + 0.30f * (e / (0.30f + e))
                if (rwR0 >= 0f) b else -b
            }
            val wetMid = 0.5f * (boundedL + boundedR)
            val wetSide = 0.5f * (boundedL - boundedR) * spreadF
            val newWetL = (wetMid + wetSide) * wet * mix * fIn
            val newWetR = (wetMid - wetSide) * wet * mix * fIn

            var totalWetL = newWetL
            var totalWetR = newWetR
            if (hasFadeTail) {
                val fwL0 = oldL[i] * oldScale
                val afwL = abs(fwL0)
                val bOldL = if (afwL <= 0.90f) fwL0 else {
                    val e = afwL - 0.90f
                    val b = 0.90f + 0.30f * (e / (0.30f + e))
                    if (fwL0 >= 0f) b else -b
                }
                val fwR0 = oldR[i] * oldScale
                val afwR = abs(fwR0)
                val bOldR = if (afwR <= 0.90f) fwR0 else {
                    val e = afwR - 0.90f
                    val b = 0.90f + 0.30f * (e / (0.30f + e))
                    if (fwR0 >= 0f) b else -b
                }
                val fMid = 0.5f * (bOldL + bOldR)
                val fSide = 0.5f * (bOldL - bOldR) * oldSpread
                totalWetL += (fMid + fSide) * oldWetMix * fOut
                totalWetR += (fMid - fSide) * oldWetMix * fOut
            }

            val dryL = dL[i]
            val dryR = dR[i]
            val dryGain = 1.0f + (dry - 1.0f) * mix
            val mixedL = dryL * dryGain + totalWetL
            val mixedR = dryR * dryGain + totalWetR
            if (applyOutputCeiling) {
                val aml = abs(mixedL)
                val cL = if (aml <= 0.85f) mixedL else {
                    val e = aml - 0.85f
                    val b = 0.85f + 0.145f * (e / (0.145f + e))
                    if (mixedL >= 0f) b else -b
                }
                val amr = abs(mixedR)
                val cR = if (amr <= 0.85f) mixedR else {
                    val e = amr - 0.85f
                    val b = 0.85f + 0.145f * (e / (0.145f + e))
                    if (mixedR >= 0f) b else -b
                }
                interleavedStereo[bi] = cleanFloatBitwise(cL)
                interleavedStereo[bi + 1] = cleanFloatBitwise(cR)
            } else {
                interleavedStereo[bi] = cleanFloatBitwise(mixedL)
                interleavedStereo[bi + 1] = cleanFloatBitwise(mixedR)
            }
            spreadF += stepSpreadFactor
            dry += stepDry
            wet += stepWet
            mix += stepMix
            fOut += stepFadeOutGain
            fIn += stepFadeInGain
            bi += 2
        }
    }

    private fun advanceAndSnapSmoothing(chunk: Int) {
        val sCoeff = if (chunk == K_RAMP_SUB_BLOCK_FRAMES) {
            smoothCoeff16
        } else {
            1.0f - (1.0f - smoothCoeff).pow(chunk)
        }
        val pCoeff = if (chunk == K_RAMP_SUB_BLOCK_FRAMES) {
            preDelaySmoothCoeff16
        } else {
            1.0f - (1.0f - preDelaySmoothCoeff).pow(chunk)
        }
        val sEps = settleEps(1.0f, smoothCoeff, 2.0e-5f)

        fun stepSnap(cur: Float, tgt: Float, coeff: Float, eps: Float): Float {
            val d = tgt - cur
            return if (abs(d) <= eps) tgt else cur + d * coeff
        }

        currentEnabledMix = stepSnap(currentEnabledMix, targetEnabledMix, sCoeff, sEps)
        currentWet = stepSnap(currentWet, targetWet, sCoeff, sEps)
        currentDry = stepSnap(currentDry, targetDry, sCoeff, sEps)
        currentSpread = stepSnap(currentSpread, targetSpread, sCoeff, sEps)
        currentDamping = stepSnap(currentDamping, targetDamping, sCoeff, sEps)
        currentDistance = stepSnap(currentDistance, targetDistance, sCoeff, sEps)
        currentDepth = stepSnap(currentDepth, targetDepth, sCoeff, sEps)
        currentDiffusion = stepSnap(currentDiffusion, targetDiffusion, sCoeff, sEps)
        currentPreDelaySamples = stepSnap(
            currentPreDelaySamples,
            targetPreDelaySamples,
            pCoeff,
            settleEps(targetPreDelaySamples, preDelaySmoothCoeff, 1.0e-2f),
        )
        currentHfDampScale = stepSnap(currentHfDampScale, targetHfDampScale, sCoeff, sEps)
        currentInputDiffCoeff = stepSnap(currentInputDiffCoeff, targetInputDiffCoeff, sCoeff, sEps)
        currentTankDiffCoeff = stepSnap(currentTankDiffCoeff, targetTankDiffCoeff, sCoeff, sEps)
        currentEarlyDiffCoeff = stepSnap(currentEarlyDiffCoeff, targetEarlyDiffCoeff, sCoeff, sEps)
        currentGivensAngle = stepSnap(currentGivensAngle, targetGivensAngle, sCoeff, sEps)
        currentBloomMix = stepSnap(currentBloomMix, targetBloomMix, sCoeff, sEps)
        currentEarlyLevel = stepSnap(currentEarlyLevel, targetEarlyLevel, sCoeff, sEps)
        currentLateLevel = stepSnap(currentLateLevel, targetLateLevel, sCoeff, sEps)
        currentCrossInject = stepSnap(currentCrossInject, targetCrossInject, sCoeff, sEps)
        currentFdnModDepth = stepSnap(
            currentFdnModDepth,
            targetFdnModDepth,
            sCoeff,
            settleEps(targetFdnModDepth, smoothCoeff, 1.0e-4f),
        )
        currentTankDrive = stepSnap(currentTankDrive, targetTankDrive, sCoeff, sEps)

        for (c in 0 until K_FDN_ORDER) {
            currentFdnFeedback[c] = stepSnap(currentFdnFeedback[c], targetFdnFeedback[c], sCoeff, sEps)
        }

        if (abs(currentGivensAngle - cachedGivensAngle) > 5.0e-4f) {
            cachedGivensAngle = currentGivensAngle
            cachedGivensCos = cos(currentGivensAngle)
            cachedGivensSin = sin(currentGivensAngle)
        }
    }

    /**
     * Unified L1-cache-resident sub-block ramping and 65 ms tail-preserving dual-tank crossfade path.
     * Executes the exact same 6 JIT-warmed sub-block stages as [processBlockSteady] in
     * compact 16-frame chunks while linearly interpolating dry/wet/spread/enable/crossfade output
     * gains per sample (zero zippering, zero tail cutoff, zero allocations).
     */
    private fun processBlockRamping(
        interleavedStereo: FloatArray,
        offsetFrames: Int,
        safeFrames: Int,
        applyOutputCeiling: Boolean,
    ) {
        val invTotalFade = 1.0f / tailCrossfadeTotalFrames.toFloat()
        val halfPi = (0.5 * PI).toFloat()
        var framePos = offsetFrames
        var remaining = safeFrames

        while (remaining > 0) {
            if ((lfoRenormCounter and 255) == 0) {
                renormLfoOscillators()
            }
            val renormDist = 256 - (lfoRenormCounter and 255)
            val preCap = (min(currentPreDelaySamples, targetPreDelaySamples) - 2.0f).toInt()
            val safeCap = min(maxSafeSubBlockFrames(), preCap).coerceIn(1, K_RAMP_SUB_BLOCK_FRAMES)
            val chunk = min(min(remaining, safeCap), renormDist)
            lfoRenormCounter = (lfoRenormCounter + chunk) and 0x7FFF
            remaining -= chunk

            val startWet = currentWet
            val startDry = currentDry
            val startMix = currentEnabledMix
            val startSpreadFactor = 1.28f * currentSpread

            advanceAndSnapSmoothing(chunk)

            val endWet = currentWet
            val endDry = currentDry
            val endMix = currentEnabledMix
            val endSpreadFactor = 1.28f * currentSpread

            val invChunk = 1.0f / chunk.toFloat()
            val stepWet = (endWet - startWet) * invChunk
            val stepDry = (endDry - startDry) * invChunk
            val stepMix = (endMix - startMix) * invChunk
            val stepSpreadFactor = (endSpreadFactor - startSpreadFactor) * invChunk

            val hasFadeTail = tailCrossfadeRemaining > 0
            val startFadeOutGain: Float
            val stepFadeOutGain: Float
            val startFadeInGain: Float
            val stepFadeInGain: Float
            if (hasFadeTail) {
                val remStart = tailCrossfadeRemaining
                val remEnd = max(0, remStart - chunk)
                tailCrossfadeRemaining = remEnd
                val pStart = (1.0f - remStart * invTotalFade).coerceIn(0.0f, 1.0f)
                val pEnd = (1.0f - remEnd * invTotalFade).coerceIn(0.0f, 1.0f)
                val aStart = halfPi * pStart
                val aEnd = halfPi * pEnd
                startFadeOutGain = cos(aStart)
                startFadeInGain = sin(aStart)
                stepFadeOutGain = (cos(aEnd) - startFadeOutGain) * invChunk
                stepFadeInGain = (sin(aEnd) - startFadeInGain) * invChunk
            } else {
                startFadeOutGain = 0.0f
                stepFadeOutGain = 0.0f
                startFadeInGain = 1.0f
                stepFadeInGain = 0.0f
            }

            val depth = currentDepth
            val damping = currentDamping
            val distance = currentDistance
            val hfDampScale = currentHfDampScale
            val diffusion = currentDiffusion

            val pocketDip = 0.28f * depth
            val inputLpAlpha48k = (0.08f + 0.44f * distance + 0.20f * damping * hfDampScale).coerceIn(0.06f, 0.78f)
            val inputLpAlpha = scaleAlphaFrom48k(inputLpAlpha48k)
            val oneMinusLp = 1.0f - inputLpAlpha
            val sendWidth = 0.15f + 0.85f * currentSpread
            val bloomDiffC0 = (0.38f + 0.24f * diffusion).coerceIn(0.30f, 0.64f)
            val bloomDiffC1 = (0.34f + 0.22f * diffusion).coerceIn(0.26f, 0.58f)
            val effBloomMix = (currentBloomMix * (0.30f + 1.05f * depth)).coerceIn(0.0f, 0.92f)
            val baseDampMix = damping * hfDampScale
            val effCrossInject = (currentCrossInject * (0.55f + 0.65f * depth)).coerceIn(0.0f, 0.55f)
            val depthErScale = 1.08f - 0.24f * depth
            val depthLateScale = 0.56f + 0.74f * depth
            val depthGain = 0.76f + 0.44f * depth
            val erWeight = currentEarlyLevel * (1.26f - 0.60f * distance) * depthErScale
            val lateWeight = currentLateLevel * (0.68f + 0.62f * distance) * depthLateScale

            val safePre = currentPreDelaySamples.coerceIn(2.0f, (earlyCapacity - 4).toFloat())
            val preD0 = safePre.toInt()
            val preOff0 = (earlyCapacity - preD0) and earlyMask
            val preFrac = safePre - preD0.toFloat()

            val startEarlyWrite = earlyWriteIdx
            stageSendConditioningSubBlock(
                interleavedStereo = interleavedStereo,
                sampleOffset = framePos * 2,
                count = chunk,
                startEarlyWrite = startEarlyWrite,
                pocketDip = pocketDip,
                inputLpAlpha = inputLpAlpha,
                oneMinusLp = oneMinusLp,
                sendWidth = sendWidth,
            )
            earlyWriteIdx = (startEarlyWrite + chunk) and earlyMask

            stageEarlyReflectionsSubBlock(startEarlyWrite, chunk, currentEarlyDiffCoeff)

            stageInputAndBloomSubBlock(
                startEarlyWrite = startEarlyWrite,
                count = chunk,
                preOff0 = preOff0,
                preFrac = preFrac,
                tankDrive = currentTankDrive,
                inputDiffCBase = currentInputDiffCoeff,
                bloomDiffC0 = bloomDiffC0,
                bloomDiffC1 = bloomDiffC1,
                effBloomMix = effBloomMix,
            )

            val tankDiffC = currentTankDiffCoeff
            val modDepth = currentFdnModDepth
            for (c in 0 until K_FDN_ORDER) {
                val outBuf = subFdnBuf[c]
                readModulatedFdnSubBlock(
                    line = fdnLines[c],
                    startWrite = fdnWriteIdx[c],
                    baseLen = currentFdnLengths[c],
                    modDepth = modDepth,
                    ch = c,
                    out = outBuf,
                    count = chunk,
                )
                val td = tankDiffusers[c]
                td.index = processAllPassSubBlock(td.buffer, td.delaySamples, td.index, outBuf, chunk, tankDiffC)
                val lineDampMix = (baseDampMix * (0.82f + 0.045f * c.toFloat())).coerceIn(0.02f, 0.90f)
                processTankDampDcSubBlock(
                    data = outBuf,
                    count = chunk,
                    dampAlpha = tankDampAlpha,
                    oneMinusDamp = oneMinusDampAlpha,
                    lineDampMix = lineDampMix,
                    feedback = currentFdnFeedback[c],
                    ch = c,
                )
            }

            stageWhtGivensAndWriteFdnSubBlock(chunk, cachedGivensCos, cachedGivensSin, effCrossInject)
            if (hasFadeTail) {
                stageFadeTankFreeDecaySubBlock(chunk)
            }

            stageOutputMixSubBlockRamped(
                interleavedStereo = interleavedStereo,
                sampleOffset = framePos * 2,
                count = chunk,
                erWeight = erWeight,
                lateWeight = lateWeight,
                depthGain = depthGain,
                startSpreadFactor = startSpreadFactor,
                stepSpreadFactor = stepSpreadFactor,
                startDry = startDry,
                stepDry = stepDry,
                startWet = startWet,
                stepWet = stepWet,
                startMix = startMix,
                stepMix = stepMix,
                hasFadeTail = hasFadeTail,
                startFadeOutGain = startFadeOutGain,
                stepFadeOutGain = stepFadeOutGain,
                startFadeInGain = startFadeInGain,
                stepFadeInGain = stepFadeInGain,
                applyOutputCeiling = applyOutputCeiling,
            )

            if (hasFadeTail && tailCrossfadeRemaining == 0) {
                clearFadeTank()
            }

            framePos += chunk
        }

        if (isAllParamsSettled()) {
            paramsSettledCached = true
            steadyConstantsDirty = true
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
        const val STEREO_WIDTH_DEFAULT_PCT = 140f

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
        private const val K_SUB_BLOCK_FRAMES = 64
        private const val K_RAMP_SUB_BLOCK_FRAMES = 16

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
        internal const val K_REVERB_SEND_HPF_HZ = 220.0f
        internal const val K_VOCAL_POCKET_HZ = 2050.0f
        internal const val K_VOCAL_POCKET_Q = 1.05f
        internal const val K_TANK_DAMP_FILTER_HZ = 3600.0f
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
        internal val K_LFO_RATES_HZ = floatArrayOf(
            0.31f, 0.41f, 0.53f, 0.67f, 0.79f, 0.94f, 1.09f, 1.27f,
        )

        // Exact PlayFi-7 acoustic arrays/coefficients preserved verbatim + Part 2 algorithm identities/spread/distance
        internal val K_ALGORITHM_PROFILES = arrayOf(
            // 0: Intimate Studio - Room 36%, Decay 0.85 s, Damping 50%, Spread 76%, Distance 20%, Depth 38%, Diffusion 66%
            AlgorithmProfile(
                id = 0,
                name = "Intimate Studio",
                roomSizePercent = 36f,
                decaySeconds = 0.85f,
                dampingPercent = 50f,
                spreadPercent = 76f,
                distancePercent = 20f,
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
            // 1: Acoustic Wood - Room 54%, Decay 1.40 s, Damping 54%, Spread 86%, Distance 34%, Depth 50%, Diffusion 74%
            AlgorithmProfile(
                id = 1,
                name = "Acoustic Wood",
                roomSizePercent = 54f,
                decaySeconds = 1.40f,
                dampingPercent = 54f,
                spreadPercent = 86f,
                distancePercent = 34f,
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
            // 2: Concert Stage - Room 72%, Decay 2.10 s, Damping 40%, Spread 94%, Distance 48%, Depth 64%, Diffusion 80%
            AlgorithmProfile(
                id = 2,
                name = "Concert Stage",
                roomSizePercent = 72f,
                decaySeconds = 2.10f,
                dampingPercent = 40f,
                spreadPercent = 94f,
                distancePercent = 48f,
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
            // 3: Cathedral Air - Room 88%, Decay 3.10 s, Damping 28%, Spread 98%, Distance 68%, Depth 76%, Diffusion 86%
            AlgorithmProfile(
                id = 3,
                name = "Cathedral Air",
                roomSizePercent = 88f,
                decaySeconds = 3.10f,
                dampingPercent = 28f,
                spreadPercent = 98f,
                distancePercent = 68f,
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
            // 4: Cinematic Horizon - Room 92%, Decay 3.85 s, Damping 32%, Spread 100%, Distance 76%, Depth 84%, Diffusion 90%
            AlgorithmProfile(
                id = 4,
                name = "Cinematic Horizon",
                roomSizePercent = 92f,
                decaySeconds = 3.85f,
                dampingPercent = 32f,
                spreadPercent = 100f,
                distancePercent = 76f,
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
            // 5: Velvet Bloom - Room 76%, Decay 2.75 s, Damping 34%, Spread 100%, Distance 58%, Depth 90%, Diffusion 94%
            AlgorithmProfile(
                id = 5,
                name = "Velvet Bloom",
                roomSizePercent = 76f,
                decaySeconds = 2.75f,
                dampingPercent = 34f,
                spreadPercent = 100f,
                distancePercent = 58f,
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

        private fun computeBlockSmoothingCoeff(sampleRate: Double, timeMs: Double, blockFrames: Int): Float {
            val safeRate = max(sampleRate, 1.0)
            val safeMs = max(timeMs, 0.1)
            val samples = (safeMs * 0.001) * safeRate
            return (1.0 - exp(-blockFrames.toDouble() / samples)).toFloat()
        }

        private fun cleanFloatBitwise(x: Float): Float {
            val bits = java.lang.Float.floatToRawIntBits(x)
            val absBits = bits and 0x7FFFFFFF
            val keepMask = ((0x1FFFFFFF - absBits) and (absBits - 0x7F800000)) shr 31
            return java.lang.Float.intBitsToFloat(bits and keepMask)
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
