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
 *     range -20 .. +20 dB) with focused Q (2.2) on 42 Hz & 64 Hz so deep bass bands stay tight
 *     and never smear into mid-bass, evaluated on the EXACT same phase-aligned base as Subwoofer.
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
    private val lowBandLimiter = StereoLookaheadLimiter(
        sampleRate = sampleRate,
        lookaheadSamples = lookaheadFrames,
        ceiling = LOW_LIMIT_CEILING,
        holdMs = 85f,
        releaseMs = 380f,
        slowAttackMs = 110f,
        slowReleaseDbPerSec = 2.0f,
    )
    private val highBandDelay = StereoDelayBuffer(lookaheadFrames)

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

    // 2. Strict <= 52 Hz stereo LR20 crossover (-120 dB/oct @ 51.5 Hz): exact 0.000 dB all-pass,
    //    no 27 Hz subsonic stage or AP4 needed, keeping sub-bass tight and rejecting >= 64 Hz cleanly.
    //    Completely bypassed when Volume == 0 dB.
    private val subLpRail = Array(10) { StereoTptSvf() }        // 2 x 10th-order Butterworth LP
    private val subHpRail = Array(10) { StereoTptSvf() }        // 2 x 10th-order Butterworth HP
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

    // Preallocated double-precision block scratch for register-hoisted steady-state TPT SVF stages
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

    @Volatile
    private var headphonesConnected: Boolean = true

    private var hasProcessedBlock = false
    private var eqWasActive = false
    private val eqBandWasActive = BooleanArray(EqualizerState.BAND_COUNT)
    private var subWasActive = false
    private var subBoostWasActive = false
    private var subVolLinDelta = 0f
    private var coeffRampRemaining = 0
    private var subRampRemaining = 0
    private var lastSubVolDbForLin = Float.NaN
    private var trebleWasActive = false
    private var splitWasActive = false
    private var reverbWasActiveInEngine = false
    private var smoothSplitMix = 0f
    private val pendingReset = AtomicBoolean(false)
    private val configPushLock = Any()
    @Volatile
    private var lastAppliedReverbState: ReverbState? = null
    @Volatile
    private var lastAppliedMasterEnabled: Boolean = true
    private var steadyFinalIsUnity = false

    init {
        val sr = sampleRate.toDouble()
        for (k in 0 until 5) {
            val q = BUTTERWORTH_10_QS[k]
            subLpRail[k].setLowPass(sr, SUB_CROSSOVER_HZ, q)
            subLpRail[k + 5].setLowPass(sr, SUB_CROSSOVER_HZ, q)
            subHpRail[k].setHighPass(sr, SUB_CROSSOVER_HZ, q)
            subHpRail[k + 5].setHighPass(sr, SUB_CROSSOVER_HZ, q)
        }

        for (k in 0 until 2) {
            val q = BUTTERWORTH_4_QS[k]
            lowSplitLpRail[k].setLowPass(sr, LOW_SPLIT_HZ, q)
            lowSplitLpRail[k + 2].setLowPass(sr, LOW_SPLIT_HZ, q)
            lowSplitHpRail[k].setHighPass(sr, LOW_SPLIT_HZ, q)
            lowSplitHpRail[k + 2].setHighPass(sr, LOW_SPLIT_HZ, q)
        }

        snapSmoothingTo(targetConfig)
        refreshFilterCoefficients(force = true)
    }

    fun applyConfig(config: AudioFxConfig) {
        // Wait-free publish so Sub Bass / EQ / Treble / Channel / Adjust updates never stall
        // the audio thread or contend with the UI thread on configPushLock.
        targetConfig = config
        val prevRev = lastAppliedReverbState
        val prevMaster = lastAppliedMasterEnabled
        if (prevMaster == config.masterEnabled && (prevRev === config.reverb || prevRev == config.reverb)) {
            return
        }
        synchronized(configPushLock) {
            val lockedRev = lastAppliedReverbState
            val lockedMaster = lastAppliedMasterEnabled
            if (lockedMaster != config.masterEnabled || (lockedRev !== config.reverb && lockedRev != config.reverb)) {
                reverbProcessor.applyState(config.reverb, masterEnabled = config.masterEnabled)
                lastAppliedReverbState = config.reverb
                lastAppliedMasterEnabled = config.masterEnabled
            }
        }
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

    private fun resetStatesInternal() {
        for (b in eqBands) b.reset()
        eqBandWasActive.fill(false)
        resetSubBranch()
        resetSplitLimiter()
        masterLimiter.reset()
        reverbProcessor.reset()
        trebleShelf.reset()
        coeffRampRemaining = 0
        subRampRemaining = 0
        subVolLinDelta = 0f
    }

    private fun snapSmoothingTo(cfg: AudioFxConfig) {
        val prevRev = lastAppliedReverbState
        val prevMaster = lastAppliedMasterEnabled
        if (prevMaster != cfg.masterEnabled || (prevRev !== cfg.reverb && prevRev != cfg.reverb)) {
            synchronized(configPushLock) {
                val lockedRev = lastAppliedReverbState
                val lockedMaster = lastAppliedMasterEnabled
                if (lockedMaster != cfg.masterEnabled || (lockedRev !== cfg.reverb && lockedRev != cfg.reverb)) {
                    reverbProcessor.applyState(cfg.reverb, masterEnabled = cfg.masterEnabled)
                    lastAppliedReverbState = cfg.reverb
                    lastAppliedMasterEnabled = cfg.masterEnabled
                }
            }
        }
        reverbWasActiveInEngine = cfg.masterEnabled && cfg.reverb.enabled
        smoothMasterMix = if (cfg.masterEnabled) 1f else 0f
        smoothEqMix = if (cfg.equalizer.enabled) 1f else 0f
        smoothEqGainLin = dbToLinear(cfg.equalizer.gainDb.coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB))
        for (b in 0 until EqualizerState.BAND_COUNT) {
            smoothEqDb[b] = cfg.equalizer.bandsDb.getOrElse(b) { 0f }
                .coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB)
        }
        val subVolDbClamped = cfg.sub.volumeDb.coerceIn(SubState.MIN_VOLUME_DB, SubState.MAX_VOLUME_DB)
        val subHasGain = cfg.sub.enabled && subVolDbClamped > 0.01f
        val subActive = cfg.sub.enabled
        smoothSubMix = if (subActive) 1f else 0f
        smoothMonoSubMix = if (cfg.sub.enabled && cfg.sub.monoSubEnabled) 1f else 0f
        smoothSplitMix = if (subActive || cfg.equalizer.enabled) 1f else 0f
        splitWasActive = subActive || cfg.equalizer.enabled
        smoothSubVolDb = subVolDbClamped
        val subVolNorm = (smoothSubVolDb / SubState.MAX_VOLUME_DB).coerceIn(0f, 1f)
        smoothSubVolLin = if (subHasGain) dbToLinear(subVolNorm * SUB_BASE_MAX_BOOST_DB) else 1f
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

        if (cfg.masterEnabled && cfg.reverb.enabled) {
            reverbWasActiveInEngine = true
        }
        val masterTarget = if (cfg.masterEnabled) 1f else 0f
        val eqMixTarget = if (cfg.equalizer.enabled) 1f else 0f
        val eqGainTarget = dbToLinear(cfg.equalizer.gainDb.coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB))
        val subVolDbTarget = cfg.sub.volumeDb.coerceIn(SubState.MIN_VOLUME_DB, SubState.MAX_VOLUME_DB)
        // Keep the phase-exact LR20 crossover warm whenever Sub is enabled (even at Volume = 0 dB,
        // where LP + HP has exact 0.000 dB magnitude) so adjusting Volume never comb-filters dry audio.
        val subActiveTarget = if (cfg.sub.enabled) 1f else 0f
        val monoSubTarget = if (cfg.sub.enabled && cfg.sub.monoSubEnabled) 1f else 0f
        val sub32DbTarget = cfg.sub.gain32HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        val sub42DbTarget = cfg.sub.gain42HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        val sub52DbTarget = cfg.sub.gain52HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        val trebleActiveTarget = if (cfg.treble.enabled) 1f else 0f
        val trebleDbTarget = cfg.treble.gainDb.coerceIn(TrebleState.MIN_DB, TrebleState.MAX_DB)
        val monoTarget = if (cfg.channel.enabled && cfg.channel.mode == ChannelMode.MONO) 1f else 0f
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
        val targetSubVolNorm = if (subVolDbTarget > 0.01f) {
            (subVolDbTarget / SubState.MAX_VOLUME_DB).coerceIn(0f, 1f)
        } else {
            0f
        }
        val targetSubVolLin = if (targetSubVolNorm > 0f) dbToLinear(targetSubVolNorm * SUB_BASE_MAX_BOOST_DB) else 1f
        val eqGainTol = max(0.0001f, eqGainTarget * 0.00015f)
        val subVolLinTol = max(0.0002f, targetSubVolLin * 0.00015f)

        val nonSubFiltersSettled = maxNonSubFilterDeltaDb <= FILTER_SETTLE_DB && coeffRampRemaining == 0
        val subFiltersSlewing = maxSubDeltaDb > FILTER_SETTLE_DB || subRampRemaining > 0 ||
            abs(targetSubVolLin - smoothSubVolLin) > subVolLinTol
        var filtersSlewing = max(maxSubDeltaDb, maxNonSubFilterDeltaDb) > FILTER_SETTLE_DB ||
            coeffRampRemaining > 0 || subRampRemaining > 0 ||
            abs(targetSubVolLin - smoothSubVolLin) > subVolLinTol

        // Keep LR8 split-band limiter crossover warm whenever EQ or Sub is enabled so engaging
        // any EQ/Sub slider from 0 dB never crossfades cold phase-shifted rails against dry audio.
        val splitTargetConst = if (cfg.sub.enabled || cfg.equalizer.enabled || smoothSubMix > 0.0005f || eqWasActive) 1f else 0f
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
            var idx = sampleOffset
            for (i in 0 until frameCount) {
            // Smooth all scalar parameters per sample (subVolDb uses matched filter smoothing tau)
            smoothMasterMix += (masterTarget - smoothMasterMix) * sA
            smoothEqMix += (eqMixTarget - smoothEqMix) * sA
            smoothEqGainLin += (eqGainTarget - smoothEqGainLin) * sA
            smoothSubMix += (subActiveTarget - smoothSubMix) * sA
            smoothMonoSubMix += (monoSubTarget - smoothMonoSubMix) * sA
            smoothTrebleMix += (trebleActiveTarget - smoothTrebleMix) * sA
            smoothMonoMix += (monoTarget - smoothMonoMix) * sA
            smoothAdjustLeftGain += (adjustLeftTarget - smoothAdjustLeftGain) * sA
            smoothAdjustRightGain += (adjustRightTarget - smoothAdjustRightGain) * sA
            masterMixScratch[i] = smoothMasterMix
            monoMixScratch[i] = smoothMonoMix
            adjustLeftScratch[i] = smoothAdjustLeftGain
            adjustRightScratch[i] = smoothAdjustRightGain

            // Per-sample linear interpolation of TPT SVF coefficients and subVolLin across 16-sample ramps
            if (coeffRampRemaining == 0) {
                if (filtersSlewing) {
                    val nextVolDb = smoothSubVolDb + (subVolDbTarget - smoothSubVolDb) * vStep
                    smoothSubVolDb = if (abs(subVolDbTarget - nextVolDb) <= FILTER_SETTLE_DB) subVolDbTarget else nextVolDb
                    val nextSubVolLin = if (smoothSubVolDb > 0.01f) {
                        val volNorm = (smoothSubVolDb / SubState.MAX_VOLUME_DB).coerceIn(0f, 1f)
                        lastSubVolDbForLin = smoothSubVolDb
                        dbToLinear(volNorm * SUB_BASE_MAX_BOOST_DB)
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
                    subRampRemaining = 0
                    filtersSlewing = remainingMaxDelta > FILTER_SETTLE_DB ||
                        abs(targetSubVolLin - nextSubVolLin) > subVolLinTol
                } else {
                    subVolLinDelta = 0f
                }
            }
            if (coeffRampRemaining > 0) {
                smoothSubVolLin += subVolLinDelta
                if (eqHasActiveRamp()) {
                    for (b in 0 until EqualizerState.BAND_COUNT) eqBands[b].stepCoeffRamp()
                }
                sub32Bell.stepCoeffRamp()
                sub42Bell.stepCoeffRamp()
                sub52Bell.stepCoeffRamp()
                trebleShelf.stepCoeffRamp()
                coeffRampRemaining--
                if (coeffRampRemaining == 0) {
                    subVolLinDelta = 0f
                    if (abs(smoothSubVolDb - subVolDbTarget) <= FILTER_SETTLE_DB) {
                        smoothSubVolDb = subVolDbTarget
                        smoothSubVolLin = targetSubVolLin
                    }
                }
            }

            val rawL = interleavedStereo[idx]
            val rawR = interleavedStereo[idx + 1]
            val dryL = if (rawL.isFinite()) rawL else 0f
            val dryR = if (rawR.isFinite()) rawR else 0f

            // Start from clean dry signal — every branch uses phase-aligned reference
            var baseL = dryL
            var baseR = dryR
            var busL = dryL
            var busR = dryR

            // 1. SUBWOOFER BRANCH (strictly 32–52 Hz, phase-exact LR20 crossover @ 51.5 Hz)
            if (smoothSubMix > 0.0005f) {
                subWasActive = true
                var lpL = dryL.toDouble()
                var lpR = dryR.toDouble()
                var hpL = lpL
                var hpR = lpR
                for (s in 0 until 10) {
                    val lpStage = sLpRail[s]
                    lpStage.process(lpL, lpR)
                    lpL = lpStage.outL
                    lpR = lpStage.outR

                    val hpStage = sHpRail[s]
                    hpStage.process(hpL, hpR)
                    hpL = hpStage.outL
                    hpR = hpStage.outR
                }

                if (smoothMonoSubMix > 0.0005f) {
                    val mSub = if (smoothMonoSubMix > 0.9995f) 1.0 else smoothMonoSubMix.toDouble()
                    val lpMono = 0.5 * (lpL + lpR)
                    lpL += (lpMono - lpL) * mSub
                    lpR += (lpMono - lpR) * mSub
                }

                val subMix = if (smoothSubMix > 0.9995f) 1.0 else smoothSubMix.toDouble()
                val invSubMix = 1.0 - subMix
                val apL = lpL + hpL
                val apR = lpR + hpR
                baseL = if (subMix >= 1.0) apL.toFloat() else (dryL.toDouble() * invSubMix + apL * subMix).toFloat()
                baseR = if (subMix >= 1.0) apR.toFloat() else (dryR.toDouble() * invSubMix + apR * subMix).toFloat()

                val subActiveBoost =
                    smoothSubVolDb > 0.01f ||
                        abs(smoothSubVolLin - 1f) > 0.0002f ||
                        appliedSub32Db > 0.01f ||
                        appliedSub42Db > 0.01f ||
                        appliedSub52Db > 0.01f ||
                        sub32Bell.isRamping() ||
                        sub42Bell.isRamping() ||
                        sub52Bell.isRamping()
                if (subActiveBoost) {
                    subBoostWasActive = true
                    sub32Bell.process(lpL, lpR)
                    sub42Bell.process(sub32Bell.outL, sub32Bell.outR)
                    sub52Bell.process(sub42Bell.outL, sub42Bell.outR)
                    val shapedL = sub52Bell.outL * smoothSubVolLin.toDouble()
                    val shapedR = sub52Bell.outR * smoothSubVolLin.toDouble()

                    busL = if (subMix >= 1.0) {
                        (shapedL + hpL).toFloat()
                    } else {
                        (dryL.toDouble() * invSubMix + (shapedL + hpL) * subMix).toFloat()
                    }
                    busR = if (subMix >= 1.0) {
                        (shapedR + hpR).toFloat()
                    } else {
                        (dryR.toDouble() * invSubMix + (shapedR + hpR) * subMix).toFloat()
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
                    busL = baseL
                    busR = baseR
                }
            } else if (subWasActive) {
                resetSubBranch()
                subWasActive = false
            }

            // 2. EQUALIZER BRANCH (pre-indexed active bands only -> zero skipped-band loop work)
            if (smoothEqMix > 0.0005f) {
                eqWasActive = true
                var eqL = (baseL * smoothEqGainLin).toDouble()
                var eqR = (baseR * smoothEqGainLin).toDouble()
                val bandCount = activeEqCount
                for (k in 0 until bandCount) {
                    val band = eqArr[k]!!
                    band.process(eqL, eqR)
                    eqL = band.outL
                    eqR = band.outR
                }
                val mix = smoothEqMix
                busL += (eqL.toFloat() - baseL) * mix
                busR += (eqR.toFloat() - baseR) * mix
            } else if (eqWasActive) {
                for (b in eqBands) b.reset()
                eqBandWasActive.fill(false)
                eqWasActive = false
            }

            // 3. TREBLE BRANCH (100% independent of EQ & Sub — 0 .. +24 dB high-shelf delta)
            if (smoothTrebleMix > 0.0005f && (abs(appliedTrebleDb) > 0.005f || trebleShelf.isRamping())) {
                trebleWasActive = true
                trebleShelf.process(dryL.toDouble(), dryR.toDouble())
                busL += (trebleShelf.outL.toFloat() - dryL) * smoothTrebleMix
                busR += (trebleShelf.outR.toFloat() - dryR) * smoothTrebleMix
            } else if (trebleWasActive) {
                trebleShelf.reset()
                trebleWasActive = false
            }

            // Master dry/wet crossfade on dry+Sub+EQ+Treble bus BEFORE Stage 5 split limiter
            val mMix = smoothMasterMix
            var outL = if (mMix >= 0.9995f) busL else dryL + (busL - dryL) * mMix
            var outR = if (mMix >= 0.9995f) busR else dryR + (busR - dryR) * mMix

            // 5. SPLIT-BAND LOOKAHEAD HOLD-RELEASE ANTI-PUMPING LIMITER (strictly dry+Sub+EQ+Treble bus)
            val splitTarget = if (cfg.sub.enabled || cfg.equalizer.enabled || smoothSubMix > 0.0005f || eqWasActive) 1f else 0f
            smoothSplitMix += (splitTarget - smoothSplitMix) * sA
            if (splitTarget > 0f || smoothSplitMix > 0.0005f) {
                splitWasActive = true
                var lpL = outL.toDouble()
                var lpR = outR.toDouble()
                var hpL = lpL
                var hpR = lpR
                for (s in 0 until 4) {
                    val lStage = splitLp[s]
                    lStage.process(lpL, lpR)
                    lpL = lStage.outL
                    lpR = lStage.outR

                    val hStage = splitHp[s]
                    hStage.process(hpL, hpR)
                    hpL = hStage.outL
                    hpR = hStage.outR
                }

                lowBandLimiter.process(lpL.toFloat(), lpR.toFloat())
                if (smoothSplitMix > 0.9995f) {
                    smoothSplitMix = 1f
                    highBandDelay.process(hpL.toFloat(), hpR.toFloat())
                    outL = lowBandLimiter.outL + highBandDelay.outL
                    outR = lowBandLimiter.outR + highBandDelay.outR
                } else {
                    val sm = smoothSplitMix
                    val invSm = 1f - sm
                    highBandDelay.process(
                        hpL.toFloat() * sm + outL * invSm,
                        hpR.toFloat() * sm + outR * invSm,
                    )
                    outL = lowBandLimiter.outL * sm + highBandDelay.outL
                    outR = lowBandLimiter.outR * sm + highBandDelay.outR
                }
            } else {
                if (splitWasActive) {
                    for (s in splitLp) s.reset()
                    for (s in splitHp) s.reset()
                    lowBandLimiter.reset()
                    splitWasActive = false
                    smoothSplitMix = 0f
                }
                highBandDelay.process(outL, outR)
                outL = highBandDelay.outL
                outR = highBandDelay.outR
            }

            // Save the dry/downstream-processed bus before reverb, channel, balance and master limiting.
            interleavedStereo[idx] = if (outL.isFinite()) outL else 0f
            interleavedStereo[idx + 1] = if (outR.isFinite()) outR else 0f
            idx += 2
            }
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
        for (i in 0 until frameCount) {
            val rawL = interleavedStereo[idx]
            val rawR = interleavedStereo[idx + 1]
            val dL = if (rawL.isFinite()) rawL.toDouble() else 0.0
            val dR = if (rawR.isFinite()) rawR.toDouble() else 0.0
            dryLBuf[i] = dL; dryRBuf[i] = dR
            workAL[i] = dL; workAR[i] = dR
            workBL[i] = dL; workBR[i] = dR
            idx += 2
        }

        // 1. Register-hoisted LR20 crossover @ 51.5 Hz (fixed constants — never depends on Sub sliders)
        smoothSubMix = 1f
        subWasActive = true
        val sLpRail = subLpRail
        val sHpRail = subHpRail
        for (s in 0 until 10) {
            sLpRail[s].processLowPassBlock(workAL, workAR, frameCount)
            sHpRail[s].processHighPassBlock(workBL, workBR, frameCount)
        }
        if (smoothMonoSubMix >= 0.9995f) {
            smoothMonoSubMix = 1f
            for (i in 0 until frameCount) {
                val m = 0.5 * (workAL[i] + workAR[i])
                workAL[i] = m
                workAR[i] = m
            }
        } else {
            smoothMonoSubMix = 0f
        }
        for (i in 0 until frameCount) {
            baseLBuf[i] = workAL[i] + workBL[i]
            baseRBuf[i] = workAR[i] + workBR[i]
        }

        // 1b. Smooth 16-sample ramped 32/42/52 Hz sub-bass bells + linear volume gain (zero EQ/Treble churn)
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
                        val volNorm = (smoothSubVolDb / SubState.MAX_VOLUME_DB).coerceIn(0f, 1f)
                        lastSubVolDbForLin = smoothSubVolDb
                        dbToLinear(volNorm * SUB_BASE_MAX_BOOST_DB)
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
                sub32Bell.processBellBlockRamped(workAL, workAR, pos, step)
                sub42Bell.processBellBlockRamped(workAL, workAR, pos, step)
                sub52Bell.processBellBlockRamped(workAL, workAR, pos, step)
                var volLin = smoothSubVolLin
                val dVol = subVolLinDelta
                val end = pos + step
                for (i in pos until end) {
                    if (subRampRemaining > 0) volLin += dVol
                    val v = volLin.toDouble()
                    busLBuf[i] = workAL[i] * v + workBL[i]
                    busRBuf[i] = workAR[i] * v + workBR[i]
                }
                if (subRampRemaining > 0) {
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
                System.arraycopy(baseLBuf, pos, busLBuf, pos, step)
                System.arraycopy(baseRBuf, pos, busRBuf, pos, step)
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

        // 2. EQUALIZER BRANCH (pre-indexed active bands only, register-hoisted per band)
        if (smoothEqMix >= 0.9995f) {
            smoothEqMix = 1f
            eqWasActive = true
            val eqGain = smoothEqGainLin.toDouble()
            for (i in 0 until frameCount) {
                workAL[i] = baseLBuf[i] * eqGain
                workAR[i] = baseRBuf[i] * eqGain
            }
            val bandCount = activeEqCount
            val eqArr = activeEqBands
            for (k in 0 until bandCount) {
                eqArr[k]!!.processBellBlock(workAL, workAR, frameCount)
            }
            for (i in 0 until frameCount) {
                busLBuf[i] += workAL[i] - baseLBuf[i]
                busRBuf[i] += workAR[i] - baseRBuf[i]
            }
        } else {
            smoothEqMix = 0f
            if (eqWasActive) {
                for (b in eqBands) b.reset()
                eqBandWasActive.fill(false)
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
        }

        // 5. SPLIT-BAND LOOKAHEAD HOLD-RELEASE ANTI-PUMPING LIMITER (LR8 @ 115 Hz)
        var idx = sampleOffset
        if (splitActive) {
            smoothSplitMix = 1f
            splitWasActive = true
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
            val lb = lowBandLimiter
            val hd = highBandDelay
            for (i in 0 until frameCount) {
                lb.process(workAL[i].toFloat(), workAR[i].toFloat())
                hd.process(workBL[i].toFloat(), workBR[i].toFloat())
                val oL = lb.outL + hd.outL
                val oR = lb.outR + hd.outR
                interleavedStereo[idx] = if (oL.isFinite()) oL else 0f
                interleavedStereo[idx + 1] = if (oR.isFinite()) oR else 0f
                idx += 2
            }
        } else {
            if (splitWasActive) {
                for (s in lowSplitLpRail) s.reset()
                for (s in lowSplitHpRail) s.reset()
                lowBandLimiter.reset()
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
        if (subActive || eqActive || trebleActive) {
            for (i in 0 until frameCount) {
                val rawL = interleavedStereo[idx]
                val rawR = interleavedStereo[idx + 1]
                val dL = if (rawL.isFinite()) rawL.toDouble() else 0.0
                val dR = if (rawR.isFinite()) rawR.toDouble() else 0.0
                dryLBuf[i] = dL; dryRBuf[i] = dR
                baseLBuf[i] = dL; baseRBuf[i] = dR
                busLBuf[i] = dL; busRBuf[i] = dR
                idx += 2
            }
        } else {
            for (i in 0 until frameCount) {
                val rawL = interleavedStereo[idx]
                val rawR = interleavedStereo[idx + 1]
                busLBuf[i] = if (rawL.isFinite()) rawL.toDouble() else 0.0
                busRBuf[i] = if (rawR.isFinite()) rawR.toDouble() else 0.0
                idx += 2
            }
        }

        // 1. SUBWOOFER BRANCH (strictly 32–52 Hz, phase-exact LR20 crossover @ 51.5 Hz)
        if (smoothSubMix >= 0.9995f) {
            smoothSubMix = 1f
            subWasActive = true
            System.arraycopy(dryLBuf, 0, workAL, 0, frameCount)
            System.arraycopy(dryRBuf, 0, workAR, 0, frameCount)
            System.arraycopy(dryLBuf, 0, workBL, 0, frameCount)
            System.arraycopy(dryRBuf, 0, workBR, 0, frameCount)
            val sLpRail = subLpRail
            val sHpRail = subHpRail
            for (s in 0 until 10) {
                sLpRail[s].processLowPassBlock(workAL, workAR, frameCount)
                sHpRail[s].processHighPassBlock(workBL, workBR, frameCount)
            }
            if (smoothMonoSubMix >= 0.9995f) {
                smoothMonoSubMix = 1f
                for (i in 0 until frameCount) {
                    val m = 0.5 * (workAL[i] + workAR[i])
                    workAL[i] = m
                    workAR[i] = m
                }
            } else {
                smoothMonoSubMix = 0f
            }
            for (i in 0 until frameCount) {
                val apL = workAL[i] + workBL[i]
                val apR = workAR[i] + workBR[i]
                baseLBuf[i] = apL
                baseRBuf[i] = apR
            }
            val subActiveBoost =
                smoothSubVolDb > 0.01f ||
                    appliedSub32Db > 0.01f ||
                    appliedSub42Db > 0.01f ||
                    appliedSub52Db > 0.01f
            if (subActiveBoost) {
                subBoostWasActive = true
                sub32Bell.processBellBlock(workAL, workAR, frameCount)
                sub42Bell.processBellBlock(workAL, workAR, frameCount)
                sub52Bell.processBellBlock(workAL, workAR, frameCount)
                val volLin = smoothSubVolLin.toDouble()
                for (i in 0 until frameCount) {
                    busLBuf[i] = workAL[i] * volLin + workBL[i]
                    busRBuf[i] = workAR[i] * volLin + workBR[i]
                }
            } else {
                if (subBoostWasActive) {
                    sub32Bell.reset()
                    sub42Bell.reset()
                    sub52Bell.reset()
                    subBoostWasActive = false
                }
                System.arraycopy(baseLBuf, 0, busLBuf, 0, frameCount)
                System.arraycopy(baseRBuf, 0, busRBuf, 0, frameCount)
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
            if (subBoostWasActive) {
                sub32Bell.flushDenormals()
                sub42Bell.flushDenormals()
                sub52Bell.flushDenormals()
            }
        }
        if (eqWasActive) {
            var write = 0
            for (b in 0 until EqualizerState.BAND_COUNT) {
                val band = eqBands[b]
                if (appliedEqDb[b] == 0f && !band.isRamping() && eqBandWasActive[b] && band.isNearlySilent()) {
                    band.reset()
                    eqBandWasActive[b] = false
                } else if (abs(appliedEqDb[b]) > 0.002f || band.isRamping() || eqBandWasActive[b]) {
                    band.flushDenormals()
                    activeEqBands[write++] = band
                }
            }
            activeEqCount = write
        }
        if (trebleWasActive) trebleShelf.flushDenormals()
        if (splitWasActive) {
            for (s in lowSplitLpRail) s.flushDenormals()
            for (s in lowSplitHpRail) s.flushDenormals()
        }
    }

    private fun resetSubBranch() {
        for (s in subLpRail) s.reset()
        for (s in subHpRail) s.reset()
        sub32Bell.reset()
        sub42Bell.reset()
        sub52Bell.reset()
        subBoostWasActive = false
        lastSubVolDbForLin = Float.NaN
    }

    private fun resetSplitLimiter() {
        for (s in lowSplitLpRail) s.reset()
        for (s in lowSplitHpRail) s.reset()
        lowBandLimiter.reset()
        highBandDelay.reset()
    }

    private fun refreshSubCoefficients(rampSamples: Int) {
        val subVolNorm = (smoothSubVolDb / SubState.MAX_VOLUME_DB).coerceIn(0f, 1f)
        val raw32 = (smoothSub32Db * subVolNorm).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        val raw42 = (smoothSub42Db * subVolNorm).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        val raw52 = (smoothSub52Db * subVolNorm).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
        // Individual 32/42/52 Hz bands retain full 0..+24 dB boost; when all three are stacked
        // past 30 dB simultaneously, softly normalize so overlapping skirts never blow past +40 dB
        // or leak into 64 Hz above the LR20 crossover.
        val rawSubSum = raw32 + raw42 + raw52
        val subStackScale = if (rawSubSum > SUB_MAX_COMBINED_BELL_DB) {
            SUB_MAX_COMBINED_BELL_DB / rawSubSum
        } else {
            1f
        }
        val g32 = if (raw32 * subStackScale <= 0.002f) 0f else raw32 * subStackScale
        if (abs(g32 - appliedSub32Db) > 0.002f || (g32 == 0f && appliedSub32Db != 0f)) {
            sub32Bell.setBellPrecomputedRamped(sub32G, SUB_32_BELL_Q, g32.toDouble(), rampSamples)
            appliedSub32Db = g32
        }
        val g42 = if (raw42 * subStackScale <= 0.002f) 0f else raw42 * subStackScale
        if (abs(g42 - appliedSub42Db) > 0.002f || (g42 == 0f && appliedSub42Db != 0f)) {
            sub42Bell.setBellPrecomputedRamped(sub42G, SUB_42_BELL_Q, g42.toDouble(), rampSamples)
            appliedSub42Db = g42
        }
        val g52 = if (raw52 * subStackScale <= 0.002f) 0f else raw52 * subStackScale
        if (abs(g52 - appliedSub52Db) > 0.002f || (g52 == 0f && appliedSub52Db != 0f)) {
            sub52Bell.setBellPrecomputedRamped(sub52G, SUB_52_BELL_Q, g52.toDouble(), rampSamples)
            appliedSub52Db = g52
        }
    }

    private fun refreshFilterCoefficients(force: Boolean, rampSamples: Int = 0) {
        var count = 0
        for (b in 0 until EqualizerState.BAND_COUNT) {
            val g = if (abs(smoothEqDb[b]) <= 0.002f) 0f else smoothEqDb[b]
            if (force || abs(g - appliedEqDb[b]) > 0.002f || (g == 0f && appliedEqDb[b] != 0f)) {
                val q = if (b <= 1) EQ_LOW_BAND_Q else EQ_BAND_Q
                if (force || rampSamples <= 0) {
                    eqBands[b].setBellPrecomputed(eqBandG[b], q, g.toDouble())
                } else {
                    eqBands[b].setBellPrecomputedRamped(eqBandG[b], q, g.toDouble(), rampSamples)
                }
                appliedEqDb[b] = g
            }
            if (g == 0f && eqBandWasActive[b] && eqBands[b].isNearlySilent()) {
                // Only clear state once decayed to silence so live 0 dB crossings never pop
                eqBands[b].reset()
                eqBandWasActive[b] = false
            }
            if (abs(appliedEqDb[b]) > 0.002f || eqBands[b].isRamping() || eqBandWasActive[b]) {
                if (abs(appliedEqDb[b]) > 0.002f) eqBandWasActive[b] = true
                activeEqBands[count++] = eqBands[b]
            }
        }
        activeEqCount = count
        if (force || rampSamples <= 0) {
            val subVolNorm = (smoothSubVolDb / SubState.MAX_VOLUME_DB).coerceIn(0f, 1f)
            val raw32 = (smoothSub32Db * subVolNorm).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
            val raw42 = (smoothSub42Db * subVolNorm).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
            val raw52 = (smoothSub52Db * subVolNorm).coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
            val rawSubSum = raw32 + raw42 + raw52
            val subStackScale = if (rawSubSum > SUB_MAX_COMBINED_BELL_DB) {
                SUB_MAX_COMBINED_BELL_DB / rawSubSum
            } else {
                1f
            }
            val g32 = if (raw32 * subStackScale <= 0.002f) 0f else raw32 * subStackScale
            if (force || abs(g32 - appliedSub32Db) > 0.002f || (g32 == 0f && appliedSub32Db != 0f)) {
                sub32Bell.setBellPrecomputed(sub32G, SUB_32_BELL_Q, g32.toDouble())
                appliedSub32Db = g32
            }
            val g42 = if (raw42 * subStackScale <= 0.002f) 0f else raw42 * subStackScale
            if (force || abs(g42 - appliedSub42Db) > 0.002f || (g42 == 0f && appliedSub42Db != 0f)) {
                sub42Bell.setBellPrecomputed(sub42G, SUB_42_BELL_Q, g42.toDouble())
                appliedSub42Db = g42
            }
            val g52 = if (raw52 * subStackScale <= 0.002f) 0f else raw52 * subStackScale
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
        private const val EQ_BAND_Q = 1.4142135623730951
        private const val EQ_LOW_BAND_Q = 2.2 // Tighter focus for 42 Hz & 64 Hz EQ bands (less mid-bass bleed)

        // 4th-order Butterworth section Q values: 1 / (2 * cos((2k + 1) * pi / 8))
        private val BUTTERWORTH_4_QS = doubleArrayOf(
            0.5411961001461970,
            1.3065629648763764,
        )

        // 10th-order Butterworth section Q values: 1 / (2 * cos((2k + 1) * pi / 20))
        private val BUTTERWORTH_10_QS = DoubleArray(5) { k ->
            1.0 / (2.0 * cos((2 * k + 1) * PI / 20.0))
        }

        // Strictly 32–52 Hz phase-exact LR20 (-120 dB/oct) sub-bass isolation constants
        private const val SUB_CROSSOVER_HZ = 51.5
        private const val SUB_BASE_MAX_BOOST_DB = 8.0f
        private const val SUB_MAX_COMBINED_BELL_DB = 30.0f
        private const val SUB_32_BELL_HZ = 32.0
        private const val SUB_32_BELL_Q = 3.00
        private const val SUB_42_BELL_HZ = 42.0
        private const val SUB_42_BELL_Q = 3.40
        private const val SUB_52_BELL_HZ = 52.0
        private const val SUB_52_BELL_Q = 3.80

        // Split-band anti-pumping limiter crossover & ceilings
        private const val LOW_SPLIT_HZ = 115.0
        private const val LOW_LIMIT_CEILING = 0.72f // Deeper bass vs 0.62f while leaving 0.26 headroom for mids
        private const val TREBLE_SHELF_HZ = 5500.0
        private const val MASTER_LIMIT_CEILING = 0.98f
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

    companion object {
        private const val LN10_OVER_40 = 0.057564627324851145
    }
}

/**
 * Exact fixed-frame stereo delay buffer for phase-aligned split-band lookahead recombination.
 */
private class StereoDelayBuffer(delaySamples: Int) {
    private val bufL = FloatArray(delaySamples.coerceAtLeast(1))
    private val bufR = FloatArray(delaySamples.coerceAtLeast(1))
    private var idx = 0

    var outL = 0f
    var outR = 0f

    fun reset() {
        bufL.fill(0f)
        bufR.fill(0f)
        idx = 0
        outL = 0f
        outR = 0f
    }

    fun process(inL: Float, inR: Float) {
        outL = bufL[idx]
        outR = bufR[idx]
        bufL[idx] = inL
        bufR[idx] = inR
        idx++
        if (idx >= bufL.size) idx = 0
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
    private var writeIdx = 0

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

    fun reset() {
        delayL.fill(0f)
        delayR.fill(0f)
        writeIdx = 0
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
        outL = 0f
        outR = 0f
    }

    fun process(inL: Float, inR: Float) {
        val safeL = if (inL.isFinite()) inL else 0f
        val safeR = if (inR.isFinite()) inR else 0f
        val dL = delayL[writeIdx]
        val dR = delayR[writeIdx]
        delayL[writeIdx] = safeL
        delayR[writeIdx] = safeR
        writeIdx++
        if (writeIdx >= size) writeIdx = 0

        val curPeak = max(abs(safeL), abs(safeR))
        val tick = sampleTick++

        // Fast bit-exact unity path when below ceiling with empty lookahead deque and settled MA buffer
        if (curPeak <= ceiling && dequeCount == 0 && holdCounter == 0 && heldGain >= 1f && slowGain >= 1f && maIdleCounter >= size) {
            outL = dL
            outR = dR
            return
        }

        while (dequeCount > 0 && tick - dequeIdx[dequeHead] >= size) {
            dequeHead++
            if (dequeHead >= size) dequeHead = 0
            dequeCount--
        }

        // Only push peaks above ceiling — keeps dequeCount == 0 whenever signal is safely below threshold
        if (curPeak > ceiling) {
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
        val reqGain = if (windowPeak > ceiling && windowPeak > 1e-6f) ceiling / windowPeak else 1f

        // Hold-release envelope with dual-stage program-dependent gain memory:
        //  - Repeated peaks (EQ/Sub boosted beats every 0.5-1.0s) settle smoothly near slowGain
        //    instead of snapping back up and crashing down every second.
        //  - Brief isolated peaks dip slowGain only slightly and recover smoothly to 1.0x unity.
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
        // Track sustained gain reduction only while a peak is held; otherwise glide smoothly
        // up toward reqGain at a constant dB/s rate so gain never locks or pumps deeply.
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

        // L-sample boxcar moving average: reaches <= reqGain by the exact sample the peak exits
        // delayL/R — mathematically overshoot-free with zero instantCap 1-sample discontinuities!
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
