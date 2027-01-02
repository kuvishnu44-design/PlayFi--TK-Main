package com.example.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * PlayFi real-time stereo audio DSP processor (48 kHz internal reference).
 *
 * Strictly zero-allocation inside [processBlock] to eliminate GC-induced audio cracking.
 *
 * Phase-coherent, anti-pumping, zero-waveshaping architecture:
 *  1. Subwoofer branch (strictly 32–52 Hz, positive 0 .. +24 dB for Volume, 32 Hz, 42 Hz & 52 Hz):
 *     - Phase-exact stereo 24th-order Linkwitz-Riley (LR24, -144 dB/oct) crossover at 52.0 Hz
 *       (|LP24 + HP24| = 0.000 dB exact all-pass, 0° phase delta between rails, zero mid-bass bleed).
 *     - Matched 8th-order Linkwitz-Riley (LR8) subsonic crossover at 27.0 Hz inside the LP24 rail
 *       with exact 4th-order Butterworth all-pass alignment on HP24 (zero phase cancellation notches
 *       anywhere; leaves <27.0 Hz untouched at 0 dB — zero DC or subsonic rumble/thump).
 *     - In-band double-precision Cytomic TPT SVF bells centered at 32.0 Hz, 42.0 Hz & 52.0 Hz
 *       (0 .. +24 dB) plus pure linear Subwoofer Volume gain (0 .. +24 dB) applied directly to
 *       the isolated sub-bass rail (ZERO subtraction, ZERO waveshaping, ZERO harmonics).
 *  2. Equalizer branch: Pre-Gain + 10-band Cytomic TPT SVF peaking filters (42 Hz .. 16 kHz,
 *     range -20 .. +20 dB) with controlled per-band Q (5.0 at 42 Hz, 5.5 at 64 Hz, 2.0 across
 *     128 Hz .. 16 kHz) so 42 Hz & 64 Hz stay isolated from each other and never bleed into mid-bass,
 *     evaluated on the EXACT same phase-aligned base as Subwoofer.
 *  3. Treble branch: 5.5 kHz TPT SVF high-shelf delta (0 .. +24 dB).
 *  4. Split-band Lookahead Hold-Release Anti-Pumping Limiter (LR8 @ 115 Hz, 2 ms lookahead,
 *     60 ms hold > 32 Hz period, 280 ms release, constant latency delay across toggles):
 *     - Holds extreme EQ + Sub low-frequency boosts cleanly at <= 0.78f with constant hold gain
 *       (restoring deep physical bass while eliminating half-cycle humming and midrange pumping)
 *       leaving headroom below the master limiter so >115 Hz vocals stay at untouched 1.000x unity.
 *  5. Smooth Stereo Ambient Reverb (4-stage stereo diffusion, 8-ch modulated FDN, Hadamard matrix, HF damping).
 *  6. Channel (Stereo / Mono) + Adjust (Left / Center / Right) + bit-clean Master bypass.
 *  7. Transparent 2 ms Lookahead Hold-Release Master Peak Limiter (exact 1.000x unity below 0.98f).
 */
class PlayFiDspProcessor(
    private val sampleRate: Float = 48_000f,
) {
    @Volatile
    private var targetConfig: AudioFxConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)

    // Per-sample exponential smoothing coefficients (gentle 24–28 ms curves eliminate rapid volume jumps)
    private val smoothAlpha: Float =
        (1.0 - exp(-1.0 / (sampleRate.toDouble() * 0.024))).toFloat().coerceIn(0.0003f, 0.05f)
    private val filterSmoothAlpha: Float =
        (1.0 - exp(-1.0 / (sampleRate.toDouble() * 0.028))).toFloat().coerceIn(0.0003f, 0.05f)
    // Exact matched 16-sample (0.33 ms @ 48 kHz) ramp target step during active slewing;
    // coefficients & subVolLin interpolate linearly PER SAMPLE across every ramp window (zero zippering).
    private val filterRampBlockAlpha: Float =
        (1.0 - (1.0 - filterSmoothAlpha.toDouble()).pow(COEFF_RAMP_SAMPLES.toDouble())).toFloat().coerceIn(0.0008f, 0.35f)
    private val scalarRampBlockAlpha: Float =
        (1.0 - (1.0 - smoothAlpha.toDouble()).pow(COEFF_RAMP_SAMPLES.toDouble())).toFloat().coerceIn(0.0008f, 0.35f)

    // Lookahead window length (2.0 ms — 96 samples @ 48 kHz)
    private val lookaheadFrames: Int = (sampleRate * 0.002f).toInt().coerceIn(24, 256)

    // Split-band low-end lookahead limiter (<= 115 Hz, LR8 -48 dB/oct) — strictly on dry+Sub+EQ+Treble bus.
    private val lowSplitLpRail = Array(4) { StereoTptSvf() }
    private val lowSplitHpRail = Array(4) { StereoTptSvf() }
    private val boostSplitLpRail = Array(4) { StereoTptSvf() }
    private val boostSplitHpRail = Array(4) { StereoTptSvf() }
    private val subSplitLpRail = Array(4) { StereoTptSvf() }
    private val subSplitHpRail = Array(4) { StereoTptSvf() }
    private val subBoostLimiter = IsolatedSubBoostLimiter(
        sampleRate = sampleRate,
        lookaheadSamples = lookaheadFrames,
        holdMs = 70f,
        releaseMs = 320f,
        slowAttackMs = 95f,
        slowReleaseDbPerSec = 3.5f,
    )
    private val lowBandLimiter = StereoLookaheadLimiter(
        sampleRate = sampleRate,
        lookaheadSamples = lookaheadFrames,
        ceiling = EQ_HEADROOM_CEILING,
        holdMs = 70f,
        releaseMs = 260f,
        slowAttackMs = 95f,
        slowReleaseDbPerSec = 3.5f,
    )
    private val highBandDelay = StereoDelayBuffer(sampleRate, lookaheadFrames)

    // Smooth Stereo Ambient Reverb DSP (real-time-safe, zero allocations)
    private val reverbProcessor = PlayFiSmoothReverbProcessor(sampleRate)

    // Transparent master stereo-linked lookahead peak limiter (exact 1.0x unity below 0.98f)
    private val masterLimiter = StereoLookaheadLimiter(
        sampleRate = sampleRate,
        lookaheadSamples = lookaheadFrames,
        ceiling = MASTER_LIMIT_CEILING,
        holdMs = 70f,
        releaseMs = 320f,
        slowAttackMs = 100f,
        slowReleaseDbPerSec = 2.5f,
    )

    // Smoothed scalar parameters (updated PER SAMPLE — zero zippering or block-boundary steps)
    private var smoothMasterMix = 1f
    private var smoothEqMix = 1f
    private var smoothEqGainLin = 1f
    private var smoothSubMix = 0f
    private var smoothMonoSubMix = 0f
    private var smoothSubVolLin = 1f
    private var smoothTrebleMix = 0f
    private var smoothMonoMix = 0f
    private var smoothAdjustLeftGain = 1f
    private var smoothAdjustRightGain = 1f

    // Smoothed per-band filter gains in dB + primitive per-block target cache (zero boxed List lookups in loop)
    private val eqTargetDb = FloatArray(EqualizerState.BAND_COUNT)
    private val smoothEqDb = FloatArray(EqualizerState.BAND_COUNT)
    private val appliedEqDb = FloatArray(EqualizerState.BAND_COUNT) { Float.NaN }
    private var smoothSubVolDb = 0f
    private var smoothSub32Db = 0f
    private var appliedSub32Db = Float.NaN
    private var smoothSub42Db = 0f
    private var appliedSub42Db = Float.NaN
    private var smoothSub52Db = 0f
    private var appliedSub52Db = Float.NaN
    private var smoothTrebleDb = 0f
    private var appliedTrebleDb = Float.NaN

    // Precomputed tan(PI * f / sampleRate) constants (zero tan() calls during slider drags!)
    private val eqBandG = DoubleArray(EqualizerState.BAND_COUNT) { b ->
        val f = EqualizerState.BAND_FREQUENCIES_HZ[b].toDouble().coerceIn(15.0, sampleRate.toDouble() * 0.45)
        tan(PI * f / sampleRate.toDouble())
    }
    private val sub32G = tan(PI * SUB_32_BELL_HZ.coerceIn(15.0, sampleRate.toDouble() * 0.45) / sampleRate.toDouble())
    private val sub42G = tan(PI * SUB_42_BELL_HZ.coerceIn(15.0, sampleRate.toDouble() * 0.45) / sampleRate.toDouble())
    private val sub52G = tan(PI * SUB_52_BELL_HZ.coerceIn(15.0, sampleRate.toDouble() * 0.45) / sampleRate.toDouble())
    private val trebleTan = tan(PI * TREBLE_SHELF_HZ.coerceIn(100.0, sampleRate.toDouble() * 0.45) / sampleRate.toDouble())

    // 1. Independent Equalizer TPT SVF filters (Double precision, zero-allocation)
    private val eqBands = Array(EqualizerState.BAND_COUNT) { StereoTptSvf() }
    private val activeEqBands = arrayOfNulls<StereoTptSvf>(EqualizerState.BAND_COUNT)
    private var activeEqCount = 0
    private val activeCutEqBands = arrayOfNulls<StereoTptSvf>(EqualizerState.BAND_COUNT)
    private var activeCutEqCount = 0
    private val activeBoostEqBands = arrayOfNulls<StereoTptSvf>(EqualizerState.BAND_COUNT)
    private var activeBoostEqCount = 0

    // 2. Strict <= 53.8 Hz stereo LR40 crossover (-240 dB/oct @ 53.8 Hz): exact 0.000 dB all-pass,
    //    keeping 32/42/52 Hz full (52 Hz only -1.84 dB) while rejecting >= 64 Hz by -60.4 dB.
    private val subLpRail = Array(20) { StereoTptSvf() }        // 2 x 20th-order Butterworth LP
    private val subHpRail = Array(20) { StereoTptSvf() }        // 2 x 20th-order Butterworth HP
    //    Matched LR16 (-96 dB/oct) subsonic crossover at 27.0 Hz inside subLpRail with matched LR16
    //    all-pass alignment on subHpRail: protects <27 Hz from boost while keeping 0 dB flat everywhere.
    private val subsonicLpRail = Array(8) { StereoTptSvf() }    // 2 x 8th-order Butterworth LP (<27 Hz unboosted)
    private val subsonicHpRail = Array(8) { StereoTptSvf() }    // 2 x 8th-order Butterworth HP (>=27 Hz boosted)
    private val subsonicApLpRail = Array(8) { StereoTptSvf() }  // Matched LR16 all-pass LP for HP rail
    private val subsonicApHpRail = Array(8) { StereoTptSvf() }  // Matched LR16 all-pass HP for HP rail
    private val sub32Bell = StereoTptSvf()                      // Genuine 32.0 Hz sub-bass bell (0 .. +24 dB)
    private val sub42Bell = StereoTptSvf()                      // Genuine 42.0 Hz sub-bass bell (0 .. +24 dB)
    private val sub52Bell = StereoTptSvf()                      // Genuine 52.0 Hz sub-bass bell (0 .. +24 dB)

    // 3. Independent Treble high-shelf
    private val trebleShelf = StereoTptSvf()

    // 4. Per-sample smoothing scratch buffers (zero allocation, L1-cache-sized for low-RAM devices)
    private var masterMixScratch = FloatArray(MAX_PROCESS_CHUNK_FRAMES)
    private var monoMixScratch = FloatArray(MAX_PROCESS_CHUNK_FRAMES)
    private var adjustLeftScratch = FloatArray(MAX_PROCESS_CHUNK_FRAMES)
    private var adjustRightScratch = FloatArray(MAX_PROCESS_CHUNK_FRAMES)
    private val eqMixScratch = FloatArray(MAX_PROCESS_CHUNK_FRAMES)
    private val eqGainScratch = FloatArray(MAX_PROCESS_CHUNK_FRAMES)
    private val subMixScratch = FloatArray(MAX_PROCESS_CHUNK_FRAMES)
    private val monoSubMixScratch = FloatArray(MAX_PROCESS_CHUNK_FRAMES)
    private val trebleMixScratch = FloatArray(MAX_PROCESS_CHUNK_FRAMES)
    private val splitMixScratch = FloatArray(MAX_PROCESS_CHUNK_FRAMES)

    // Preallocated double-precision block scratch for register-hoisted steady-state and ramping TPT SVF stages
    private val dspDryL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspDryR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspBaseL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspBaseR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspBusL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspBusR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspWorkAL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspWorkAR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspWorkBL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspWorkBR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspEqL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspEqR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspCutL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspCutR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspEqBoostL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspEqBoostR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspSubBoostL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspSubBoostR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspWorkCL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspWorkCR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspWorkDL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspWorkDR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspTrL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspTrR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspSubsonicL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspSubsonicR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspApTmpL = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)
    private val dspApTmpR = DoubleArray(MAX_PROCESS_CHUNK_FRAMES)

    @Volatile
    private var headphonesConnected: Boolean = true

    private var hasProcessedBlock = false
    private var eqWasActive = false
    private val eqBandWasActive = BooleanArray(EqualizerState.BAND_COUNT)
    private val eqBandIsBoostMode = BooleanArray(EqualizerState.BAND_COUNT)
    private var subWasActive = false
    private var subBoostWasActive = false
    private var subVolLinDelta = 0f
    private var coeffRampRemaining = 0
    private var subRampRemaining = 0
    private var lastSubVolDbForLin = Float.NaN
    private val subCorrAlpha: Double =
        (1.0 - exp(-1.0 / (sampleRate.toDouble() * 0.032))).coerceIn(0.0001, 0.05)
    private val subCorrSignAlpha: Double =
        (1.0 - exp(-1.0 / (sampleRate.toDouble() * 0.032))).coerceIn(0.0001, 0.05)
    private val subCorrGainAlpha: Double =
        (1.0 - exp(-1.0 / (sampleRate.toDouble() * 0.014))).coerceIn(0.0002, 0.08)
    private var subCorrL2 = 0.0
    private var subCorrR2 = 0.0
    private var subCorrLR = 0.0
    private var monoSubPolarity = 1.0
    private var monoSubCorrGain = 1.0
    private var trebleWasActive = false
    private var splitWasActive = false
    private var boostSplitWasActive = false
    private var subSplitWasActive = false
    private var eqBoostInBus = false
    private var hasHighBandEqBoost = false
    private var subBoostInBus = false
    private var reverbWasActiveInEngine = false
    private var smoothSplitMix = 0f
    private var consecutiveSilentFrames = 0
    private val silentEqResetFrames: Int = (sampleRate * 0.08f).toInt().coerceAtLeast(1024)
    private val pendingReset = AtomicBoolean(false)
    private var lastAppliedReverbState: ReverbState? = null
    private var lastAppliedMasterEnabled: Boolean = true
    private var steadyFinalIsUnity = false

    init {
        val sr = sampleRate.toDouble()
        for (k in 0 until 10) {
            val q = BUTTERWORTH_20_QS[k]
            subLpRail[k].setLowPass(sr, SUB_CROSSOVER_HZ, q)
            subLpRail[k + 10].setLowPass(sr, SUB_CROSSOVER_HZ, q)
            subHpRail[k].setHighPass(sr, SUB_CROSSOVER_HZ, q)
            subHpRail[k + 10].setHighPass(sr, SUB_CROSSOVER_HZ, q)
        }
        for (k in 0 until 4) {
            val q = BUTTERWORTH_8_QS[k]
            subsonicLpRail[k].setLowPass(sr, SUBSONIC_CROSSOVER_HZ, q)
            subsonicLpRail[k + 4].setLowPass(sr, SUBSONIC_CROSSOVER_HZ, q)
            subsonicHpRail[k].setHighPass(sr, SUBSONIC_CROSSOVER_HZ, q)
            subsonicHpRail[k + 4].setHighPass(sr, SUBSONIC_CROSSOVER_HZ, q)
            subsonicApLpRail[k].setLowPass(sr, SUBSONIC_CROSSOVER_HZ, q)
            subsonicApLpRail[k + 4].setLowPass(sr, SUBSONIC_CROSSOVER_HZ, q)
            subsonicApHpRail[k].setHighPass(sr, SUBSONIC_CROSSOVER_HZ, q)
            subsonicApHpRail[k + 4].setHighPass(sr, SUBSONIC_CROSSOVER_HZ, q)
        }

        for (k in 0 until 2) {
            val q = BUTTERWORTH_4_QS[k]
            lowSplitLpRail[k].setLowPass(sr, LOW_SPLIT_HZ, q)
            lowSplitLpRail[k + 2].setLowPass(sr, LOW_SPLIT_HZ, q)
            lowSplitHpRail[k].setHighPass(sr, LOW_SPLIT_HZ, q)
            lowSplitHpRail[k + 2].setHighPass(sr, LOW_SPLIT_HZ, q)
            boostSplitLpRail[k].setLowPass(sr, LOW_SPLIT_HZ, q)
            boostSplitLpRail[k + 2].setLowPass(sr, LOW_SPLIT_HZ, q)
            boostSplitHpRail[k].setHighPass(sr, LOW_SPLIT_HZ, q)
            boostSplitHpRail[k + 2].setHighPass(sr, LOW_SPLIT_HZ, q)
            subSplitLpRail[k].setLowPass(sr, LOW_SPLIT_HZ, q)
            subSplitLpRail[k + 2].setLowPass(sr, LOW_SPLIT_HZ, q)
            subSplitHpRail[k].setHighPass(sr, LOW_SPLIT_HZ, q)
            subSplitHpRail[k + 2].setHighPass(sr, LOW_SPLIT_HZ, q)
        }

        snapSmoothingTo(targetConfig)
        refreshFilterCoefficients(force = true)
    }

    fun applyConfig(config: AudioFxConfig) {
        // Strictly wait-free and allocation-free: audio thread pulls targetConfig at block start
        // and updates reverb state via applyStateDirect() with zero lock contention or CAS churn.
        targetConfig = config
    }

    fun setHeadphonesConnected(connected: Boolean) {
        headphonesConnected = connected
    }

    fun isHeadphonesConnected(): Boolean = headphonesConnected

    fun getCurrentConfig(): AudioFxConfig = targetConfig

    /**
     * Wait-free reset request (e.g., on seek or new track start) while preserving all current AudioFX settings.
     * Actual buffer/filter clearing runs safely on the audio thread at the start of the next block.
     */
    fun resetStates() {
        pendingReset.set(true)
    }

    /**
     * Releases native DSP resources (if any) owned by the reverb engine. Idempotent.
     * Call only after the audio thread has stopped invoking [processBlock].
     */
    fun release() {
        reverbProcessor.release()
    }

    private fun resetStatesInternal() {
        for (b in eqBands) b.reset()
        eqBandWasActive.fill(false)
        eqBandIsBoostMode.fill(false)
        resetSubBranch()
        resetSplitLimiter()
        masterLimiter.reset()
        reverbProcessor.reset()
        trebleShelf.reset()
        coeffRampRemaining = 0
        subRampRemaining = 0
        subVolLinDelta = 0f
        consecutiveSilentFrames = 0
    }

    private fun snapSmoothingTo(cfg: AudioFxConfig) {
        reverbProcessor.applyStateDirect(cfg.reverb, masterEnabled = cfg.masterEnabled)
        lastAppliedReverbState = cfg.reverb
        lastAppliedMasterEnabled = cfg.masterEnabled
        reverbWasActiveInEngine = cfg.masterEnabled && cfg.reverb.enabled
        smoothMasterMix = if (cfg.masterEnabled) 1f else 0f
        smoothEqMix = if (cfg.equalizer.enabled) 1f else 0f
        smoothEqGainLin = computeEffectiveEqGainLin(cfg.equalizer)
        for (b in 0 until EqualizerState.BAND_COUNT) {
            smoothEqDb[b] = cfg.equalizer.bandsDb.getOrElse(b) { 0f }
                .coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB)
        }
        val eqHasNonZero = eqHasAnyNonZero(cfg.equalizer)
        val subVolDbClamped = cfg.sub.volumeDb.coerceIn(SubState.MIN_VOLUME_DB, SubState.MAX_VOLUME_DB)
        val subHasGain = cfg.sub.enabled && subVolDbClamped > 0.01f
        val subActive = cfg.sub.enabled
        smoothSubMix = if (subActive) 1f else 0f
        smoothMonoSubMix = if (subActive && cfg.sub.monoSubEnabled) 1f else 0f
        smoothSplitMix = if (subActive || eqHasNonZero) 1f else 0f
        splitWasActive = subActive || eqHasNonZero
        smoothSubVolDb = subVolDbClamped
        smoothSubVolLin = if (subHasGain) computeSubBaseBoostLin(smoothSubVolDb) else 1f
        subVolLinDelta = 0f
        coeffRampRemaining = 0
        subRampRemaining = 0
        lastSubVolDbForLin = if (subHasGain) smoothSubVolDb else Float.NaN
        smoothSub32Db = cfg.sub.gain32HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        smoothSub42Db = cfg.sub.gain42HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        smoothSub52Db = cfg.sub.gain52HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        smoothTrebleMix = if (cfg.treble.enabled) 1f else 0f
        smoothTrebleDb = cfg.treble.gainDb.coerceIn(TrebleState.MIN_DB, TrebleState.MAX_DB)
        smoothMonoMix = if (cfg.channel.enabled && cfg.channel.mode == ChannelMode.MONO) 1f else 0f
        if (cfg.adjust.enabled) {
            smoothAdjustLeftGain = if (cfg.adjust.position == AdjustPosition.RIGHT) 0f else 1f
            smoothAdjustRightGain = if (cfg.adjust.position == AdjustPosition.LEFT) 0f else 1f
        } else {
            smoothAdjustLeftGain = 1f
            smoothAdjustRightGain = 1f
        }
    }

    /**
     * Process interleaved stereo float buffer in-place.
     * Frame count = buffer.size / 2. Strictly zero heap allocations for any [frameCount].
     */
    fun processBlock(interleavedStereo: FloatArray, frameCount: Int) {
        if (frameCount <= 0 || interleavedStereo.size < 2) return
        val totalFrames = min(frameCount, interleavedStereo.size ushr 1)
        if (totalFrames <= 0) return
        if (pendingReset.getAndSet(false)) {
            resetStatesInternal()
        }
        var offsetFrames = 0
        while (offsetFrames < totalFrames) {
            val chunk = min(MAX_PROCESS_CHUNK_FRAMES, totalFrames - offsetFrames)
            processChunk(interleavedStereo, offsetFrames * 2, chunk)
            offsetFrames += chunk
        }
    }

    private fun processChunk(interleavedStereo: FloatArray, sampleOffset: Int, frameCount: Int) {
        val cfg = targetConfig
        if (!hasProcessedBlock) {
            hasProcessedBlock = true
            snapSmoothingTo(cfg)
            refreshFilterCoefficients(force = true)
        } else if (lastAppliedMasterEnabled != cfg.masterEnabled ||
            (lastAppliedReverbState !== cfg.reverb && lastAppliedReverbState != cfg.reverb)
        ) {
            reverbProcessor.applyStateDirect(cfg.reverb, masterEnabled = cfg.masterEnabled)
            lastAppliedReverbState = cfg.reverb
            lastAppliedMasterEnabled = cfg.masterEnabled
        }

        // Fast 100% bit-clean transparent bypass when master AudioFX is disabled and settled
        if (!cfg.masterEnabled && smoothMasterMix < 0.0005f) {
            smoothMasterMix = 0f
            masterLimiter.reset()
            if (eqWasActive) {
                for (b in eqBands) b.reset()
                eqBandWasActive.fill(false)
                eqWasActive = false
            }
            if (subWasActive) {
                resetSubBranch()
                subWasActive = false
            }
            if (trebleWasActive) {
                trebleShelf.reset()
                trebleWasActive = false
            }
            if (splitWasActive) {
                resetSplitLimiter()
                splitWasActive = false
                smoothSplitMix = 0f
            }
            if (reverbWasActiveInEngine) {
                reverbProcessor.reset()
                reverbWasActiveInEngine = false
            }
            var bi = sampleOffset
            for (i in 0 until frameCount) {
                val l = interleavedStereo[bi]
                val r = interleavedStereo[bi + 1]
                interleavedStereo[bi] = if (l.isFinite()) l.coerceIn(-1f, 1f) else 0f
                interleavedStereo[bi + 1] = if (r.isFinite()) r.coerceIn(-1f, 1f) else 0f
                bi += 2
            }
            return
        }

        val eqHasNonZero = eqHasAnyNonZero(cfg.equalizer)
        val subVolDbTarget = cfg.sub.volumeDb.coerceIn(SubState.MIN_VOLUME_DB, SubState.MAX_VOLUME_DB)
        // Keep the phase-exact LR20 crossover warm whenever Sub is enabled (even at Volume = 0 dB,
        // where LP + HP has exact 0.000 dB magnitude) so adjusting Volume never comb-filters dry audio.
        val subActiveTarget = if (cfg.sub.enabled) 1f else 0f
        val trebleHasActive = cfg.treble.enabled && cfg.treble.gainDb > 0.01f
        val reverbHasActive = cfg.reverb.enabled && cfg.reverb.volumePercent > 0.01f
        val monoTarget = if (cfg.channel.enabled && cfg.channel.mode == ChannelMode.MONO) 1f else 0f
        val adjustNonCenter = cfg.adjust.enabled && cfg.adjust.position != AdjustPosition.CENTER

        // Fast bit-clean transparent bypass for Flat / all-neutral configs when smoothers are settled.
        // Avoids running 20-stage LR20 crossover + 24-stage LR8 split limiter + master limiter on Flat.
        // Strictly zero-allocation (indexed loop only).
        if (!eqHasNonZero && !cfg.sub.enabled && !trebleHasActive && !reverbHasActive &&
            monoTarget < 0.0005f && !adjustNonCenter &&
            smoothSubMix < 0.0005f && smoothSplitMix < 0.0005f &&
            smoothTrebleMix < 0.0005f && smoothMonoMix < 0.0005f &&
            abs(smoothAdjustLeftGain - 1f) < 0.0005f && abs(smoothAdjustRightGain - 1f) < 0.0005f &&
            abs(smoothEqGainLin - 1f) < 0.0005f && !eqWasActive && !subWasActive &&
            !trebleWasActive && !splitWasActive && !reverbWasActiveInEngine
        ) {
            masterLimiter.reset()
            highBandDelay.reset()
            var bi = sampleOffset
            for (i in 0 until frameCount) {
                val l = interleavedStereo[bi]
                val r = interleavedStereo[bi + 1]
                interleavedStereo[bi] = if (l.isFinite()) l.coerceIn(-1f, 1f) else 0f
                interleavedStereo[bi + 1] = if (r.isFinite()) r.coerceIn(-1f, 1f) else 0f
                bi += 2
            }
            return
        }

        if (cfg.masterEnabled && cfg.reverb.enabled) {
            reverbWasActiveInEngine = true
        }
        val masterTarget = if (cfg.masterEnabled) 1f else 0f
        val eqMixTarget = if (eqHasNonZero) 1f else 0f
        val eqGainTarget = computeEffectiveEqGainLin(cfg.equalizer)
        val monoSubTarget = if (cfg.sub.enabled && cfg.sub.monoSubEnabled) 1f else 0f
        val sub32DbTarget = cfg.sub.gain32HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        val sub42DbTarget = cfg.sub.gain42HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        val sub52DbTarget = cfg.sub.gain52HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        val trebleActiveTarget = if (cfg.treble.enabled) 1f else 0f
        val trebleDbTarget = cfg.treble.gainDb.coerceIn(TrebleState.MIN_DB, TrebleState.MAX_DB)
        val adjustLeftTarget: Float
        val adjustRightTarget: Float
        if (cfg.adjust.enabled) {
            when (cfg.adjust.position) {
                AdjustPosition.LEFT -> {
                    adjustLeftTarget = 1f
                    adjustRightTarget = 0f
                }
                AdjustPosition.CENTER -> {
                    adjustLeftTarget = 1f
                    adjustRightTarget = 1f
                }
                AdjustPosition.RIGHT -> {
                    adjustLeftTarget = 0f
                    adjustRightTarget = 1f
                }
            }
        } else {
            adjustLeftTarget = 1f
            adjustRightTarget = 1f
        }

        val eqTargets = cfg.equalizer.bandsDb
        val eqTargetArr = eqTargetDb
        val eqTargetCount = eqTargets.size
        for (b in 0 until EqualizerState.BAND_COUNT) {
            val raw = if (b < eqTargetCount) eqTargets[b] else 0f
            eqTargetArr[b] = raw.coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB)
        }
        val sA = smoothAlpha
        val fStep = filterRampBlockAlpha
        val vStep = scalarRampBlockAlpha

        var maxSubDeltaDb = abs(sub32DbTarget - smoothSub32Db)
        maxSubDeltaDb = max(maxSubDeltaDb, abs(sub42DbTarget - smoothSub42Db))
        maxSubDeltaDb = max(maxSubDeltaDb, abs(sub52DbTarget - smoothSub52Db))
        maxSubDeltaDb = max(maxSubDeltaDb, abs(subVolDbTarget - smoothSubVolDb))

        var maxNonSubFilterDeltaDb = abs(trebleDbTarget - smoothTrebleDb)
        for (b in 0 until EqualizerState.BAND_COUNT) {
            val d = abs(eqTargetArr[b] - smoothEqDb[b])
            if (d > maxNonSubFilterDeltaDb) maxNonSubFilterDeltaDb = d
        }
        val targetSubVolLin = computeSubBaseBoostLin(subVolDbTarget)
        val eqGainTol = max(0.0001f, eqGainTarget * 0.00015f)
        val subVolLinTol = max(0.0002f, targetSubVolLin * 0.00015f)

        val nonSubFiltersSettled = maxNonSubFilterDeltaDb <= FILTER_SETTLE_DB && coeffRampRemaining == 0
        val subFiltersSlewing = maxSubDeltaDb > FILTER_SETTLE_DB || subRampRemaining > 0 ||
            abs(targetSubVolLin - smoothSubVolLin) > subVolLinTol
        var filtersSlewing = max(maxSubDeltaDb, maxNonSubFilterDeltaDb) > FILTER_SETTLE_DB ||
            coeffRampRemaining > 0 || subRampRemaining > 0 ||
            abs(targetSubVolLin - smoothSubVolLin) > subVolLinTol

        // Engage LR8 split-band limiter crossover only when Sub is enabled or EQ has non-neutral processing
        // (or while an active branch is smoothly ramping back down), so Flat stays light and bit-clean.
        val splitTargetConst = if (cfg.sub.enabled || eqHasNonZero || smoothSubMix > 0.0005f || eqWasActive) 1f else 0f
        val splitSettled = abs(splitTargetConst - smoothSplitMix) <= 0.0005f &&
            (smoothSplitMix <= 0.0005f || smoothSplitMix >= 0.9995f)

        val nonSubScalarsSettled = nonSubFiltersSettled &&
            abs(masterTarget - smoothMasterMix) <= 0.0005f &&
            abs(eqMixTarget - smoothEqMix) <= 0.0005f &&
            abs(eqGainTarget - smoothEqGainLin) <= eqGainTol &&
            abs(subActiveTarget - smoothSubMix) <= 0.0005f &&
            abs(monoSubTarget - smoothMonoSubMix) <= 0.0005f &&
            abs(trebleActiveTarget - smoothTrebleMix) <= 0.0005f &&
            (smoothSubMix <= 0.0005f || smoothSubMix >= 0.9995f) &&
            (smoothMonoSubMix <= 0.0005f || smoothMonoSubMix >= 0.9995f) &&
            (smoothEqMix <= 0.0005f || smoothEqMix >= 0.9995f) &&
            (smoothTrebleMix <= 0.0005f || smoothTrebleMix >= 0.9995f) &&
            (smoothMasterMix <= 0.0005f || smoothMasterMix >= 0.9995f)

        val scalarsSettled = nonSubScalarsSettled && !subFiltersSlewing

        val sLpRail = subLpRail
        val sHpRail = subHpRail
        val splitLp = lowSplitLpRail
        val splitHp = lowSplitHpRail
        val eqArr = activeEqBands

        if (scalarsSettled && splitSettled) {
            smoothSubVolDb = subVolDbTarget
            smoothSubVolLin = targetSubVolLin
            subVolLinDelta = 0f
            subRampRemaining = 0
            processChunkSteadyBlock(
                interleavedStereo = interleavedStereo,
                sampleOffset = sampleOffset,
                frameCount = frameCount,
                masterTarget = masterTarget,
                monoTarget = monoTarget,
                adjustLeftTarget = adjustLeftTarget,
                adjustRightTarget = adjustRightTarget,
                splitActive = splitTargetConst > 0f,
                sA = sA,
            )
        } else if (nonSubScalarsSettled && splitSettled && smoothSubMix >= 0.9995f &&
            masterTarget >= 0.9995f && !eqHasActiveRamp() && !trebleShelf.isRamping()
        ) {
            // Fast register-hoisted path dedicated to live Sub Bass adjustments (Volume, 32/42/52 Hz):
            // keeps LR20 crossover, 10-band EQ, Treble shelf, and LR8 split limiter in register-hoisted
            // block loops while smoothly interpolating ONLY the 3 sub-bass bells and linear sub gain.
            processChunkSubRampingBlock(
                interleavedStereo = interleavedStereo,
                sampleOffset = sampleOffset,
                frameCount = frameCount,
                masterTarget = masterTarget,
                monoTarget = monoTarget,
                adjustLeftTarget = adjustLeftTarget,
                adjustRightTarget = adjustRightTarget,
                splitActive = splitTargetConst > 0f,
                sA = sA,
                vStep = vStep,
                fStep = fStep,
                subVolDbTarget = subVolDbTarget,
                sub32DbTarget = sub32DbTarget,
                sub42DbTarget = sub42DbTarget,
                sub52DbTarget = sub52DbTarget,
                targetSubVolLin = targetSubVolLin,
                subVolLinTol = subVolLinTol,
            )
        } else {
            steadyFinalIsUnity = false
            processChunkGeneralRampingBlock(
                interleavedStereo = interleavedStereo,
                sampleOffset = sampleOffset,
                frameCount = frameCount,
                masterTarget = masterTarget,
                eqMixTarget = eqMixTarget,
                eqGainTarget = eqGainTarget,
                subVolDbTarget = subVolDbTarget,
                subActiveTarget = subActiveTarget,
                monoSubTarget = monoSubTarget,
                sub32DbTarget = sub32DbTarget,
                sub42DbTarget = sub42DbTarget,
                sub52DbTarget = sub52DbTarget,
                trebleActiveTarget = trebleActiveTarget,
                trebleDbTarget = trebleDbTarget,
                monoTarget = monoTarget,
                adjustLeftTarget = adjustLeftTarget,
                adjustRightTarget = adjustRightTarget,
                targetSubVolLin = targetSubVolLin,
                subVolLinTol = subVolLinTol,
                splitTarget = splitTargetConst,
                initialFiltersSlewing = filtersSlewing,
                sA = sA,
                vStep = vStep,
                fStep = fStep,
            )
        }

        // Smooth ambient stereo reverb stage (100% independent of EQ, Sub, Treble, Channel, Adjust)
        reverbProcessor.processBlockRange(
            interleavedStereo,
            sampleOffset ushr 1,
            frameCount,
            applyOutputCeiling = false,
        )

        // Final stage: channel/balance and the master limiter.
        var idx = sampleOffset
        val ml = masterLimiter
        if (steadyFinalIsUnity) {
            for (i in 0 until frameCount) {
                var outL = interleavedStereo[idx]
                var outR = interleavedStereo[idx + 1]
                if (outL.isFinite() && outR.isFinite()) {
                    ml.process(outL, outR)
                    outL = ml.outL.coerceIn(-1f, 1f)
                    outR = ml.outR.coerceIn(-1f, 1f)
                } else {
                    outL = 0f
                    outR = 0f
                    ml.reset()
                }
                interleavedStereo[idx] = outL
                interleavedStereo[idx + 1] = outR
                idx += 2
            }
        } else {
            for (i in 0 until frameCount) {
                var outL = interleavedStereo[idx]
                var outR = interleavedStereo[idx + 1]
                val mMix = masterMixScratch[i]

                val effMono = monoMixScratch[i] * mMix
                if (effMono > 0.0005f) {
                    val mono = 0.5f * (outL + outR)
                    outL += (mono - outL) * effMono
                    outR += (mono - outR) * effMono
                }

                val leftGain = adjustLeftScratch[i]
                val rightGain = adjustRightScratch[i]
                if (mMix < 0.9995f) {
                    outL *= 1f + (leftGain - 1f) * mMix
                    outR *= 1f + (rightGain - 1f) * mMix
                } else {
                    outL *= leftGain
                    outR *= rightGain
                }

                if (outL.isFinite() && outR.isFinite()) {
                    ml.process(outL, outR)
                    outL = ml.outL.coerceIn(-1f, 1f)
                    outR = ml.outR.coerceIn(-1f, 1f)
                } else {
                    outL = 0f
                    outR = 0f
                    ml.reset()
                }
                interleavedStereo[idx] = outL
                interleavedStereo[idx + 1] = outR
                idx += 2
            }
        }

        // Flush filter denormals once per block instead of 200+ branches per sample
        flushBlockDenormals()
    }

    private fun eqHasAnyNonZero(eq: EqualizerState): Boolean {
        if (!eq.enabled) return false
        if (abs(eq.gainDb) > 0.01f) return true
        val bands = eq.bandsDb
        val n = bands.size
        for (i in 0 until n) {
            if (abs(bands[i]) > 0.01f) return true
        }
        return false
    }

    private fun eqHasActiveRamp(): Boolean {
        val count = activeEqCount
        val eqArr = activeEqBands
        for (k in 0 until count) {
            if (eqArr[k]?.isRamping() == true) return true
        }
        return false
    }

    private fun prepareFinalMixScratch(
        frameCount: Int,
        mMixConst: Float,
        monoTarget: Float,
        adjustLeftTarget: Float,
        adjustRightTarget: Float,
        sA: Float,
    ) {
        smoothMasterMix = mMixConst
        val monoSettled = abs(monoTarget - smoothMonoMix) <= 0.0005f
        val adjLSettled = abs(adjustLeftTarget - smoothAdjustLeftGain) <= 0.0005f
        val adjRSettled = abs(adjustRightTarget - smoothAdjustRightGain) <= 0.0005f
        if (monoSettled && adjLSettled && adjRSettled) {
            smoothMonoMix = monoTarget
            smoothAdjustLeftGain = adjustLeftTarget
            smoothAdjustRightGain = adjustRightTarget
            if (mMixConst >= 0.9995f && monoTarget <= 0.0005f &&
                adjustLeftTarget >= 0.9995f && adjustRightTarget >= 0.9995f
            ) {
                steadyFinalIsUnity = true
            } else {
                steadyFinalIsUnity = false
                masterMixScratch.fill(mMixConst, 0, frameCount)
                monoMixScratch.fill(monoTarget, 0, frameCount)
                adjustLeftScratch.fill(adjustLeftTarget, 0, frameCount)
                adjustRightScratch.fill(adjustRightTarget, 0, frameCount)
            }
        } else {
            steadyFinalIsUnity = false
            for (i in 0 until frameCount) {
                smoothMonoMix += (monoTarget - smoothMonoMix) * sA
                smoothAdjustLeftGain += (adjustLeftTarget - smoothAdjustLeftGain) * sA
                smoothAdjustRightGain += (adjustRightTarget - smoothAdjustRightGain) * sA
                masterMixScratch[i] = mMixConst
                monoMixScratch[i] = smoothMonoMix
                adjustLeftScratch[i] = smoothAdjustLeftGain
                adjustRightScratch[i] = smoothAdjustRightGain
            }
        }
    }

    /**
     * Register-hoisted fast block path for live Sub Bass adjustments (Volume, 32/42/52 Hz) while
     * EQ, Treble, Master, SubMix, MonoSubMix, and SplitMix are settled. Runs LR20 crossover,
     * 10-band EQ, Treble shelf, and LR8 split limiter through the exact same hoisted block loops
     * as steady state while smoothly ramping ONLY the 3 sub-bass bells and linear sub gain.
     */
    private fun processChunkSubRampingBlock(
        interleavedStereo: FloatArray,
        sampleOffset: Int,
        frameCount: Int,
        masterTarget: Float,
        monoTarget: Float,
        adjustLeftTarget: Float,
        adjustRightTarget: Float,
        splitActive: Boolean,
        sA: Float,
        vStep: Float,
        fStep: Float,
        subVolDbTarget: Float,
        sub32DbTarget: Float,
        sub42DbTarget: Float,
        sub52DbTarget: Float,
        targetSubVolLin: Float,
        subVolLinTol: Float,
    ) {
        val mMixConst = if (masterTarget >= 0.9995f) 1f else 0f
        prepareFinalMixScratch(frameCount, mMixConst, monoTarget, adjustLeftTarget, adjustRightTarget, sA)

        val dryLBuf = dspDryL; val dryRBuf = dspDryR
        val baseLBuf = dspBaseL; val baseRBuf = dspBaseR
        val busLBuf = dspBusL; val busRBuf = dspBusR
        val workAL = dspWorkAL; val workAR = dspWorkAR
        val workBL = dspWorkBL; val workBR = dspWorkBR

        var idx = sampleOffset
        var chunkPeak = 0.0
        for (i in 0 until frameCount) {
            val rawL = interleavedStereo[idx]
            val rawR = interleavedStereo[idx + 1]
            val dL = if (rawL.isFinite()) rawL.toDouble() else 0.0
            val dR = if (rawR.isFinite()) rawR.toDouble() else 0.0
            val aL = abs(dL); if (aL > chunkPeak) chunkPeak = aL
            val aR = abs(dR); if (aR > chunkPeak) chunkPeak = aR
            dryLBuf[i] = dL; dryRBuf[i] = dR
            workAL[i] = dL; workAR[i] = dR
            workBL[i] = dL; workBR[i] = dR
            idx += 2
        }
        consecutiveSilentFrames = if (chunkPeak < 1e-6) consecutiveSilentFrames + frameCount else 0

        // 1. Register-hoisted LR40 crossover @ 55.2 Hz + matched LR16 subsonic crossover @ 27.0 Hz
        smoothSubMix = 1f
        subWasActive = true
        val sLpRail = subLpRail
        val sHpRail = subHpRail
        for (s in 0 until 20) {
            sLpRail[s].processLowPassBlock(workAL, workAR, frameCount)
            sHpRail[s].processHighPassBlock(workBL, workBR, frameCount)
        }
        if (smoothMonoSubMix >= 0.9995f) {
            smoothMonoSubMix = 1f
            applyCorrelationAwareMonoSubSteady(workAL, workAR, frameCount)
        } else {
            smoothMonoSubMix = 0f
            resetMonoSubCorrelation()
        }
        val subsonicLBuf = dspSubsonicL
        val subsonicRBuf = dspSubsonicR
        applySubsonicSplitAndAlign(workAL, workAR, workBL, workBR, subsonicLBuf, subsonicRBuf, frameCount)
        for (i in 0 until frameCount) {
            baseLBuf[i] = workAL[i] + subsonicLBuf[i] + workBL[i]
            baseRBuf[i] = workAR[i] + subsonicRBuf[i] + workBR[i]
        }

        // 1b. Smooth 16-sample ramped 32/42/52 Hz sub-bass bells + linear volume gain (zero EQ/Treble churn).
        // Keep baseLBuf/baseRBuf (pure original full-range audio) inside busLBuf/busRBuf and store ONLY
        // the added sub-bass enhancement delta inside dspSubBoostL/R so Sub never ducks dry bass or vocals.
        val subBoostLBuf = dspSubBoostL
        val subBoostRBuf = dspSubBoostR
        subBoostInBus = false
        var pos = 0
        while (pos < frameCount) {
            if (subRampRemaining == 0) {
                val maxSubDelta = max(
                    max(abs(subVolDbTarget - smoothSubVolDb), abs(sub32DbTarget - smoothSub32Db)),
                    max(abs(sub42DbTarget - smoothSub42Db), abs(sub52DbTarget - smoothSub52Db)),
                )
                if (maxSubDelta > FILTER_SETTLE_DB || abs(targetSubVolLin - smoothSubVolLin) > subVolLinTol) {
                    val nextVolDb = smoothSubVolDb + (subVolDbTarget - smoothSubVolDb) * vStep
                    smoothSubVolDb = if (abs(subVolDbTarget - nextVolDb) <= FILTER_SETTLE_DB) subVolDbTarget else nextVolDb
                    val nextSubVolLin = if (smoothSubVolDb > 0.01f) {
                        lastSubVolDbForLin = smoothSubVolDb
                        computeSubBaseBoostLin(smoothSubVolDb)
                    } else {
                        lastSubVolDbForLin = Float.NaN
                        1f
                    }
                    subVolLinDelta = (nextSubVolLin - smoothSubVolLin) * INV_COEFF_RAMP_SAMPLES

                    val next32 = smoothSub32Db + (sub32DbTarget - smoothSub32Db) * fStep
                    val next42 = smoothSub42Db + (sub42DbTarget - smoothSub42Db) * fStep
                    val next52 = smoothSub52Db + (sub52DbTarget - smoothSub52Db) * fStep
                    smoothSub32Db = if (abs(sub32DbTarget - next32) <= FILTER_SETTLE_DB) {
                        if (abs(sub32DbTarget) <= 0.002f) 0f else sub32DbTarget
                    } else next32
                    smoothSub42Db = if (abs(sub42DbTarget - next42) <= FILTER_SETTLE_DB) {
                        if (abs(sub42DbTarget) <= 0.002f) 0f else sub42DbTarget
                    } else next42
                    smoothSub52Db = if (abs(sub52DbTarget - next52) <= FILTER_SETTLE_DB) {
                        if (abs(sub52DbTarget) <= 0.002f) 0f else sub52DbTarget
                    } else next52
                    refreshSubCoefficients(rampSamples = COEFF_RAMP_SAMPLES)
                    subRampRemaining = COEFF_RAMP_SAMPLES
                } else {
                    smoothSubVolDb = subVolDbTarget
                    smoothSubVolLin = targetSubVolLin
                    subVolLinDelta = 0f
                }
            }

            val step = if (subRampRemaining > 0) {
                min(subRampRemaining, frameCount - pos)
            } else {
                frameCount - pos
            }

            System.arraycopy(baseLBuf, pos, busLBuf, pos, step)
            System.arraycopy(baseRBuf, pos, busRBuf, pos, step)

            val subActiveBoost =
                smoothSubVolDb > 0.01f ||
                    abs(smoothSubVolLin - 1f) > 0.0002f ||
                    subRampRemaining > 0 && abs(subVolLinDelta) > 0f ||
                    appliedSub32Db > 0.01f ||
                    appliedSub42Db > 0.01f ||
                    appliedSub52Db > 0.01f ||
                    sub32Bell.isRamping() ||
                    sub42Bell.isRamping() ||
                    sub52Bell.isRamping()
            if (subActiveBoost) {
                subBoostWasActive = true
                subBoostInBus = true
                val end = pos + step
                val tmpL = dspWorkCL
                val tmpR = dspWorkCR
                val need32 = appliedSub32Db > 0.01f || sub32Bell.isRamping()
                val need42 = appliedSub42Db > 0.01f || sub42Bell.isRamping()
                val need52 = appliedSub52Db > 0.01f || sub52Bell.isRamping()
                // Parallel additive deltas: base volume boost + independent 32/42/52 Hz bell deltas
                // (prevents series multiplicative skirt stacking of +34..+40 dB).
                var volLin = smoothSubVolLin
                val dVol = subVolLinDelta
                for (i in pos until end) {
                    if (subRampRemaining > 0) volLin += dVol
                    val vMinus1 = volLin.toDouble() - 1.0
                    subBoostLBuf[i] = workAL[i] * vMinus1
                    subBoostRBuf[i] = workAR[i] * vMinus1
                }
                val volEnd = volLin.toDouble()
                val volStart = smoothSubVolLin.toDouble()
                val volStepD = if (subRampRemaining > 0) dVol.toDouble() else 0.0
                if (need32) {
                    System.arraycopy(workAL, pos, tmpL, pos, step)
                    System.arraycopy(workAR, pos, tmpR, pos, step)
                    sub32Bell.processBellBlockRamped(tmpL, tmpR, pos, step)
                    var v = volStart
                    for (i in pos until end) {
                        v += volStepD
                        subBoostLBuf[i] += (tmpL[i] - workAL[i]) * v
                        subBoostRBuf[i] += (tmpR[i] - workAR[i]) * v
                    }
                } else if (sub32Bell.isNearlySilent()) {
                    sub32Bell.reset()
                }
                if (need42) {
                    System.arraycopy(workAL, pos, tmpL, pos, step)
                    System.arraycopy(workAR, pos, tmpR, pos, step)
                    sub42Bell.processBellBlockRamped(tmpL, tmpR, pos, step)
                    var v = volStart
                    for (i in pos until end) {
                        v += volStepD
                        subBoostLBuf[i] += (tmpL[i] - workAL[i]) * v
                        subBoostRBuf[i] += (tmpR[i] - workAR[i]) * v
                    }
                } else if (sub42Bell.isNearlySilent()) {
                    sub42Bell.reset()
                }
                if (need52) {
                    System.arraycopy(workAL, pos, tmpL, pos, step)
                    System.arraycopy(workAR, pos, tmpR, pos, step)
                    sub52Bell.processBellBlockRamped(tmpL, tmpR, pos, step)
                    var v = volStart
                    for (i in pos until end) {
                        v += volStepD
                        subBoostLBuf[i] += (tmpL[i] - workAL[i]) * v
                        subBoostRBuf[i] += (tmpR[i] - workAR[i]) * v
                    }
                } else if (sub52Bell.isNearlySilent()) {
                    sub52Bell.reset()
                }
                if (subRampRemaining > 0) {
                    smoothSubVolLin = volEnd.toFloat()
                }
            } else {
                if (subBoostWasActive &&
                    sub32Bell.isNearlySilent() &&
                    sub42Bell.isNearlySilent() &&
                    sub52Bell.isNearlySilent()
                ) {
                    sub32Bell.reset()
                    sub42Bell.reset()
                    sub52Bell.reset()
                    subBoostWasActive = false
                }
                subBoostLBuf.fill(0.0, pos, pos + step)
                subBoostRBuf.fill(0.0, pos, pos + step)
                if (subRampRemaining > 0) {
                    smoothSubVolLin += subVolLinDelta * step
                }
            }

            if (subRampRemaining > 0) {
                subRampRemaining -= step
                if (subRampRemaining == 0) {
                    subVolLinDelta = 0f
                    if (abs(smoothSubVolDb - subVolDbTarget) <= FILTER_SETTLE_DB) {
                        smoothSubVolDb = subVolDbTarget
                        smoothSubVolLin = targetSubVolLin
                    }
                }
            }
            pos += step
        }

        // 2. Register-hoisted EQ, Treble, and LR8 split-band limiter stages
        finishDownstreamSteadyStages(interleavedStereo, sampleOffset, frameCount, mMixConst, splitActive)
    }

    /**
     * Register-hoisted block & 16-sample-sub-block processor for preset switches, EQ/Treble/Master
     * adjustments, and simultaneous multi-stage ramps. Keeps all LR20 crossover stages, sub bells,
     * active EQ bands, Treble high-shelf, and LR8 split-band limiter stages inside local-variable-hoisted
     * array loops — eliminating JIT cold-path stalls during preset changes.
     */
    private fun processChunkGeneralRampingBlock(
        interleavedStereo: FloatArray,
        sampleOffset: Int,
        frameCount: Int,
        masterTarget: Float,
        eqMixTarget: Float,
        eqGainTarget: Float,
        subVolDbTarget: Float,
        subActiveTarget: Float,
        monoSubTarget: Float,
        sub32DbTarget: Float,
        sub42DbTarget: Float,
        sub52DbTarget: Float,
        trebleActiveTarget: Float,
        trebleDbTarget: Float,
        monoTarget: Float,
        adjustLeftTarget: Float,
        adjustRightTarget: Float,
        targetSubVolLin: Float,
        subVolLinTol: Float,
        splitTarget: Float,
        initialFiltersSlewing: Boolean,
        sA: Float,
        vStep: Float,
        fStep: Float,
    ) {
        if (subRampRemaining > coeffRampRemaining) {
            coeffRampRemaining = subRampRemaining
        }
        subRampRemaining = 0

        val dryLBuf = dspDryL; val dryRBuf = dspDryR
        val baseLBuf = dspBaseL; val baseRBuf = dspBaseR
        val busLBuf = dspBusL; val busRBuf = dspBusR
        val workAL = dspWorkAL; val workAR = dspWorkAR
        val workBL = dspWorkBL; val workBR = dspWorkBR
        val eqLBuf = dspEqL; val eqRBuf = dspEqR
        val trLBuf = dspTrL; val trRBuf = dspTrR

        var idx = sampleOffset
        var maxSubMixInBlock = smoothSubMix
        var maxMonoSubMixInBlock = smoothMonoSubMix
        var maxEqMixInBlock = smoothEqMix
        var maxTrebleMixInBlock = smoothTrebleMix
        var maxSplitMixInBlock = smoothSplitMix
        var chunkPeak = 0.0
        for (i in 0 until frameCount) {
            smoothMasterMix += (masterTarget - smoothMasterMix) * sA
            smoothEqMix += (eqMixTarget - smoothEqMix) * sA
            smoothEqGainLin += (eqGainTarget - smoothEqGainLin) * sA
            smoothSubMix += (subActiveTarget - smoothSubMix) * sA
            smoothMonoSubMix += (monoSubTarget - smoothMonoSubMix) * sA
            smoothTrebleMix += (trebleActiveTarget - smoothTrebleMix) * sA
            smoothMonoMix += (monoTarget - smoothMonoMix) * sA
            smoothAdjustLeftGain += (adjustLeftTarget - smoothAdjustLeftGain) * sA
            smoothAdjustRightGain += (adjustRightTarget - smoothAdjustRightGain) * sA
            smoothSplitMix += (splitTarget - smoothSplitMix) * sA

            masterMixScratch[i] = smoothMasterMix
            eqMixScratch[i] = smoothEqMix
            eqGainScratch[i] = smoothEqGainLin
            subMixScratch[i] = smoothSubMix
            monoSubMixScratch[i] = smoothMonoSubMix
            trebleMixScratch[i] = smoothTrebleMix
            monoMixScratch[i] = smoothMonoMix
            adjustLeftScratch[i] = smoothAdjustLeftGain
            adjustRightScratch[i] = smoothAdjustRightGain
            splitMixScratch[i] = smoothSplitMix

            if (smoothSubMix > maxSubMixInBlock) maxSubMixInBlock = smoothSubMix
            if (smoothMonoSubMix > maxMonoSubMixInBlock) maxMonoSubMixInBlock = smoothMonoSubMix
            if (smoothEqMix > maxEqMixInBlock) maxEqMixInBlock = smoothEqMix
            if (smoothTrebleMix > maxTrebleMixInBlock) maxTrebleMixInBlock = smoothTrebleMix
            if (smoothSplitMix > maxSplitMixInBlock) maxSplitMixInBlock = smoothSplitMix

            val rawL = interleavedStereo[idx]
            val rawR = interleavedStereo[idx + 1]
            val dL = if (rawL.isFinite()) rawL.toDouble() else 0.0
            val dR = if (rawR.isFinite()) rawR.toDouble() else 0.0
            val aL = abs(dL); if (aL > chunkPeak) chunkPeak = aL
            val aR = abs(dR); if (aR > chunkPeak) chunkPeak = aR
            dryLBuf[i] = dL
            dryRBuf[i] = dR
            idx += 2
        }
        consecutiveSilentFrames = if (chunkPeak < 1e-6) consecutiveSilentFrames + frameCount else 0

        // 1. Register-hoisted LR40 Sub Crossover @ 55.2 Hz + matched LR16 Subsonic Crossover @ 27.0 Hz
        val subAnyActive = maxSubMixInBlock > 0.0005f
        if (subAnyActive) {
            subWasActive = true
            System.arraycopy(dryLBuf, 0, workAL, 0, frameCount)
            System.arraycopy(dryRBuf, 0, workAR, 0, frameCount)
            System.arraycopy(dryLBuf, 0, workBL, 0, frameCount)
            System.arraycopy(dryRBuf, 0, workBR, 0, frameCount)
            val sLpRail = subLpRail
            val sHpRail = subHpRail
            for (s in 0 until 20) {
                sLpRail[s].processLowPassBlock(workAL, workAR, frameCount)
                sHpRail[s].processHighPassBlock(workBL, workBR, frameCount)
            }
            if (maxMonoSubMixInBlock > 0.0005f) {
                applyCorrelationAwareMonoSubRamped(workAL, workAR, monoSubMixScratch, frameCount)
            } else {
                resetMonoSubCorrelation()
            }
            val subsonicLBuf = dspSubsonicL
            val subsonicRBuf = dspSubsonicR
            applySubsonicSplitAndAlign(workAL, workAR, workBL, workBR, subsonicLBuf, subsonicRBuf, frameCount)
            for (i in 0 until frameCount) {
                val sm = subMixScratch[i]
                if (sm > 0.0005f) {
                    val apL = workAL[i] + subsonicLBuf[i] + workBL[i]
                    val apR = workAR[i] + subsonicRBuf[i] + workBR[i]
                    if (sm > 0.9995f) {
                        baseLBuf[i] = apL
                        baseRBuf[i] = apR
                    } else {
                        val sMix = sm.toDouble()
                        val invSMix = 1.0 - sMix
                        baseLBuf[i] = dryLBuf[i] * invSMix + apL * sMix
                        baseRBuf[i] = dryRBuf[i] * invSMix + apR * sMix
                    }
                } else {
                    baseLBuf[i] = dryLBuf[i]
                    baseRBuf[i] = dryRBuf[i]
                }
            }
        } else {
            if (subWasActive) {
                resetSubBranch()
                subWasActive = false
            }
            System.arraycopy(dryLBuf, 0, baseLBuf, 0, frameCount)
            System.arraycopy(dryRBuf, 0, baseRBuf, 0, frameCount)
        }

        val eqAnyActive = maxEqMixInBlock > 0.0005f
        eqBoostInBus = false
        if (eqAnyActive) {
            eqWasActive = true
            for (i in 0 until frameCount) {
                val g = eqGainScratch[i].toDouble()
                val gPre = if (g < 1.0) g else 1.0
                eqLBuf[i] = baseLBuf[i] * gPre
                eqRBuf[i] = baseRBuf[i] * gPre
            }
        } else if (eqWasActive) {
            for (b in eqBands) b.reset()
            eqBandWasActive.fill(false)
            eqWasActive = false
        }

        val trebleAnyActive = maxTrebleMixInBlock > 0.0005f
        if (trebleAnyActive) {
            System.arraycopy(dryLBuf, 0, trLBuf, 0, frameCount)
            System.arraycopy(dryRBuf, 0, trRBuf, 0, frameCount)
        } else if (trebleWasActive) {
            trebleShelf.reset()
            trebleWasActive = false
        }

        // 2. 16-sample register-hoisted sub-blocks for ramped Sub bells, EQ bands, and Treble shelf
        val subBoostLBuf = dspSubBoostL
        val subBoostRBuf = dspSubBoostR
        subBoostInBus = false
        val eqTargetArr = eqTargetDb
        val eqArr = activeEqBands
        var filtersSlewing = initialFiltersSlewing
        var pos = 0
        while (pos < frameCount) {
            if (coeffRampRemaining == 0) {
                if (filtersSlewing) {
                    val nextVolDb = smoothSubVolDb + (subVolDbTarget - smoothSubVolDb) * vStep
                    smoothSubVolDb = if (abs(subVolDbTarget - nextVolDb) <= FILTER_SETTLE_DB) subVolDbTarget else nextVolDb
                    val nextSubVolLin = if (smoothSubVolDb > 0.01f) {
                        lastSubVolDbForLin = smoothSubVolDb
                        computeSubBaseBoostLin(smoothSubVolDb)
                    } else {
                        lastSubVolDbForLin = Float.NaN
                        1f
                    }
                    subVolLinDelta = (nextSubVolLin - smoothSubVolLin) * INV_COEFF_RAMP_SAMPLES

                    var remainingMaxDelta = abs(subVolDbTarget - smoothSubVolDb)
                    for (b in 0 until EqualizerState.BAND_COUNT) {
                        val next = smoothEqDb[b] + (eqTargetArr[b] - smoothEqDb[b]) * fStep
                        smoothEqDb[b] = if (abs(eqTargetArr[b] - next) <= FILTER_SETTLE_DB) {
                            if (abs(eqTargetArr[b]) <= 0.002f) 0f else eqTargetArr[b]
                        } else {
                            next
                        }
                        val d = abs(eqTargetArr[b] - smoothEqDb[b])
                        if (d > remainingMaxDelta) remainingMaxDelta = d
                    }
                    val next32 = smoothSub32Db + (sub32DbTarget - smoothSub32Db) * fStep
                    val next42 = smoothSub42Db + (sub42DbTarget - smoothSub42Db) * fStep
                    val next52 = smoothSub52Db + (sub52DbTarget - smoothSub52Db) * fStep
                    val nextTr = smoothTrebleDb + (trebleDbTarget - smoothTrebleDb) * fStep
                    smoothSub32Db = if (abs(sub32DbTarget - next32) <= FILTER_SETTLE_DB) {
                        if (abs(sub32DbTarget) <= 0.002f) 0f else sub32DbTarget
                    } else next32
                    smoothSub42Db = if (abs(sub42DbTarget - next42) <= FILTER_SETTLE_DB) {
                        if (abs(sub42DbTarget) <= 0.002f) 0f else sub42DbTarget
                    } else next42
                    smoothSub52Db = if (abs(sub52DbTarget - next52) <= FILTER_SETTLE_DB) {
                        if (abs(sub52DbTarget) <= 0.002f) 0f else sub52DbTarget
                    } else next52
                    smoothTrebleDb = if (abs(trebleDbTarget - nextTr) <= FILTER_SETTLE_DB) {
                        if (abs(trebleDbTarget) <= 0.002f) 0f else trebleDbTarget
                    } else nextTr
                    remainingMaxDelta = max(remainingMaxDelta, abs(sub32DbTarget - smoothSub32Db))
                    remainingMaxDelta = max(remainingMaxDelta, abs(sub42DbTarget - smoothSub42Db))
                    remainingMaxDelta = max(remainingMaxDelta, abs(sub52DbTarget - smoothSub52Db))
                    remainingMaxDelta = max(remainingMaxDelta, abs(trebleDbTarget - smoothTrebleDb))
                    refreshFilterCoefficients(force = false, rampSamples = COEFF_RAMP_SAMPLES)
                    coeffRampRemaining = COEFF_RAMP_SAMPLES
                    filtersSlewing = remainingMaxDelta > FILTER_SETTLE_DB ||
                        abs(targetSubVolLin - nextSubVolLin) > subVolLinTol
                } else {
                    subVolLinDelta = 0f
                }
            }

            val rampActive = coeffRampRemaining > 0
            val step = if (rampActive) min(coeffRampRemaining, frameCount - pos) else frameCount - pos
            val end = pos + step

            // 2a. Sub bells (32/42/52 Hz) + linear sub gain -> isolated dspSubBoostL/R (bus keeps dry audio!)
            System.arraycopy(baseLBuf, pos, busLBuf, pos, step)
            System.arraycopy(baseRBuf, pos, busRBuf, pos, step)
            if (subAnyActive) {
                val subActiveBoost =
                    smoothSubVolDb > 0.01f ||
                        abs(smoothSubVolLin - 1f) > 0.0002f ||
                        (rampActive && abs(subVolLinDelta) > 0f) ||
                        appliedSub32Db > 0.01f ||
                        appliedSub42Db > 0.01f ||
                        appliedSub52Db > 0.01f ||
                        sub32Bell.isRamping() ||
                        sub42Bell.isRamping() ||
                        sub52Bell.isRamping()
                if (subActiveBoost) {
                    subBoostWasActive = true
                    subBoostInBus = true
                    val tmpL = dspWorkCL
                    val tmpR = dspWorkCR
                    val need32 = appliedSub32Db > 0.01f || sub32Bell.isRamping()
                    val need42 = appliedSub42Db > 0.01f || sub42Bell.isRamping()
                    val need52 = appliedSub52Db > 0.01f || sub52Bell.isRamping()
                    var volLin = smoothSubVolLin
                    val dVol = subVolLinDelta
                    val volStart = smoothSubVolLin.toDouble()
                    val volStepD = if (rampActive) dVol.toDouble() else 0.0
                    for (i in pos until end) {
                        if (rampActive) volLin += dVol
                        val vMinus1 = volLin.toDouble() - 1.0
                        subBoostLBuf[i] = workAL[i] * vMinus1
                        subBoostRBuf[i] = workAR[i] * vMinus1
                    }
                    if (need32) {
                        System.arraycopy(workAL, pos, tmpL, pos, step)
                        System.arraycopy(workAR, pos, tmpR, pos, step)
                        sub32Bell.processBellBlockRamped(tmpL, tmpR, pos, step)
                        var v = volStart
                        for (i in pos until end) {
                            v += volStepD
                            subBoostLBuf[i] += (tmpL[i] - workAL[i]) * v
                            subBoostRBuf[i] += (tmpR[i] - workAR[i]) * v
                        }
                    } else if (sub32Bell.isNearlySilent()) {
                        sub32Bell.reset()
                    }
                    if (need42) {
                        System.arraycopy(workAL, pos, tmpL, pos, step)
                        System.arraycopy(workAR, pos, tmpR, pos, step)
                        sub42Bell.processBellBlockRamped(tmpL, tmpR, pos, step)
                        var v = volStart
                        for (i in pos until end) {
                            v += volStepD
                            subBoostLBuf[i] += (tmpL[i] - workAL[i]) * v
                            subBoostRBuf[i] += (tmpR[i] - workAR[i]) * v
                        }
                    } else if (sub42Bell.isNearlySilent()) {
                        sub42Bell.reset()
                    }
                    if (need52) {
                        System.arraycopy(workAL, pos, tmpL, pos, step)
                        System.arraycopy(workAR, pos, tmpR, pos, step)
                        sub52Bell.processBellBlockRamped(tmpL, tmpR, pos, step)
                        var v = volStart
                        for (i in pos until end) {
                            v += volStepD
                            subBoostLBuf[i] += (tmpL[i] - workAL[i]) * v
                            subBoostRBuf[i] += (tmpR[i] - workAR[i]) * v
                        }
                    } else if (sub52Bell.isNearlySilent()) {
                        sub52Bell.reset()
                    }
                    for (i in pos until end) {
                        val sm = subMixScratch[i]
                        if (sm <= 0.0005f) {
                            subBoostLBuf[i] = 0.0
                            subBoostRBuf[i] = 0.0
                        } else if (sm <= 0.9995f) {
                            val sMix = sm.toDouble()
                            subBoostLBuf[i] *= sMix
                            subBoostRBuf[i] *= sMix
                        }
                    }
                    if (rampActive) {
                        smoothSubVolLin = volLin
                    }
                } else {
                    if (subBoostWasActive &&
                        sub32Bell.isNearlySilent() &&
                        sub42Bell.isNearlySilent() &&
                        sub52Bell.isNearlySilent()
                    ) {
                        sub32Bell.reset()
                        sub42Bell.reset()
                        sub52Bell.reset()
                        subBoostWasActive = false
                    }
                    subBoostLBuf.fill(0.0, pos, end)
                    subBoostRBuf.fill(0.0, pos, end)
                    if (rampActive) {
                        smoothSubVolLin += subVolLinDelta * step
                    }
                }
            } else {
                subBoostLBuf.fill(0.0, pos, end)
                subBoostRBuf.fill(0.0, pos, end)
                if (rampActive) {
                    smoothSubVolLin += subVolLinDelta * step
                }
            }

            // 2b. Equalizer active bands (cuts first, then positive boosts cleanly isolated)
            if (eqAnyActive) {
                val cutCount = activeCutEqCount
                val cutArr = activeCutEqBands
                for (k in 0 until cutCount) {
                    cutArr[k]!!.processBellBlockRamped(eqLBuf, eqRBuf, pos, step)
                }
                val cutLBuf = dspCutL; val cutRBuf = dspCutR
                val boostDeltaLBuf = dspEqBoostL; val boostDeltaRBuf = dspEqBoostR
                val boostCount = activeBoostEqCount
                var blockHasPostGain = false
                for (i in pos until end) {
                    val cL = eqLBuf[i]
                    val cR = eqRBuf[i]
                    cutLBuf[i] = cL
                    cutRBuf[i] = cR
                    val g = eqGainScratch[i].toDouble()
                    if (g > 1.0001) {
                        eqLBuf[i] = cL * g
                        eqRBuf[i] = cR * g
                        blockHasPostGain = true
                    }
                }
                if (boostCount > 0 || blockHasPostGain) {
                    eqBoostInBus = true
                    val boostArr = activeBoostEqBands
                    for (k in 0 until boostCount) {
                        boostArr[k]!!.processBellBlockRamped(eqLBuf, eqRBuf, pos, step)
                    }
                    for (i in pos until end) {
                        val em = eqMixScratch[i]
                        if (em > 0.0005f) {
                            val mix = em.toDouble()
                            val cutDeltaL = (cutLBuf[i] - baseLBuf[i]) * mix
                            val cutDeltaR = (cutRBuf[i] - baseRBuf[i]) * mix
                            val bDeltaL = (eqLBuf[i] - cutLBuf[i]) * mix
                            val bDeltaR = (eqRBuf[i] - cutRBuf[i]) * mix
                            busLBuf[i] += cutDeltaL + bDeltaL
                            busRBuf[i] += cutDeltaR + bDeltaR
                            boostDeltaLBuf[i] = bDeltaL
                            boostDeltaRBuf[i] = bDeltaR
                        } else {
                            boostDeltaLBuf[i] = 0.0
                            boostDeltaRBuf[i] = 0.0
                        }
                    }
                } else {
                    for (i in pos until end) {
                        val em = eqMixScratch[i]
                        if (em > 0.0005f) {
                            val mix = em.toDouble()
                            busLBuf[i] += (cutLBuf[i] - baseLBuf[i]) * mix
                            busRBuf[i] += (cutRBuf[i] - baseRBuf[i]) * mix
                        }
                        boostDeltaLBuf[i] = 0.0
                        boostDeltaRBuf[i] = 0.0
                    }
                }
            }

            // 2c. Treble high-shelf (register-hoisted ramped block)
            if (trebleAnyActive && (abs(appliedTrebleDb) > 0.005f || trebleShelf.isRamping())) {
                trebleWasActive = true
                trebleShelf.processHighShelfBlockRamped(trLBuf, trRBuf, pos, step)
                for (i in pos until end) {
                    val tm = trebleMixScratch[i]
                    if (tm > 0.0005f) {
                        val mix = tm.toDouble()
                        busLBuf[i] += (trLBuf[i] - dryLBuf[i]) * mix
                        busRBuf[i] += (trRBuf[i] - dryRBuf[i]) * mix
                    }
                }
            } else if (trebleWasActive) {
                trebleShelf.reset()
                trebleWasActive = false
            }

            if (rampActive) {
                coeffRampRemaining -= step
                if (coeffRampRemaining == 0) {
                    subVolLinDelta = 0f
                    if (abs(smoothSubVolDb - subVolDbTarget) <= FILTER_SETTLE_DB) {
                        smoothSubVolDb = subVolDbTarget
                        smoothSubVolLin = targetSubVolLin
                    }
                }
            }
            pos = end
        }

        // Clean up branches whose mix faded out to <= 0.0005f during this block
        if (subWasActive && smoothSubMix <= 0.0005f && subActiveTarget <= 0.5f) {
            resetSubBranch()
            subWasActive = false
        }
        if (eqWasActive && smoothEqMix <= 0.0005f && eqMixTarget <= 0.5f) {
            for (b in eqBands) b.reset()
            eqBandWasActive.fill(false)
            eqBandIsBoostMode.fill(false)
            eqWasActive = false
        }
        if (trebleWasActive && smoothTrebleMix <= 0.0005f && trebleActiveTarget <= 0.5f) {
            trebleShelf.reset()
            trebleWasActive = false
        }

        // 3. Master dry/wet mix before LR8 split-band limiter
        val boostDeltaLBuf = dspEqBoostL; val boostDeltaRBuf = dspEqBoostR
        for (i in 0 until frameCount) {
            val mMix = masterMixScratch[i]
            if (mMix < 0.9995f) {
                val m = mMix.toDouble()
                busLBuf[i] = dryLBuf[i] + (busLBuf[i] - dryLBuf[i]) * m
                busRBuf[i] = dryRBuf[i] + (busRBuf[i] - dryRBuf[i]) * m
                if (eqBoostInBus) {
                    boostDeltaLBuf[i] *= m
                    boostDeltaRBuf[i] *= m
                }
                if (subBoostInBus) {
                    subBoostLBuf[i] *= m
                    subBoostRBuf[i] *= m
                }
            }
        }

        // 4. Register-hoisted LR8 Split-Band Lookahead Limiter with independent EQ & Sub boost isolation
        idx = sampleOffset
        if (splitTarget > 0f || maxSplitMixInBlock > 0.0005f) {
            splitWasActive = true
            processSplitRailStage(
                interleavedStereo = interleavedStereo,
                sampleOffset = sampleOffset,
                frameCount = frameCount,
                useMixScratch = true,
            )
            if (splitTarget <= 0f && smoothSplitMix <= 0.0005f) {
                for (s in lowSplitLpRail) s.reset()
                for (s in lowSplitHpRail) s.reset()
                resetBoostSplitFilters()
                resetSubSplitFilters()
                subBoostLimiter.reset()
                lowBandLimiter.reset()
                highBandDelay.resetBoostTracker()
                splitWasActive = false
                smoothSplitMix = 0f
            }
        } else {
            if (splitWasActive) {
                for (s in lowSplitLpRail) s.reset()
                for (s in lowSplitHpRail) s.reset()
                resetBoostSplitFilters()
                resetSubSplitFilters()
                subBoostLimiter.reset()
                lowBandLimiter.reset()
                highBandDelay.resetBoostTracker()
                splitWasActive = false
            }
            smoothSplitMix = 0f
            val hd = highBandDelay
            for (i in 0 until frameCount) {
                hd.process(busLBuf[i].toFloat(), busRBuf[i].toFloat())
                val oL = hd.outL
                val oR = hd.outR
                interleavedStereo[idx] = if (oL.isFinite()) oL else 0f
                interleavedStereo[idx + 1] = if (oR.isFinite()) oR else 0f
                idx += 2
            }
        }
    }

    private fun finishDownstreamSteadyStages(
        interleavedStereo: FloatArray,
        sampleOffset: Int,
        frameCount: Int,
        mMixConst: Float,
        splitActive: Boolean,
    ) {
        val dryLBuf = dspDryL; val dryRBuf = dspDryR
        val baseLBuf = dspBaseL; val baseRBuf = dspBaseR
        val busLBuf = dspBusL; val busRBuf = dspBusR
        val workAL = dspWorkAL; val workAR = dspWorkAR
        val workBL = dspWorkBL; val workBR = dspWorkBR

        // 2. EQUALIZER BRANCH (cuts first, then positive boosts cleanly isolated)
        eqBoostInBus = false
        if (smoothEqMix >= 0.9995f) {
            smoothEqMix = 1f
            eqWasActive = true
            val eqGain = smoothEqGainLin.toDouble()
            if (eqGain < 0.9999) {
                for (i in 0 until frameCount) {
                    workAL[i] = baseLBuf[i] * eqGain
                    workAR[i] = baseRBuf[i] * eqGain
                }
            } else {
                System.arraycopy(baseLBuf, 0, workAL, 0, frameCount)
                System.arraycopy(baseRBuf, 0, workAR, 0, frameCount)
            }
            val cutCount = activeCutEqCount
            val cutArr = activeCutEqBands
            for (k in 0 until cutCount) {
                cutArr[k]!!.processBellBlock(workAL, workAR, frameCount)
            }
            val boostCount = activeBoostEqCount
            if (boostCount > 0 || eqGain > 1.0001) {
                eqBoostInBus = true
                val cutLBuf = dspCutL; val cutRBuf = dspCutR
                val boostDeltaLBuf = dspEqBoostL; val boostDeltaRBuf = dspEqBoostR
                System.arraycopy(workAL, 0, cutLBuf, 0, frameCount)
                System.arraycopy(workAR, 0, cutRBuf, 0, frameCount)
                if (eqGain > 1.0001) {
                    for (i in 0 until frameCount) {
                        workAL[i] *= eqGain
                        workAR[i] *= eqGain
                    }
                }
                val boostArr = activeBoostEqBands
                for (k in 0 until boostCount) {
                    boostArr[k]!!.processBellBlock(workAL, workAR, frameCount)
                }
                for (i in 0 until frameCount) {
                    val bDeltaL = workAL[i] - cutLBuf[i]
                    val bDeltaR = workAR[i] - cutRBuf[i]
                    busLBuf[i] += workAL[i] - baseLBuf[i]
                    busRBuf[i] += workAR[i] - baseRBuf[i]
                    boostDeltaLBuf[i] = bDeltaL
                    boostDeltaRBuf[i] = bDeltaR
                }
            } else {
                for (i in 0 until frameCount) {
                    busLBuf[i] += workAL[i] - baseLBuf[i]
                    busRBuf[i] += workAR[i] - baseRBuf[i]
                }
            }
        } else {
            smoothEqMix = 0f
            if (eqWasActive) {
                for (b in eqBands) b.reset()
                eqBandWasActive.fill(false)
                eqBandIsBoostMode.fill(false)
                eqWasActive = false
            }
        }

        // 3. TREBLE BRANCH (100% independent of EQ & Sub — 0 .. +24 dB high-shelf delta)
        if (smoothTrebleMix >= 0.9995f && abs(appliedTrebleDb) > 0.005f) {
            smoothTrebleMix = 1f
            trebleWasActive = true
            System.arraycopy(dryLBuf, 0, workAL, 0, frameCount)
            System.arraycopy(dryRBuf, 0, workAR, 0, frameCount)
            trebleShelf.processHighShelfBlock(workAL, workAR, frameCount)
            for (i in 0 until frameCount) {
                busLBuf[i] += workAL[i] - dryLBuf[i]
                busRBuf[i] += workAR[i] - dryRBuf[i]
            }
        } else {
            if (smoothTrebleMix < 0.0005f) smoothTrebleMix = 0f
            if (trebleWasActive) {
                trebleShelf.reset()
                trebleWasActive = false
            }
        }

        // Master dry/wet mix before split limiter
        if (mMixConst < 0.5f) {
            System.arraycopy(dryLBuf, 0, busLBuf, 0, frameCount)
            System.arraycopy(dryRBuf, 0, busRBuf, 0, frameCount)
            eqBoostInBus = false
            subBoostInBus = false
        }

        // 5. SPLIT-BAND LOOKAHEAD HOLD-RELEASE ANTI-PUMPING LIMITER (LR8 @ 115 Hz)
        if (splitActive) {
            smoothSplitMix = 1f
            splitWasActive = true
            processSplitRailStage(
                interleavedStereo = interleavedStereo,
                sampleOffset = sampleOffset,
                frameCount = frameCount,
                useMixScratch = false,
            )
        } else {
            if (splitWasActive) {
                for (s in lowSplitLpRail) s.reset()
                for (s in lowSplitHpRail) s.reset()
                resetBoostSplitFilters()
                resetSubSplitFilters()
                subBoostLimiter.reset()
                lowBandLimiter.reset()
                highBandDelay.resetBoostTracker()
                splitWasActive = false
            }
            smoothSplitMix = 0f
            var idx = sampleOffset
            val hd = highBandDelay
            for (i in 0 until frameCount) {
                hd.process(busLBuf[i].toFloat(), busRBuf[i].toFloat())
                val oL = hd.outL
                val oR = hd.outR
                interleavedStereo[idx] = if (oL.isFinite()) oL else 0f
                interleavedStereo[idx + 1] = if (oR.isFinite()) oR else 0f
                idx += 2
            }
        }
    }

    private fun processSplitRailStage(
        interleavedStereo: FloatArray,
        sampleOffset: Int,
        frameCount: Int,
        useMixScratch: Boolean,
    ) {
        val busLBuf = dspBusL; val busRBuf = dspBusR
        val workAL = dspWorkAL; val workAR = dspWorkAR
        val workBL = dspWorkBL; val workBR = dspWorkBR
        System.arraycopy(busLBuf, 0, workAL, 0, frameCount)
        System.arraycopy(busRBuf, 0, workAR, 0, frameCount)
        System.arraycopy(busLBuf, 0, workBL, 0, frameCount)
        System.arraycopy(busRBuf, 0, workBR, 0, frameCount)
        val splitLp = lowSplitLpRail
        val splitHp = lowSplitHpRail
        for (s in 0 until 4) {
            splitLp[s].processLowPassBlock(workAL, workAR, frameCount)
            splitHp[s].processHighPassBlock(workBL, workBR, frameCount)
        }

        // Phase-align the isolated Sub Bass boost delta through a matching LR8 @ 115 Hz all-pass rail
        // so subBoost adds with 0.000° phase error to dry + EQ without touching lowBandLimiter or masterLimiter.
        val sbl = subBoostLimiter
        val hasSubDelta = subBoostInBus
        val needSubRail = hasSubDelta || subSplitWasActive || !sbl.isSettled()
        if (needSubRail) {
            val sbL = dspSubBoostL
            val sbR = dspSubBoostR
            if (hasSubDelta) {
                subSplitWasActive = true
                if (useMixScratch) {
                    for (i in 0 until frameCount) {
                        val sm = splitMixScratch[i].toDouble()
                        sbL[i] *= sm
                        sbR[i] *= sm
                    }
                }
            } else {
                sbL.fill(0.0, 0, frameCount)
                sbR.fill(0.0, 0, frameCount)
            }
            // Use temporary copies in dspCutL/R for LP and process HP in-place on sbL/R
            val subLpL = dspCutL; val subLpR = dspCutR
            System.arraycopy(sbL, 0, subLpL, 0, frameCount)
            System.arraycopy(sbR, 0, subLpR, 0, frameCount)
            val sLp = subSplitLpRail
            val sHp = subSplitHpRail
            for (s in 0 until 4) {
                sLp[s].processLowPassBlock(subLpL, subLpR, frameCount)
                sHp[s].processHighPassBlock(sbL, sbR, frameCount)
            }
            for (i in 0 until frameCount) {
                sbL[i] += subLpL[i]
                sbR[i] += subLpR[i]
            }
            if (!hasSubDelta && subSplitWasActive) {
                var maxAbs = 0.0
                for (s in sLp) maxAbs += s.stateMagnitude()
                for (s in sHp) maxAbs += s.stateMagnitude()
                if (maxAbs < 1e-12 && sbl.isSettled()) {
                    resetSubSplitFilters()
                }
            }
        }

        val lb = lowBandLimiter
        val hd = highBandDelay
        val lowTotalCeiling = EQ_HEADROOM_CEILING
        val hasBoostDelta = eqBoostInBus

        if (hasBoostDelta || boostSplitWasActive || !lb.isBoostTrackerSettled() || !hd.isBoostTrackerSettled()) {
            val workCL = dspWorkCL; val workCR = dspWorkCR
            val workDL = dspWorkDL; val workDR = dspWorkDR
            if (hasBoostDelta) {
                boostSplitWasActive = true
                System.arraycopy(dspEqBoostL, 0, workCL, 0, frameCount)
                System.arraycopy(dspEqBoostR, 0, workCR, 0, frameCount)
                System.arraycopy(dspEqBoostL, 0, workDL, 0, frameCount)
                System.arraycopy(dspEqBoostR, 0, workDR, 0, frameCount)
                val bLp = boostSplitLpRail
                val bHp = boostSplitHpRail
                for (s in 0 until 4) {
                    bLp[s].processLowPassBlock(workCL, workCR, frameCount)
                    bHp[s].processHighPassBlock(workDL, workDR, frameCount)
                }
            } else {
                workCL.fill(0.0, 0, frameCount)
                workCR.fill(0.0, 0, frameCount)
                workDL.fill(0.0, 0, frameCount)
                workDR.fill(0.0, 0, frameCount)
                if (boostSplitWasActive) {
                    val bLp = boostSplitLpRail
                    val bHp = boostSplitHpRail
                    for (s in 0 until 4) {
                        bLp[s].processLowPassBlock(workCL, workCR, frameCount)
                        bHp[s].processHighPassBlock(workDL, workDR, frameCount)
                    }
                    var maxAbs = 0.0
                    for (s in bLp) maxAbs += s.stateMagnitude()
                    for (s in bHp) maxAbs += s.stateMagnitude()
                    if (maxAbs < 1e-12 && lb.isBoostTrackerSettled() && hd.isBoostTrackerSettled()) {
                        resetBoostSplitFilters()
                    }
                }
            }

            var idx = sampleOffset
            val sbL = dspSubBoostL
            val sbR = dspSubBoostR
            for (i in 0 until frameCount) {
                val lowTotL = workAL[i].toFloat()
                val lowTotR = workAR[i].toFloat()
                val lowBstL = workCL[i].toFloat()
                val lowBstR = workCR[i].toFloat()
                val lowDryL = lowTotL - lowBstL
                val lowDryR = lowTotR - lowBstR

                val highTotL = workBL[i].toFloat()
                val highTotR = workBR[i].toFloat()
                val highBstL = workDL[i].toFloat()
                val highBstR = workDR[i].toFloat()
                val highDryL = highTotL - highBstL
                val highDryR = highTotR - highBstR

                // Keep lowBandTotalCeiling strictly config-driven (no per-sample 0.96 <-> 0.78 snapping on
                // transient high-band energy, which caused overall low-end volume modulation).
                val highEqBoostActive = hasHighBandEqBoost && smoothEqGainLin > 1.045f
                val lowBoostCeiling: Float
                val lowBandTotalCeiling: Float
                if (highEqBoostActive) {
                    val dryPeak = max(abs(lowDryL + highDryL), abs(lowDryR + highDryR))
                    val availBoost = (EQ_HEADROOM_CEILING - dryPeak).coerceAtLeast(0f)
                    val highBMag = max(abs(highBstL), abs(highBstR))
                    val highReserve = min(highBMag, availBoost * 0.85f)
                    lowBoostCeiling = (dryPeak + availBoost - highReserve).coerceIn(0.65f, EQ_HEADROOM_CEILING)
                    lowBandTotalCeiling = 0.84f
                } else {
                    lowBoostCeiling = EQ_HEADROOM_CEILING
                    lowBandTotalCeiling = EQ_HEADROOM_CEILING
                }

                // Give bass-only EQ boosts full headroom up to EQ_HEADROOM_CEILING, and when both
                // low and high EQ bands boost simultaneously, reserve fair headroom so neither starves.
                lb.processWithBoost(
                    dryL = lowDryL,
                    dryR = lowDryR,
                    boostL = lowBstL,
                    boostR = lowBstR,
                    otherDryL = highDryL,
                    otherDryR = highDryR,
                    totalCeiling = lowBandTotalCeiling,
                    boostHeadroomCeiling = lowBoostCeiling,
                )

                val lowGainPrev = lb.currentTotalHeldGain()
                val lowBoostPrev = lb.currentBoostHeldGain()
                val lowPrevL = ((lowDryL + lowBstL * lowBoostPrev) * lowGainPrev).coerceIn(-lowBandTotalCeiling, lowBandTotalCeiling)
                val lowPrevR = ((lowDryR + lowBstR * lowBoostPrev) * lowGainPrev).coerceIn(-lowBandTotalCeiling, lowBandTotalCeiling)

                var oL: Float
                var oR: Float
                val baseDryPrevL: Float
                val baseDryPrevR: Float
                if (useMixScratch) {
                    val sm = splitMixScratch[i]
                    if (sm > 0.9995f) {
                        hd.processWithBoost(
                            dryL = highDryL,
                            dryR = highDryR,
                            boostL = highBstL,
                            boostR = highBstR,
                            otherPreviewL = lowPrevL,
                            otherPreviewR = lowPrevR,
                            boostHeadroomCeiling = EQ_HIGH_BOOST_CEILING,
                        )
                        oL = lb.outL + hd.outL
                        oR = lb.outR + hd.outR
                        val hb = hd.currentBoostHeldGain()
                        baseDryPrevL = lowPrevL + highDryL + highBstL * hb
                        baseDryPrevR = lowPrevR + highDryR + highBstR * hb
                    } else if (sm > 0.0005f) {
                        val invSm = 1f - sm
                        val bL = busLBuf[i].toFloat()
                        val bR = busRBuf[i].toFloat()
                        val hdDryL = highDryL * sm + bL * invSm
                        val hdDryR = highDryR * sm + bR * invSm
                        hd.processWithBoost(
                            dryL = hdDryL,
                            dryR = hdDryR,
                            boostL = highBstL * sm,
                            boostR = highBstR * sm,
                            otherPreviewL = lowPrevL * sm,
                            otherPreviewR = lowPrevR * sm,
                            boostHeadroomCeiling = EQ_HIGH_BOOST_CEILING,
                        )
                        oL = lb.outL * sm + hd.outL
                        oR = lb.outR * sm + hd.outR
                        val hb = hd.currentBoostHeldGain()
                        baseDryPrevL = lowPrevL * sm + hdDryL + highBstL * sm * hb
                        baseDryPrevR = lowPrevR * sm + hdDryR + highBstR * sm * hb
                    } else {
                        val bL = busLBuf[i].toFloat()
                        val bR = busRBuf[i].toFloat()
                        hd.process(bL, bR)
                        oL = hd.outL
                        oR = hd.outR
                        baseDryPrevL = bL
                        baseDryPrevR = bR
                    }
                } else {
                    hd.processWithBoost(
                        dryL = highDryL,
                        dryR = highDryR,
                        boostL = highBstL,
                        boostR = highBstR,
                        otherPreviewL = lowPrevL,
                        otherPreviewR = lowPrevR,
                        boostHeadroomCeiling = EQ_HIGH_BOOST_CEILING,
                    )
                    oL = lb.outL + hd.outL
                    oR = lb.outR + hd.outR
                    val hb = hd.currentBoostHeldGain()
                    baseDryPrevL = lowPrevL + highDryL + highBstL * hb
                    baseDryPrevR = lowPrevR + highDryR + highBstR * hb
                }
                if (needSubRail) {
                    sbl.process(
                        subL = sbL[i].toFloat(),
                        subR = sbR[i].toFloat(),
                        baseL = baseDryPrevL,
                        baseR = baseDryPrevR,
                        ceiling = SUB_SAFE_CEILING,
                    )
                    oL += sbl.outL
                    oR += sbl.outR
                }
                interleavedStereo[idx] = if (oL.isFinite()) oL else 0f
                interleavedStereo[idx + 1] = if (oR.isFinite()) oR else 0f
                idx += 2
            }
            return
        }

        var idx = sampleOffset
        val sbL = dspSubBoostL
        val sbR = dspSubBoostR
        if (useMixScratch) {
            for (i in 0 until frameCount) {
                val sm = splitMixScratch[i]
                val bL = busLBuf[i].toFloat()
                val bR = busRBuf[i].toFloat()
                val lwL = workAL[i].toFloat()
                val lwR = workAR[i].toFloat()
                val hwL = workBL[i].toFloat()
                val hwR = workBR[i].toFloat()
                lb.processWithCeiling(lwL, lwR, lowTotalCeiling)
                var oL: Float
                var oR: Float
                val baseDryPrevL: Float
                val baseDryPrevR: Float
                if (sm > 0.9995f) {
                    hd.process(hwL, hwR)
                    oL = lb.outL + hd.outL
                    oR = lb.outR + hd.outR
                    val lg = lb.currentTotalHeldGain()
                    baseDryPrevL = lwL * lg + hwL
                    baseDryPrevR = lwR * lg + hwR
                } else if (sm > 0.0005f) {
                    val invSm = 1f - sm
                    val hdInL = hwL * sm + bL * invSm
                    val hdInR = hwR * sm + bR * invSm
                    hd.process(hdInL, hdInR)
                    oL = lb.outL * sm + hd.outL
                    oR = lb.outR * sm + hd.outR
                    val lg = lb.currentTotalHeldGain()
                    baseDryPrevL = lwL * lg * sm + hdInL
                    baseDryPrevR = lwR * lg * sm + hdInR
                } else {
                    hd.process(bL, bR)
                    oL = hd.outL
                    oR = hd.outR
                    baseDryPrevL = bL
                    baseDryPrevR = bR
                }
                if (needSubRail) {
                    sbl.process(
                        subL = sbL[i].toFloat(),
                        subR = sbR[i].toFloat(),
                        baseL = baseDryPrevL,
                        baseR = baseDryPrevR,
                        ceiling = SUB_SAFE_CEILING,
                    )
                    oL += sbl.outL
                    oR += sbl.outR
                }
                interleavedStereo[idx] = if (oL.isFinite()) oL else 0f
                interleavedStereo[idx + 1] = if (oR.isFinite()) oR else 0f
                idx += 2
            }
        } else {
            for (i in 0 until frameCount) {
                val lwL = workAL[i].toFloat()
                val lwR = workAR[i].toFloat()
                val hwL = workBL[i].toFloat()
                val hwR = workBR[i].toFloat()
                lb.processWithCeiling(lwL, lwR, lowTotalCeiling)
                hd.process(hwL, hwR)
                var oL = lb.outL + hd.outL
                var oR = lb.outR + hd.outR
                if (needSubRail) {
                    val lg = lb.currentTotalHeldGain()
                    sbl.process(
                        subL = sbL[i].toFloat(),
                        subR = sbR[i].toFloat(),
                        baseL = lwL * lg + hwL,
                        baseR = lwR * lg + hwR,
                        ceiling = SUB_SAFE_CEILING,
                    )
                    oL += sbl.outL
                    oR += sbl.outR
                }
                interleavedStereo[idx] = if (oL.isFinite()) oL else 0f
                interleavedStereo[idx + 1] = if (oR.isFinite()) oR else 0f
                idx += 2
            }
        }
    }

    private fun resetBoostSplitFilters() {
        for (s in boostSplitLpRail) s.reset()
        for (s in boostSplitHpRail) s.reset()
        boostSplitWasActive = false
    }

    private fun resetSubSplitFilters() {
        for (s in subSplitLpRail) s.reset()
        for (s in subSplitHpRail) s.reset()
        subSplitWasActive = false
    }

    /**
     * Register-hoisted steady-state block path for LR20 sub crossover, sub bells, EQ bands,
     * treble shelf, and LR8 split-band limiter crossover. Mathematically identical to the
     * per-sample loop while eliminating tens of thousands of heap field round-trips per block.
     */
    private fun processChunkSteadyBlock(
        interleavedStereo: FloatArray,
        sampleOffset: Int,
        frameCount: Int,
        masterTarget: Float,
        monoTarget: Float,
        adjustLeftTarget: Float,
        adjustRightTarget: Float,
        splitActive: Boolean,
        sA: Float,
    ) {
        val mMixConst = if (masterTarget >= 0.9995f) 1f else 0f
        prepareFinalMixScratch(frameCount, mMixConst, monoTarget, adjustLeftTarget, adjustRightTarget, sA)

        val subActive = smoothSubMix >= 0.9995f
        val eqActive = smoothEqMix >= 0.9995f
        val trebleActive = smoothTrebleMix >= 0.9995f && abs(appliedTrebleDb) > 0.005f

        // Ultra-fast direct delay-line path when Sub, EQ, Treble, and LR8 split limiter are all inactive
        if (!subActive && !eqActive && !trebleActive && !splitActive) {
            smoothSubMix = 0f
            if (subWasActive) {
                resetSubBranch()
                subWasActive = false
            }
            smoothEqMix = 0f
            if (eqWasActive) {
                for (b in eqBands) b.reset()
                eqBandWasActive.fill(false)
                eqWasActive = false
            }
            if (smoothTrebleMix < 0.0005f) smoothTrebleMix = 0f
            if (trebleWasActive) {
                trebleShelf.reset()
                trebleWasActive = false
            }
            if (splitWasActive) {
                for (s in lowSplitLpRail) s.reset()
                for (s in lowSplitHpRail) s.reset()
                resetBoostSplitFilters()
                resetSubSplitFilters()
                subBoostLimiter.reset()
                lowBandLimiter.reset()
                splitWasActive = false
            }
            smoothSplitMix = 0f
            var idx = sampleOffset
            val hd = highBandDelay
            for (i in 0 until frameCount) {
                val rawL = interleavedStereo[idx]
                val rawR = interleavedStereo[idx + 1]
                hd.process(if (rawL.isFinite()) rawL else 0f, if (rawR.isFinite()) rawR else 0f)
                val oL = hd.outL
                val oR = hd.outR
                interleavedStereo[idx] = if (oL.isFinite()) oL else 0f
                interleavedStereo[idx + 1] = if (oR.isFinite()) oR else 0f
                idx += 2
            }
            return
        }

        val dryLBuf = dspDryL; val dryRBuf = dspDryR
        val baseLBuf = dspBaseL; val baseRBuf = dspBaseR
        val busLBuf = dspBusL; val busRBuf = dspBusR
        val workAL = dspWorkAL; val workAR = dspWorkAR
        val workBL = dspWorkBL; val workBR = dspWorkBR

        var idx = sampleOffset
        var chunkPeak = 0.0
        if (subActive || eqActive || trebleActive) {
            for (i in 0 until frameCount) {
                val rawL = interleavedStereo[idx]
                val rawR = interleavedStereo[idx + 1]
                val dL = if (rawL.isFinite()) rawL.toDouble() else 0.0
                val dR = if (rawR.isFinite()) rawR.toDouble() else 0.0
                val aL = abs(dL); if (aL > chunkPeak) chunkPeak = aL
                val aR = abs(dR); if (aR > chunkPeak) chunkPeak = aR
                dryLBuf[i] = dL; dryRBuf[i] = dR
                baseLBuf[i] = dL; baseRBuf[i] = dR
                busLBuf[i] = dL; busRBuf[i] = dR
                idx += 2
            }
        } else {
            for (i in 0 until frameCount) {
                val rawL = interleavedStereo[idx]
                val rawR = interleavedStereo[idx + 1]
                val dL = if (rawL.isFinite()) rawL.toDouble() else 0.0
                val dR = if (rawR.isFinite()) rawR.toDouble() else 0.0
                val aL = abs(dL); if (aL > chunkPeak) chunkPeak = aL
                val aR = abs(dR); if (aR > chunkPeak) chunkPeak = aR
                busLBuf[i] = dL
                busRBuf[i] = dR
                idx += 2
            }
        }
        consecutiveSilentFrames = if (chunkPeak < 1e-6) consecutiveSilentFrames + frameCount else 0

        // 1. SUBWOOFER BRANCH (strictly 32–52 Hz, phase-exact LR20 crossover @ 51.5 Hz)
        // Keep baseLBuf/baseRBuf (dry full-range audio) inside busLBuf/busRBuf and store ONLY
        // the added sub-bass boost delta in dspSubBoostL/R so Sub never ducks the song.
        subBoostInBus = false
        if (smoothSubMix >= 0.9995f) {
            smoothSubMix = 1f
            subWasActive = true
            System.arraycopy(dryLBuf, 0, workAL, 0, frameCount)
            System.arraycopy(dryRBuf, 0, workAR, 0, frameCount)
            System.arraycopy(dryLBuf, 0, workBL, 0, frameCount)
            System.arraycopy(dryRBuf, 0, workBR, 0, frameCount)
            val sLpRail = subLpRail
            val sHpRail = subHpRail
            for (s in 0 until 20) {
                sLpRail[s].processLowPassBlock(workAL, workAR, frameCount)
                sHpRail[s].processHighPassBlock(workBL, workBR, frameCount)
            }
            if (smoothMonoSubMix >= 0.9995f) {
                smoothMonoSubMix = 1f
                applyCorrelationAwareMonoSubSteady(workAL, workAR, frameCount)
            } else {
                smoothMonoSubMix = 0f
                resetMonoSubCorrelation()
            }
            val subsonicLBuf = dspSubsonicL
            val subsonicRBuf = dspSubsonicR
            applySubsonicSplitAndAlign(workAL, workAR, workBL, workBR, subsonicLBuf, subsonicRBuf, frameCount)
            for (i in 0 until frameCount) {
                val apL = workAL[i] + subsonicLBuf[i] + workBL[i]
                val apR = workAR[i] + subsonicRBuf[i] + workBR[i]
                baseLBuf[i] = apL
                baseRBuf[i] = apR
                busLBuf[i] = apL
                busRBuf[i] = apR
            }
            val subActiveBoost =
                smoothSubVolDb > 0.01f ||
                    appliedSub32Db > 0.01f ||
                    appliedSub42Db > 0.01f ||
                    appliedSub52Db > 0.01f
            if (subActiveBoost) {
                subBoostWasActive = true
                subBoostInBus = true
                val subBoostLBuf = dspSubBoostL
                val subBoostRBuf = dspSubBoostR
                val tmpL = dspWorkCL
                val tmpR = dspWorkCR
                val volLin = smoothSubVolLin.toDouble()
                val vMinus1 = volLin - 1.0
                for (i in 0 until frameCount) {
                    subBoostLBuf[i] = workAL[i] * vMinus1
                    subBoostRBuf[i] = workAR[i] * vMinus1
                }
                if (appliedSub32Db > 0.01f) {
                    System.arraycopy(workAL, 0, tmpL, 0, frameCount)
                    System.arraycopy(workAR, 0, tmpR, 0, frameCount)
                    sub32Bell.processBellBlock(tmpL, tmpR, frameCount)
                    for (i in 0 until frameCount) {
                        subBoostLBuf[i] += (tmpL[i] - workAL[i]) * volLin
                        subBoostRBuf[i] += (tmpR[i] - workAR[i]) * volLin
                    }
                } else if (sub32Bell.isNearlySilent()) {
                    sub32Bell.reset()
                }
                if (appliedSub42Db > 0.01f) {
                    System.arraycopy(workAL, 0, tmpL, 0, frameCount)
                    System.arraycopy(workAR, 0, tmpR, 0, frameCount)
                    sub42Bell.processBellBlock(tmpL, tmpR, frameCount)
                    for (i in 0 until frameCount) {
                        subBoostLBuf[i] += (tmpL[i] - workAL[i]) * volLin
                        subBoostRBuf[i] += (tmpR[i] - workAR[i]) * volLin
                    }
                } else if (sub42Bell.isNearlySilent()) {
                    sub42Bell.reset()
                }
                if (appliedSub52Db > 0.01f) {
                    System.arraycopy(workAL, 0, tmpL, 0, frameCount)
                    System.arraycopy(workAR, 0, tmpR, 0, frameCount)
                    sub52Bell.processBellBlock(tmpL, tmpR, frameCount)
                    for (i in 0 until frameCount) {
                        subBoostLBuf[i] += (tmpL[i] - workAL[i]) * volLin
                        subBoostRBuf[i] += (tmpR[i] - workAR[i]) * volLin
                    }
                } else if (sub52Bell.isNearlySilent()) {
                    sub52Bell.reset()
                }
            } else if (subBoostWasActive) {
                sub32Bell.reset()
                sub42Bell.reset()
                sub52Bell.reset()
                subBoostWasActive = false
            }
        } else {
            smoothSubMix = 0f
            if (subWasActive) {
                resetSubBranch()
                subWasActive = false
            }
        }

        finishDownstreamSteadyStages(interleavedStereo, sampleOffset, frameCount, mMixConst, splitActive)
    }

    private fun flushBlockDenormals() {
        if (subWasActive) {
            for (s in subLpRail) s.flushDenormals()
            for (s in subHpRail) s.flushDenormals()
            for (s in subsonicLpRail) s.flushDenormals()
            for (s in subsonicHpRail) s.flushDenormals()
            for (s in subsonicApLpRail) s.flushDenormals()
            for (s in subsonicApHpRail) s.flushDenormals()
            if (subBoostWasActive) {
                sub32Bell.flushDenormals()
                sub42Bell.flushDenormals()
                sub52Bell.flushDenormals()
            }
        }
        if (eqWasActive) {
            var write = 0
            var cutWrite = 0
            var boostWrite = 0
            val silentFlushReady = !subBoostWasActive && consecutiveSilentFrames >= silentEqResetFrames
            for (b in 0 until EqualizerState.BAND_COUNT) {
                val band = eqBands[b]
                if (appliedEqDb[b] == 0f && !band.isRamping() && eqBandWasActive[b] &&
                    (band.isNearlySilent() || silentFlushReady)
                ) {
                    band.reset()
                    eqBandWasActive[b] = false
                    eqBandIsBoostMode[b] = false
                } else if (abs(appliedEqDb[b]) > 0.002f || band.isRamping() || eqBandWasActive[b]) {
                    band.flushDenormals()
                    activeEqBands[write++] = band
                    val isBoost = if (appliedEqDb[b] > 0.002f) {
                        true
                    } else if (appliedEqDb[b] < -0.002f) {
                        false
                    } else {
                        eqBandIsBoostMode[b]
                    }
                    eqBandIsBoostMode[b] = isBoost
                    if (isBoost) {
                        activeBoostEqBands[boostWrite++] = band
                    } else {
                        activeCutEqBands[cutWrite++] = band
                    }
                }
            }
            activeEqCount = write
            activeCutEqCount = cutWrite
            activeBoostEqCount = boostWrite
        }
        if (trebleWasActive) trebleShelf.flushDenormals()
        if (splitWasActive) {
            for (s in lowSplitLpRail) s.flushDenormals()
            for (s in lowSplitHpRail) s.flushDenormals()
        }
        if (boostSplitWasActive) {
            for (s in boostSplitLpRail) s.flushDenormals()
            for (s in boostSplitHpRail) s.flushDenormals()
        }
        if (subSplitWasActive) {
            for (s in subSplitLpRail) s.flushDenormals()
            for (s in subSplitHpRail) s.flushDenormals()
        }
    }

    private fun resetMonoSubCorrelation() {
        subCorrL2 = 0.0
        subCorrR2 = 0.0
        subCorrLR = 0.0
        monoSubPolarity = 1.0
        monoSubCorrGain = 1.0
    }

    private fun applyCorrelationAwareMonoSubSteady(workAL: DoubleArray, workAR: DoubleArray, frameCount: Int) {
        val cA = subCorrAlpha
        val sA = subCorrSignAlpha
        val gA = subCorrGainAlpha
        var pL2 = subCorrL2
        var pR2 = subCorrR2
        var pLR = subCorrLR
        var pol = monoSubPolarity
        var cGain = monoSubCorrGain
        for (i in 0 until frameCount) {
            val l = workAL[i]
            val r = workAR[i]
            pL2 += cA * (l * l - pL2)
            pR2 += cA * (r * r - pR2)
            pLR += cA * (l * r - pLR)
            val energyProd = pL2 * pR2
            val targetSign = if (energyProd > 1e-18) {
                val threshold = if (pol >= 0.0) -0.18 else 0.05
                if (pLR < threshold * sqrt(energyProd)) -1.0 else 1.0
            } else {
                1.0
            }
            pol += sA * (targetSign - pol)

            val inAvgPow = 0.5 * (pL2 + pR2)
            val alignedPow = 0.25 * (pL2 + pol * pol * pR2 + 2.0 * pol * pLR)
            val targetGain = if (inAvgPow > 1e-12 && alignedPow > 1e-16) {
                sqrt((inAvgPow / alignedPow).coerceIn(1.0, 4.0))
            } else {
                1.0
            }
            cGain += gA * (targetGain - cGain)

            val m = 0.5 * (l + pol * r) * cGain
            workAL[i] = m
            workAR[i] = m
        }
        subCorrL2 = pL2
        subCorrR2 = pR2
        subCorrLR = pLR
        monoSubPolarity = pol
        monoSubCorrGain = cGain
    }

    private fun applyCorrelationAwareMonoSubRamped(
        workAL: DoubleArray,
        workAR: DoubleArray,
        mixScratch: FloatArray,
        frameCount: Int,
    ) {
        val cA = subCorrAlpha
        val sA = subCorrSignAlpha
        val gA = subCorrGainAlpha
        var pL2 = subCorrL2
        var pR2 = subCorrR2
        var pLR = subCorrLR
        var pol = monoSubPolarity
        var cGain = monoSubCorrGain
        for (i in 0 until frameCount) {
            val ms = mixScratch[i]
            val l = workAL[i]
            val r = workAR[i]
            if (ms > 0.0005f) {
                pL2 += cA * (l * l - pL2)
                pR2 += cA * (r * r - pR2)
                pLR += cA * (l * r - pLR)
                val energyProd = pL2 * pR2
                val targetSign = if (energyProd > 1e-18) {
                    val threshold = if (pol >= 0.0) -0.18 else 0.05
                    if (pLR < threshold * sqrt(energyProd)) -1.0 else 1.0
                } else {
                    1.0
                }
                pol += sA * (targetSign - pol)

                val inAvgPow = 0.5 * (pL2 + pR2)
                val alignedPow = 0.25 * (pL2 + pol * pol * pR2 + 2.0 * pol * pLR)
                val targetGain = if (inAvgPow > 1e-12 && alignedPow > 1e-16) {
                    sqrt((inAvgPow / alignedPow).coerceIn(1.0, 4.0))
                } else {
                    1.0
                }
                cGain += gA * (targetGain - cGain)

                val lpMono = 0.5 * (l + pol * r) * cGain
                if (ms > 0.9995f) {
                    workAL[i] = lpMono
                    workAR[i] = lpMono
                } else {
                    val mSub = ms.toDouble()
                    workAL[i] = l + (lpMono - l) * mSub
                    workAR[i] = r + (lpMono - r) * mSub
                }
            }
        }
        subCorrL2 = pL2
        subCorrR2 = pR2
        subCorrLR = pLR
        monoSubPolarity = pol
        monoSubCorrGain = cGain
    }

    /**
     * Splits the sub-bass low-pass rail at 27.0 Hz using a matched LR16 (-96 dB/oct) crossover:
     *  - `subsonicOut` receives `< 27 Hz` (left untouched at 0 dB so subsonic rumble never wastes headroom)
     *  - `workA` receives `>= 27 Hz` (boosted by Sub Volume and 32/42/52 Hz bells)
     *  - `workB` (HP rail >= 55.2 Hz) passes through a matched LR16 all-pass so the total sum stays
     *    exact 0.000 dB flat with 0° phase error everywhere.
     */
    private fun applySubsonicSplitAndAlign(
        workAL: DoubleArray,
        workAR: DoubleArray,
        workBL: DoubleArray,
        workBR: DoubleArray,
        subsonicOutL: DoubleArray,
        subsonicOutR: DoubleArray,
        frameCount: Int,
    ) {
        System.arraycopy(workAL, 0, subsonicOutL, 0, frameCount)
        System.arraycopy(workAR, 0, subsonicOutR, 0, frameCount)
        val apTmpL = dspApTmpL
        val apTmpR = dspApTmpR
        System.arraycopy(workBL, 0, apTmpL, 0, frameCount)
        System.arraycopy(workBR, 0, apTmpR, 0, frameCount)
        val ssLp = subsonicLpRail
        val ssHp = subsonicHpRail
        val apLp = subsonicApLpRail
        val apHp = subsonicApHpRail
        for (s in 0 until 8) {
            ssLp[s].processLowPassBlock(subsonicOutL, subsonicOutR, frameCount)
            ssHp[s].processHighPassBlock(workAL, workAR, frameCount)
            apLp[s].processLowPassBlock(apTmpL, apTmpR, frameCount)
            apHp[s].processHighPassBlock(workBL, workBR, frameCount)
        }
        for (i in 0 until frameCount) {
            workBL[i] += apTmpL[i]
            workBR[i] += apTmpR[i]
        }
    }

    private fun resetSubBranch() {
        for (s in subLpRail) s.reset()
        for (s in subHpRail) s.reset()
        for (s in subsonicLpRail) s.reset()
        for (s in subsonicHpRail) s.reset()
        for (s in subsonicApLpRail) s.reset()
        for (s in subsonicApHpRail) s.reset()
        sub32Bell.reset()
        sub42Bell.reset()
        sub52Bell.reset()
        resetMonoSubCorrelation()
        subBoostWasActive = false
        subBoostInBus = false
        lastSubVolDbForLin = Float.NaN
    }

    private fun resetSplitLimiter() {
        for (s in lowSplitLpRail) s.reset()
        for (s in lowSplitHpRail) s.reset()
        resetBoostSplitFilters()
        resetSubSplitFilters()
        subBoostLimiter.reset()
        lowBandLimiter.reset()
        highBandDelay.reset()
    }

    private fun computeEffectiveEqGainLin(eq: EqualizerState): Float {
        val clampedGain = eq.gainDb.coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB)
        if (!eq.enabled) return dbToLinear(clampedGain)
        var nonZeroBands = 0
        val bands = eq.bandsDb
        for (b in 0 until min(bands.size, EqualizerState.BAND_COUNT)) {
            if (abs(bands[b]) > 0.05f) nonZeroBands++
        }
        val presenceLiftDb = if (nonZeroBands >= 2 || clampedGain > 0.05f) EQ_OVERALL_PRESENCE_LIFT_DB else 0f
        return dbToLinear(clampedGain + presenceLiftDb)
    }

    private fun computeSubBaseBoostLin(subVolDb: Float): Float {
        if (subVolDb <= 0.01f) return 1f
        // True advertised 0 .. +24 dB Sub Volume scaling (removed previous silent +10 dB cap).
        return dbToLinear(subVolDb.coerceIn(SubState.MIN_VOLUME_DB, SubState.MAX_VOLUME_DB))
    }

    private fun computeSubBandScale(subVolDb: Float): Float {
        if (subVolDb <= 0.01f) return 0f
        // Keep Volume = 0 dB completely OFF while delivering 100% full 32/42/52 Hz gain once active.
        return (subVolDb / 1.0f).coerceIn(0f, 1f)
    }

    private fun refreshSubCoefficients(rampSamples: Int) {
        val bandScale = computeSubBandScale(smoothSubVolDb)
        // Independent 32 / 42 / 52 Hz bands: zero cross-band scaling (adjusting one never alters the others).
        val raw32 = (smoothSub32Db * bandScale).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        val raw42 = (smoothSub42Db * bandScale).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        val raw52 = (smoothSub52Db * bandScale).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        val g32 = if (raw32 <= 0.002f) 0f else raw32
        if (abs(g32 - appliedSub32Db) > 0.002f || (g32 == 0f && appliedSub32Db != 0f)) {
            sub32Bell.setBellPrecomputedRamped(sub32G, SUB_32_BELL_Q, g32.toDouble(), rampSamples)
            appliedSub32Db = g32
        }
        val g42 = if (raw42 <= 0.002f) 0f else raw42
        if (abs(g42 - appliedSub42Db) > 0.002f || (g42 == 0f && appliedSub42Db != 0f)) {
            sub42Bell.setBellPrecomputedRamped(sub42G, SUB_42_BELL_Q, g42.toDouble(), rampSamples)
            appliedSub42Db = g42
        }
        val g52 = if (raw52 <= 0.002f) 0f else raw52
        if (abs(g52 - appliedSub52Db) > 0.002f || (g52 == 0f && appliedSub52Db != 0f)) {
            sub52Bell.setBellPrecomputedRamped(sub52G, SUB_52_BELL_Q, g52.toDouble(), rampSamples)
            appliedSub52Db = g52
        }
    }

    private fun refreshFilterCoefficients(force: Boolean, rampSamples: Int = 0) {
        var count = 0
        var cutCount = 0
        var boostCount = 0
        for (b in 0 until EqualizerState.BAND_COUNT) {
            val g = if (abs(smoothEqDb[b]) <= 0.002f) 0f else smoothEqDb[b]
            if (force || abs(g - appliedEqDb[b]) > 0.002f || (g == 0f && appliedEqDb[b] != 0f)) {
                val q = EQ_BAND_QS[b]
                if (force || rampSamples <= 0) {
                    eqBands[b].setBellPrecomputed(eqBandG[b], q, g.toDouble())
                } else {
                    eqBands[b].setBellPrecomputedRamped(eqBandG[b], q, g.toDouble(), rampSamples)
                }
                appliedEqDb[b] = g
            }
            val silentFlushReady = !subBoostWasActive && consecutiveSilentFrames >= silentEqResetFrames
            if (g == 0f && !eqBands[b].isRamping() && eqBandWasActive[b] &&
                (eqBands[b].isNearlySilent() || silentFlushReady)
            ) {
                // Only clear state once decayed to silence so live 0 dB crossings never pop
                eqBands[b].reset()
                eqBandWasActive[b] = false
                eqBandIsBoostMode[b] = false
            }
            if (abs(appliedEqDb[b]) > 0.002f || eqBands[b].isRamping() || eqBandWasActive[b]) {
                if (abs(appliedEqDb[b]) > 0.002f) eqBandWasActive[b] = true
                activeEqBands[count++] = eqBands[b]
                val isBoost = if (appliedEqDb[b] > 0.002f) {
                    true
                } else if (appliedEqDb[b] < -0.002f) {
                    false
                } else {
                    eqBandIsBoostMode[b]
                }
                eqBandIsBoostMode[b] = isBoost
                if (isBoost) {
                    activeBoostEqBands[boostCount++] = eqBands[b]
                } else {
                    activeCutEqBands[cutCount++] = eqBands[b]
                }
            }
        }
        activeEqCount = count
        activeCutEqCount = cutCount
        activeBoostEqCount = boostCount
        var highBoost = targetConfig.equalizer.enabled && targetConfig.equalizer.gainDb > 0.1f
        if (!highBoost) {
            for (b in 2 until EqualizerState.BAND_COUNT) {
                if (appliedEqDb[b] > 0.1f || smoothEqDb[b] > 0.1f) {
                    highBoost = true
                    break
                }
            }
        }
        hasHighBandEqBoost = highBoost
        if (force || rampSamples <= 0) {
            val bandScale = computeSubBandScale(smoothSubVolDb)
            val raw32 = (smoothSub32Db * bandScale).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
            val raw42 = (smoothSub42Db * bandScale).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
            val raw52 = (smoothSub52Db * bandScale).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
            val g32 = if (raw32 <= 0.002f) 0f else raw32
            if (force || abs(g32 - appliedSub32Db) > 0.002f || (g32 == 0f && appliedSub32Db != 0f)) {
                sub32Bell.setBellPrecomputed(sub32G, SUB_32_BELL_Q, g32.toDouble())
                appliedSub32Db = g32
            }
            val g42 = if (raw42 <= 0.002f) 0f else raw42
            if (force || abs(g42 - appliedSub42Db) > 0.002f || (g42 == 0f && appliedSub42Db != 0f)) {
                sub42Bell.setBellPrecomputed(sub42G, SUB_42_BELL_Q, g42.toDouble())
                appliedSub42Db = g42
            }
            val g52 = if (raw52 <= 0.002f) 0f else raw52
            if (force || abs(g52 - appliedSub52Db) > 0.002f || (g52 == 0f && appliedSub52Db != 0f)) {
                sub52Bell.setBellPrecomputed(sub52G, SUB_52_BELL_Q, g52.toDouble())
                appliedSub52Db = g52
            }
        } else {
            refreshSubCoefficients(rampSamples)
        }
        val gTr = if (smoothTrebleDb <= 0.005f) 0f else smoothTrebleDb
        if (force || abs(gTr - appliedTrebleDb) > 0.002f || (gTr == 0f && appliedTrebleDb != 0f)) {
            if (force || rampSamples <= 0) {
                trebleShelf.setHighShelfPrecomputed(trebleTan, BUTTERWORTH_Q, gTr.toDouble())
            } else {
                trebleShelf.setHighShelfPrecomputedRamped(trebleTan, BUTTERWORTH_Q, gTr.toDouble(), rampSamples)
            }
            appliedTrebleDb = gTr
        }
    }

    // exp(x * ln(10)/20) is mathematically identical to 10^(x/20) and ~3x faster than Math.pow on ARM Cortex-A53
    private fun dbToLinear(db: Float): Float = exp(db.toDouble() * LN10_OVER_20).toFloat()

    companion object {
        private const val MAX_PROCESS_CHUNK_FRAMES = 1024
        private const val COEFF_RAMP_SAMPLES = 16
        private const val INV_COEFF_RAMP_SAMPLES = 1f / COEFF_RAMP_SAMPLES
        private const val FILTER_SETTLE_DB = 0.005f
        private const val LN10_OVER_20 = 0.11512925464970229
        private const val BUTTERWORTH_Q = 0.7071067811865476
        private const val EQ_OVERALL_PRESENCE_LIFT_DB = 0.70f
        private const val EQ_BAND_Q = 2.0
        private const val EQ_42HZ_BAND_Q = 4.95
        private const val EQ_64HZ_BAND_Q = 5.45
        private val EQ_BAND_QS = doubleArrayOf(
            EQ_42HZ_BAND_Q, // 42 Hz: accurate, full low-end impact with negligible mid-bass skirt
            EQ_64HZ_BAND_Q, // 64 Hz: accurate punch isolated from 42 Hz and 80-160 Hz mid-bass
            EQ_BAND_Q,      // 128 Hz
            EQ_BAND_Q,      // 256 Hz
            EQ_BAND_Q,      // 512 Hz
            EQ_BAND_Q,      // 1 kHz
            EQ_BAND_Q,      // 2 kHz
            EQ_BAND_Q,      // 4 kHz
            EQ_BAND_Q,      // 8 kHz
            EQ_BAND_Q,      // 16 kHz
        )

        // 4th-order Butterworth section Q values: 1 / (2 * cos((2k + 1) * pi / 8))
        private val BUTTERWORTH_4_QS = doubleArrayOf(
            0.5411961001461970,
            1.3065629648763764,
        )

        // 8th-order Butterworth section Q values (for LR16 27 Hz subsonic crossover): 1 / (2 * cos((2k + 1) * pi / 16))
        private val BUTTERWORTH_8_QS = DoubleArray(4) { k ->
            1.0 / (2.0 * cos((2 * k + 1) * PI / 16.0))
        }

        // 20th-order Butterworth section Q values (for LR40 53.8 Hz sub crossover): 1 / (2 * cos((2k + 1) * pi / 40))
        private val BUTTERWORTH_20_QS = DoubleArray(10) { k ->
            1.0 / (2.0 * cos((2 * k + 1) * PI / 40.0))
        }

        // Strictly 27–53.8 Hz phase-exact LR40 (-240 dB/oct) sub-bass isolation + LR16 (-96 dB/oct) 27 Hz subsonic protection
        private const val SUBSONIC_CROSSOVER_HZ = 27.0
        private const val SUB_CROSSOVER_HZ = 53.8
        private const val SUB_32_BELL_HZ = 32.0
        private const val SUB_32_BELL_Q = 4.50
        private const val SUB_42_BELL_HZ = 42.0
        private const val SUB_42_BELL_Q = 5.00
        private const val SUB_52_BELL_HZ = 52.0
        private const val SUB_52_BELL_Q = 6.60

        // Split-band anti-pumping limiter crossover & ceilings
        private const val LOW_SPLIT_HZ = 115.0
        private const val EQ_HEADROOM_CEILING = 0.96f // Full headroom for dry + EQ without master limiter pumping
        private const val EQ_HIGH_BOOST_CEILING = 0.975f // High-band boost ceiling below master limiter
        private const val SUB_SAFE_CEILING = 0.975f // Full clean sub-bass headroom below 0.99 master limiter
        private const val TREBLE_SHELF_HZ = 5500.0
        private const val MASTER_LIMIT_CEILING = 0.99f
    }
}

/**
 * Thread-safe real-time AudioTrack preview player streaming a warm, click-free crossfaded
 * acoustic + sub-bass harmonic chord progression through [PlayFiDspProcessor].
 */
class PlayFiAudioEngine {
    val processor = PlayFiDspProcessor(SAMPLE_RATE.toFloat())

    @Volatile
    private var running = false
    @Volatile
    private var paused = false
    @Volatile
    private var targetOutputGain = 1f
    private var smoothOutputGain = 1f
    @Volatile
    private var activeTrack: AudioTrack? = null
    @Volatile
    private var rampGeneration = 0L
    @Volatile
    private var currentTrackVol = 0f
    @Volatile
    var underrunRecoveryCount: Int = 0
        private set
    private var worker: Thread? = null
    private var lastConfig: AudioFxConfig? = null
    private val pauseLock = java.util.concurrent.locks.ReentrantLock()
    private val pauseCondition = pauseLock.newCondition()

    fun applyConfig(config: AudioFxConfig) {
        if (lastConfig == config) return
        lastConfig = config
        processor.applyConfig(config)
    }

    fun setHeadphonesConnected(connected: Boolean) {
        processor.setHeadphonesConnected(connected)
    }

    fun setDucking(ducked: Boolean) {
        val next = if (ducked) 0.25f else 1f
        if (targetOutputGain == next) return
        targetOutputGain = next
    }

    fun setPlaying(play: Boolean) {
        if (play) startOrResume() else pause()
    }

    fun stopAndReset() {
        synchronized(this) {
            running = false
            paused = false
            rampGeneration++
            currentTrackVol = 0f
            runCatching {
                activeTrack?.setVolume(0f)
                activeTrack?.pause()
                activeTrack?.flush()
            }
            pauseLock.lock()
            try {
                pauseCondition.signalAll()
            } finally {
                pauseLock.unlock()
            }
        }
    }

    private fun startOrResume() {
        var prevToJoin: Thread? = null
        synchronized(this) {
            if (running && worker?.isAlive == true) {
                if (!paused) return
                val track = activeTrack
                val gen = ++rampGeneration
                paused = false
                pauseLock.lock()
                try {
                    pauseCondition.signalAll()
                } finally {
                    pauseLock.unlock()
                }
                if (track != null) {
                    val startVol = if (track.playState != AudioTrack.PLAYSTATE_PLAYING) 0f else currentTrackVol
                    runCatching {
                        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            currentTrackVol = 0f
                            track.setVolume(0f)
                            track.play()
                        }
                    }
                    PlayFiVolumeRampScheduler.scheduleRamp(
                        startGain = startVol,
                        targetGain = 1f,
                        durationMs = 24,
                        isStillValid = { gen == rampGeneration && running && !paused && activeTrack === track },
                        onStep = { vol ->
                            currentTrackVol = vol
                            runCatching { track.setVolume(vol) }
                        },
                    )
                }
                return
            }
            prevToJoin = worker?.takeIf { it.isAlive && it !== Thread.currentThread() }
        }
        // Wait briefly OUTSIDE `synchronized(this)` so runAudioLoop()'s finally block cannot deadlock on `this`.
        // Never block the Main/UI thread on audio thread teardown.
        if (prevToJoin != null && Looper.myLooper() != Looper.getMainLooper()) {
            try {
                prevToJoin.join(150L)
            } catch (_: InterruptedException) {
            }
        }
        synchronized(this) {
            if (running && worker?.isAlive == true) return
            running = true
            paused = false
            worker = Thread(
                { runAudioLoop() },
                "PlayFi-DSP-Audio",
            ).apply {
                priority = Thread.MAX_PRIORITY - 1
                isDaemon = true
                start()
            }
        }
    }

    @Synchronized
    private fun pause() {
        if (!running || paused) return
        paused = true
        val track = activeTrack
        val gen = ++rampGeneration
        val startVol = currentTrackVol
        pauseLock.lock()
        try {
            pauseCondition.signalAll()
        } finally {
            pauseLock.unlock()
        }
        if (track != null) {
            PlayFiVolumeRampScheduler.scheduleRamp(
                startGain = startVol,
                targetGain = 0f,
                durationMs = 14,
                isStillValid = { gen == rampGeneration && running && paused && activeTrack === track },
                onStep = { vol ->
                    currentTrackVol = vol
                    runCatching { track.setVolume(vol) }
                },
                onComplete = {
                    if (gen == rampGeneration && running && paused && activeTrack === track) {
                        currentTrackVol = 0f
                        runCatching {
                            track.setVolume(0f)
                            track.pause()
                        }
                    }
                },
            )
        }
    }

    private fun runAudioLoop() {
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        }
        val minBuf = try {
            AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        } catch (_: Throwable) {
            return
        }
        if (minBuf <= 0) return

        // Generous ~2000 ms jitter buffer (384 KB @ 48 kHz) absorbs multitasking CPU/GC stalls without underruns
        val targetBufBytes = max(minBuf * 8, SAMPLE_RATE * 8)

        val track = try {
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(targetBufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
            builder.build().also { built ->
                if (built.state != AudioTrack.STATE_INITIALIZED) {
                    runCatching { built.release() }
                    throw IllegalStateException("AudioTrack not initialized (state=${built.state})")
                }
                runCatching { built.setVolume(0f) }
            }
        } catch (_: Throwable) {
            running = false
            synchronized(this) {
                if (worker === Thread.currentThread()) {
                    worker = null
                }
            }
            return
        }
        activeTrack = track
        smoothOutputGain = targetOutputGain
        val startEnvelope = TransportFadeEnvelope(SAMPLE_RATE.toFloat(), fadeInMs = 20f, fadeOutMs = 12f)

        val floatBlock = FloatArray(BLOCK_FRAMES * 2)
        val pcmBlock = ShortArray(BLOCK_FRAMES * 2)

        // Warm chord progression including real sub/bass fundamentals (32-65 Hz)
        val chords = arrayOf(
            floatArrayOf(32.70f, 65.41f, 130.81f, 196.00f, 246.94f, 329.63f),
            floatArrayOf(55.00f, 110.00f, 164.81f, 220.00f, 261.63f, 329.63f),
            floatArrayOf(43.65f, 87.31f, 130.81f, 174.61f, 220.00f, 261.63f),
            floatArrayOf(49.00f, 98.00f, 146.83f, 196.00f, 246.94f, 329.63f),
        )
        val voiceWeights = floatArrayOf(0.11f, 0.13f, 0.13f, 0.11f, 0.09f, 0.08f)
        val voicePans = floatArrayOf(0f, 0f, -0.35f, 0.35f, -0.22f, 0.22f)
        val phasesA = DoubleArray(6)
        val phasesB = DoubleArray(6)
        var sampleCounter = 0L
        val samplesPerChord = SAMPLE_RATE * 3L
        val crossfadeSamples = SAMPLE_RATE / 8L // 125 ms smooth chord crossfade (zero click!)
        val twoPiOverSr = (2.0 * PI) / SAMPLE_RATE.toDouble()
        val twoPi = 2.0 * PI

        try {
            var started = false
            var prefillBytes = 0
            var lastUnderrunCount = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                runCatching { track.underrunCount }.getOrDefault(0)
            } else {
                0
            }
            var writeErrorStreak = 0
            while (running) {
                pauseLock.lock()
                try {
                    while (paused && running) {
                        try {
                            pauseCondition.await(80L, java.util.concurrent.TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                } finally {
                    pauseLock.unlock()
                }
                if (!running) break

                for (i in 0 until BLOCK_FRAMES) {
                    val chordIdx = ((sampleCounter / samplesPerChord) % chords.size).toInt()
                    val prevChordIdx = (chordIdx + chords.size - 1) % chords.size
                    val posSamples = sampleCounter % samplesPerChord

                    val curNotes = chords[chordIdx]
                    val prevNotes = chords[prevChordIdx]
                    val fadeIn = if (posSamples < crossfadeSamples) {
                        val t = posSamples.toFloat() / crossfadeSamples.toFloat()
                        0.5f - 0.5f * kotlin.math.cos(t * PI.toFloat())
                    } else {
                        1f
                    }
                    val fadeOut = 1f - fadeIn

                    var l = 0f
                    var r = 0f
                    for (n in curNotes.indices) {
                        phasesA[n] += twoPiOverSr * curNotes[n]
                        if (phasesA[n] >= twoPi) phasesA[n] -= twoPi
                        val sA = sin(phasesA[n]).toFloat()
                        val harmA = if (n >= 2) 0.24f * sin(phasesA[n] * 2.0).toFloat() + 0.07f * sin(phasesA[n] * 3.0).toFloat() else 0f
                        var voice = (sA + harmA) * voiceWeights[n] * fadeIn

                        if (fadeOut > 0.001f) {
                            phasesB[n] += twoPiOverSr * prevNotes[n]
                            if (phasesB[n] >= twoPi) phasesB[n] -= twoPi
                            val sB = sin(phasesB[n]).toFloat()
                            val harmB = if (n >= 2) 0.24f * sin(phasesB[n] * 2.0).toFloat() + 0.07f * sin(phasesB[n] * 3.0).toFloat() else 0f
                            voice += (sB + harmB) * voiceWeights[n] * fadeOut
                        }

                        val pan = voicePans[n]
                        l += voice * (1f - pan * 0.5f)
                        r += voice * (1f + pan * 0.5f)
                    }

                    // Keep prev-chord phase continuous at boundary
                    if (posSamples == samplesPerChord - 1L) {
                        for (n in phasesA.indices) {
                            phasesB[n] = phasesA[n]
                        }
                    }

                    floatBlock[i * 2] = l
                    floatBlock[i * 2 + 1] = r
                    sampleCounter++
                }

                processor.processBlock(floatBlock, BLOCK_FRAMES)

                if (started && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                    val underruns = runCatching { track.underrunCount }.getOrDefault(lastUnderrunCount)
                    if (underruns > lastUnderrunCount) {
                        lastUnderrunCount = underruns
                        underrunRecoveryCount++
                        startEnvelope.beginFadeIn()
                    }
                }

                val gTarget = targetOutputGain
                for (i in 0 until BLOCK_FRAMES) {
                    smoothOutputGain += (gTarget - smoothOutputGain) * 0.004f
                    val env = startEnvelope.nextGain()
                    val gain = smoothOutputGain * env
                    val base = i * 2
                    val lOut = (floatBlock[base] * gain).coerceIn(-1f, 1f)
                    val rOut = (floatBlock[base + 1] * gain).coerceIn(-1f, 1f)
                    pcmBlock[base] = (lOut * 32767f).toInt().coerceIn(-32767, 32767).toShort()
                    pcmBlock[base + 1] = (rOut * 32767f).toInt().coerceIn(-32767, 32767).toShort()
                }

                var written = 0
                var zeroWriteStreak = 0
                while (written < pcmBlock.size && running) {
                    if (paused) {
                        zeroWriteStreak = 0
                        pauseLock.lock()
                        try {
                            while (paused && running) {
                                try {
                                    pauseCondition.await(80L, java.util.concurrent.TimeUnit.MILLISECONDS)
                                } catch (_: InterruptedException) {
                                    break
                                }
                            }
                        } finally {
                            pauseLock.unlock()
                        }
                        continue
                    }
                    val res = try {
                        track.write(
                            pcmBlock,
                            written,
                            pcmBlock.size - written,
                            AudioTrack.WRITE_NON_BLOCKING,
                        )
                    } catch (_: IllegalStateException) {
                        AudioTrack.ERROR_DEAD_OBJECT
                    }
                    if (res == AudioTrack.ERROR_DEAD_OBJECT) {
                        running = false
                        break
                    }
                    if (res < 0) {
                        zeroWriteStreak = 0
                        writeErrorStreak++
                        try {
                            Thread.sleep(5L)
                        } catch (_: InterruptedException) {
                            break
                        }
                        if (writeErrorStreak >= 10) {
                            running = false
                            break
                        }
                        continue
                    }
                    writeErrorStreak = 0
                    if (res == 0) {
                        if (!started && running && !paused && prefillBytes > 0) {
                            val gen = ++rampGeneration
                            currentTrackVol = 0f
                            val playOk = runCatching {
                                track.setVolume(0f)
                                track.play()
                                true
                            }.getOrDefault(false)
                            if (playOk) {
                                started = true
                                PlayFiVolumeRampScheduler.scheduleRamp(
                                    startGain = 0f,
                                    targetGain = 1f,
                                    durationMs = 24,
                                    isStillValid = { gen == rampGeneration && running && !paused && activeTrack === track },
                                    onStep = { vol ->
                                        currentTrackVol = vol
                                        runCatching { track.setVolume(vol) }
                                    },
                                )
                                zeroWriteStreak = 0
                                continue
                            }
                        } else if (started && running && !paused) {
                            zeroWriteStreak++
                            if (zeroWriteStreak % 5 == 0) {
                                val st = runCatching { track.state }.getOrDefault(AudioTrack.STATE_UNINITIALIZED)
                                val ps = runCatching { track.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED)
                                if (st != AudioTrack.STATE_INITIALIZED) {
                                    running = false
                                    break
                                } else if (ps != AudioTrack.PLAYSTATE_PLAYING) {
                                    val gen = ++rampGeneration
                                    currentTrackVol = 0f
                                    val playOk = runCatching {
                                        track.setVolume(0f)
                                        track.play()
                                        true
                                    }.getOrDefault(false)
                                    if (playOk) {
                                        PlayFiVolumeRampScheduler.scheduleRamp(
                                            startGain = 0f,
                                            targetGain = 1f,
                                            durationMs = 24,
                                            isStillValid = { gen == rampGeneration && running && !paused && activeTrack === track },
                                            onStep = { vol ->
                                                currentTrackVol = vol
                                                runCatching { track.setVolume(vol) }
                                            },
                                        )
                                        zeroWriteStreak = 0
                                        continue
                                    }
                                }
                            }
                        }
                        pauseLock.lock()
                        try {
                            if (!paused && running) {
                                try {
                                    pauseCondition.await(10L, java.util.concurrent.TimeUnit.MILLISECONDS)
                                } catch (_: InterruptedException) {
                                    break
                                }
                            }
                        } finally {
                            pauseLock.unlock()
                        }
                    } else {
                        zeroWriteStreak = 0
                        written += res
                    }
                }
                if (!started && running && !paused) {
                    prefillBytes += written * 2
                    val prefillThreshold = (targetBufBytes / 3).coerceAtLeast(BLOCK_FRAMES * 4 * 4)
                        .coerceAtMost((targetBufBytes * 2) / 3)
                    if (prefillBytes >= prefillThreshold) {
                        val gen = ++rampGeneration
                        currentTrackVol = 0f
                        val playOk = runCatching {
                            track.setVolume(0f)
                            track.play()
                            true
                        }.getOrDefault(false)
                        if (playOk) {
                            started = true
                            PlayFiVolumeRampScheduler.scheduleRamp(
                                startGain = 0f,
                                targetGain = 1f,
                                durationMs = 24,
                                isStillValid = { gen == rampGeneration && running && !paused && activeTrack === track },
                                onStep = { vol ->
                                    currentTrackVol = vol
                                    runCatching { track.setVolume(vol) }
                                },
                            )
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Safe cleanup if device/emulator suspends audio output
        } finally {
            if (activeTrack === track) {
                activeTrack = null
            }
            try {
                track.setVolume(0f)
                track.pause()
                track.flush()
                track.release()
            } catch (_: Throwable) {
            }
            synchronized(this) {
                if (worker === Thread.currentThread()) {
                    worker = null
                }
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val BLOCK_FRAMES = 1024
    }
}

/**
 * Zero-allocation double-precision mono Cytomic Trapezoidal-Integrated State Variable Filter (TPT SVF).
 * Unconditionally stable down to 15 Hz even at 192 kHz sample rates.
 */
private class MonoTptSvf {
    private var a1 = 0.0
    private var a2 = 0.0
    private var a3 = 0.0
    private var m0 = 1.0
    private var m1 = 0.0
    private var m2 = 0.0
    private var ic1 = 0.0
    private var ic2 = 0.0

    fun setLowPass(sampleRate: Double, freqHz: Double, q: Double) {
        val f = freqHz.coerceIn(10.0, sampleRate * 0.45)
        val g = tan(PI * f / sampleRate)
        val k = 1.0 / q.coerceAtLeast(0.1)
        a1 = 1.0 / (1.0 + g * (g + k))
        a2 = g * a1
        a3 = g * a2
        m0 = 0.0
        m1 = 0.0
        m2 = 1.0
    }

    fun setHighPass(sampleRate: Double, freqHz: Double, q: Double) {
        val f = freqHz.coerceIn(10.0, sampleRate * 0.45)
        val g = tan(PI * f / sampleRate)
        val k = 1.0 / q.coerceAtLeast(0.1)
        a1 = 1.0 / (1.0 + g * (g + k))
        a2 = g * a1
        a3 = g * a2
        m0 = 1.0
        m1 = -k
        m2 = -1.0
    }

    fun setBell(sampleRate: Double, freqHz: Double, q: Double, gainDb: Double) {
        val f = freqHz.coerceIn(15.0, sampleRate * 0.45)
        val a = 10.0.pow(gainDb / 40.0)
        val g = tan(PI * f / sampleRate)
        val k = 1.0 / (q.coerceAtLeast(0.1) * a)
        a1 = 1.0 / (1.0 + g * (g + k))
        a2 = g * a1
        a3 = g * a2
        m0 = 1.0
        m1 = k * (a * a - 1.0)
        m2 = 0.0
    }

    fun reset() {
        ic1 = 0.0
        ic2 = 0.0
    }

    fun flushDenormals() {
        if (!ic1.isFinite() || abs(ic1) < 1e-18) ic1 = 0.0
        if (!ic2.isFinite() || abs(ic2) < 1e-18) ic2 = 0.0
    }

    fun process(x: Double): Double {
        val v3 = x - ic2
        val v1 = a1 * ic1 + a2 * v3
        val v2 = ic2 + a2 * ic1 + a3 * v3
        ic1 = 2.0 * v1 - ic1
        ic2 = 2.0 * v2 - ic2
        return m0 * x + m1 * v1 + m2 * v2
    }
}

/**
 * Zero-allocation double-precision stereo Cytomic TPT SVF.
 * Writes outputs to [outL] and [outR] to avoid per-sample heap allocations.
 */
private class StereoTptSvf {
    private var a1 = 0.0
    private var a2 = 0.0
    private var a3 = 0.0
    private var m0 = 1.0
    private var m1 = 0.0
    private var m2 = 0.0

    // Per-sample linear coefficient ramp state (zero zippering during EQ/Sub/Treble slider drags)
    private var da1 = 0.0
    private var da2 = 0.0
    private var da3 = 0.0
    private var dm0 = 0.0
    private var dm1 = 0.0
    private var dm2 = 0.0
    private var ta1 = 0.0
    private var ta2 = 0.0
    private var ta3 = 0.0
    private var tm0 = 1.0
    private var tm1 = 0.0
    private var tm2 = 0.0
    private var rampRemaining = 0

    private var ic1L = 0.0
    private var ic2L = 0.0
    private var ic1R = 0.0
    private var ic2R = 0.0

    var outL = 0.0
    var outR = 0.0

    fun isRamping(): Boolean = rampRemaining > 0

    fun isNearlySilent(): Boolean = abs(ic1L) + abs(ic2L) + abs(ic1R) + abs(ic2R) < 1e-5

    fun stateMagnitude(): Double = abs(ic1L) + abs(ic2L) + abs(ic1R) + abs(ic2R)

    fun stepCoeffRamp() {
        val rem = rampRemaining
        if (rem <= 0) return
        if (rem == 1) {
            a1 = ta1; a2 = ta2; a3 = ta3
            m0 = tm0; m1 = tm1; m2 = tm2
            da1 = 0.0; da2 = 0.0; da3 = 0.0
            dm0 = 0.0; dm1 = 0.0; dm2 = 0.0
            rampRemaining = 0
        } else {
            a1 += da1; a2 += da2; a3 += da3
            m0 += dm0; m1 += dm1; m2 += dm2
            rampRemaining = rem - 1
        }
    }

    private fun startRampTo(na1: Double, na2: Double, na3: Double, nm0: Double, nm1: Double, nm2: Double, samples: Int) {
        if (samples <= 1) {
            a1 = na1; a2 = na2; a3 = na3
            m0 = nm0; m1 = nm1; m2 = nm2
            ta1 = na1; ta2 = na2; ta3 = na3
            tm0 = nm0; tm1 = nm1; tm2 = nm2
            da1 = 0.0; da2 = 0.0; da3 = 0.0
            dm0 = 0.0; dm1 = 0.0; dm2 = 0.0
            rampRemaining = 0
            return
        }
        val inv = 1.0 / samples.toDouble()
        ta1 = na1; ta2 = na2; ta3 = na3
        tm0 = nm0; tm1 = nm1; tm2 = nm2
        da1 = (na1 - a1) * inv
        da2 = (na2 - a2) * inv
        da3 = (na3 - a3) * inv
        dm0 = (nm0 - m0) * inv
        dm1 = (nm1 - m1) * inv
        dm2 = (nm2 - m2) * inv
        rampRemaining = samples
    }

    fun setBell(sampleRate: Double, freqHz: Double, q: Double, gainDb: Double) {
        val f = freqHz.coerceIn(15.0, sampleRate * 0.45)
        setBellPrecomputed(tan(PI * f / sampleRate), q, gainDb)
    }

    fun setBellPrecomputed(g: Double, q: Double, gainDb: Double) {
        val a = exp(gainDb * LN10_OVER_40)
        val k = 1.0 / (q.coerceAtLeast(0.1) * a)
        val na1 = 1.0 / (1.0 + g * (g + k))
        val na2 = g * na1
        val na3 = g * na2
        startRampTo(na1, na2, na3, 1.0, k * (a * a - 1.0), 0.0, 0)
    }

    fun setBellPrecomputedRamped(g: Double, q: Double, gainDb: Double, samples: Int) {
        val a = exp(gainDb * LN10_OVER_40)
        val k = 1.0 / (q.coerceAtLeast(0.1) * a)
        val na1 = 1.0 / (1.0 + g * (g + k))
        val na2 = g * na1
        val na3 = g * na2
        startRampTo(na1, na2, na3, 1.0, k * (a * a - 1.0), 0.0, samples)
    }

    fun setHighShelf(sampleRate: Double, freqHz: Double, q: Double, gainDb: Double) {
        val f = freqHz.coerceIn(100.0, sampleRate * 0.45)
        setHighShelfPrecomputed(tan(PI * f / sampleRate), q, gainDb)
    }

    fun setHighShelfPrecomputed(tanPiFOverSr: Double, q: Double, gainDb: Double) {
        val a = exp(gainDb * LN10_OVER_40)
        val g = (tanPiFOverSr * sqrt(a)).coerceIn(1e-5, 100.0)
        val k = 1.0 / q.coerceAtLeast(0.1)
        val na1 = 1.0 / (1.0 + g * (g + k))
        val na2 = g * na1
        val na3 = g * na2
        startRampTo(na1, na2, na3, a * a, k * (1.0 - a) * a, 1.0 - a * a, 0)
    }

    fun setHighShelfPrecomputedRamped(tanPiFOverSr: Double, q: Double, gainDb: Double, samples: Int) {
        val a = exp(gainDb * LN10_OVER_40)
        val g = (tanPiFOverSr * sqrt(a)).coerceIn(1e-5, 100.0)
        val k = 1.0 / q.coerceAtLeast(0.1)
        val na1 = 1.0 / (1.0 + g * (g + k))
        val na2 = g * na1
        val na3 = g * na2
        startRampTo(na1, na2, na3, a * a, k * (1.0 - a) * a, 1.0 - a * a, samples)
    }

    fun setLowPass(sampleRate: Double, freqHz: Double, q: Double) {
        val f = freqHz.coerceIn(10.0, sampleRate * 0.45)
        val g = tan(PI * f / sampleRate)
        val k = 1.0 / q.coerceAtLeast(0.1)
        val na1 = 1.0 / (1.0 + g * (g + k))
        val na2 = g * na1
        val na3 = g * na2
        startRampTo(na1, na2, na3, 0.0, 0.0, 1.0, 0)
    }

    fun setHighPass(sampleRate: Double, freqHz: Double, q: Double) {
        val f = freqHz.coerceIn(10.0, sampleRate * 0.45)
        val g = tan(PI * f / sampleRate)
        val k = 1.0 / q.coerceAtLeast(0.1)
        val na1 = 1.0 / (1.0 + g * (g + k))
        val na2 = g * na1
        val na3 = g * na2
        startRampTo(na1, na2, na3, 1.0, -k, -1.0, 0)
    }

    /**
     * Exact 2nd-order all-pass matching LR4 (LP4 + HP4) phase response at unity gain everywhere.
     */
    fun setAllPass2(sampleRate: Double, freqHz: Double, q: Double) {
        val f = freqHz.coerceIn(10.0, sampleRate * 0.45)
        val g = tan(PI * f / sampleRate)
        val k = 1.0 / q.coerceAtLeast(0.1)
        val na1 = 1.0 / (1.0 + g * (g + k))
        val na2 = g * na1
        val na3 = g * na2
        startRampTo(na1, na2, na3, 1.0, -2.0 * k, 0.0, 0)
    }

    fun reset() {
        ic1L = 0.0
        ic2L = 0.0
        ic1R = 0.0
        ic2R = 0.0
        outL = 0.0
        outR = 0.0
        // Preserve target coefficients while clearing transient ramp delta
        if (rampRemaining > 0) {
            a1 = ta1; a2 = ta2; a3 = ta3
            m0 = tm0; m1 = tm1; m2 = tm2
            da1 = 0.0; da2 = 0.0; da3 = 0.0
            dm0 = 0.0; dm1 = 0.0; dm2 = 0.0
            rampRemaining = 0
        }
    }

    fun flushDenormals() {
        if (!ic1L.isFinite() || abs(ic1L) < 1e-18) ic1L = 0.0
        if (!ic2L.isFinite() || abs(ic2L) < 1e-18) ic2L = 0.0
        if (!ic1R.isFinite() || abs(ic1R) < 1e-18) ic1R = 0.0
        if (!ic2R.isFinite() || abs(ic2R) < 1e-18) ic2R = 0.0
    }

    fun process(inL: Double, inR: Double) {
        val v3L = inL - ic2L
        val v1L = a1 * ic1L + a2 * v3L
        val v2L = ic2L + a2 * ic1L + a3 * v3L
        ic1L = 2.0 * v1L - ic1L
        ic2L = 2.0 * v2L - ic2L
        outL = m0 * inL + m1 * v1L + m2 * v2L

        val v3R = inR - ic2R
        val v1R = a1 * ic1R + a2 * v3R
        val v2R = ic2R + a2 * ic1R + a3 * v3R
        ic1R = 2.0 * v1R - ic1R
        ic2R = 2.0 * v2R - ic2R
        outR = m0 * inR + m1 * v1R + m2 * v2R
    }

    /**
     * Register-hoisted in-place low-pass block processor (m0=0, m1=0, m2=1 -> out=v2).
     */
    fun processLowPassBlock(bufL: DoubleArray, bufR: DoubleArray, count: Int) {
        val la1 = a1; val la2 = a2; val la3 = a3
        var s1L = ic1L; var s2L = ic2L
        var s1R = ic1R; var s2R = ic2R
        for (i in 0 until count) {
            val v3L = bufL[i] - s2L
            val v1L = la1 * s1L + la2 * v3L
            val v2L = s2L + la2 * s1L + la3 * v3L
            s1L = 2.0 * v1L - s1L
            s2L = 2.0 * v2L - s2L
            bufL[i] = v2L

            val v3R = bufR[i] - s2R
            val v1R = la1 * s1R + la2 * v3R
            val v2R = s2R + la2 * s1R + la3 * v3R
            s1R = 2.0 * v1R - s1R
            s2R = 2.0 * v2R - s2R
            bufR[i] = v2R
        }
        ic1L = s1L; ic2L = s2L
        ic1R = s1R; ic2R = s2R
    }

    /**
     * Register-hoisted in-place high-pass block processor (m0=1, m1=-k, m2=-1 -> out=x + m1*v1 - v2).
     */
    fun processHighPassBlock(bufL: DoubleArray, bufR: DoubleArray, count: Int) {
        val la1 = a1; val la2 = a2; val la3 = a3; val lm1 = m1
        var s1L = ic1L; var s2L = ic2L
        var s1R = ic1R; var s2R = ic2R
        for (i in 0 until count) {
            val xL = bufL[i]
            val v3L = xL - s2L
            val v1L = la1 * s1L + la2 * v3L
            val v2L = s2L + la2 * s1L + la3 * v3L
            s1L = 2.0 * v1L - s1L
            s2L = 2.0 * v2L - s2L
            bufL[i] = xL + lm1 * v1L - v2L

            val xR = bufR[i]
            val v3R = xR - s2R
            val v1R = la1 * s1R + la2 * v3R
            val v2R = s2R + la2 * s1R + la3 * v3R
            s1R = 2.0 * v1R - s1R
            s2R = 2.0 * v2R - s2R
            bufR[i] = xR + lm1 * v1R - v2R
        }
        ic1L = s1L; ic2L = s2L
        ic1R = s1R; ic2R = s2R
    }

    /**
     * Register-hoisted in-place peaking-bell block processor (m0=1, m2=0 -> out=x + m1*v1).
     */
    fun processBellBlock(bufL: DoubleArray, bufR: DoubleArray, count: Int) {
        val la1 = a1; val la2 = a2; val la3 = a3; val lm1 = m1
        var s1L = ic1L; var s2L = ic2L
        var s1R = ic1R; var s2R = ic2R
        for (i in 0 until count) {
            val xL = bufL[i]
            val v3L = xL - s2L
            val v1L = la1 * s1L + la2 * v3L
            val v2L = s2L + la2 * s1L + la3 * v3L
            s1L = 2.0 * v1L - s1L
            s2L = 2.0 * v2L - s2L
            bufL[i] = xL + lm1 * v1L

            val xR = bufR[i]
            val v3R = xR - s2R
            val v1R = la1 * s1R + la2 * v3R
            val v2R = s2R + la2 * s1R + la3 * v3R
            s1R = 2.0 * v1R - s1R
            s2R = 2.0 * v2R - s2R
            bufR[i] = xR + lm1 * v1R
        }
        ic1L = s1L; ic2L = s2L
        ic1R = s1R; ic2R = s2R
    }

    /**
     * Register-hoisted in-place peaking-bell sub-block processor supporting per-sample linear
     * coefficient ramping across [start] until `[start] + [count]` with zero heap round-trips.
     */
    fun processBellBlockRamped(bufL: DoubleArray, bufR: DoubleArray, start: Int, count: Int) {
        val end = start + count
        var rem = rampRemaining
        var la1 = a1; var la2 = a2; var la3 = a3; var lm1 = m1
        var s1L = ic1L; var s2L = ic2L
        var s1R = ic1R; var s2R = ic2R
        if (rem <= 0) {
            for (i in start until end) {
                val xL = bufL[i]
                val v3L = xL - s2L
                val v1L = la1 * s1L + la2 * v3L
                val v2L = s2L + la2 * s1L + la3 * v3L
                s1L = 2.0 * v1L - s1L
                s2L = 2.0 * v2L - s2L
                bufL[i] = xL + lm1 * v1L

                val xR = bufR[i]
                val v3R = xR - s2R
                val v1R = la1 * s1R + la2 * v3R
                val v2R = s2R + la2 * s1R + la3 * v3R
                s1R = 2.0 * v1R - s1R
                s2R = 2.0 * v2R - s2R
                bufR[i] = xR + lm1 * v1R
            }
            ic1L = s1L; ic2L = s2L
            ic1R = s1R; ic2R = s2R
            return
        }
        val lda1 = da1; val lda2 = da2; val lda3 = da3; val ldm1 = dm1
        for (i in start until end) {
            if (rem > 0) {
                if (rem == 1) {
                    la1 = ta1; la2 = ta2; la3 = ta3
                    m0 = tm0; lm1 = tm1; m2 = tm2
                    da1 = 0.0; da2 = 0.0; da3 = 0.0
                    dm0 = 0.0; dm1 = 0.0; dm2 = 0.0
                    rem = 0
                } else {
                    la1 += lda1; la2 += lda2; la3 += lda3
                    lm1 += ldm1
                    rem--
                }
            }
            val xL = bufL[i]
            val v3L = xL - s2L
            val v1L = la1 * s1L + la2 * v3L
            val v2L = s2L + la2 * s1L + la3 * v3L
            s1L = 2.0 * v1L - s1L
            s2L = 2.0 * v2L - s2L
            bufL[i] = xL + lm1 * v1L

            val xR = bufR[i]
            val v3R = xR - s2R
            val v1R = la1 * s1R + la2 * v3R
            val v2R = s2R + la2 * s1R + la3 * v3R
            s1R = 2.0 * v1R - s1R
            s2R = 2.0 * v2R - s2R
            bufR[i] = xR + lm1 * v1R
        }
        a1 = la1; a2 = la2; a3 = la3; m1 = lm1
        if (rem > 0) {
            m0 += dm0 * count; m2 += dm2 * count
        }
        rampRemaining = rem
        ic1L = s1L; ic2L = s2L
        ic1R = s1R; ic2R = s2R
    }

    /**
     * Register-hoisted in-place high-shelf block processor.
     */
    fun processHighShelfBlock(bufL: DoubleArray, bufR: DoubleArray, count: Int) {
        val la1 = a1; val la2 = a2; val la3 = a3
        val lm0 = m0; val lm1 = m1; val lm2 = m2
        var s1L = ic1L; var s2L = ic2L
        var s1R = ic1R; var s2R = ic2R
        for (i in 0 until count) {
            val xL = bufL[i]
            val v3L = xL - s2L
            val v1L = la1 * s1L + la2 * v3L
            val v2L = s2L + la2 * s1L + la3 * v3L
            s1L = 2.0 * v1L - s1L
            s2L = 2.0 * v2L - s2L
            bufL[i] = lm0 * xL + lm1 * v1L + lm2 * v2L

            val xR = bufR[i]
            val v3R = xR - s2R
            val v1R = la1 * s1R + la2 * v3R
            val v2R = s2R + la2 * s1R + la3 * v3R
            s1R = 2.0 * v1R - s1R
            s2R = 2.0 * v2R - s2R
            bufR[i] = lm0 * xR + lm1 * v1R + lm2 * v2R
        }
        ic1L = s1L; ic2L = s2L
        ic1R = s1R; ic2R = s2R
    }

    /**
     * Register-hoisted in-place high-shelf sub-block processor supporting per-sample linear
     * coefficient ramping across [start] until `[start] + [count]`.
     */
    fun processHighShelfBlockRamped(bufL: DoubleArray, bufR: DoubleArray, start: Int, count: Int) {
        val end = start + count
        var rem = rampRemaining
        var la1 = a1; var la2 = a2; var la3 = a3
        var lm0 = m0; var lm1 = m1; var lm2 = m2
        var s1L = ic1L; var s2L = ic2L
        var s1R = ic1R; var s2R = ic2R
        if (rem <= 0) {
            for (i in start until end) {
                val xL = bufL[i]
                val v3L = xL - s2L
                val v1L = la1 * s1L + la2 * v3L
                val v2L = s2L + la2 * s1L + la3 * v3L
                s1L = 2.0 * v1L - s1L
                s2L = 2.0 * v2L - s2L
                bufL[i] = lm0 * xL + lm1 * v1L + lm2 * v2L

                val xR = bufR[i]
                val v3R = xR - s2R
                val v1R = la1 * s1R + la2 * v3R
                val v2R = s2R + la2 * s1R + la3 * v3R
                s1R = 2.0 * v1R - s1R
                s2R = 2.0 * v2R - s2R
                bufR[i] = lm0 * xR + lm1 * v1R + lm2 * v2R
            }
            ic1L = s1L; ic2L = s2L
            ic1R = s1R; ic2R = s2R
            return
        }
        val lda1 = da1; val lda2 = da2; val lda3 = da3
        val ldm0 = dm0; val ldm1 = dm1; val ldm2 = dm2
        for (i in start until end) {
            if (rem > 0) {
                if (rem == 1) {
                    la1 = ta1; la2 = ta2; la3 = ta3
                    lm0 = tm0; lm1 = tm1; lm2 = tm2
                    da1 = 0.0; da2 = 0.0; da3 = 0.0
                    dm0 = 0.0; dm1 = 0.0; dm2 = 0.0
                    rem = 0
                } else {
                    la1 += lda1; la2 += lda2; la3 += lda3
                    lm0 += ldm0; lm1 += ldm1; lm2 += ldm2
                    rem--
                }
            }
            val xL = bufL[i]
            val v3L = xL - s2L
            val v1L = la1 * s1L + la2 * v3L
            val v2L = s2L + la2 * s1L + la3 * v3L
            s1L = 2.0 * v1L - s1L
            s2L = 2.0 * v2L - s2L
            bufL[i] = lm0 * xL + lm1 * v1L + lm2 * v2L

            val xR = bufR[i]
            val v3R = xR - s2R
            val v1R = la1 * s1R + la2 * v3R
            val v2R = s2R + la2 * s1R + la3 * v3R
            s1R = 2.0 * v1R - s1R
            s2R = 2.0 * v2R - s2R
            bufR[i] = lm0 * xR + lm1 * v1R + lm2 * v2R
        }
        a1 = la1; a2 = la2; a3 = la3
        m0 = lm0; m1 = lm1; m2 = lm2
        rampRemaining = rem
        ic1L = s1L; ic2L = s2L
        ic1R = s1R; ic2R = s2R
    }

    companion object {
        private const val LN10_OVER_40 = 0.057564627324851145
    }
}

private fun solveBoostGainLimit(drySum: Float, boost: Float, ceiling: Float): Float {
    if (ceiling <= 0f || abs(boost) < 1e-6f) return 1f
    val sum = drySum + boost
    if (abs(sum) <= ceiling) return 1f
    return if (sum > ceiling) {
        if (boost > 0f) ((ceiling - drySum) / boost).coerceIn(0f, 1f) else 1f
    } else {
        if (boost < 0f) ((-ceiling - drySum) / boost).coerceIn(0f, 1f) else 1f
    }
}

/**
 * Zero-allocation lookahead hold-release gain tracker that attenuates only positive EQ boost
 * overshoot with an L-sample boxcar smoother (zero overshoot, zero master-bus pumping).
 */
private class LookaheadMinGainTracker(
    sampleRate: Float,
    lookaheadSamples: Int,
    holdMs: Float,
    releaseMs: Float,
    slowAttackMs: Float = 95f,
    slowReleaseDbPerSec: Float = 3.0f,
) {
    private val size = lookaheadSamples.coerceAtLeast(8)
    private val invSize = 1.0 / size.toDouble()
    private val dequeIdx = LongArray(size)
    private val dequeVal = FloatArray(size)
    private var dequeHead = 0
    private var dequeTail = 0
    private var dequeCount = 0
    private var sampleTick = 0L

    private val maBuf = FloatArray(size) { 1f }
    private var maIdx = 0
    private var maSum = size.toDouble()
    private var maDriftCounter = 0

    private val holdSamples = (sampleRate * holdMs * 0.001f).toInt().coerceAtLeast(1)
    private val releaseCoef =
        (1.0 - exp(-1.0 / (sampleRate.toDouble() * (releaseMs * 0.001)))).toFloat().coerceIn(0.00002f, 0.02f)
    private val slowAttackCoef =
        (1.0 - exp(-1.0 / (sampleRate.toDouble() * (slowAttackMs * 0.001)))).toFloat().coerceIn(0.00002f, 0.02f)
    private val slowReleaseMul =
        exp((slowReleaseDbPerSec.toDouble() * 0.11512925464970229) / sampleRate.toDouble())
            .toFloat()
            .coerceIn(1.000001f, 1.001f)

    private var heldGain = 1f
    private var slowGain = 1f
    private var holdCounter = 0
    private var maIdleCounter = size

    fun currentHeldGain(): Float = heldGain

    fun isSettled(): Boolean =
        dequeCount == 0 && holdCounter == 0 && heldGain >= 1f && slowGain >= 1f && maIdleCounter >= size

    fun reset() {
        dequeHead = 0
        dequeTail = 0
        dequeCount = 0
        sampleTick = 0L
        maBuf.fill(1f)
        maIdx = 0
        maSum = size.toDouble()
        maDriftCounter = 0
        heldGain = 1f
        slowGain = 1f
        holdCounter = 0
        maIdleCounter = size
    }

    fun step(reqGain: Float): Float {
        val safeReq = if (reqGain.isFinite()) reqGain.coerceIn(0f, 1f) else 1f
        val tick = sampleTick++

        if (safeReq >= 1f && isSettled()) {
            return 1f
        }

        while (dequeCount > 0 && tick - dequeIdx[dequeHead] >= size) {
            dequeHead++
            if (dequeHead >= size) dequeHead = 0
            dequeCount--
        }

        if (safeReq < 1f) {
            while (dequeCount > 0) {
                val last = if (dequeTail == 0) size - 1 else dequeTail - 1
                if (dequeVal[last] >= safeReq) {
                    dequeTail = last
                    dequeCount--
                } else {
                    break
                }
            }
            dequeIdx[dequeTail] = tick
            dequeVal[dequeTail] = safeReq
            dequeTail++
            if (dequeTail >= size) dequeTail = 0
            dequeCount++
        }

        val windowReq = if (dequeCount > 0) dequeVal[dequeHead] else 1f

        if (windowReq < heldGain) {
            heldGain = windowReq
            holdCounter = holdSamples
            maIdleCounter = 0
        } else if (holdCounter > 0) {
            holdCounter--
            maIdleCounter = 0
        } else {
            if (slowGain < windowReq) {
                if (heldGain < slowGain) {
                    heldGain += (slowGain - heldGain) * releaseCoef
                } else {
                    val next = if (heldGain < 0.005f) {
                        max(heldGain * slowReleaseMul, heldGain + 5e-6f)
                    } else {
                        heldGain * slowReleaseMul
                    }
                    heldGain = if (next < windowReq) next else windowReq
                }
            } else {
                heldGain += (windowReq - heldGain) * releaseCoef
            }
            if (heldGain > 0.9999f) {
                heldGain = 1f
                if (maIdleCounter < size) maIdleCounter++
            } else {
                maIdleCounter = 0
            }
        }

        if (holdCounter > 0) {
            if (heldGain < slowGain) {
                slowGain += (heldGain - slowGain) * slowAttackCoef
            }
        } else if (windowReq < slowGain) {
            slowGain += (windowReq - slowGain) * slowAttackCoef
        } else {
            val nextSlow = if (slowGain < 0.005f) {
                max(slowGain * slowReleaseMul, slowGain + 5e-6f)
            } else {
                slowGain * slowReleaseMul
            }
            slowGain = if (nextSlow < windowReq) nextSlow else windowReq
            if (slowGain > 0.9999f) slowGain = 1f
        }

        maSum += heldGain.toDouble() - maBuf[maIdx].toDouble()
        maBuf[maIdx] = heldGain
        maIdx++
        if (maIdx >= size) maIdx = 0
        if ((++maDriftCounter and 4095) == 0) {
            var exact = 0.0
            for (k in 0 until size) exact += maBuf[k].toDouble()
            maSum = exact
        }
        var gain = (maSum * invSize).toFloat()
        if (gain > 0.9999f) gain = 1f
        else if (gain < 0f) gain = 0f
        return gain
    }
}

/**
 * Exact fixed-frame stereo delay buffer for phase-aligned split-band lookahead recombination,
 * with isolated lookahead limiting on positive EQ boosts so unboosted bands remain untouched.
 */
private class StereoDelayBuffer(
    sampleRate: Float,
    delaySamples: Int,
) {
    private val size = delaySamples.coerceAtLeast(1)
    private val bufL = FloatArray(size)
    private val bufR = FloatArray(size)
    private val boostBufL = FloatArray(size)
    private val boostBufR = FloatArray(size)
    private var idx = 0
    private var boostPipeZeroCounter = size

    private val boostTracker = LookaheadMinGainTracker(
        sampleRate = sampleRate,
        lookaheadSamples = size,
        holdMs = 60f,
        releaseMs = 190f,
        slowAttackMs = 75f,
        slowReleaseDbPerSec = 6.0f,
    )

    var outL = 0f
    var outR = 0f

    fun currentBoostHeldGain(): Float = boostTracker.currentHeldGain()

    fun isBoostTrackerSettled(): Boolean = boostPipeZeroCounter >= size && boostTracker.isSettled()

    fun resetBoostTracker() {
        boostBufL.fill(0f)
        boostBufR.fill(0f)
        boostPipeZeroCounter = size
        boostTracker.reset()
    }

    fun reset() {
        bufL.fill(0f)
        bufR.fill(0f)
        boostBufL.fill(0f)
        boostBufR.fill(0f)
        idx = 0
        boostPipeZeroCounter = size
        boostTracker.reset()
        outL = 0f
        outR = 0f
    }

    fun process(inL: Float, inR: Float) {
        if (isBoostTrackerSettled()) {
            outL = bufL[idx]
            outR = bufR[idx]
            bufL[idx] = inL
            bufR[idx] = inR
            idx++
            if (idx >= size) idx = 0
        } else {
            processWithBoost(
                dryL = inL,
                dryR = inR,
                boostL = 0f,
                boostR = 0f,
                otherPreviewL = 0f,
                otherPreviewR = 0f,
                boostHeadroomCeiling = 0f,
            )
        }
    }

    fun processWithBoost(
        dryL: Float,
        dryR: Float,
        boostL: Float,
        boostR: Float,
        otherPreviewL: Float,
        otherPreviewR: Float,
        boostHeadroomCeiling: Float,
    ) {
        val safeDryL = if (dryL.isFinite()) dryL else 0f
        val safeDryR = if (dryR.isFinite()) dryR else 0f
        val safeBstL = if (boostL.isFinite()) boostL else 0f
        val safeBstR = if (boostR.isFinite()) boostR else 0f
        val safeOtherL = if (otherPreviewL.isFinite()) otherPreviewL else 0f
        val safeOtherR = if (otherPreviewR.isFinite()) otherPreviewR else 0f

        if (abs(safeBstL) < 1e-7f && abs(safeBstR) < 1e-7f) {
            if (boostPipeZeroCounter < size) boostPipeZeroCounter++
        } else {
            boostPipeZeroCounter = 0
        }

        val reqBoost = if (boostHeadroomCeiling > 0f) {
            min(
                solveBoostGainLimit(safeDryL + safeOtherL, safeBstL, boostHeadroomCeiling),
                solveBoostGainLimit(safeDryR + safeOtherR, safeBstR, boostHeadroomCeiling),
            )
        } else {
            1f
        }
        val bGain = boostTracker.step(reqBoost)

        val dDryL = bufL[idx]
        val dDryR = bufR[idx]
        val dBstL = boostBufL[idx]
        val dBstR = boostBufR[idx]
        bufL[idx] = safeDryL
        bufR[idx] = safeDryR
        boostBufL[idx] = safeBstL
        boostBufR[idx] = safeBstR
        idx++
        if (idx >= size) idx = 0

        outL = dDryL + dBstL * bGain
        outR = dDryR + dBstR * bGain
    }
}

/**
 * Zero-allocation isolated lookahead limiter acting strictly on the added Sub Bass boost delta.
 * Guarantees dry full-range audio (52–115 Hz bass, 115–24000 Hz vocals/mids/highs) is never
 * ducked or pumped when Sub Volume or 32/42/52 Hz controls are raised.
 */
private class IsolatedSubBoostLimiter(
    sampleRate: Float,
    lookaheadSamples: Int,
    holdMs: Float,
    releaseMs: Float,
    slowAttackMs: Float,
    slowReleaseDbPerSec: Float,
) {
    private val size = lookaheadSamples.coerceAtLeast(1)
    private val bufL = FloatArray(size)
    private val bufR = FloatArray(size)
    private var idx = 0
    private var pipeZeroCounter = size

    private val tracker = LookaheadMinGainTracker(
        sampleRate = sampleRate,
        lookaheadSamples = size,
        holdMs = holdMs,
        releaseMs = releaseMs,
        slowAttackMs = slowAttackMs,
        slowReleaseDbPerSec = slowReleaseDbPerSec,
    )

    var outL = 0f
    var outR = 0f

    fun currentHeldGain(): Float = tracker.currentHeldGain()

    fun isSettled(): Boolean = pipeZeroCounter >= size && tracker.isSettled()

    fun reset() {
        bufL.fill(0f)
        bufR.fill(0f)
        idx = 0
        pipeZeroCounter = size
        tracker.reset()
        outL = 0f
        outR = 0f
    }

    fun process(subL: Float, subR: Float, baseL: Float, baseR: Float, ceiling: Float) {
        val safeSubL = if (subL.isFinite()) subL else 0f
        val safeSubR = if (subR.isFinite()) subR else 0f
        val safeBaseL = if (baseL.isFinite()) baseL else 0f
        val safeBaseR = if (baseR.isFinite()) baseR else 0f

        if (abs(safeSubL) < 1e-7f && abs(safeSubR) < 1e-7f) {
            if (pipeZeroCounter < size) pipeZeroCounter++
        } else {
            pipeZeroCounter = 0
        }

        val req = if (ceiling > 0f && (abs(safeSubL) > 1e-6f || abs(safeSubR) > 1e-6f)) {
            min(
                solveBoostGainLimit(safeBaseL, safeSubL, ceiling),
                solveBoostGainLimit(safeBaseR, safeSubR, ceiling),
            )
        } else {
            1f
        }
        val gain = tracker.step(req)

        val dSubL = bufL[idx]
        val dSubR = bufR[idx]
        bufL[idx] = safeSubL
        bufR[idx] = safeSubR
        idx++
        if (idx >= size) idx = 0

        outL = dSubL * gain
        outR = dSubR * gain
    }
}

/**
 * Zero-allocation stereo-linked lookahead hold-release peak limiter.
 *
 * - Exact 1.0000x unity gain whenever peaks stay below [ceiling] (zero volume reduction, zero THD).
 * - Linear lookahead gain ramp reaches the required attenuation BEFORE the peak exits the buffer
 *   (zero overshoot, zero hard clipping, zero waveshaper harmonics).
 * - Hold time (> 31.25 ms period of 32 Hz) locks gain steady across full sub-bass cycles,
 *   eliminating half-cycle AM humming and volume pumping.
 */
private class StereoLookaheadLimiter(
    sampleRate: Float,
    lookaheadSamples: Int,
    private val ceiling: Float,
    holdMs: Float,
    releaseMs: Float,
    slowAttackMs: Float = 70f,
    slowReleaseDbPerSec: Float = 3.0f,
) {
    private val size = lookaheadSamples.coerceAtLeast(8)
    private val invSize = 1.0 / size.toDouble()
    private val delayL = FloatArray(size)
    private val delayR = FloatArray(size)
    private val delayBstL = FloatArray(size)
    private val delayBstR = FloatArray(size)
    private var writeIdx = 0
    private var boostPipeZeroCounter = size

    // Monotonic decreasing deque stored in fixed circular primitive arrays (zero allocations)
    private val dequeIdx = LongArray(size)
    private val dequeVal = FloatArray(size)
    private var dequeHead = 0
    private var dequeTail = 0
    private var dequeCount = 0
    private var sampleTick = 0L

    // Exact L-sample moving-average smoother guaranteeing zero overshoot AND zero 1-sample steps
    private val maBuf = FloatArray(size) { 1f }
    private var maIdx = 0
    private var maSum = size.toDouble()
    private var maDriftCounter = 0

    private val boostTracker = LookaheadMinGainTracker(
        sampleRate = sampleRate,
        lookaheadSamples = size,
        holdMs = 60f,
        releaseMs = 190f,
        slowAttackMs = 75f,
        slowReleaseDbPerSec = 6.0f,
    )

    private val holdSamples = (sampleRate * holdMs * 0.001f).toInt().coerceAtLeast(1)
    private val releaseCoef =
        (1.0 - exp(-1.0 / (sampleRate.toDouble() * (releaseMs * 0.001)))).toFloat().coerceIn(0.00002f, 0.02f)
    private val slowAttackCoef =
        (1.0 - exp(-1.0 / (sampleRate.toDouble() * (slowAttackMs * 0.001)))).toFloat().coerceIn(0.00002f, 0.02f)
    // Constant-dB/sec multiplicative release prevents deep EQ/Sub boosts from pumping
    // +6..+8 dB between 1-second beats while still returning cleanly to 1.0x unity.
    private val slowReleaseMul =
        exp((slowReleaseDbPerSec.toDouble() * 0.11512925464970229) / sampleRate.toDouble())
            .toFloat()
            .coerceIn(1.000001f, 1.001f)

    private var heldGain = 1f
    private var slowGain = 1f
    private var holdCounter = 0
    private var maIdleCounter = size

    var outL = 0f
    var outR = 0f

    fun currentTotalHeldGain(): Float = heldGain

    fun currentBoostHeldGain(): Float = boostTracker.currentHeldGain()

    fun isBoostTrackerSettled(): Boolean = boostPipeZeroCounter >= size && boostTracker.isSettled()

    fun reset() {
        delayL.fill(0f)
        delayR.fill(0f)
        delayBstL.fill(0f)
        delayBstR.fill(0f)
        writeIdx = 0
        boostPipeZeroCounter = size
        dequeHead = 0
        dequeTail = 0
        dequeCount = 0
        sampleTick = 0L
        maBuf.fill(1f)
        maIdx = 0
        maSum = size.toDouble()
        maDriftCounter = 0
        boostTracker.reset()
        heldGain = 1f
        slowGain = 1f
        holdCounter = 0
        maIdleCounter = size
        outL = 0f
        outR = 0f
    }

    fun process(inL: Float, inR: Float) {
        processWithCeiling(inL, inR, ceiling)
    }

    fun processWithCeiling(inL: Float, inR: Float, activeCeiling: Float) {
        if (isBoostTrackerSettled()) {
            stepCore(inL, inR, 0f, 0f, 1f, activeCeiling, hasBoostPipe = false)
        } else {
            val bGain = boostTracker.step(1f)
            if (boostPipeZeroCounter < size) boostPipeZeroCounter++
            stepCore(inL, inR, 0f, 0f, bGain, activeCeiling, hasBoostPipe = true)
        }
    }

    fun processWithBoost(
        dryL: Float,
        dryR: Float,
        boostL: Float,
        boostR: Float,
        otherDryL: Float,
        otherDryR: Float,
        totalCeiling: Float,
        boostHeadroomCeiling: Float,
    ) {
        val safeDryL = if (dryL.isFinite()) dryL else 0f
        val safeDryR = if (dryR.isFinite()) dryR else 0f
        val safeBstL = if (boostL.isFinite()) boostL else 0f
        val safeBstR = if (boostR.isFinite()) boostR else 0f
        val safeOtherL = if (otherDryL.isFinite()) otherDryL else 0f
        val safeOtherR = if (otherDryR.isFinite()) otherDryR else 0f

        if (abs(safeBstL) < 1e-7f && abs(safeBstR) < 1e-7f) {
            if (boostPipeZeroCounter < size) boostPipeZeroCounter++
        } else {
            boostPipeZeroCounter = 0
        }

        val reqBoost = if (boostHeadroomCeiling > 0f) {
            min(
                solveBoostGainLimit(safeDryL + safeOtherL, safeBstL, boostHeadroomCeiling),
                solveBoostGainLimit(safeDryR + safeOtherR, safeBstR, boostHeadroomCeiling),
            )
        } else {
            1f
        }
        val bGain = boostTracker.step(reqBoost)
        stepCore(safeDryL, safeDryR, safeBstL, safeBstR, bGain, totalCeiling, hasBoostPipe = true)
    }

    private fun stepCore(
        inDryL: Float,
        inDryR: Float,
        inBstL: Float,
        inBstR: Float,
        bGain: Float,
        activeCeiling: Float,
        hasBoostPipe: Boolean,
    ) {
        val safeDryL = if (inDryL.isFinite()) inDryL else 0f
        val safeDryR = if (inDryR.isFinite()) inDryR else 0f
        val dDryL = delayL[writeIdx]
        val dDryR = delayR[writeIdx]
        delayL[writeIdx] = safeDryL
        delayR[writeIdx] = safeDryR

        val dL: Float
        val dR: Float
        val curPeak: Float
        if (hasBoostPipe) {
            val dBstL = delayBstL[writeIdx]
            val dBstR = delayBstR[writeIdx]
            delayBstL[writeIdx] = inBstL
            delayBstR[writeIdx] = inBstR
            dL = dDryL + dBstL * bGain
            dR = dDryR + dBstR * bGain
            val bHeld = boostTracker.currentHeldGain()
            curPeak = max(abs(safeDryL + inBstL * bHeld), abs(safeDryR + inBstR * bHeld))
        } else {
            dL = dDryL
            dR = dDryR
            curPeak = max(abs(safeDryL), abs(safeDryR))
        }

        writeIdx++
        if (writeIdx >= size) writeIdx = 0

        val tick = sampleTick++

        // Fast bit-exact unity path when below activeCeiling with empty lookahead deque and settled MA buffer
        if (curPeak <= activeCeiling && dequeCount == 0 && holdCounter == 0 && heldGain >= 1f && slowGain >= 1f && maIdleCounter >= size) {
            outL = dL
            outR = dR
            return
        }

        while (dequeCount > 0 && tick - dequeIdx[dequeHead] >= size) {
            dequeHead++
            if (dequeHead >= size) dequeHead = 0
            dequeCount--
        }

        // Only push peaks above activeCeiling — keeps dequeCount == 0 whenever signal is safely below threshold
        if (curPeak > activeCeiling) {
            while (dequeCount > 0) {
                val last = if (dequeTail == 0) size - 1 else dequeTail - 1
                if (dequeVal[last] <= curPeak) {
                    dequeTail = last
                    dequeCount--
                } else {
                    break
                }
            }
            dequeIdx[dequeTail] = tick
            dequeVal[dequeTail] = curPeak
            dequeTail++
            if (dequeTail >= size) dequeTail = 0
            dequeCount++
        }

        val windowPeak = if (dequeCount > 0) dequeVal[dequeHead] else 0f
        val reqGain = if (windowPeak > activeCeiling && windowPeak > 1e-6f) activeCeiling / windowPeak else 1f

        if (reqGain < heldGain) {
            heldGain = reqGain
            holdCounter = holdSamples
            maIdleCounter = 0
        } else if (holdCounter > 0) {
            holdCounter--
            maIdleCounter = 0
        } else {
            if (slowGain < reqGain) {
                if (heldGain < slowGain) {
                    heldGain += (slowGain - heldGain) * releaseCoef
                } else {
                    val next = heldGain * slowReleaseMul
                    heldGain = if (next < reqGain) next else reqGain
                }
            } else {
                heldGain += (reqGain - heldGain) * releaseCoef
            }
            if (heldGain > 0.9999f) {
                heldGain = 1f
                if (maIdleCounter < size) maIdleCounter++
            } else {
                maIdleCounter = 0
            }
        }

        if (holdCounter > 0) {
            if (heldGain < slowGain) {
                slowGain += (heldGain - slowGain) * slowAttackCoef
            }
        } else if (reqGain < slowGain) {
            slowGain += (reqGain - slowGain) * slowAttackCoef
        } else {
            val nextSlow = slowGain * slowReleaseMul
            slowGain = if (nextSlow < reqGain) nextSlow else reqGain
            if (slowGain > 0.9999f) slowGain = 1f
        }

        maSum += heldGain.toDouble() - maBuf[maIdx].toDouble()
        maBuf[maIdx] = heldGain
        maIdx++
        if (maIdx >= size) maIdx = 0
        if ((++maDriftCounter and 4095) == 0) {
            var exact = 0.0
            for (k in 0 until size) exact += maBuf[k].toDouble()
            maSum = exact
        }
        var gain = (maSum * invSize).toFloat()
        if (gain > 0.9999f) gain = 1f
        else if (gain < 0f) gain = 0f

        outL = dL * gain
        outR = dR * gain
    }
}
