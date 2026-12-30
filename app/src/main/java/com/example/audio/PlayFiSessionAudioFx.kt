package com.example.audio

import android.media.MediaPlayer
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.lang.ref.WeakReference
import kotlin.math.pow

/**
 * Attaches real-time platform audio DSP effects directly to a MediaPlayer audioSessionId.
 *
 * Used for:
 *  - VideoView / MediaPlayer video playback so Equalizer,
 *    Sub-bass, Treble, Channel (Stereo/Mono), and Left/Center/Right Adjust operate live
 *    on actual video audio output.
 *  - Graceful fallback audio playback if an unusual container/codec cannot be decoded
 *    via MediaExtractor + MediaCodec.
 */
class PlayFiSessionAudioFx {
    private var attachedSessionId: Int = 0
    private var mediaPlayerRef: WeakReference<MediaPlayer>? = null
    private var isDucked: Boolean = false
    private var transportScale: Float = 1.0f
    private var lastConfig: AudioFxConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)
    private var lastAppliedFxConfig: AudioFxConfig? = null
    private var lastAppliedLeftGain: Float = Float.NaN
    private var lastAppliedRightGain: Float = Float.NaN
    private var lastDpEnabled: Boolean? = null
    private var lastDpInputGainDb: Float = Float.NaN
    private var lastDpPreEqEnabled: Boolean? = null
    private var lastDpPreEqBands: List<Float>? = null
    private var lastDpPostSubActive: Boolean? = null
    private var lastDpPostSubVolDb: Float = Float.NaN
    private var lastDpPostSub32Db: Float = Float.NaN
    private var lastDpPostSub42Db: Float = Float.NaN
    private var lastDpPostSub52Db: Float = Float.NaN
    private var lastDpPostTrebleActive: Boolean? = null
    private var lastDpPostTrebleDb: Float = Float.NaN
    private var lastDpLimiterConfigured: Boolean = false
    private var lastEqEnabled: Boolean? = null
    private val fxLock = Any()
    @Volatile
    private var sessionToken: Long = 0L
    private var lastFxDispatchElapsedMs: Long = 0L
    @Volatile
    private var pendingFxConfig: AudioFxConfig? = null
    private val fxHandler: Handler? by lazy {
        runCatching {
            val ht = HandlerThread("PlayFi-SessionFx", Process.THREAD_PRIORITY_DEFAULT).apply {
                isDaemon = true
                start()
            }
            Handler(ht.looper)
        }.getOrNull() ?: runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
    }
    private val flushPendingRunnable = Runnable {
        val pending = pendingFxConfig ?: return@Runnable
        pendingFxConfig = null
        dispatchFxConfigNow(pending)
    }

    private var dynamicsProcessing: DynamicsProcessing? = null
    private var legacyEqualizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    @Volatile
    private var loggedFallbackReverbWarning: Boolean = false

    fun attach(
        mediaPlayer: MediaPlayer,
        initialConfig: AudioFxConfig,
        ducked: Boolean = false,
        initialTransportScale: Float = 1.0f,
    ) {
        val sessionId = runCatching { mediaPlayer.audioSessionId }.getOrDefault(0)
        mediaPlayerRef = WeakReference(mediaPlayer)
        isDucked = ducked
        transportScale = initialTransportScale.coerceIn(0f, 1f)
        lastConfig = initialConfig
        // Always invalidate cached MediaPlayer volume so a reused audioSessionId or a player
        // previously muted via mp.setVolume(0f, 0f) is guaranteed to be unmuted.
        lastAppliedLeftGain = Float.NaN
        lastAppliedRightGain = Float.NaN

        if (sessionId <= 0 || sessionId == attachedSessionId) {
            applyConfig(initialConfig)
            return
        }

        val nextToken = ++sessionToken
        synchronized(fxLock) {
            releaseEffectsOnly()
            if (sessionToken != nextToken) return
            attachedSessionId = sessionId

            // 1. Exact 10-band EQ + Pre-Gain + Sub + Treble + Limiter on Android 9+ (API 28+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dynamicsProcessing = runCatching {
                    val dpConfig = DynamicsProcessing.Config.Builder(
                        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                        2,
                        true, // preEq (10 PlayFi EQ bands)
                        EqualizerState.BAND_COUNT,
                        false, // mbc disabled (keep dynamics clean and transparent)
                        0,
                        true, // postEq (Sub 32Hz/42Hz/52Hz + Treble 8.5kHz/20kHz)
                        5,
                        true, // limiter (anti-clipping guard)
                    ).build()
                    DynamicsProcessing(0, sessionId, dpConfig).apply {
                        enabled = true
                    }
                }.onFailure { err ->
                    Log.w(TAG, "DynamicsProcessing init failed (session=$sessionId): ${err.message}", err)
                }.getOrNull()
            }

            // Fallback Equalizer for API 24–27 or devices refusing DynamicsProcessing
            if (dynamicsProcessing == null) {
                legacyEqualizer = runCatching {
                    Equalizer(0, sessionId).apply { enabled = true }
                }.onFailure { err ->
                    Log.w(TAG, "Legacy Equalizer init failed (session=$sessionId): ${err.message}", err)
                }.getOrNull()
            }
            Log.i(
                TAG,
                "attach session=$sessionId dp=${dynamicsProcessing != null} legacyEq=${legacyEqualizer != null}",
            )

            // 2. Sub BassBoost
            bassBoost = runCatching {
                BassBoost(0, sessionId).apply { enabled = false }
            }.getOrNull()

            // Keep Virtualizer disabled so it never phase-attenuates the dry stereo audio
            virtualizer = null
        }

        applyConfig(initialConfig)
    }

    fun setDucking(ducked: Boolean) {
        if (isDucked == ducked) return
        isDucked = ducked
        applyBalance(lastConfig)
    }

    /**
     * Scales MediaPlayer output smoothly during Play/Pause/Start transitions
     * without altering the user's selected volume, balance, or AudioFX configuration.
     */
    fun setTransportScale(scale: Float) {
        val clamped = scale.coerceIn(0f, 1f)
        if (!lastAppliedLeftGain.isNaN() && kotlin.math.abs(clamped - transportScale) <= 0.0005f) return
        transportScale = clamped
        applyBalance(lastConfig)
    }

    fun applyConfig(config: AudioFxConfig) {
        val prevConfig = lastConfig
        lastConfig = config
        applyBalance(config)

        if (attachedSessionId <= 0) return
        // Skip redundant hardware effect rewrites so AudioFlinger never resets/bypasses the chain on transport taps
        if (lastAppliedFxConfig == config && pendingFxConfig == null) return

        val structuralChange = lastAppliedFxConfig == null ||
            prevConfig.masterEnabled != config.masterEnabled ||
            prevConfig.equalizer.enabled != config.equalizer.enabled ||
            prevConfig.sub.enabled != config.sub.enabled ||
            prevConfig.treble.enabled != config.treble.enabled ||
            hasActiveFxProcessing(prevConfig) != hasActiveFxProcessing(config)
        val now = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
        val elapsed = now - lastFxDispatchElapsedMs
        val handler = fxHandler
        if (handler == null) {
            pendingFxConfig = null
            dispatchFxConfigNow(config)
        } else {
            pendingFxConfig = config
            handler.removeCallbacks(flushPendingRunnable)
            val delayMs = if (structuralChange || now == 0L || elapsed >= MIN_FX_IPC_INTERVAL_MS) {
                0L
            } else {
                (MIN_FX_IPC_INTERVAL_MS - elapsed).coerceAtLeast(10L)
            }
            if (delayMs == 0L) {
                handler.post(flushPendingRunnable)
            } else {
                handler.postDelayed(flushPendingRunnable, delayMs)
            }
        }
    }

    private fun dispatchFxConfigNow(config: AudioFxConfig) {
        synchronized(fxLock) {
            if (attachedSessionId <= 0) return
            if (lastAppliedFxConfig == config) return
            lastAppliedFxConfig = config
            lastFxDispatchElapsedMs = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)

            val masterOn = config.masterEnabled
            applyDynamicsOrEq(config, masterOn)
            applySub(config, masterOn)
            applyVirtualizer(config, masterOn)
            applyReverb(config, masterOn)
        }
    }

    private fun applyBalance(config: AudioFxConfig) {
        val mp = mediaPlayerRef?.get() ?: return
        val duckMul = if (isDucked) 0.28f else 1.0f
        val scale = duckMul * transportScale
        val (l, r) = if (config.masterEnabled && config.adjust.enabled) {
            when (config.adjust.position) {
                AdjustPosition.LEFT -> 1.0f to 0.0f
                AdjustPosition.CENTER -> 1.0f to 1.0f
                AdjustPosition.RIGHT -> 0.0f to 1.0f
            }
        } else {
            1.0f to 1.0f
        }
        val outL = (l * scale).coerceIn(0f, 1f)
        val outR = (r * scale).coerceIn(0f, 1f)
        if (!lastAppliedLeftGain.isNaN() &&
            kotlin.math.abs(outL - lastAppliedLeftGain) <= 0.0005f &&
            kotlin.math.abs(outR - lastAppliedRightGain) <= 0.0005f
        ) {
            return
        }
        lastAppliedLeftGain = outL
        lastAppliedRightGain = outR
        runCatching { mp.setVolume(outL, outR) }
    }

    private fun applyDynamicsOrEq(config: AudioFxConfig, masterOn: Boolean) {
        val dp = dynamicsProcessing
        val dpActive = masterOn && hasActiveFxProcessing(config)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && dp != null) {
            var dpFailed = false
            try {
                if (lastDpEnabled != dpActive) {
                    dp.enabled = dpActive
                    lastDpEnabled = dpActive
                }
                if (!dpActive) return

                // Input gain (EQ Gain knob + slight multi-band EQ level lift)
                val gainDb = if (config.equalizer.enabled) {
                    val baseGain = config.equalizer.gainDb.coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB)
                    val nonZeroBands = config.equalizer.bandsDb.count { kotlin.math.abs(it) > 0.05f }
                    val lift = if (nonZeroBands >= 2 || baseGain > 0.05f) 0.70f else 0f
                    (baseGain + lift).coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB)
                } else {
                    0f
                }
                if (lastDpInputGainDb.isNaN() || kotlin.math.abs(gainDb - lastDpInputGainDb) > 0.001f) {
                    dp.setInputGainAllChannelsTo(gainDb)
                    lastDpInputGainDb = gainDb
                }

                // Pre-EQ: exact 10 PlayFi frequency bands using TRUE upper cutoff boundaries
                // (DynamicsProcessing cutoffFrequency specifies the UPPER edge of each band, not the center).
                val eqEnabled = config.equalizer.enabled
                val eqBandsTarget = config.equalizer.bandsDb
                if (lastDpPreEqEnabled != eqEnabled || lastDpPreEqBands != eqBandsTarget) {
                    val preEq = dp.getPreEqByChannelIndex(0)
                    preEq.isEnabled = eqEnabled
                    val upperCutoffs = PRE_EQ_UPPER_CUTOFFS_HZ
                    for (i in 0 until EqualizerState.BAND_COUNT) {
                        val band = preEq.getBand(i)
                        band.isEnabled = eqEnabled
                        band.cutoffFrequency = upperCutoffs[i]
                        band.gain = if (eqEnabled) {
                            eqBandsTarget.getOrElse(i) { 0f }
                                .coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB)
                        } else {
                            0f
                        }
                        preEq.setBand(i, band)
                    }
                    dp.setPreEqAllChannelsTo(preEq)
                    lastDpPreEqEnabled = eqEnabled
                    lastDpPreEqBands = eqBandsTarget
                }

                // Post-EQ: strictly 32-52 Hz Sub (Volume = 0 dB completely OFF) & full-range Treble (0..+24 dB)
                val subVolDb = config.sub.volumeDb.coerceIn(SubState.MIN_VOLUME_DB, SubState.MAX_VOLUME_DB)
                val subActive = config.sub.enabled && subVolDb > 0.01f
                val subVolNorm = (subVolDb / SubState.MAX_VOLUME_DB).coerceIn(0f, 1f)
                val subBaseDb = subVolNorm.toDouble().pow(0.85).toFloat() * 10.0f
                val subBandScale = subVolNorm.toDouble().pow(0.45).toFloat()
                val trebleActive = config.treble.enabled
                val sub32Db = config.sub.gain32HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
                val sub42Db = config.sub.gain42HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
                val sub52Db = config.sub.gain52HzDb.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
                val trebleDb = config.treble.gainDb.coerceIn(TrebleState.MIN_DB, TrebleState.MAX_DB)
                val postEqChanged = lastDpPostSubActive != subActive ||
                    lastDpPostSubVolDb != subVolDb ||
                    lastDpPostSub32Db != sub32Db ||
                    lastDpPostSub42Db != sub42Db ||
                    lastDpPostSub52Db != sub52Db ||
                    lastDpPostTrebleActive != trebleActive ||
                    lastDpPostTrebleDb != trebleDb
                if (postEqChanged) {
                    val postEq = dp.getPostEqByChannelIndex(0)
                    val subModuleOn = config.sub.enabled
                    postEq.isEnabled = subModuleOn || trebleActive

                    // DynamicsProcessing cutoffFrequency specifies the UPPER edge of each band, so
                    // geometric midpoints (36.7, 46.7, 57.7 Hz) center 32, 42, and 52 Hz inside their bands.
                    val b0 = postEq.getBand(0).apply {
                        isEnabled = subModuleOn
                        cutoffFrequency = 36.7f
                        gain = if (subActive) {
                            (subBaseDb + sub32Db * subBandScale).coerceIn(0f, SubState.MAX_GAIN_DB)
                        } else {
                            0f
                        }
                    }
                    val b1 = postEq.getBand(1).apply {
                        isEnabled = subModuleOn
                        cutoffFrequency = 46.7f
                        gain = if (subActive) {
                            (subBaseDb + sub42Db * subBandScale).coerceIn(0f, SubState.MAX_GAIN_DB)
                        } else {
                            0f
                        }
                    }
                    val b2 = postEq.getBand(2).apply {
                        isEnabled = subModuleOn
                        cutoffFrequency = 57.7f
                        gain = if (subActive) {
                            (subBaseDb + sub52Db * subBandScale).coerceIn(0f, SubState.MAX_GAIN_DB)
                        } else {
                            0f
                        }
                    }
                    val b3 = postEq.getBand(3).apply {
                        isEnabled = trebleActive
                        cutoffFrequency = 8500f
                        gain = if (trebleActive && trebleDb > 0.01f) trebleDb * 0.85f else 0f
                    }
                    val b4 = postEq.getBand(4).apply {
                        isEnabled = trebleActive
                        cutoffFrequency = 20000f
                        gain = if (trebleActive && trebleDb > 0.01f) trebleDb else 0f
                    }
                    postEq.setBand(0, b0)
                    postEq.setBand(1, b1)
                    postEq.setBand(2, b2)
                    postEq.setBand(3, b3)
                    postEq.setBand(4, b4)
                    dp.setPostEqAllChannelsTo(postEq)
                    lastDpPostSubActive = subActive
                    lastDpPostSubVolDb = subVolDb
                    lastDpPostSub32Db = sub32Db
                    lastDpPostSub42Db = sub42Db
                    lastDpPostSub52Db = sub52Db
                    lastDpPostTrebleActive = trebleActive
                    lastDpPostTrebleDb = trebleDb
                }

                // Built-in anti-clipping safety ceiling with smooth release to avoid bass pumping
                if (!lastDpLimiterConfigured) {
                    val limiter = dp.getLimiterByChannelIndex(0).apply {
                        isEnabled = true
                        threshold = -0.2f
                        ratio = 16f
                        attackTime = 1.5f
                        releaseTime = 180f
                        postGain = 0f
                    }
                    dp.setLimiterAllChannelsTo(limiter)
                    lastDpLimiterConfigured = true
                }
            } catch (err: Throwable) {
                Log.e(TAG, "DynamicsProcessing runtime failure; switching to legacy Equalizer: ${err.message}", err)
                dpFailed = true
            }
            if (!dpFailed) return
            // Disable & release broken DynamicsProcessing instance so fallback session audio stays audible.
            runCatching { dp.enabled = false }
            runCatching { dp.release() }
            dynamicsProcessing = null
            lastDpEnabled = null
            lastDpInputGainDb = Float.NaN
            lastDpPreEqEnabled = null
            lastDpPreEqBands = null
            lastDpPostSubActive = null
            lastDpPostSubVolDb = Float.NaN
            lastDpPostSub32Db = Float.NaN
            lastDpPostSub42Db = Float.NaN
            lastDpPostSub52Db = Float.NaN
            lastDpPostTrebleActive = null
            lastDpPostTrebleDb = Float.NaN
            lastDpLimiterConfigured = false
            lastEqEnabled = null
            if (legacyEqualizer == null && attachedSessionId > 0) {
                legacyEqualizer = runCatching {
                    Equalizer(0, attachedSessionId).apply { enabled = masterOn }
                }.onFailure { err ->
                    Log.w(TAG, "Legacy Equalizer fallback init failed: ${err.message}", err)
                }.getOrNull()
            }
        }

        // Legacy Equalizer fallback (API 24–27 or devices without DynamicsProcessing)
        val eq = legacyEqualizer ?: return
        runCatching {
            val subVolDb = config.sub.volumeDb.coerceIn(SubState.MIN_VOLUME_DB, SubState.MAX_VOLUME_DB)
            val subActive = config.sub.enabled && subVolDb > 0.01f
            val subVolNorm = (subVolDb / SubState.MAX_VOLUME_DB).coerceIn(0f, 1f)
            val subBaseDb = subVolNorm.toDouble().pow(0.85).toFloat() * 10.0f
            val subBandScale = subVolNorm.toDouble().pow(0.45).toFloat()
            val active = masterOn && hasActiveFxProcessing(config)
            if (lastEqEnabled != active) {
                eq.enabled = active
                lastEqEnabled = active
            }
            if (!active) return
            val range = eq.bandLevelRange
            val minMb = range[0].toInt()
            val maxMb = range[1].toInt()
            val numBands = eq.numberOfBands.toInt()
            val eqLiftDb = if (config.equalizer.enabled &&
                (config.equalizer.bandsDb.count { kotlin.math.abs(it) > 0.05f } >= 2 || config.equalizer.gainDb > 0.05f)
            ) 0.70f else 0f
            for (b in 0 until numBands) {
                val centerHz = eq.getCenterFreq(b.toShort()) / 1000f
                var db = if (config.equalizer.enabled) {
                    config.equalizer.gainDb + eqLiftDb + interpolateEqBandDb(config.equalizer.bandsDb, centerHz)
                } else {
                    0f
                }
                if (subActive && centerHz <= 80f) {
                    val subDb = when {
                        centerHz <= 36.7f -> config.sub.gain32HzDb
                        centerHz <= 46.7f -> config.sub.gain42HzDb
                        else -> config.sub.gain52HzDb
                    }.coerceIn(SubState.MIN_GAIN_DB, SubState.MAX_GAIN_DB)
                    val bandRatio = if (centerHz > 58f) 0.65f else 1f
                    db += ((subBaseDb + subDb * subBandScale) * bandRatio).coerceIn(0f, SubState.MAX_GAIN_DB)
                }
                if (config.treble.enabled && centerHz >= 4500f) {
                    db += config.treble.gainDb.coerceIn(TrebleState.MIN_DB, TrebleState.MAX_DB)
                }
                val mb = (db * 100f).toInt().coerceIn(minMb, maxMb).toShort()
                eq.setBandLevel(b.toShort(), mb)
            }
        }.onFailure { err ->
            Log.w(TAG, "Legacy Equalizer apply failed: ${err.message}", err)
        }
    }

    private fun applySub(config: AudioFxConfig, masterOn: Boolean) {
        val bb = bassBoost ?: return
        runCatching {
            // Never stack wide-band platform BassBoost (60-250 Hz mid-bass) on top of 32-64 Hz sub processing
            bb.enabled = false
        }
    }

    private fun applyVirtualizer(config: AudioFxConfig, masterOn: Boolean) {
        val virt = virtualizer ?: return
        runCatching { virt.enabled = false }
    }

    private fun applyReverb(config: AudioFxConfig, masterOn: Boolean) {
        // Deliberately avoid global session-0 EnvironmentalReverb + dynamic MediaPlayer.attachAuxEffect()
        // on the fallback MediaPlayer path. On Android 10-16+ and emulators, global aux reverb causes
        // AudioFlinger track re-routing (audible sticking/cracking) and native/Binder crashes.
        // Primary music and video playback runs full software reverb in PlayFiPcmAudioPlayer.
        if (masterOn && config.reverb.enabled && config.reverb.volumePercent > 0.01f && !loggedFallbackReverbWarning) {
            loggedFallbackReverbWarning = true
            Log.w(TAG, "Reverb requested on fallback MediaPlayer session FX path (software reverb unavailable in fallback)")
        }
    }

    private fun interpolateEqBandDb(bands: List<Float>, targetHz: Float): Float {
        val freqs = EqualizerState.BAND_FREQUENCIES_HZ
        if (targetHz <= freqs.first()) return bands.firstOrNull() ?: 0f
        if (targetHz >= freqs.last()) return bands.lastOrNull() ?: 0f
        val logTarget = kotlin.math.ln(targetHz.toDouble())
        for (i in 0 until freqs.lastIndex) {
            val f0 = freqs[i]
            val f1 = freqs[i + 1]
            if (targetHz in f0..f1) {
                val log0 = kotlin.math.ln(f0.toDouble())
                val log1 = kotlin.math.ln(f1.toDouble())
                val t = ((logTarget - log0) / (log1 - log0)).toFloat().coerceIn(0f, 1f)
                val v0 = bands.getOrElse(i) { 0f }
                val v1 = bands.getOrElse(i + 1) { 0f }
                return v0 + (v1 - v0) * t
            }
        }
        return 0f
    }

    fun release() {
        val releaseToken = ++sessionToken
        pendingFxConfig = null
        attachedSessionId = 0
        mediaPlayerRef = null
        val isMainThread = runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)
        val handler = fxHandler
        if (isMainThread && handler != null) {
            handler.removeCallbacks(flushPendingRunnable)
            handler.post {
                synchronized(fxLock) {
                    if (sessionToken == releaseToken) {
                        releaseEffectsOnly()
                    }
                }
            }
        } else {
            synchronized(fxLock) {
                if (sessionToken == releaseToken) {
                    releaseEffectsOnly()
                }
            }
        }
    }

    private fun releaseEffectsOnly() {
        fxHandler?.removeCallbacks(flushPendingRunnable)
        pendingFxConfig = null
        lastFxDispatchElapsedMs = 0L
        lastAppliedFxConfig = null
        lastAppliedLeftGain = Float.NaN
        lastAppliedRightGain = Float.NaN
        lastDpEnabled = null
        lastDpInputGainDb = Float.NaN
        lastDpPreEqEnabled = null
        lastDpPreEqBands = null
        lastDpPostSubActive = null
        lastDpPostSubVolDb = Float.NaN
        lastDpPostSub32Db = Float.NaN
        lastDpPostSub42Db = Float.NaN
        lastDpPostSub52Db = Float.NaN
        lastDpPostTrebleActive = null
        lastDpPostTrebleDb = Float.NaN
        lastDpLimiterConfigured = false
        lastEqEnabled = null
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dynamicsProcessing?.release()
            }
        }
        dynamicsProcessing = null
        runCatching { legacyEqualizer?.release() }
        legacyEqualizer = null
        runCatching { bassBoost?.release() }
        bassBoost = null
        runCatching { virtualizer?.release() }
        virtualizer = null
    }

    companion object {
        private const val TAG = "PlayFiAudioFx"
        private const val MIN_FX_IPC_INTERVAL_MS = 33L

        // Upper cutoff frequencies for PlayFi's 10 EQ bands (42 .. 16000 Hz):
        // 42/64 boundary = sqrt(42*64) = 51.85 Hz; 64 Hz upper = 79.0 Hz (center = sqrt(51.85*79) = 64.0 Hz, < 80 Hz mid-bass).
        private val PRE_EQ_UPPER_CUTOFFS_HZ = floatArrayOf(
            51.85f, 79f, 181f, 362f, 715.5f, 1414f, 2828f, 5657f, 11314f, 20000f,
        )

        /**
         * Returns true when EQ, Gain, Sub Bass, or Treble introduces any non-neutral processing.
         * Used on the fallback MediaPlayer session-FX path so Flat bypasses DynamicsProcessing
         * (including its limiter) for genuinely neutral output.
         */
        internal fun hasActiveFxProcessing(config: AudioFxConfig): Boolean {
            if (!config.masterEnabled) return false
            val eqActive = config.equalizer.enabled && (
                kotlin.math.abs(config.equalizer.gainDb) > 0.05f ||
                    config.equalizer.bandsDb.any { kotlin.math.abs(it) > 0.05f }
                )
            val subActive = config.sub.enabled &&
                config.sub.volumeDb.coerceIn(SubState.MIN_VOLUME_DB, SubState.MAX_VOLUME_DB) > 0.01f
            val trebleActive = config.treble.enabled &&
                config.treble.gainDb.coerceIn(TrebleState.MIN_DB, TrebleState.MAX_DB) > 0.01f
            return eqActive || subActive || trebleActive
        }
    }
}
