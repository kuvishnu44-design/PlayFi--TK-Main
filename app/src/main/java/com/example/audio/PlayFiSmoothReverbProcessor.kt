package com.example.audio

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Snapshot of the internal reverb engine parameters mapped from [ReverbState]
 * (or set directly in DSP verification tests).
 */
data class ReverbInternalParams(
    val decayTimeSeconds: Float = PlayFiSmoothReverbProcessor.DECAY_TIME_DEFAULT_SEC,
    val preDelayMs: Float = PlayFiSmoothReverbProcessor.PRE_DELAY_DEFAULT_MS,
    val diffusionPercent: Float = PlayFiSmoothReverbProcessor.DIFFUSION_DEFAULT_PCT,
    val sizePercent: Float = PlayFiSmoothReverbProcessor.SIZE_DEFAULT_PCT,
    val dampingPercent: Float = PlayFiSmoothReverbProcessor.DAMPING_DEFAULT_PCT,
    val stereoWidthPercent: Float = PlayFiSmoothReverbProcessor.STEREO_WIDTH_DEFAULT_PCT,
    val modulationDepthPercent: Float = PlayFiSmoothReverbProcessor.MOD_DEPTH_DEFAULT_PCT,
    val modulationRateHz: Float = PlayFiSmoothReverbProcessor.MOD_RATE_DEFAULT_HZ,
    val wetDryMixPercent: Float = ReverbState.DEFAULT_VOLUME_PERCENT,
)

/**
 * Real-time-safe full-range lush ambient stereo reverb DSP processor.
 *
 * Architecture:
 *  - Full-range reverb processing (150 Hz - 20 kHz, zero fixed crossover restriction)
 *  - Original dry stereo signal preserved cleanly with distance-controlled Direct-to-Reverberant balance
 *  - Gentle 72 Hz 1st-order bilinear HPF on reverb send only (prevents sub-bass mud while keeping 150 Hz warm)
 *  - Smoothly interpolated stereo pre-delay (0..100 ms) with zero slapback split into the FDN
 *  - Continuous 4-stage modulated cross-coupled Early Bloom all-pass cloud (stage-wise, cache-friendly)
 *  - Deep 6-stage modulated cross-coupled stereo all-pass diffusion network (stage-wise, cache-friendly)
 *  - Size-scalable (0..100%) 16-channel modulated FDN with mutually coprime prime delays (0.2..8.0 s RT60)
 *  - Orthogonal signed-permuted 16x16 Walsh-Hadamard feedback matrix (zero axial/metallic ringing)
 *  - Per-channel delay-normalized frequency-dependent loop damping (uniform silky HF roll-off + 60 Hz LF guard)
 *  - 4-stage modulated post-FDN stereo decorrelation + atmospheric distance air-absorption filter
 *  - Mono-compatible Mid/Side stereo width & diffusion mixer (0..200% width / 0..100% Spread)
 *  - Smooth C1 algebraic headroom limiter above 0.95 (zero clipping, zero transcendental math)
 *  - Lock-free atomic target snapshot publishing + wait-free AtomicBoolean reset
 *  - Per-feedback-sample denormal flushing inside all-pass & FDN loops
 *  - Non-finite state self-healing + strictly zero heap allocations inside audio processing paths
 */
class PlayFiSmoothReverbProcessor(
    sampleRate: Float = 48_000f,
) {
    private val sr: Double = sampleRate.toDouble().let { if (it.isFinite()) it else 48_000.0 }.coerceIn(8_000.0, 192_000.0)
    private val srFloat: Float = sr.toFloat()

    // Per-sample and 16-sample control-rate exponential smoothing coefficients
    private val paramSmoothAlpha: Float = (1.0 - exp(-1.0 / (sr * 0.018))).toFloat()
    private val fastSmoothAlpha: Float = (1.0 - exp(-1.0 / (sr * 0.012))).toFloat()
    private val pA16: Float = (1.0 - (1.0 - paramSmoothAlpha.toDouble()).pow(CONTROL_STRIDE.toDouble()))
        .toFloat()
        .coerceIn(0.001f, 0.35f)
    private val controlStepRate: Float = (TWO_PI / sr * CONTROL_STRIDE.toDouble()).toFloat()

    /**
     * Immutable control snapshot published atomically to the audio thread.
     * The audio thread reads this single @Volatile reference once per block
     * without ever taking a lock or observing torn partial updates.
     */
    private class ReverbTargetSnapshot(
        val mechanismEnabled: Boolean,
        val volumePercent: Float,
        val distancePercent: Float,
        val spreadPercent: Float,
        val decayTimeSeconds: Float,
        val preDelayMs: Float,
        val diffusionPercent: Float,
        val sizePercent: Float,
        val dampingPercent: Float,
        val stereoWidthPercent: Float,
        val modulationDepthPercent: Float,
        val modulationRateHz: Float,
        val wetDryMixPercent: Float,
        val targetMechanismMix: Float,
        val targetWetGain: Float,
        val targetDryGain: Float,
        val targetWidthNorm: Float,
        val targetPreDelaySamples: Float,
        val targetDiffusionCoeff: Float,
        val targetSizeScale: Float,
        val targetDampingNorm: Float,
        val targetAirLpCoeff: Float,
        val targetErMix: Float,
        val targetLateMix: Float,
        val targetDecayTimeSec: Float,
        val targetModDepthNorm: Float,
        val targetModRateHz: Float,
    )

    // Fully lock-free atomic snapshot reference; ZERO locks in both control and audio paths.
    private val targetSnapshotRef: AtomicReference<ReverbTargetSnapshot>

    // Audio-thread-owned smoothed scalar parameters
    private var smoothMechanismMix = 1f
    private var smoothWetGain = 0.45f
    private var smoothDryGain = 0.95f
    private var smoothWidthNorm = 1.30f
    private var smoothPreDelaySamples = (sr * 0.0255).toFloat()
    private var smoothDiffusionCoeff = 0.65f
    private var smoothSizeScale = 1.05f
    private var smoothDampingNorm = 0.448f
    private var smoothAirLpCoeff = 0.45f
    private var smoothErMix = 0.38f
    private var smoothLateMix = 0.85f
    private var smoothDecayTimeSec = DECAY_TIME_DEFAULT_SEC
    private var smoothModDepthNorm = 0.005f
    private var smoothModRateHz = MOD_RATE_DEFAULT_HZ

    // Gentle 96 Hz 1st-order bilinear HPF + silky 6.2 kHz LPF on reverb send only
    // (removes sub-bass mud & harsh sibilant/EQ-boosted HF before entering the ambient cloud)
    private val sendHpCoeffA: Float
    private val sendHpGainNorm: Float
    private val sendLpCoeff: Float = (1.0 - exp(-TWO_PI * min(6200.0, sr * 0.42) / sr)).toFloat()
    private var sendHpPrevInL = 0f
    private var sendHpPrevInR = 0f
    private var sendHpStateL = 0f
    private var sendHpStateR = 0f
    private var sendLpStateL = 0f
    private var sendLpStateR = 0f

    // Pre-delay stereo flat ring buffers (0..100 ms)
    private val preDelayBufL: FloatArray
    private val preDelayMaskL: Int
    private var preDelayWriteL = 0
    private val preDelayBufR: FloatArray
    private val preDelayMaskR: Int
    private var preDelayWriteR = 0

    // Continuous 4-stage Early Bloom all-pass cloud (no discrete reflection points)
    private val erBufL: Array<FloatArray>
    private val erBufR: Array<FloatArray>
    private val erMaskL = IntArray(EARLY_BLOOM_STAGES)
    private val erMaskR = IntArray(EARLY_BLOOM_STAGES)
    private val erWriteL = IntArray(EARLY_BLOOM_STAGES)
    private val erWriteR = IntArray(EARLY_BLOOM_STAGES)
    private val erBaseIntL = IntArray(EARLY_BLOOM_STAGES)
    private val erBaseIntR = IntArray(EARLY_BLOOM_STAGES)
    private val erBloomBaseL = FloatArray(EARLY_BLOOM_STAGES)
    private val erBloomBaseR = FloatArray(EARLY_BLOOM_STAGES)
    private val erBloomLfoPhaseL = FloatArray(EARLY_BLOOM_STAGES)
    private val erBloomLfoPhaseR = FloatArray(EARLY_BLOOM_STAGES)
    private val erSoftLpCoeff: Float = (1.0 - exp(-TWO_PI * min(2800.0, sr * 0.36) / sr)).toFloat()
    private var erSoftLpStateL = 0f
    private var erSoftLpStateR = 0f

    // Deep 8-stage modulated stereo all-pass diffusion network
    private val diffBufL: Array<FloatArray>
    private val diffBufR: Array<FloatArray>
    private val diffMaskL = IntArray(DIFFUSER_STAGES)
    private val diffMaskR = IntArray(DIFFUSER_STAGES)
    private val diffWriteL = IntArray(DIFFUSER_STAGES)
    private val diffWriteR = IntArray(DIFFUSER_STAGES)
    private val diffBaseIntL = IntArray(DIFFUSER_STAGES)
    private val diffBaseIntR = IntArray(DIFFUSER_STAGES)
    private val diffBaseL = FloatArray(DIFFUSER_STAGES)
    private val diffBaseR = FloatArray(DIFFUSER_STAGES)
    private val diffLfoPhaseL = FloatArray(DIFFUSER_STAGES)
    private val diffLfoPhaseR = FloatArray(DIFFUSER_STAGES)

    // 8-channel size-scalable modulated Feedback Delay Network (FDN) — cache-resident & register-hoisted
    private val fdnBufs: Array<FloatArray>
    private val fdnMasks = IntArray(FDN_CHANNELS)
    private val fdnWriteIdx = IntArray(FDN_CHANNELS)
    private val fdnBaseLen = FloatArray(FDN_CHANNELS)
    private val fdnDelaySec = FloatArray(FDN_CHANNELS)
    private val fdnDecayGains = FloatArray(FDN_CHANNELS)
    private val fdnChannelDampCoeff = FloatArray(FDN_CHANNELS)
    private val fdnChannelOneMinusDamp = FloatArray(FDN_CHANNELS)
    // Precomputed (1 - damp) * decayGain * WHT_COUPLE_SCALE to eliminate 80 mults/sample in the FDN loop
    private val fdnIpDec = FloatArray(FDN_CHANNELS)
    private val fdnDampLpState = FloatArray(FDN_CHANNELS)
    private val fdnLfHpState = FloatArray(FDN_CHANNELS)
    private val fdnLfoPhase = FloatArray(FDN_CHANNELS)
    private val fdnInt = IntArray(FDN_CHANNELS)
    private val fdnFrac = FloatArray(FDN_CHANNELS)
    private val fdnLfHpCoeff: Float = exp(-TWO_PI * 60.0 / sr).toFloat()
    private val fdnLfOneMinusHpCoeff: Float = 1f - fdnLfHpCoeff
    private var lastAppliedDecaySec = -1f
    private var lastAppliedSizeScale = -1f
    private var lastAppliedDampingNorm = -1f

    // 4-stage modulated post-FDN stereo decorrelation
    private val postBufL: Array<FloatArray>
    private val postBufR: Array<FloatArray>
    private val postMaskL = IntArray(POST_DECOR_STAGES)
    private val postMaskR = IntArray(POST_DECOR_STAGES)
    private val postWriteL = IntArray(POST_DECOR_STAGES)
    private val postWriteR = IntArray(POST_DECOR_STAGES)
    private val postBaseIntL = IntArray(POST_DECOR_STAGES)
    private val postBaseIntR = IntArray(POST_DECOR_STAGES)
    private val postBaseL = FloatArray(POST_DECOR_STAGES)
    private val postBaseR = FloatArray(POST_DECOR_STAGES)
    private val postLfoPhaseL = FloatArray(POST_DECOR_STAGES)
    private val postLfoPhaseR = FloatArray(POST_DECOR_STAGES)

    // Atmospheric distance air-absorption LPF & DC protection
    private var outAirStateL = 0f
    private var outAirStateR = 0f
    private val outDcHpCoeff: Float = exp(-TWO_PI * 18.0 / sr).toFloat()
    private val outDcOneMinusCoeff: Float = 1f - outDcHpCoeff
    private var outDcStateL = 0f
    private var outDcStateR = 0f

    // Stereo width mixer cached scalars
    private var cachedWidthValue = -1f
    private var cachedMidGain = 0.844f
    private var cachedSideGain = 0.936f
    private var cachedWidthNorm = 1.12f

    private var hasProcessedAnyBlock = false
    private var reverbWasActive = false

    // Wait-free reset flag; reset() never mutates active delay buffers from caller threads.
    private val pendingReset = AtomicBoolean(false)

    // Preallocated fixed-size zero-allocation working buffers (chunked at MAX_CHUNK_FRAMES)
    private val erScratchL = FloatArray(MAX_CHUNK_FRAMES)
    private val erScratchR = FloatArray(MAX_CHUNK_FRAMES)
    private val lateScratchL = FloatArray(MAX_CHUNK_FRAMES)
    private val lateScratchR = FloatArray(MAX_CHUNK_FRAMES)
    private val postScratchL = FloatArray(MAX_CHUNK_FRAMES)
    private val postScratchR = FloatArray(MAX_CHUNK_FRAMES)
    private val mechMixScratch = FloatArray(MAX_CHUNK_FRAMES)
    private val ctrlStepsCap = (MAX_CHUNK_FRAMES + CONTROL_MASK) shr CONTROL_SHIFT
    private val sizeScaleScratch = FloatArray(ctrlStepsCap)
    private val gDiffScratch = FloatArray(ctrlStepsCap)
    private val gBloomScratch = FloatArray(ctrlStepsCap)
    private val airLpScratch = FloatArray(ctrlStepsCap)
    private val modDepthScratch = FloatArray(ctrlStepsCap)
    private val modRateScratch = FloatArray(ctrlStepsCap)
    private val planarScratch = FloatArray(MAX_CHUNK_FRAMES * 2)
    // Compact L1-resident micro-block scratch (16 * 32 * 4B = 2 KB) so FDN methods stay <60 DEX registers on ART
    private val fdnSubTap = Array(FDN_CHANNELS) { FloatArray(CONTROL_STRIDE) }

    init {
        val sendHpFc = min(96.0, sr * 0.15)
        val gHp = tan(PI * sendHpFc / sr)
        sendHpGainNorm = (1.0 / (1.0 + gHp)).toFloat()
        sendHpCoeffA = ((1.0 - gHp) / (1.0 + gHp)).toFloat()

        val maxPreDelaySamples = ceil(sr * 0.105).toInt() + 16
        val preCap = nextPow2Cap(maxPreDelaySamples)
        preDelayBufL = FloatArray(preCap)
        preDelayMaskL = preCap - 1
        preDelayBufR = FloatArray(preCap)
        preDelayMaskR = preCap - 1

        val diffMargin = ceil(sr * 0.002).toInt() + 32
        erBufL = Array(EARLY_BLOOM_STAGES) { s ->
            val dL = scalePrimeDelay(ER_BLOOM_SAMPLES_L[s], sr)
            erBaseIntL[s] = dL
            erBloomBaseL[s] = dL.toFloat()
            erBloomLfoPhaseL[s] = (TWO_PI * (s.toDouble() / EARLY_BLOOM_STAGES.toDouble())).toFloat()
            val cap = nextPow2Cap(dL + diffMargin)
            erMaskL[s] = cap - 1
            FloatArray(cap)
        }
        erBufR = Array(EARLY_BLOOM_STAGES) { s ->
            val dR = scalePrimeDelay(ER_BLOOM_SAMPLES_R[s], sr)
            erBaseIntR[s] = dR
            erBloomBaseR[s] = dR.toFloat()
            erBloomLfoPhaseR[s] = (TWO_PI * ((s.toDouble() + 0.5) / EARLY_BLOOM_STAGES.toDouble())).toFloat()
            val cap = nextPow2Cap(dR + diffMargin)
            erMaskR[s] = cap - 1
            FloatArray(cap)
        }

        diffBufL = Array(DIFFUSER_STAGES) { s ->
            val dL = scalePrimeDelay(DIFF_BASE_SAMPLES_L[s], sr)
            diffBaseIntL[s] = dL
            diffBaseL[s] = dL.toFloat()
            diffLfoPhaseL[s] = (TWO_PI * (s.toDouble() / DIFFUSER_STAGES.toDouble())).toFloat()
            val cap = nextPow2Cap(dL + diffMargin)
            diffMaskL[s] = cap - 1
            FloatArray(cap)
        }
        diffBufR = Array(DIFFUSER_STAGES) { s ->
            val dR = scalePrimeDelay(DIFF_BASE_SAMPLES_R[s], sr)
            diffBaseIntR[s] = dR
            diffBaseR[s] = dR.toFloat()
            diffLfoPhaseR[s] = (TWO_PI * ((s.toDouble() + 0.5) / DIFFUSER_STAGES.toDouble())).toFloat()
            val cap = nextPow2Cap(dR + diffMargin)
            diffMaskR[s] = cap - 1
            FloatArray(cap)
        }

        val modMargin = ceil(sr * 0.004).toInt() + 16
        fdnBufs = Array(FDN_CHANNELS) { c ->
            val len = scalePrimeDelay(FDN_BASE_SAMPLES_48K[c], sr)
            val maxScaled = ceil(len.toDouble() * 1.32).toInt() + modMargin
            fdnBaseLen[c] = len.toFloat()
            fdnDelaySec[c] = (len.toDouble() / sr).toFloat()
            fdnLfoPhase[c] = (TWO_PI * (c.toDouble() / FDN_CHANNELS.toDouble())).toFloat()
            val cap = nextPow2Cap(maxScaled)
            fdnMasks[c] = cap - 1
            FloatArray(cap)
        }

        postBufL = Array(POST_DECOR_STAGES) { s ->
            val dL = scalePrimeDelay(POST_DECOR_SAMPLES_L[s], sr)
            postBaseIntL[s] = dL
            postBaseL[s] = dL.toFloat()
            postLfoPhaseL[s] = (TWO_PI * (s.toDouble() / POST_DECOR_STAGES.toDouble())).toFloat()
            val cap = nextPow2Cap(dL + diffMargin)
            postMaskL[s] = cap - 1
            FloatArray(cap)
        }
        postBufR = Array(POST_DECOR_STAGES) { s ->
            val dR = scalePrimeDelay(POST_DECOR_SAMPLES_R[s], sr)
            postBaseIntR[s] = dR
            postBaseR[s] = dR.toFloat()
            postLfoPhaseR[s] = (TWO_PI * ((s.toDouble() + 0.5) / POST_DECOR_STAGES.toDouble())).toFloat()
            val cap = nextPow2Cap(dR + diffMargin)
            postMaskR[s] = cap - 1
            FloatArray(cap)
        }

        val initDist = ReverbState.DEFAULT_DISTANCE_PERCENT
        val initVol = ReverbState.DEFAULT_VOLUME_PERCENT
        val initSpread = ReverbState.DEFAULT_SPREAD_PERCENT
        val (dDecay, dPre, dDiff, dSize, dDamp) = mapDistanceToInternal(initDist)
        val initSnap = buildSnapshot(
            mechanismEnabled = true,
            volumePercent = initVol,
            distancePercent = initDist,
            spreadPercent = initSpread,
            decayTimeSeconds = dDecay,
            preDelayMs = dPre,
            diffusionPercent = dDiff,
            sizePercent = dSize,
            dampingPercent = dDamp,
            stereoWidthPercent = sanitizeClamp(initSpread * 2f, STEREO_WIDTH_MIN_PCT, STEREO_WIDTH_MAX_PCT),
            modulationDepthPercent = MOD_DEPTH_DEFAULT_PCT,
            modulationRateHz = MOD_RATE_DEFAULT_HZ,
            wetDryMixPercent = initVol,
        )
        targetSnapshotRef = AtomicReference(initSnap)
        snapSmoothingToTargets(initSnap)
        resetInternal()
    }

    private inline fun updateSnapshot(transform: (ReverbTargetSnapshot) -> ReverbTargetSnapshot) {
        while (true) {
            val prev = targetSnapshotRef.get()
            val next = transform(prev)
            if (next === prev || targetSnapshotRef.compareAndSet(prev, next)) {
                return
            }
        }
    }

    fun applyState(state: ReverbState, masterEnabled: Boolean = true) {
        val effEnabled = masterEnabled && state.enabled
        val clampedVol = sanitizeClamp(state.volumePercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val clampedDist = sanitizeClamp(state.distancePercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val clampedSpread = sanitizeClamp(state.spreadPercent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)

        updateSnapshot { prev ->
            val distChanged = abs(clampedDist - prev.distancePercent) > 1e-4f
            if (effEnabled == prev.mechanismEnabled &&
                abs(clampedVol - prev.volumePercent) <= 1e-4f &&
                !distChanged &&
                abs(clampedSpread - prev.spreadPercent) <= 1e-4f
            ) {
                return@updateSnapshot prev
            }

            val decay: Float
            val preMs: Float
            val diffPct: Float
            val sizePct: Float
            val dampPct: Float
            if (distChanged) {
                val mapped = mapDistanceToInternal(clampedDist)
                decay = mapped.decayTimeSeconds
                preMs = mapped.preDelayMs
                diffPct = mapped.diffusionPercent
                sizePct = mapped.sizePercent
                dampPct = mapped.dampingPercent
            } else {
                decay = prev.decayTimeSeconds
                preMs = prev.preDelayMs
                diffPct = prev.diffusionPercent
                sizePct = prev.sizePercent
                dampPct = prev.dampingPercent
            }

            buildSnapshot(
                mechanismEnabled = effEnabled,
                volumePercent = clampedVol,
                distancePercent = clampedDist,
                spreadPercent = clampedSpread,
                decayTimeSeconds = decay,
                preDelayMs = preMs,
                diffusionPercent = diffPct,
                sizePercent = sizePct,
                dampingPercent = dampPct,
                stereoWidthPercent = sanitizeClamp(clampedSpread * 2f, STEREO_WIDTH_MIN_PCT, STEREO_WIDTH_MAX_PCT),
                modulationDepthPercent = prev.modulationDepthPercent,
                modulationRateHz = prev.modulationRateHz,
                wetDryMixPercent = clampedVol,
            )
        }
    }

    fun setMechanismEnabled(enabled: Boolean) {
        updateSnapshot { p ->
            buildSnapshot(
                enabled, p.volumePercent, p.distancePercent, p.spreadPercent,
                p.decayTimeSeconds, p.preDelayMs, p.diffusionPercent, p.sizePercent,
                p.dampingPercent, p.stereoWidthPercent, p.modulationDepthPercent,
                p.modulationRateHz, p.wetDryMixPercent,
            )
        }
    }

    fun setVolumePercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        updateSnapshot { p ->
            buildSnapshot(
                p.mechanismEnabled, clamped, p.distancePercent, p.spreadPercent,
                p.decayTimeSeconds, p.preDelayMs, p.diffusionPercent, p.sizePercent,
                p.dampingPercent, p.stereoWidthPercent, p.modulationDepthPercent,
                p.modulationRateHz, clamped,
            )
        }
    }

    fun setDistancePercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val mapped = mapDistanceToInternal(clamped)
        updateSnapshot { p ->
            buildSnapshot(
                p.mechanismEnabled, p.volumePercent, clamped, p.spreadPercent,
                mapped.decayTimeSeconds, mapped.preDelayMs, mapped.diffusionPercent, mapped.sizePercent,
                mapped.dampingPercent, p.stereoWidthPercent, p.modulationDepthPercent,
                p.modulationRateHz, p.wetDryMixPercent,
            )
        }
    }

    fun setSpreadPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        val widthPct = sanitizeClamp(clamped * 2f, STEREO_WIDTH_MIN_PCT, STEREO_WIDTH_MAX_PCT)
        updateSnapshot { p ->
            buildSnapshot(
                p.mechanismEnabled, p.volumePercent, p.distancePercent, clamped,
                p.decayTimeSeconds, p.preDelayMs, p.diffusionPercent, p.sizePercent,
                p.dampingPercent, widthPct, p.modulationDepthPercent,
                p.modulationRateHz, p.wetDryMixPercent,
            )
        }
    }

    fun setDecayTimeSeconds(seconds: Float) {
        val clamped = sanitizeClamp(seconds, DECAY_TIME_MIN_SEC, DECAY_TIME_MAX_SEC)
        updateSnapshot { p ->
            buildSnapshot(
                p.mechanismEnabled, p.volumePercent, p.distancePercent, p.spreadPercent,
                clamped, p.preDelayMs, p.diffusionPercent, p.sizePercent,
                p.dampingPercent, p.stereoWidthPercent, p.modulationDepthPercent,
                p.modulationRateHz, p.wetDryMixPercent,
            )
        }
    }

    fun setPreDelayMs(milliseconds: Float) {
        val clamped = sanitizeClamp(milliseconds, PRE_DELAY_MIN_MS, PRE_DELAY_MAX_MS)
        updateSnapshot { p ->
            buildSnapshot(
                p.mechanismEnabled, p.volumePercent, p.distancePercent, p.spreadPercent,
                p.decayTimeSeconds, clamped, p.diffusionPercent, p.sizePercent,
                p.dampingPercent, p.stereoWidthPercent, p.modulationDepthPercent,
                p.modulationRateHz, p.wetDryMixPercent,
            )
        }
    }

    fun setDiffusionPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, DIFFUSION_MIN_PCT, DIFFUSION_MAX_PCT)
        updateSnapshot { p ->
            buildSnapshot(
                p.mechanismEnabled, p.volumePercent, p.distancePercent, p.spreadPercent,
                p.decayTimeSeconds, p.preDelayMs, clamped, p.sizePercent,
                p.dampingPercent, p.stereoWidthPercent, p.modulationDepthPercent,
                p.modulationRateHz, p.wetDryMixPercent,
            )
        }
    }

    fun setSizePercent(percent: Float) {
        val clamped = sanitizeClamp(percent, SIZE_MIN_PCT, SIZE_MAX_PCT)
        updateSnapshot { p ->
            buildSnapshot(
                p.mechanismEnabled, p.volumePercent, p.distancePercent, p.spreadPercent,
                p.decayTimeSeconds, p.preDelayMs, p.diffusionPercent, clamped,
                p.dampingPercent, p.stereoWidthPercent, p.modulationDepthPercent,
                p.modulationRateHz, p.wetDryMixPercent,
            )
        }
    }

    fun setDampingPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, DAMPING_MIN_PCT, DAMPING_MAX_PCT)
        updateSnapshot { p ->
            buildSnapshot(
                p.mechanismEnabled, p.volumePercent, p.distancePercent, p.spreadPercent,
                p.decayTimeSeconds, p.preDelayMs, p.diffusionPercent, p.sizePercent,
                clamped, p.stereoWidthPercent, p.modulationDepthPercent,
                p.modulationRateHz, p.wetDryMixPercent,
            )
        }
    }

    fun setStereoWidthPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, STEREO_WIDTH_MIN_PCT, STEREO_WIDTH_MAX_PCT)
        val spreadPct = sanitizeClamp(clamped * 0.5f, ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        updateSnapshot { p ->
            buildSnapshot(
                p.mechanismEnabled, p.volumePercent, p.distancePercent, spreadPct,
                p.decayTimeSeconds, p.preDelayMs, p.diffusionPercent, p.sizePercent,
                p.dampingPercent, clamped, p.modulationDepthPercent,
                p.modulationRateHz, p.wetDryMixPercent,
            )
        }
    }

    fun setModulationDepthPercent(percent: Float) {
        val clamped = sanitizeClamp(percent, MOD_DEPTH_MIN_PCT, MOD_DEPTH_MAX_PCT)
        updateSnapshot { p ->
            buildSnapshot(
                p.mechanismEnabled, p.volumePercent, p.distancePercent, p.spreadPercent,
                p.decayTimeSeconds, p.preDelayMs, p.diffusionPercent, p.sizePercent,
                p.dampingPercent, p.stereoWidthPercent, clamped,
                p.modulationRateHz, p.wetDryMixPercent,
            )
        }
    }

    fun setModulationRateHz(hz: Float) {
        val clamped = sanitizeClamp(hz, MOD_RATE_MIN_HZ, MOD_RATE_MAX_HZ)
        updateSnapshot { p ->
            buildSnapshot(
                p.mechanismEnabled, p.volumePercent, p.distancePercent, p.spreadPercent,
                p.decayTimeSeconds, p.preDelayMs, p.diffusionPercent, p.sizePercent,
                p.dampingPercent, p.stereoWidthPercent, p.modulationDepthPercent,
                clamped, p.wetDryMixPercent,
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
        )
    }

    fun getInternalParams(): ReverbInternalParams {
        val p = targetSnapshotRef.get()
        return ReverbInternalParams(
            decayTimeSeconds = p.decayTimeSeconds,
            preDelayMs = p.preDelayMs,
            diffusionPercent = p.diffusionPercent,
            sizePercent = p.sizePercent,
            dampingPercent = p.dampingPercent,
            stereoWidthPercent = p.stereoWidthPercent,
            modulationDepthPercent = p.modulationDepthPercent,
            modulationRateHz = p.modulationRateHz,
            wetDryMixPercent = p.wetDryMixPercent,
        )
    }

    /**
     * Wait-free, lock-free reset request.
     * Actual buffer clearing runs safely on the audio thread at the start of the next block.
     */
    fun reset() {
        pendingReset.set(true)
    }

    private fun resetInternal() {
        preDelayBufL.fill(0f)
        preDelayBufR.fill(0f)
        preDelayWriteL = 0
        preDelayWriteR = 0
        erSoftLpStateL = 0f
        erSoftLpStateR = 0f
        sendHpPrevInL = 0f
        sendHpPrevInR = 0f
        sendHpStateL = 0f
        sendHpStateR = 0f
        sendLpStateL = 0f
        sendLpStateR = 0f
        for (s in 0 until EARLY_BLOOM_STAGES) {
            erBufL[s].fill(0f)
            erBufR[s].fill(0f)
            erWriteL[s] = 0
            erWriteR[s] = 0
        }
        for (s in 0 until DIFFUSER_STAGES) {
            diffBufL[s].fill(0f)
            diffBufR[s].fill(0f)
            diffWriteL[s] = 0
            diffWriteR[s] = 0
        }
        for (c in 0 until FDN_CHANNELS) {
            fdnBufs[c].fill(0f)
            fdnWriteIdx[c] = 0
            fdnDampLpState[c] = 0f
            fdnLfHpState[c] = 0f
        }
        for (s in 0 until POST_DECOR_STAGES) {
            postBufL[s].fill(0f)
            postBufR[s].fill(0f)
            postWriteL[s] = 0
            postWriteR[s] = 0
        }
        outAirStateL = 0f
        outAirStateR = 0f
        outDcStateL = 0f
        outDcStateR = 0f
        reverbWasActive = false
    }

    private data class DistanceMapping(
        val decayTimeSeconds: Float,
        val preDelayMs: Float,
        val diffusionPercent: Float,
        val sizePercent: Float,
        val dampingPercent: Float,
    )

    private fun mapDistanceToInternal(distancePct: Float): DistanceMapping {
        val d = distancePct.toDouble() * 0.01
        return DistanceMapping(
            decayTimeSeconds = sanitizeClamp(
                (0.45 + 5.55 * d.pow(1.30)).toFloat(),
                DECAY_TIME_MIN_SEC,
                DECAY_TIME_MAX_SEC,
            ),
            preDelayMs = sanitizeClamp(
                (2.0 + 56.0 * d.pow(1.25)).toFloat(),
                PRE_DELAY_MIN_MS,
                PRE_DELAY_MAX_MS,
            ),
            diffusionPercent = sanitizeClamp(
                (55.0 + 45.0 * d.pow(0.60)).toFloat(),
                DIFFUSION_MIN_PCT,
                DIFFUSION_MAX_PCT,
            ),
            sizePercent = sanitizeClamp(
                (24.0 + 76.0 * d.pow(0.85)).toFloat(),
                SIZE_MIN_PCT,
                SIZE_MAX_PCT,
            ),
            dampingPercent = sanitizeClamp(
                (12.0 + 68.0 * d.pow(1.05)).toFloat(),
                DAMPING_MIN_PCT,
                DAMPING_MAX_PCT,
            ),
        )
    }

    private fun buildSnapshot(
        mechanismEnabled: Boolean,
        volumePercent: Float,
        distancePercent: Float,
        spreadPercent: Float,
        decayTimeSeconds: Float,
        preDelayMs: Float,
        diffusionPercent: Float,
        sizePercent: Float,
        dampingPercent: Float,
        stereoWidthPercent: Float,
        modulationDepthPercent: Float,
        modulationRateHz: Float,
        wetDryMixPercent: Float,
    ): ReverbTargetSnapshot {
        val volNorm = (wetDryMixPercent * 0.01f).coerceIn(0f, 1f)
        val active = mechanismEnabled && volNorm > 0.00001f
        val targetMechMix = if (active) 1f else 0f

        val distNorm = (distancePercent * 0.01f).coerceIn(0f, 1f)
        val tWetGain = if (active) {
            volNorm.toDouble().pow(0.95).toFloat() * 1.12f * (0.80f + 0.44f * distNorm)
        } else {
            0f
        }
        val tDryGain = if (active) {
            1f - 0.20f * distNorm * sqrt(volNorm)
        } else {
            1f
        }

        val tWidthNorm = (stereoWidthPercent * 0.01f).coerceIn(0f, 2f)
        val tPreDelaySamples = (preDelayMs.toDouble() * 0.001 * sr)
            .coerceIn(1.0, sr * 0.102)
            .toFloat()

        val diffNorm = (diffusionPercent * 0.01f).coerceIn(0f, 1f)
        val tDiffCoeff = 0.715f * sqrt(diffNorm)

        val sizeNorm = (sizePercent * 0.01f).coerceIn(0f, 1f)
        val tSizeScale = 0.56f + 0.74f * sizeNorm

        val tDecaySec = decayTimeSeconds.coerceIn(DECAY_TIME_MIN_SEC, DECAY_TIME_MAX_SEC)
        val tDampNorm = (dampingPercent * 0.01f).coerceIn(0f, 1f)

        val airWeight = (0.65 * distNorm.toDouble() + 0.35 * tDampNorm.toDouble()).coerceIn(0.0, 1.0)
        val airCutoffHz = min(11_800.0 * 0.26.pow(airWeight), sr * 0.44)
        val tAirLpCoeff = (1.0 - exp(-TWO_PI * airCutoffHz / sr)).coerceIn(0.05, 0.96).toFloat()

        val tailGainComp = 1f / (0.85f + 0.16f * sqrt(tDecaySec))
        val tErMix = 0.60f - 0.24f * distNorm
        val tLateMix = (0.56f + 0.54f * distNorm) * tailGainComp

        val tModDepthNorm = (modulationDepthPercent * 0.01f).coerceIn(0f, 0.02f)
        val tModRateHz = modulationRateHz.coerceIn(MOD_RATE_MIN_HZ, MOD_RATE_MAX_HZ)

        return ReverbTargetSnapshot(
            mechanismEnabled = mechanismEnabled,
            volumePercent = volumePercent,
            distancePercent = distancePercent,
            spreadPercent = spreadPercent,
            decayTimeSeconds = decayTimeSeconds,
            preDelayMs = preDelayMs,
            diffusionPercent = diffusionPercent,
            sizePercent = sizePercent,
            dampingPercent = dampingPercent,
            stereoWidthPercent = stereoWidthPercent,
            modulationDepthPercent = modulationDepthPercent,
            modulationRateHz = modulationRateHz,
            wetDryMixPercent = wetDryMixPercent,
            targetMechanismMix = targetMechMix,
            targetWetGain = tWetGain,
            targetDryGain = tDryGain,
            targetWidthNorm = tWidthNorm,
            targetPreDelaySamples = tPreDelaySamples,
            targetDiffusionCoeff = tDiffCoeff,
            targetSizeScale = tSizeScale,
            targetDampingNorm = tDampNorm,
            targetAirLpCoeff = tAirLpCoeff,
            targetErMix = tErMix,
            targetLateMix = tLateMix,
            targetDecayTimeSec = tDecaySec,
            targetModDepthNorm = tModDepthNorm,
            targetModRateHz = tModRateHz,
        )
    }

    private fun snapSpatialAndToneSmoothingToTargets(snap: ReverbTargetSnapshot) {
        smoothWidthNorm = snap.targetWidthNorm
        smoothPreDelaySamples = snap.targetPreDelaySamples
        smoothDiffusionCoeff = snap.targetDiffusionCoeff
        smoothSizeScale = snap.targetSizeScale
        smoothDampingNorm = snap.targetDampingNorm
        smoothAirLpCoeff = snap.targetAirLpCoeff
        smoothErMix = snap.targetErMix
        smoothLateMix = snap.targetLateMix
        smoothDecayTimeSec = snap.targetDecayTimeSec
        smoothModDepthNorm = snap.targetModDepthNorm
        smoothModRateHz = snap.targetModRateHz
        updateSpreadCache(smoothWidthNorm)
        updateLoopDecayAndDamping(smoothDecayTimeSec, smoothSizeScale, smoothDampingNorm)
    }

    private fun snapSmoothingToTargets(snap: ReverbTargetSnapshot) {
        smoothMechanismMix = snap.targetMechanismMix
        smoothWetGain = snap.targetWetGain
        smoothDryGain = snap.targetDryGain
        snapSpatialAndToneSmoothingToTargets(snap)
    }

    private fun updateSpreadCache(widthNorm: Float) {
        val safeW = if (widthNorm.isFinite()) widthNorm.coerceIn(0f, 2f) else 1f
        cachedWidthValue = safeW
        val midG = 1f
        val sideG = safeW * 0.52f
        val energyDenom = 0.5f * (midG * midG + sideG * sideG)
        cachedSideGain = sideG
        cachedMidGain = midG
        cachedWidthNorm = if (energyDenom > 1e-6f) 1f / sqrt(energyDenom) else 1f
    }

    /**
     * Reuses a single exp() exponent for both gDc and its HF damping ratio r = gDc^hfExtraRatio,
     * eliminating 16 expensive pow() calls per control update.
     */
    private fun updateLoopDecayAndDamping(decaySec: Float, sizeScale: Float, dampingNorm: Float) {
        val safeDecay = if (decaySec.isFinite()) decaySec.coerceIn(DECAY_TIME_MIN_SEC, DECAY_TIME_MAX_SEC) else DECAY_TIME_DEFAULT_SEC
        val safeSize = if (sizeScale.isFinite()) sizeScale.coerceIn(0.4f, 1.32f) else 1.0f
        val safeDamp = if (dampingNorm.isFinite()) dampingNorm.coerceIn(0f, 1f) else 0.45f

        lastAppliedDecaySec = safeDecay
        lastAppliedSizeScale = safeSize
        lastAppliedDampingNorm = safeDamp

        val invDecay = 1.0 / safeDecay.toDouble()
        val sScale = safeSize.toDouble()
        val hfExtraRatio = 0.04 + 2.4 * safeDamp.toDouble() * safeDamp.toDouble()
        val negLn1000InvDecayScale = -LN_1000 * sScale * invDecay

        for (c in 0 until FDN_CHANNELS) {
            val exponent = negLn1000InvDecayScale * fdnDelaySec[c].toDouble()
            val gDc = exp(exponent).coerceIn(0.0, 0.9999)
            val r = if (gDc <= 0.0) 0.0 else exp(exponent * hfExtraRatio)
            val p = ((1.0 - r) / (1.0 + r)).coerceIn(0.0, 0.86)
            val gDcF = gDc.toFloat()
            fdnDecayGains[c] = gDcF
            val pf = p.toFloat()
            val oneMinusPf = 1f - pf
            fdnChannelDampCoeff[c] = pf
            fdnChannelOneMinusDamp[c] = oneMinusPf
            fdnIpDec[c] = oneMinusPf * gDcF * WHT_COUPLE_SCALE
        }
    }

    private fun flushDenormals() {
        sendHpPrevInL = flushDenormal(sendHpPrevInL)
        sendHpPrevInR = flushDenormal(sendHpPrevInR)
        sendHpStateL = flushDenormal(sendHpStateL)
        sendHpStateR = flushDenormal(sendHpStateR)
        sendLpStateL = flushDenormal(sendLpStateL)
        sendLpStateR = flushDenormal(sendLpStateR)
        erSoftLpStateL = flushDenormal(erSoftLpStateL)
        erSoftLpStateR = flushDenormal(erSoftLpStateR)
        outAirStateL = flushDenormal(outAirStateL)
        outAirStateR = flushDenormal(outAirStateR)
        outDcStateL = flushDenormal(outDcStateL)
        outDcStateR = flushDenormal(outDcStateR)
        for (c in 0 until FDN_CHANNELS) {
            fdnDampLpState[c] = flushDenormal(fdnDampLpState[c])
            fdnLfHpState[c] = flushDenormal(fdnLfHpState[c])
        }
    }

    /**
     * Real-time-safe in-place stereo processing (`interleavedStereo.size >= frameCount * 2`).
     * Zero heap allocations and zero locks regardless of block size.
     */
    fun processBlock(interleavedStereo: FloatArray, frameCount: Int) {
        processBlockRange(interleavedStereo, 0, frameCount)
    }

    internal fun processBlockRange(
        interleavedStereo: FloatArray,
        offsetFrames: Int,
        frameCount: Int,
        applyOutputCeiling: Boolean = true,
    ) {
        if (frameCount <= 0 || offsetFrames < 0) return
        val totalAvailFrames = interleavedStereo.size ushr 1
        if (offsetFrames >= totalAvailFrames) return
        val safeFrames = min(frameCount, totalAvailFrames - offsetFrames)
        if (safeFrames <= 0) return

        // Handle wait-free reset request strictly on the audio thread (skip redundant zeroing if already clean)
        if (pendingReset.getAndSet(false) && reverbWasActive) {
            resetInternal()
        }

        // Single atomic snapshot read for the entire block (100% lock-free)
        val snap = targetSnapshotRef.get()

        if (!hasProcessedAnyBlock) {
            hasProcessedAnyBlock = true
            snapSmoothingToTargets(snap)
        }

        if (snap.targetMechanismMix <= 0f && smoothMechanismMix < 0.0005f) {
            smoothMechanismMix = 0f
            if (reverbWasActive) {
                resetInternal()
            }
            return
        }

        // When waking up from OFF/reset with Reverb ON, snap delay lengths & tonal targets
        // immediately so ONLY the wet/dry crossfade ramps smoothly without pitch sweeps.
        if (!reverbWasActive) {
            snapSpatialAndToneSmoothingToTargets(snap)
            smoothWetGain = snap.targetWetGain
            smoothDryGain = snap.targetDryGain
        }
        reverbWasActive = true

        var processedFrames = 0
        while (processedFrames < safeFrames) {
            val chunk = min(MAX_CHUNK_FRAMES, safeFrames - processedFrames)
            val sampleOffset = (offsetFrames + processedFrames) * 2
            runSendConditioningAndPreDelay(interleavedStereo, sampleOffset, chunk, snap)
            runBloomAndDiffuserStageWise(chunk)
            val fdnOk = runFdnStage(chunk, snap)
            val mixOk = if (fdnOk) {
                runPostDecorStage(chunk)
                runMixOutputStage(interleavedStereo, sampleOffset, chunk, snap, applyOutputCeiling)
            } else {
                false
            }
            if (!mixOk) {
                // Self-heal immediately if any non-finite anomaly arose; restore dry samples safely
                var restoreIdx = sampleOffset
                for (i in 0 until chunk) {
                    val l = interleavedStereo[restoreIdx]
                    val r = interleavedStereo[restoreIdx + 1]
                    val safeL = if (l.isFinite()) l else 0f
                    val safeR = if (r.isFinite()) r else 0f
                    interleavedStereo[restoreIdx] = if (applyOutputCeiling) softLimitCeiling(safeL) else safeL
                    interleavedStereo[restoreIdx + 1] = if (applyOutputCeiling) softLimitCeiling(safeR) else safeR
                    restoreIdx += 2
                }
                resetInternal()
                snapSmoothingToTargets(snap)
                break
            }
            processedFrames += chunk
        }

        flushDenormals()
    }

    /**
     * Fuses send HPF conditioning, control-rate smoothing curve generation,
     * and stereo pre-delay tap extraction into a single cache-friendly pass.
     */
    private fun runSendConditioningAndPreDelay(
        interleavedStereo: FloatArray,
        sampleOffset: Int,
        frameCount: Int,
        snap: ReverbTargetSnapshot,
    ) {
        val fA = fastSmoothAlpha
        val hpA = sendHpCoeffA
        val hpG = sendHpGainNorm
        val sLpC = sendLpCoeff
        val erLpC = erSoftLpCoeff

        var locMechMix = if (smoothMechanismMix.isFinite()) smoothMechanismMix.coerceIn(0f, 1f) else 0f
        val tgtMechMix = snap.targetMechanismMix
        var prevInL = if (sendHpPrevInL.isFinite()) sendHpPrevInL else 0f
        var prevInR = if (sendHpPrevInR.isFinite()) sendHpPrevInR else 0f
        var hpStL = if (sendHpStateL.isFinite()) sendHpStateL else 0f
        var hpStR = if (sendHpStateR.isFinite()) sendHpStateR else 0f
        var lpStL = if (sendLpStateL.isFinite()) sendLpStateL else 0f
        var lpStR = if (sendLpStateR.isFinite()) sendLpStateR else 0f
        var locErSoftL = if (erSoftLpStateL.isFinite()) erSoftLpStateL else 0f
        var locErSoftR = if (erSoftLpStateR.isFinite()) erSoftLpStateR else 0f

        val preLBuf = preDelayBufL; val preLMask = preDelayMaskL; var preLW = preDelayWriteL
        val preRBuf = preDelayBufR; val preRMask = preDelayMaskR; var preRW = preDelayWriteR
        val preMaxTapL = preLMask - 2
        val preMaxTapR = preRMask - 2

        val tgtPre = snap.targetPreDelaySamples
        val tgtDiff = snap.targetDiffusionCoeff
        val tgtSize = snap.targetSizeScale
        val tgtAir = snap.targetAirLpCoeff
        val tgtModDepth = snap.targetModDepthNorm
        val tgtModRate = snap.targetModRateHz
        val maxPreDelayFloat = srFloat * 0.102f
        val preMaxTapLFloat = preMaxTapL.toFloat()
        val preMaxTapRFloat = preMaxTapR.toFloat()

        var locPre = smoothPreDelaySamples
        var locDiff = smoothDiffusionCoeff
        var locSize = smoothSizeScale
        var locAir = smoothAirLpCoeff
        var locModDepth = smoothModDepthNorm
        var locModRate = smoothModRateHz

        val outErL = erScratchL; val outErR = erScratchR
        val outLateL = lateScratchL; val outLateR = lateScratchR
        val outMech = mechMixScratch
        val sizeArr = sizeScaleScratch
        val gDiffArr = gDiffScratch
        val gBloomArr = gBloomScratch
        val airArr = airLpScratch
        val modDepthArr = modDepthScratch
        val modRateArr = modRateScratch

        var preDInt = 1; var preDFrac = 0f
        var bridgeDInt = 1; var bridgeDFrac = 0f
        var srcIdx = sampleOffset

        // Gentle slew caps prevent pitch chirp/warble during rapid preset switches or Distance drags
        val maxPreStep = 0.08f * CONTROL_STRIDE.toFloat()
        val maxSizeStep = 0.0006f

        var off = 0
        while (off < frameCount) {
            val end = min(frameCount, off + CONTROL_STRIDE)
            val ctrlIdx = off shr CONTROL_SHIFT
            val preStep = ((tgtPre - locPre) * pA16).coerceIn(-maxPreStep, maxPreStep)
            locPre = sanitizeClamp(locPre + preStep, 1f, maxPreDelayFloat)
            locDiff = sanitizeClamp(locDiff + (tgtDiff - locDiff) * pA16, 0f, 0.75f)
            val sizeStep = ((tgtSize - locSize) * pA16).coerceIn(-maxSizeStep, maxSizeStep)
            locSize = sanitizeClamp(locSize + sizeStep, 0.4f, 1.32f)
            locAir = sanitizeClamp(locAir + (tgtAir - locAir) * pA16, 0.04f, 0.98f)
            locModDepth = sanitizeClamp(locModDepth + (tgtModDepth - locModDepth) * pA16, 0f, 0.02f)
            locModRate = sanitizeClamp(locModRate + (tgtModRate - locModRate) * pA16, MOD_RATE_MIN_HZ, MOD_RATE_MAX_HZ)

            sizeArr[ctrlIdx] = locSize
            gDiffArr[ctrlIdx] = locDiff
            gBloomArr[ctrlIdx] = max(0.62f, locDiff * 0.96f)
            airArr[ctrlIdx] = locAir
            modDepthArr[ctrlIdx] = locModDepth
            modRateArr[ctrlIdx] = locModRate

            val cPreL = locPre.coerceIn(1f, preMaxTapLFloat)
            preDInt = cPreL.toInt().coerceIn(1, preMaxTapL)
            preDFrac = (cPreL - preDInt.toFloat()).coerceIn(0f, 1f)
            val cBridge = max(1f, cPreL * 0.44f).coerceAtMost(preMaxTapRFloat)
            bridgeDInt = cBridge.toInt().coerceIn(1, preMaxTapR)
            bridgeDFrac = (cBridge - bridgeDInt.toFloat()).coerceIn(0f, 1f)

            for (i in off until end) {
                locMechMix += (tgtMechMix - locMechMix) * fA
                outMech[i] = locMechMix

                val rawL = interleavedStereo[srcIdx]
                val rawR = interleavedStereo[srcIdx + 1]
                val dryL = if (rawL.isFinite()) rawL else 0f
                val dryR = if (rawR.isFinite()) rawR else 0f
                srcIdx += 2

                val sendRawL = dryL * locMechMix
                val sendRawR = dryR * locMechMix
                val hpL = flushDenormalFast(hpA * hpStL + hpG * (sendRawL - prevInL))
                val hpR = flushDenormalFast(hpA * hpStR + hpG * (sendRawR - prevInR))
                prevInL = sendRawL
                prevInR = sendRawR
                hpStL = hpL
                hpStR = hpR
                // Silky wet-only send LPF tames harsh consonants & EQ-boosted HF before the diffusion cloud
                lpStL = flushDenormalFast(lpStL + sLpC * (hpL - lpStL))
                lpStR = flushDenormalFast(lpStR + sLpC * (hpR - lpStR))

                preLBuf[preLW] = lpStL; preLW = (preLW + 1) and preLMask
                preRBuf[preRW] = lpStR; preRW = (preRW + 1) and preRMask

                val preIdxL = (preLW - preDInt) and preLMask
                val preS0L = preLBuf[preIdxL]
                outLateL[i] = preS0L + (preLBuf[(preIdxL - 1) and preLMask] - preS0L) * preDFrac

                val preIdxR = (preRW - preDInt) and preRMask
                val preS0R = preRBuf[preIdxR]
                outLateR[i] = preS0R + (preRBuf[(preIdxR - 1) and preRMask] - preS0R) * preDFrac

                val brIdxL = (preLW - bridgeDInt) and preLMask
                val brS0L = preLBuf[brIdxL]
                val erFeedL = brS0L + (preLBuf[(brIdxL - 1) and preLMask] - brS0L) * bridgeDFrac

                val brIdxR = (preRW - bridgeDInt) and preRMask
                val brS0R = preRBuf[brIdxR]
                val erFeedR = brS0R + (preRBuf[(brIdxR - 1) and preRMask] - brS0R) * bridgeDFrac

                // Gentle LPF softens transient edges entering the Early Bloom cloud
                locErSoftL = flushDenormalFast(locErSoftL + erLpC * (erFeedL - locErSoftL))
                locErSoftR = flushDenormalFast(locErSoftR + erLpC * (erFeedR - locErSoftR))
                outErL[i] = locErSoftL
                outErR[i] = locErSoftR
            }
            off = end
        }

        smoothMechanismMix = locMechMix
        smoothPreDelaySamples = locPre
        smoothDiffusionCoeff = locDiff
        smoothSizeScale = locSize
        smoothAirLpCoeff = locAir
        smoothModDepthNorm = locModDepth
        smoothModRateHz = locModRate
        sendHpPrevInL = prevInL
        sendHpPrevInR = prevInR
        sendHpStateL = hpStL
        sendHpStateR = hpStR
        sendLpStateL = lpStL
        sendLpStateR = lpStR
        preDelayWriteL = preLW
        preDelayWriteR = preRW
        erSoftLpStateL = locErSoftL
        erSoftLpStateR = locErSoftR
    }

    /**
     * Stage-wise Early Bloom (4 stages) and Diffuser (8 stages).
     * Each stage holds its delay buffer arrays, masks, and write indices in local registers
     * across the entire chunk, drastically reducing ART/JVM double-indirection & cache misses.
     */
    private fun runBloomAndDiffuserStageWise(frameCount: Int) {
        val diffModMaxSamples = srFloat * 0.00034f
        val stepRate = controlStepRate
        val ioErL = erScratchL; val ioErR = erScratchR
        val ioLateL = lateScratchL; val ioLateR = lateScratchR
        val gBloomArr = gBloomScratch
        val gDiffArr = gDiffScratch
        val modDepthArr = modDepthScratch
        val modRateArr = modRateScratch

        // 1. Continuous 4-stage Early Bloom all-pass cloud
        for (s in 0 until EARLY_BLOOM_STAGES) {
            val bL = erBufL[s]; val mL = erMaskL[s]; var wL = erWriteL[s]
            val bR = erBufR[s]; val mR = erMaskR[s]; var wR = erWriteR[s]
            val evenStage = (s and 1) == 0
            val rotCos = EB_COS_15
            val rotSin = if (evenStage) EB_SIN_15 else -EB_SIN_15

            if (evenStage) {
                val baseIntL = erBaseIntL[s]
                val baseIntR = erBaseIntR[s]
                var off = 0
                while (off < frameCount) {
                    val end = min(frameCount, off + CONTROL_STRIDE)
                    val gBloom = gBloomArr[off shr CONTROL_SHIFT]
                    for (i in off until end) {
                        val tapL = bL[(wL - baseIntL) and mL]
                        val tapR = bR[(wR - baseIntR) and mR]
                        val vL = flushDenormalFast(ioErL[i] - gBloom * tapL)
                        val vR = flushDenormalFast(ioErR[i] - gBloom * tapR)
                        bL[wL] = vL; wL = (wL + 1) and mL
                        bR[wR] = vR; wR = (wR + 1) and mR
                        val yL = tapL + gBloom * vL
                        val yR = tapR + gBloom * vR
                        ioErL[i] = yL * rotCos + yR * rotSin
                        ioErR[i] = yR * rotCos - yL * rotSin
                    }
                    off = end
                }
            } else {
                val baseL = erBloomBaseL[s]
                val baseR = erBloomBaseR[s]
                val ratioL = ER_BLOOM_LFO_RATIOS_L[s]
                val ratioR = ER_BLOOM_LFO_RATIOS_R[s]
                val maxTapL = (mL - 3).toFloat()
                val maxTapR = (mR - 3).toFloat()
                var off = 0
                while (off < frameCount) {
                    val end = min(frameCount, off + CONTROL_STRIDE)
                    val cIdx = off shr CONTROL_SHIFT
                    val gBloom = gBloomArr[cIdx]
                    val rateStep = stepRate * modRateArr[cIdx]
                    val diffModAmp = (12f * modDepthArr[cIdx] * 100f).coerceAtMost(diffModMaxSamples)
                    val sL = sanitizeClamp(baseL + diffModAmp * advanceAndSin(erBloomLfoPhaseL, s, rateStep * ratioL), 2f, maxTapL)
                    val dIntL = sL.toInt(); val dFracL = sL - dIntL.toFloat()
                    val sR = sanitizeClamp(baseR + diffModAmp * advanceAndSin(erBloomLfoPhaseR, s, rateStep * ratioR), 2f, maxTapR)
                    val dIntR = sR.toInt(); val dFracR = sR - dIntR.toFloat()
                    for (i in off until end) {
                        val idxL0 = (wL - dIntL) and mL
                        val x0 = bL[idxL0]
                        val tapL = x0 + (bL[(idxL0 - 1) and mL] - x0) * dFracL
                        val idxR0 = (wR - dIntR) and mR
                        val y0 = bR[idxR0]
                        val tapR = y0 + (bR[(idxR0 - 1) and mR] - y0) * dFracR

                        val vL = flushDenormalFast(ioErL[i] - gBloom * tapL)
                        val vR = flushDenormalFast(ioErR[i] - gBloom * tapR)
                        bL[wL] = vL; wL = (wL + 1) and mL
                        bR[wR] = vR; wR = (wR + 1) and mR
                        val yL = tapL + gBloom * vL
                        val yR = tapR + gBloom * vR
                        ioErL[i] = yL * rotCos + yR * rotSin
                        ioErR[i] = yR * rotCos - yL * rotSin
                    }
                    off = end
                }
            }

            erWriteL[s] = wL
            erWriteR[s] = wR
        }

        // 2. Deep 6-stage modulated cross-coupled stereo all-pass diffusion network (net 0-deg rotation)
        for (s in 0 until DIFFUSER_STAGES) {
            val bL = diffBufL[s]; val mL = diffMaskL[s]; var wL = diffWriteL[s]
            val bR = diffBufR[s]; val mR = diffMaskR[s]; var wR = diffWriteR[s]
            val evenStage = (s and 1) == 0

            if (evenStage) {
                val baseIntL = diffBaseIntL[s]
                val baseIntR = diffBaseIntR[s]
                var off = 0
                while (off < frameCount) {
                    val end = min(frameCount, off + CONTROL_STRIDE)
                    val gDiff = gDiffArr[off shr CONTROL_SHIFT]
                    for (i in off until end) {
                        val tapL = bL[(wL - baseIntL) and mL]
                        val tapR = bR[(wR - baseIntR) and mR]
                        val vL = flushDenormalFast(ioLateL[i] - gDiff * tapL)
                        val vR = flushDenormalFast(ioLateR[i] - gDiff * tapR)
                        bL[wL] = vL; wL = (wL + 1) and mL
                        bR[wR] = vR; wR = (wR + 1) and mR
                        ioLateL[i] = tapL + gDiff * vL
                        ioLateR[i] = tapR + gDiff * vR
                    }
                    off = end
                }
            } else {
                val baseL = diffBaseL[s]
                val baseR = diffBaseR[s]
                val ratioL = DIFF_LFO_RATIOS_L[s]
                val ratioR = DIFF_LFO_RATIOS_R[s]
                val maxTapL = (mL - 3).toFloat()
                val maxTapR = (mR - 3).toFloat()
                // s=1 (+16 deg) and s=3 (-16 deg) cancel to 0 deg net rotation; s=5 avoids extra cross-bleed
                val doRotate = (s == 1 || s == 3)
                val rotCos = CROSS_COS_16
                val rotSin = if (s == 1) CROSS_SIN_16 else -CROSS_SIN_16
                if (doRotate) {
                    var off = 0
                    while (off < frameCount) {
                        val end = min(frameCount, off + CONTROL_STRIDE)
                        val cIdx = off shr CONTROL_SHIFT
                        val gDiff = gDiffArr[cIdx]
                        val rateStep = stepRate * modRateArr[cIdx]
                        val diffModAmp = (12f * modDepthArr[cIdx] * 100f).coerceAtMost(diffModMaxSamples)
                        val sL = sanitizeClamp(baseL + diffModAmp * advanceAndSin(diffLfoPhaseL, s, rateStep * ratioL), 2f, maxTapL)
                        val dIntL = sL.toInt(); val dFracL = sL - dIntL.toFloat()
                        val sR = sanitizeClamp(baseR + diffModAmp * advanceAndSin(diffLfoPhaseR, s, rateStep * ratioR), 2f, maxTapR)
                        val dIntR = sR.toInt(); val dFracR = sR - dIntR.toFloat()
                        for (i in off until end) {
                            val idxL0 = (wL - dIntL) and mL
                            val x0 = bL[idxL0]
                            val tapL = x0 + (bL[(idxL0 - 1) and mL] - x0) * dFracL
                            val idxR0 = (wR - dIntR) and mR
                            val y0 = bR[idxR0]
                            val tapR = y0 + (bR[(idxR0 - 1) and mR] - y0) * dFracR

                            val vL = flushDenormalFast(ioLateL[i] - gDiff * tapL)
                            val vR = flushDenormalFast(ioLateR[i] - gDiff * tapR)
                            bL[wL] = vL; wL = (wL + 1) and mL
                            bR[wR] = vR; wR = (wR + 1) and mR
                            val yL = tapL + gDiff * vL
                            val yR = tapR + gDiff * vR
                            ioLateL[i] = yL * rotCos + yR * rotSin
                            ioLateR[i] = yR * rotCos - yL * rotSin
                        }
                        off = end
                    }
                } else {
                    var off = 0
                    while (off < frameCount) {
                        val end = min(frameCount, off + CONTROL_STRIDE)
                        val cIdx = off shr CONTROL_SHIFT
                        val gDiff = gDiffArr[cIdx]
                        val rateStep = stepRate * modRateArr[cIdx]
                        val diffModAmp = (12f * modDepthArr[cIdx] * 100f).coerceAtMost(diffModMaxSamples)
                        val sL = sanitizeClamp(baseL + diffModAmp * advanceAndSin(diffLfoPhaseL, s, rateStep * ratioL), 2f, maxTapL)
                        val dIntL = sL.toInt(); val dFracL = sL - dIntL.toFloat()
                        val sR = sanitizeClamp(baseR + diffModAmp * advanceAndSin(diffLfoPhaseR, s, rateStep * ratioR), 2f, maxTapR)
                        val dIntR = sR.toInt(); val dFracR = sR - dIntR.toFloat()
                        for (i in off until end) {
                            val idxL0 = (wL - dIntL) and mL
                            val x0 = bL[idxL0]
                            val tapL = x0 + (bL[(idxL0 - 1) and mL] - x0) * dFracL
                            val idxR0 = (wR - dIntR) and mR
                            val y0 = bR[idxR0]
                            val tapR = y0 + (bR[(idxR0 - 1) and mR] - y0) * dFracR

                            val vL = flushDenormalFast(ioLateL[i] - gDiff * tapL)
                            val vR = flushDenormalFast(ioLateR[i] - gDiff * tapR)
                            bL[wL] = vL; wL = (wL + 1) and mL
                            bR[wR] = vR; wR = (wR + 1) and mR
                            ioLateL[i] = tapL + gDiff * vL
                            ioLateR[i] = tapR + gDiff * vR
                        }
                        off = end
                    }
                }
            }

            diffWriteL[s] = wL
            diffWriteR[s] = wR
        }
    }

    /**
     * Runs the 16-channel modulated FDN in 32-sample L1-resident micro-blocks.
     * Because every FDN delay length is strictly > 32 samples (even at 8 kHz & Size=0%),
     * reading 32 samples before writing 32 samples is bit-exact while keeping every DEX
     * method far below Dalvik's 255-register boundary so Android ART compiles cleanly
     * with zero register-spill stalls.
     */
    private fun runFdnStage(
        frameCount: Int,
        snap: ReverbTargetSnapshot,
    ): Boolean {
        val maxModSamples = srFloat * 0.0019f
        val fBase = fdnBaseLen
        val fMasks = fdnMasks
        val fInt = fdnInt
        val fFrac = fdnFrac
        val sizeArr = sizeScaleScratch
        val modDepthArr = modDepthScratch
        val modRateArr = modRateScratch
        val stepRate = controlStepRate

        val tgtDamp = snap.targetDampingNorm
        val tgtDecay = snap.targetDecayTimeSec
        var locDecay = smoothDecayTimeSec
        var locDamp = smoothDampingNorm

        var blockOff = 0
        while (blockOff < frameCount) {
            val subLen = min(CONTROL_STRIDE, frameCount - blockOff)
            val cIdx = blockOff shr CONTROL_SHIFT
            locDamp = sanitizeClamp(locDamp + (tgtDamp - locDamp) * pA16, 0f, 1f)
            locDecay = sanitizeClamp(locDecay + (tgtDecay - locDecay) * pA16, DECAY_TIME_MIN_SEC, DECAY_TIME_MAX_SEC)

            val curSizeScale = sizeArr[cIdx]
            if (lastAppliedDecaySec < 0f ||
                ((blockOff and DECAY_UPDATE_MASK) == 0 && (
                    abs(locDecay - lastAppliedDecaySec) > 0.004f ||
                        abs(curSizeScale - lastAppliedSizeScale) > 0.002f ||
                        abs(locDamp - lastAppliedDampingNorm) > 0.002f
                    ))
            ) {
                updateLoopDecayAndDamping(locDecay, curSizeScale, locDamp)
            }

            val rateStep = stepRate * modRateArr[cIdx]
            val modDepth = modDepthArr[cIdx]
            for (c in 0 until FDN_CHANNELS) {
                val baseScaled = fBase[c] * curSizeScale
                val exc = (baseScaled * modDepth).coerceAtMost(maxModSamples)
                val s = sanitizeClamp(
                    baseScaled + exc * advanceAndSin(fdnLfoPhase, c, rateStep * FDN_LFO_RATIOS[c]),
                    2f,
                    (fMasks[c] - 3).toFloat(),
                )
                val di = s.toInt()
                fInt[c] = di
                fFrac[c] = s - di.toFloat()
            }

            fdnReadAndExtractBlock(blockOff, subLen)
            fdnWht8InPlace(0, subLen)
            fdnWht8InPlace(8, subLen)
            fdnCoupleAllInPlace(subLen)
            fdnFilterAndWriteBlock(blockOff, subLen)

            blockOff += subLen
        }

        smoothDampingNorm = locDamp
        smoothDecayTimeSec = locDecay

        val fDampSt = fdnDampLpState
        val fLfSt = fdnLfHpState
        for (c in 0 until FDN_CHANNELS) {
            if (!fDampSt[c].isFinite() || !fLfSt[c].isFinite()) return false
        }
        return true
    }

    private fun fdnReadAndExtractBlock(blockOff: Int, subLen: Int) {
        val outPostL = postScratchL
        val outPostR = postScratchR
        val tapAll = fdnSubTap
        val bufs = fdnBufs
        val masks = fdnMasks
        val writeIdx = fdnWriteIdx
        val ints = fdnInt
        val fracs = fdnFrac
        val signs = FDN_IO_SIGNS

        for (c in 0 until FDN_CHANNELS) {
            val b = bufs[c]
            val m = masks[c]
            var w = writeIdx[c]
            val d = ints[c]
            val fr = fracs[c]
            val tap = tapAll[c]
            val out = if (c < 8) outPostL else outPostR
            val g = if (signs[c and 7] > 0f) FDN_EXTRACT_GAIN else -FDN_EXTRACT_GAIN
            val isFirst = (c == 0 || c == 8)

            if (isFirst) {
                for (j in 0 until subLen) {
                    val idx = (w - d) and m
                    val x0 = b[idx]
                    val r = x0 + (b[(idx - 1) and m] - x0) * fr
                    tap[j] = r
                    out[blockOff + j] = r * g
                    w = (w + 1) and m
                }
            } else {
                for (j in 0 until subLen) {
                    val idx = (w - d) and m
                    val x0 = b[idx]
                    val r = x0 + (b[(idx - 1) and m] - x0) * fr
                    tap[j] = r
                    out[blockOff + j] += r * g
                    w = (w + 1) and m
                }
            }
        }
    }

    private fun fdnWht8InPlace(bankOffset: Int, subLen: Int) {
        val tapAll = fdnSubTap
        val t0 = tapAll[bankOffset]
        val t1 = tapAll[bankOffset + 1]
        val t2 = tapAll[bankOffset + 2]
        val t3 = tapAll[bankOffset + 3]
        val t4 = tapAll[bankOffset + 4]
        val t5 = tapAll[bankOffset + 5]
        val t6 = tapAll[bankOffset + 6]
        val t7 = tapAll[bankOffset + 7]

        for (j in 0 until subLen) {
            val r0 = t0[j]; val r1 = t1[j]; val r2 = t2[j]; val r3 = t3[j]
            val r4 = t4[j]; val r5 = t5[j]; val r6 = t6[j]; val r7 = t7[j]

            val a0 = r0 + r1; val a1 = r0 - r1; val a2 = r2 + r3; val a3 = r2 - r3
            val a4 = r4 + r5; val a5 = r4 - r5; val a6 = r6 + r7; val a7 = r6 - r7
            val c0 = a0 + a2; val c1 = a1 + a3; val c2 = a0 - a2; val c3 = a1 - a3
            val c4 = a4 + a6; val c5 = a5 + a7; val c6 = a4 - a6; val c7 = a5 - a7

            // Signed-permuted 8x8 Walsh-Hadamard (1/sqrt(8)*cos(45)=0.25f folded into fdnIpDec[])
            t1[j] = c0 + c4
            t5[j] = c4 - c0
            t2[j] = -(c1 + c5)
            t6[j] = c1 - c5
            t3[j] = c2 + c6
            t7[j] = c6 - c2
            t4[j] = -(c3 + c7)
            t0[j] = c3 - c7
        }
    }

    /**
     * Fuses all 8 orthogonal inter-bank coupling butterflies into a single loop
     * to avoid 7 redundant method calls and loop setups per 32-sample micro-block.
     */
    private fun fdnCoupleAllInPlace(subLen: Int) {
        val tapAll = fdnSubTap
        val t0 = tapAll[0]; val t1 = tapAll[1]; val t2 = tapAll[2]; val t3 = tapAll[3]
        val t4 = tapAll[4]; val t5 = tapAll[5]; val t6 = tapAll[6]; val t7 = tapAll[7]
        val t8 = tapAll[8]; val t9 = tapAll[9]; val t10 = tapAll[10]; val t11 = tapAll[11]
        val t12 = tapAll[12]; val t13 = tapAll[13]; val t14 = tapAll[14]; val t15 = tapAll[15]
        for (j in 0 until subLen) {
            var ua = t0[j]; var ub = t9[j]; t0[j] = ua + ub; t9[j] = ub - ua
            ua = t1[j]; ub = t10[j]; t1[j] = ua + ub; t10[j] = ub - ua
            ua = t2[j]; ub = t11[j]; t2[j] = ua + ub; t11[j] = ub - ua
            ua = t3[j]; ub = t12[j]; t3[j] = ua + ub; t12[j] = ub - ua
            ua = t4[j]; ub = t13[j]; t4[j] = ua + ub; t13[j] = ub - ua
            ua = t5[j]; ub = t14[j]; t5[j] = ua + ub; t14[j] = ub - ua
            ua = t6[j]; ub = t15[j]; t6[j] = ua + ub; t15[j] = ub - ua
            ua = t7[j]; ub = t8[j]; t7[j] = ua + ub; t8[j] = ub - ua
        }
    }

    private fun fdnFilterAndWriteBlock(blockOff: Int, subLen: Int) {
        val tapAll = fdnSubTap
        val bufs = fdnBufs
        val masks = fdnMasks
        val writeIdx = fdnWriteIdx
        val dampP = fdnChannelDampCoeff
        val ipDec = fdnIpDec
        val dampSt = fdnDampLpState
        val lfSt = fdnLfHpState
        val lfOneMinusHpC = fdnLfOneMinusHpCoeff
        val inDiffL = lateScratchL
        val inDiffR = lateScratchR
        val signs = FDN_IO_SIGNS

        for (c in 0 until FDN_CHANNELS) {
            val b = bufs[c]
            val m = masks[c]
            var w = writeIdx[c]
            val dp = dampP[c]
            val id = ipDec[c]
            var lp = dampSt[c]
            var hp = lfSt[c]
            val mixed = tapAll[c]
            val injSrc = if (c < 8) inDiffL else inDiffR
            val injScale = if (signs[c and 7] > 0f) INV_SQRT_8 else -INV_SQRT_8

            for (j in 0 until subLen) {
                lp = id * mixed[j] + dp * lp
                hp += lfOneMinusHpC * (lp - hp)
                b[w] = flushDenormalFast((lp - hp) + injSrc[blockOff + j] * injScale)
                w = (w + 1) and m
            }

            writeIdx[c] = w
            dampSt[c] = flushDenormalFast(lp)
            lfSt[c] = flushDenormalFast(hp)
        }
    }

    private fun runPostDecorStage(frameCount: Int) {
        val outPostL = postScratchL
        val outPostR = postScratchR
        val modDepthArr = modDepthScratch
        val modRateArr = modRateScratch
        val stepRate = controlStepRate
        val postModMaxSamples = srFloat * 0.00034f

        for (s in 0 until POST_DECOR_STAGES) {
            val bL = postBufL[s]; val mL = postMaskL[s]; var wL = postWriteL[s]
            val bR = postBufR[s]; val mR = postMaskR[s]; var wR = postWriteR[s]

            if ((s and 1) == 0) {
                val baseIntL = postBaseIntL[s]
                val baseIntR = postBaseIntR[s]
                for (i in 0 until frameCount) {
                    val tL = bL[(wL - baseIntL) and mL]
                    val tR = bR[(wR - baseIntR) and mR]
                    val vL = flushDenormalFast(outPostL[i] - POST_DECOR_G * tL)
                    val vR = flushDenormalFast(outPostR[i] - POST_DECOR_G * tR)
                    bL[wL] = vL; wL = (wL + 1) and mL
                    bR[wR] = vR; wR = (wR + 1) and mR
                    outPostL[i] = tL + POST_DECOR_G * vL
                    outPostR[i] = tR + POST_DECOR_G * vR
                }
            } else {
                val baseL = postBaseL[s]
                val baseR = postBaseR[s]
                val ratioL = POST_DECOR_LFO_RATIOS_L[s]
                val ratioR = POST_DECOR_LFO_RATIOS_R[s]
                val maxTapL = (mL - 3).toFloat()
                val maxTapR = (mR - 3).toFloat()
                var off = 0
                while (off < frameCount) {
                    val end = min(frameCount, off + CONTROL_STRIDE)
                    val cIdx = off shr CONTROL_SHIFT
                    val rateStep = stepRate * modRateArr[cIdx]
                    val postAmp = (12f * modDepthArr[cIdx] * 100f).coerceAtMost(postModMaxSamples)
                    val sL = sanitizeClamp(baseL + postAmp * advanceAndSin(postLfoPhaseL, s, rateStep * ratioL), 2f, maxTapL)
                    val pIntL = sL.toInt(); val pFracL = sL - pIntL.toFloat()
                    val sR = sanitizeClamp(baseR + postAmp * advanceAndSin(postLfoPhaseR, s, rateStep * ratioR), 2f, maxTapR)
                    val pIntR = sR.toInt(); val pFracR = sR - pIntR.toFloat()
                    for (i in off until end) {
                        val idxL0 = (wL - pIntL) and mL
                        val x0 = bL[idxL0]
                        val tL = x0 + (bL[(idxL0 - 1) and mL] - x0) * pFracL
                        val idxR0 = (wR - pIntR) and mR
                        val y0 = bR[idxR0]
                        val tR = y0 + (bR[(idxR0 - 1) and mR] - y0) * pFracR

                        val vL = flushDenormalFast(outPostL[i] - POST_DECOR_G * tL)
                        val vR = flushDenormalFast(outPostR[i] - POST_DECOR_G * tR)
                        bL[wL] = vL; wL = (wL + 1) and mL
                        bR[wR] = vR; wR = (wR + 1) and mR
                        outPostL[i] = tL + POST_DECOR_G * vL
                        outPostR[i] = tR + POST_DECOR_G * vR
                    }
                    off = end
                }
            }

            postWriteL[s] = wL
            postWriteR[s] = wR
        }
    }

    private fun runMixOutputStage(
        interleavedStereo: FloatArray,
        sampleOffset: Int,
        frameCount: Int,
        snap: ReverbTargetSnapshot,
        applyOutputCeiling: Boolean,
    ): Boolean {
        val fA = fastSmoothAlpha
        val outDcC = outDcHpCoeff
        val outDcOneMinusC = outDcOneMinusCoeff
        val inEarlyL = erScratchL; val inEarlyR = erScratchR
        val inDiffL = lateScratchL; val inDiffR = lateScratchR
        val outPostL = postScratchL; val outPostR = postScratchR
        val inMech = mechMixScratch
        val airArr = airLpScratch

        var locWetGain = if (smoothWetGain.isFinite()) smoothWetGain else 0f
        val tgtWetGain = snap.targetWetGain
        var locDryGain = if (smoothDryGain.isFinite()) smoothDryGain else 1f
        val tgtDryGain = snap.targetDryGain
        var locOutAirL = if (outAirStateL.isFinite()) outAirStateL else 0f
        var locOutAirR = if (outAirStateR.isFinite()) outAirStateR else 0f
        var locOutDcL = if (outDcStateL.isFinite()) outDcStateL else 0f
        var locOutDcR = if (outDcStateR.isFinite()) outDcStateR else 0f

        var locWidth = smoothWidthNorm
        var locErMix = smoothErMix
        var locLateMix = smoothLateMix
        val tgtWidth = snap.targetWidthNorm
        val tgtErMix = snap.targetErMix
        val tgtLateMix = snap.targetLateMix

        var airC = airArr[0]
        var midGain = cachedMidGain
        var sideGain = cachedSideGain
        var widthNormFactor = cachedWidthNorm
        var srcIdx = sampleOffset

        var off = 0
        while (off < frameCount) {
            val end = min(frameCount, off + CONTROL_STRIDE)
            airC = airArr[off shr CONTROL_SHIFT]
            locWidth = sanitizeClamp(locWidth + (tgtWidth - locWidth) * pA16, 0f, 2f)
            locErMix = sanitizeClamp(locErMix + (tgtErMix - locErMix) * pA16, 0f, 2f)
            locLateMix = sanitizeClamp(locLateMix + (tgtLateMix - locLateMix) * pA16, 0f, 2f)
            if (abs(locWidth - cachedWidthValue) > 0.0005f) {
                updateSpreadCache(locWidth)
                midGain = cachedMidGain
                sideGain = cachedSideGain
                widthNormFactor = cachedWidthNorm
            }

            for (i in off until end) {
                locWetGain += (tgtWetGain - locWetGain) * fA
                locDryGain += (tgtDryGain - locDryGain) * fA

                val earlyL = 0.46f * inEarlyL[i] + 0.80f * inDiffL[i]
                val earlyR = 0.46f * inEarlyR[i] + 0.80f * inDiffR[i]
                locOutAirL = flushDenormalFast(locOutAirL + airC * ((locErMix * earlyL + locLateMix * outPostL[i]) - locOutAirL))
                locOutAirR = flushDenormalFast(locOutAirR + airC * ((locErMix * earlyR + locLateMix * outPostR[i]) - locOutAirR))
                locOutDcL = flushDenormalFast(outDcC * locOutDcL + outDcOneMinusC * locOutAirL)
                locOutDcR = flushDenormalFast(outDcC * locOutDcR + outDcOneMinusC * locOutAirR)
                val cleanWetL = locOutAirL - locOutDcL
                val cleanWetR = locOutAirR - locOutDcR

                val wetMid = 0.5f * (cleanWetL + cleanWetR)
                val wetSide = 0.5f * (cleanWetL - cleanWetR)
                val midScaled = wetMid * midGain
                val sideScaled = wetSide * sideGain
                val mech = inMech[i]
                val wetAmp = locWetGain * mech
                val effDryGain = 1f + (locDryGain - 1f) * mech

                val rawDryL = interleavedStereo[srcIdx]
                val rawDryR = interleavedStereo[srcIdx + 1]
                val dryL = if (rawDryL.isFinite()) rawDryL else 0f
                val dryR = if (rawDryR.isFinite()) rawDryR else 0f

                val outL = dryL * effDryGain + (midScaled + sideScaled) * widthNormFactor * wetAmp
                val outR = dryR * effDryGain + (midScaled - sideScaled) * widthNormFactor * wetAmp
                if (!outL.isFinite() || !outR.isFinite()) {
                    return false
                }
                if (applyOutputCeiling) {
                    interleavedStereo[srcIdx] = softLimitCeiling(outL)
                    interleavedStereo[srcIdx + 1] = softLimitCeiling(outR)
                } else {
                    interleavedStereo[srcIdx] = outL
                    interleavedStereo[srcIdx + 1] = outR
                }
                srcIdx += 2
            }
            off = end
        }

        if (!locOutAirL.isFinite() || !locOutAirR.isFinite() ||
            !locOutDcL.isFinite() || !locOutDcR.isFinite()
        ) {
            return false
        }

        smoothWidthNorm = locWidth
        smoothErMix = locErMix
        smoothLateMix = locLateMix
        smoothWetGain = locWetGain
        smoothDryGain = locDryGain
        outAirStateL = locOutAirL; outAirStateR = locOutAirR
        outDcStateL = locOutDcL; outDcStateR = locOutDcR
        return true
    }

    /**
     * Planar stereo convenience method for standalone tests (zero-allocation via chunking).
     */
    fun processStereo(
        inLeft: FloatArray,
        inRight: FloatArray,
        outLeft: FloatArray,
        outRight: FloatArray,
        frameCount: Int,
    ) {
        if (frameCount <= 0 ||
            inLeft.size < frameCount ||
            inRight.size < frameCount ||
            outLeft.size < frameCount ||
            outRight.size < frameCount
        ) {
            return
        }
        val buf = planarScratch
        var off = 0
        while (off < frameCount) {
            val chunk = min(MAX_CHUNK_FRAMES, frameCount - off)
            var b = 0
            for (i in 0 until chunk) {
                buf[b] = inLeft[off + i]
                buf[b + 1] = inRight[off + i]
                b += 2
            }
            processBlock(buf, chunk)
            b = 0
            for (i in 0 until chunk) {
                outLeft[off + i] = buf[b]
                outRight[off + i] = buf[b + 1]
                b += 2
            }
            off += chunk
        }
    }

    private fun advanceAndSin(
        phaseArr: FloatArray,
        index: Int,
        phaseStep: Float,
    ): Float {
        var phase = phaseArr[index] + phaseStep
        if (!phase.isFinite() || phase < 0f) phase = 0f
        if (phase >= TWO_PI_F) phase -= TWO_PI_F
        if (phase >= TWO_PI_F) phase = 0f
        phaseArr[index] = phase
        return fastSin(phase)
    }

    companion object {
        const val DECAY_TIME_MIN_SEC = 0.2f
        const val DECAY_TIME_MAX_SEC = 8.0f
        const val DECAY_TIME_DEFAULT_SEC = 2.7f

        const val PRE_DELAY_MIN_MS = 0f
        const val PRE_DELAY_MAX_MS = 100f
        const val PRE_DELAY_DEFAULT_MS = 25.5f

        const val DIFFUSION_MIN_PCT = 0f
        const val DIFFUSION_MAX_PCT = 100f
        const val DIFFUSION_DEFAULT_PCT = 84.7f

        const val SIZE_MIN_PCT = 0f
        const val SIZE_MAX_PCT = 100f
        const val SIZE_DEFAULT_PCT = 66.2f

        const val DAMPING_MIN_PCT = 0f
        const val DAMPING_MAX_PCT = 100f
        const val DAMPING_DEFAULT_PCT = 44.8f

        const val STEREO_WIDTH_MIN_PCT = 0f
        const val STEREO_WIDTH_MAX_PCT = 200f
        const val STEREO_WIDTH_DEFAULT_PCT = 130f

        const val MOD_DEPTH_MIN_PCT = 0f
        const val MOD_DEPTH_MAX_PCT = 2.0f
        const val MOD_DEPTH_DEFAULT_PCT = 0.5f

        const val MOD_RATE_MIN_HZ = 0.05f
        const val MOD_RATE_MAX_HZ = 0.5f
        const val MOD_RATE_DEFAULT_HZ = 0.15f

        private const val MAX_CHUNK_FRAMES = 1024
        private const val CONTROL_SHIFT = 5
        private const val CONTROL_STRIDE = 1 shl CONTROL_SHIFT
        private const val CONTROL_MASK = CONTROL_STRIDE - 1
        private const val DECAY_UPDATE_MASK = 63
        private const val EARLY_BLOOM_STAGES = 4
        private const val DIFFUSER_STAGES = 6
        private const val FDN_CHANNELS = 16
        private const val POST_DECOR_STAGES = 4

        private const val TWO_PI = 2.0 * PI
        private const val TWO_PI_F = (2.0 * PI).toFloat()
        private const val INV_SQRT_8 = 0.35355338f
        private const val WHT_COUPLE_SCALE = 0.25f // Exact 1/sqrt(8) * 1/sqrt(2) = 1/4
        private const val FDN_EXTRACT_GAIN = 0.90f
        private const val LN_1000 = 6.907755278982137
        private const val EB_COS_15 = 0.9659258f
        private const val EB_SIN_15 = 0.2588190f
        private const val CROSS_COS_16 = 0.9612617f
        private const val CROSS_SIN_16 = 0.2756374f
        private const val POST_DECOR_G = 0.56f

        private const val SOFT_LIMIT_THRESH = 0.95f
        private const val SOFT_LIMIT_KNEE = 0.05f

        private val ER_BLOOM_SAMPLES_L = intArrayOf(97, 157, 241, 367)
        private val ER_BLOOM_SAMPLES_R = intArrayOf(107, 173, 263, 389)
        private val ER_BLOOM_LFO_RATIOS_L = floatArrayOf(0.5317f, 0.6841f, 0.7681f, 0.9127f)
        private val ER_BLOOM_LFO_RATIOS_R = floatArrayOf(0.5741f, 0.7193f, 0.8191f, 0.9539f)

        private val DIFF_BASE_SAMPLES_L = intArrayOf(137, 211, 307, 439, 607, 829)
        private val DIFF_BASE_SAMPLES_R = intArrayOf(149, 227, 331, 467, 641, 863)
        private val DIFF_LFO_RATIOS_L = floatArrayOf(0.5213f, 0.6519f, 0.7717f, 0.8933f, 1.0119f, 1.1547f)
        private val DIFF_LFO_RATIOS_R = floatArrayOf(0.5571f, 0.6911f, 0.8191f, 0.9419f, 1.0615f, 1.2017f)

        // 16 irregular coprime primes spanning 21.1..60.6 ms @ 48 kHz (L: 0..7, R: 8..15); every buffer <= 4096 floats
        private val FDN_BASE_SAMPLES_48K = intArrayOf(
            1013, 1217, 1423, 1657, 1931, 2237, 2551, 2879,
            1109, 1319, 1559, 1823, 2113, 2417, 2719, 2909,
        )
        private val FDN_IO_SIGNS = floatArrayOf(1f, 1f, -1f, -1f, 1f, -1f, 1f, -1f)
        private val FDN_LFO_RATIOS = floatArrayOf(
            0.5317f, 0.6180f, 0.7321f, 0.8541f, 0.9798f, 1.1068f, 1.2361f, 1.3748f,
            0.5741f, 0.6691f, 0.7919f, 0.9187f, 1.0439f, 1.1731f, 1.3099f, 1.6180f,
        )

        private val POST_DECOR_SAMPLES_L = intArrayOf(137, 211, 307, 449)
        private val POST_DECOR_SAMPLES_R = intArrayOf(149, 229, 331, 479)
        private val POST_DECOR_LFO_RATIOS_L = floatArrayOf(0.4713f, 0.6137f, 0.7219f, 0.8831f)
        private val POST_DECOR_LFO_RATIOS_R = floatArrayOf(0.5117f, 0.6589f, 0.7689f, 0.9293f)

        private const val SIN_LUT_SIZE = 2048
        private const val SIN_LUT_MASK = SIN_LUT_SIZE - 1
        private const val PHASE_TO_LUT = (SIN_LUT_SIZE.toDouble() / TWO_PI).toFloat()
        private val SIN_LUT = FloatArray(SIN_LUT_SIZE) { i ->
            sin(TWO_PI * i.toDouble() / SIN_LUT_SIZE.toDouble()).toFloat()
        }

        private fun fastSin(phaseRad: Float): Float {
            val pos = phaseRad * PHASE_TO_LUT
            val pInt = pos.toInt()
            val idx0 = pInt and SIN_LUT_MASK
            val frac = pos - pInt.toFloat()
            val s0 = SIN_LUT[idx0]
            val s1 = SIN_LUT[(idx0 + 1) and SIN_LUT_MASK]
            return s0 + (s1 - s0) * frac
        }

        /**
         * Fast C∞ strictly monotonic algebraic soft-ceiling limiter (slope 1 at threshold,
         * strictly < 1.0 for all finite inputs, zero transcendental math).
         */
        private fun softLimitCeiling(x: Float): Float {
            val ax = abs(x)
            if (ax <= SOFT_LIMIT_THRESH) return x
            val u = (ax - SOFT_LIMIT_THRESH) / SOFT_LIMIT_KNEE
            val limited = SOFT_LIMIT_THRESH + SOFT_LIMIT_KNEE * (u / sqrt(1f + u * u))
            return if (x >= 0f) limited else -limited
        }

        private fun sanitizeClamp(v: Float, lo: Float, hi: Float): Float {
            if (!v.isFinite()) return lo
            return v.coerceIn(lo, hi)
        }

        private fun flushDenormalFast(x: Float): Float {
            return if (abs(x) < 1e-18f) 0f else x
        }

        private fun flushDenormal(x: Float): Float {
            return if (!x.isFinite() || abs(x) < 1e-18f) 0f else x
        }

        private fun nextPow2Cap(minSamples: Int): Int {
            var cap = 64
            while (cap < minSamples + 8) {
                cap = cap shl 1
            }
            return cap
        }

        private fun scalePrimeDelay(base48k: Int, sampleRate: Double): Int {
            var n = (base48k.toDouble() * (sampleRate / 48_000.0)).roundToInt()
            if (n < 17) n = 17
            if ((n and 1) == 0) n += 1
            return n
        }
    }
}
