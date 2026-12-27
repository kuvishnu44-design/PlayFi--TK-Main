package com.example.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Real-time software-DSP audio player for device audio files (MP3, FLAC, WAV, AAC, M4A, OGG, etc.).
 *
 * Engineered for crack-free, glitch-free playback both with AudioFX enabled and disabled:
 *  - Generous ~500 ms AudioTrack jitter buffer (~125 ms prefill) with URGENT_AUDIO priority
 *  - Non-blocking dual-side MediaCodec pumping (zero 8 ms input/output stall loops)
 *  - Full short-write loop preserving unwritten frames across pause/resume (zero dropped frames)
 *  - Automatic AudioTrack rebuild on ERROR_DEAD_OBJECT during app/route switching
 *  - Buffer-remaining bounds checking + support for 16-bit, 24-bit, 32-bit, and float PCM
 *  - Sample-rate-normalized per-frame stereo-locked ducking smoothing (zero L/R zippering)
 *  - Zero-allocation PlayFiDspProcessor per block
 */
class PlayFiPcmAudioPlayer(
    private val context: Context,
    private val uriString: String,
    initialConfig: AudioFxConfig,
    private val startPositionMs: Int = 0,
    private val initialSpeed: Float = 1.0f,
    private val initialDucked: Boolean = false,
    private val startPaused: Boolean = false,
    private val videoSyncMode: Boolean = false,
    private val onPrepared: (durationMs: Int) -> Unit = {},
    private val onNoAudioTrack: () -> Unit = {},
    private val onCompletion: () -> Unit = {},
    private val onError: (Throwable) -> Unit = {},
    private val onPlaybackStarted: (positionMs: Long) -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Object()

    @Volatile
    private var currentConfig: AudioFxConfig = initialConfig

    @Volatile
    private var processor: PlayFiDspProcessor? = null

    @Volatile
    private var headphonesConnected: Boolean = true

    @Volatile
    private var released = false

    @Volatile
    private var paused = startPaused

    @Volatile
    private var targetSpeed = initialSpeed.coerceIn(0.25f, 3.0f)

    @Volatile
    private var driftCompensationRatio = 1.0f

    @Volatile
    private var lastAppliedTrackSpeed = 1.0f

    @Volatile
    private var pendingSpeedUpdate = false

    @Volatile
    private var pendingDriftUpdate = false

    private var lastPlaybackParamsUpdateNs = 0L

    @Volatile
    private var targetGain = if (initialDucked) 0.28f else 1.0f

    @Volatile
    private var pendingSeekMs: Int = startPositionMs.coerceAtLeast(0)

    @Volatile
    private var pendingSeekGen: Long = 0L

    @Volatile
    private var activeExecSeekGen: Long = 0L

    @Volatile
    private var prefillReadyForGen: Long = -1L

    @Volatile
    private var prefillNotifiedGen: Long = -1L

    @Volatile
    private var awaitingSyncedStart: Boolean = false

    @Volatile
    private var onSeekPreparedCallback: ((Long, Long) -> Unit)? = null

    @Volatile
    private var hasPendingSeek: Boolean = startPositionMs > 0

    @Volatile
    private var currentPosMsInternal: Long = startPositionMs.coerceAtLeast(0).toLong()

    @Volatile
    private var durationMsInternal: Int = 0

    @Volatile
    private var isPreparedInternal: Boolean = false

    @Volatile
    private var audioTrackRef: AudioTrack? = null

    @Volatile
    private var trackStartedFlag: Boolean = false

    @Volatile
    private var currentTrackVolume: Float = 0f

    @Volatile
    private var volumeRampGeneration: Long = 0L

    @Volatile
    private var workerAlive = false

    @Volatile
    private var errored = false

    @Volatile
    private var completed = false

    @Volatile
    private var needsTrackRebuild = false

    @Volatile
    private var framesWrittenSinceFlush: Long = 0L

    @Volatile
    private var basePtsMsAtFlush: Long = startPositionMs.coerceAtLeast(0).toLong()

    @Volatile
    private var activeSampleRate: Int = 48_000

    @Volatile
    var underrunCountObserved: Int = 0
        private set

    @Volatile
    var underrunRecoveryCount: Int = 0
        private set

    private val underrunMonitor = PlayFiUnderrunMonitor()

    private var workerThread: Thread? = null

    val isPrepared: Boolean
        get() = isPreparedInternal

    val isReleased: Boolean
        get() = released

    val isCompleted: Boolean
        get() = completed

    val isErrored: Boolean
        get() = errored

    val isAlive: Boolean
        get() = !released && !errored && !completed && (workerAlive || workerThread?.isAlive == true)

    val isPlaying: Boolean
        get() = isPreparedInternal && !paused && !released && !errored && !completed

    val currentPositionMs: Int
        get() = currentPosMsInternal.toInt().coerceAtLeast(0)

    val durationMs: Int
        get() = durationMsInternal

    val hasStartedAudioOutput: Boolean
        get() = trackStartedFlag

    val currentAudiblePositionMs: Long
        get() = currentPosMsInternal.coerceAtLeast(0L)

    fun start() {
        synchronized(lock) {
            if (workerThread != null || released) return
            workerThread = Thread(
                { runDecodeLoop() },
                "PlayFi-PCM-DSP",
            ).apply {
                priority = Thread.MAX_PRIORITY
                isDaemon = true
                start()
            }
        }
    }

    fun applyConfig(config: AudioFxConfig) {
        if (currentConfig == config) return
        currentConfig = config
        processor?.applyConfig(config)
    }

    fun setHeadphonesConnected(connected: Boolean) {
        if (headphonesConnected == connected) return
        headphonesConnected = connected
        processor?.setHeadphonesConnected(connected)
    }

    fun setDucking(ducked: Boolean) {
        val nextGain = if (ducked) 0.28f else 1.0f
        if (targetGain == nextGain) return
        targetGain = nextGain
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 3.0f)
        if (clamped == targetSpeed) return
        targetSpeed = clamped
        pendingSpeedUpdate = true
    }

    fun setDriftCompensationRatio(ratio: Float) {
        val clamped = ratio.coerceIn(0.97f, 1.03f)
        val isResetToUnity = clamped == 1.0f && driftCompensationRatio != 1.0f
        if (!isResetToUnity && kotlin.math.abs(clamped - driftCompensationRatio) < DRIFT_UPDATE_MIN_DELTA) return
        driftCompensationRatio = clamped
        pendingDriftUpdate = true
    }

    private fun maybeApplyPendingPlaybackParams(track: AudioTrack, forceImmediate: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || released) return
        if (!forceImmediate && !trackStartedFlag) return
        val speedUrgent = pendingSpeedUpdate
        val driftPending = pendingDriftUpdate
        if (!forceImmediate && !speedUrgent && !driftPending) return
        val effectiveSpeed = (targetSpeed * driftCompensationRatio).coerceIn(0.25f, 3.0f)
        if (kotlin.math.abs(effectiveSpeed - lastAppliedTrackSpeed) < 1e-4f) {
            pendingSpeedUpdate = false
            pendingDriftUpdate = false
            return
        }
        val isResetToUnity = driftCompensationRatio == 1.0f && driftPending
        val nowNs = System.nanoTime()
        val urgent = forceImmediate || speedUrgent || isResetToUnity
        if (!urgent && lastPlaybackParamsUpdateNs > 0L &&
            (nowNs - lastPlaybackParamsUpdateNs) < PLAYBACK_PARAMS_MIN_INTERVAL_NS
        ) {
            return
        }
        runCatching {
            val params = PlaybackParams().setSpeed(effectiveSpeed).setPitch(1.0f)
            track.playbackParams = params
            lastAppliedTrackSpeed = effectiveSpeed
            lastPlaybackParamsUpdateNs = nowNs
            pendingSpeedUpdate = false
            pendingDriftUpdate = false
            if (paused && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
            }
        }
    }

    fun seekTo(positionMs: Int) {
        val clamped = if (durationMsInternal > 0) {
            positionMs.coerceIn(0, durationMsInternal)
        } else {
            positionMs.coerceAtLeast(0)
        }
        synchronized(lock) {
            pendingSeekMs = clamped
            pendingSeekGen++
            awaitingSyncedStart = false
            onSeekPreparedCallback = null
            prefillReadyForGen = -1L
            prefillNotifiedGen = -1L
            hasPendingSeek = true
            currentPosMsInternal = clamped.toLong()
            lock.notifyAll()
        }
    }

    /**
     * Immediately silences and flushes buffered AudioTrack PCM while waiting for a seek or scrub,
     * preventing stale audio from playing past the user's seek gesture.
     */
    fun pauseForSeek() {
        val track: AudioTrack?
        synchronized(lock) {
            if (released) return
            paused = true
            awaitingSyncedStart = true
            ++volumeRampGeneration
            currentTrackVolume = 0f
            track = audioTrackRef
            trackStartedFlag = false
            lock.notifyAll()
        }
        if (track != null) {
            runCatching {
                track.setVolume(0f)
                track.pause()
                track.flush()
            }
        }
    }

    /**
     * Seeks the audio extractor & decoder to [positionMs] under [seekGen], pre-fills DSP-processed
     * PCM into AudioTrack while holding hardware playback paused, and invokes [onPreparedForGen]
     * as soon as the audio track is ready to start in sample-accurate lockstep with video.
     */
    fun seekToSynced(
        positionMs: Int,
        seekGen: Long,
        awaitSyncedStart: Boolean = true,
        onPreparedForGen: (seekGen: Long, actualAudioPtsMs: Long) -> Unit,
    ) {
        val clamped = if (durationMsInternal > 0) {
            positionMs.coerceIn(0, durationMsInternal)
        } else {
            positionMs.coerceAtLeast(0)
        }
        val track: AudioTrack?
        synchronized(lock) {
            if (released) return
            pendingSeekMs = clamped
            pendingSeekGen = seekGen
            hasPendingSeek = true
            this.awaitingSyncedStart = awaitSyncedStart
            this.onSeekPreparedCallback = onPreparedForGen
            prefillReadyForGen = -1L
            prefillNotifiedGen = -1L
            if (awaitSyncedStart) {
                paused = true
            }
            ++volumeRampGeneration
            currentTrackVolume = 0f
            track = audioTrackRef
            trackStartedFlag = false
            currentPosMsInternal = clamped.toLong()
            lock.notifyAll()
        }
        if (track != null) {
            runCatching {
                track.setVolume(0f)
                track.pause()
                track.flush()
            }
        }
    }

    /**
     * Releases the prefilled audio buffer for [seekGen] at the exact instant the video decoder
     * starts presenting its matching frame. Obsolete generations are safely ignored.
     */
    fun resumeSynced(seekGen: Long) {
        val track: AudioTrack?
        val fadeGen: Long
        val startPrebuffered: Boolean
        synchronized(lock) {
            if (released || errored) return
            if (hasPendingSeek || activeExecSeekGen != seekGen) return
            awaitingSyncedStart = false
            paused = false
            track = audioTrackRef
            fadeGen = ++volumeRampGeneration
            startPrebuffered = track != null && !trackStartedFlag && prefillReadyForGen == seekGen
            lock.notifyAll()
        }
        if (track != null && startPrebuffered) {
            val ok = runCatching {
                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioTrack not initialized (state=${track.state})")
                }
                currentTrackVolume = 0f
                track.setVolume(0f)
                track.play()
                pendingSpeedUpdate = true
                true
            }.getOrDefault(false)
            if (ok) {
                synchronized(lock) {
                    trackStartedFlag = true
                }
                startTrackFadeIn(track, 0f, fadeGen)
            } else {
                synchronized(lock) {
                    if (!released && !errored) {
                        needsTrackRebuild = true
                        trackStartedFlag = false
                        currentTrackVolume = 0f
                        lock.notifyAll()
                    }
                }
            }
        }
    }

    fun pause() {
        val track: AudioTrack?
        val gen: Long
        val startVol: Float
        val startedNow: Boolean
        synchronized(lock) {
            if (released || paused) return
            paused = true
            track = audioTrackRef
            startedNow = trackStartedFlag
            gen = ++volumeRampGeneration
            startVol = currentTrackVolume
            lock.notifyAll()
        }
        if (track != null && startedNow) {
            // Smoothly ramp hardware output to silence BEFORE pausing so buffered PCM never pops or bursts
            PlayFiVolumeRampScheduler.scheduleRamp(
                startGain = startVol,
                targetGain = 0f,
                durationMs = PAUSE_FADE_OUT_MS,
                isStillValid = {
                    gen == volumeRampGeneration && paused && !released && audioTrackRef === track
                },
                onStep = { vol ->
                    currentTrackVolume = vol
                    runCatching { track.setVolume(vol) }
                },
                onComplete = {
                    val shouldPause = synchronized(lock) {
                        if (gen == volumeRampGeneration && paused && !released && audioTrackRef === track) {
                            currentTrackVolume = 0f
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldPause) {
                        runCatching {
                            track.setVolume(0f)
                            track.pause()
                        }
                    }
                },
            )
        } else if (track != null) {
            currentTrackVolume = 0f
            runCatching { track.setVolume(0f) }
        }
    }

    fun resume() {
        val track: AudioTrack?
        val gen: Long
        val startVol: Float
        val shouldStartTrack: Boolean
        synchronized(lock) {
            if (released || errored || completed) return
            if (!paused && !awaitingSyncedStart) return
            awaitingSyncedStart = false
            paused = false
            track = audioTrackRef
            gen = ++volumeRampGeneration
            shouldStartTrack = trackStartedFlag && !hasPendingSeek
            startVol = if (track != null && runCatching { track.playState != AudioTrack.PLAYSTATE_PLAYING }.getOrDefault(true)) {
                0f
            } else {
                currentTrackVolume
            }
            lock.notifyAll()
        }
        if (track != null && shouldStartTrack) {
            // Verify AudioTrack is still initialized & alive; if the OS reclaimed HAL resources while paused,
            // trigger an immediate worker-thread AudioTrack rebuild instead of playing silently on a dead track.
            val startResult = runCatching {
                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioTrack is not initialized (state=${track.state})")
                }
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    currentTrackVolume = 0f
                    track.setVolume(0f)
                    track.play()
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        throw IllegalStateException("AudioTrack failed to enter PLAYING state (playState=${track.playState})")
                    }
                    pendingSpeedUpdate = true
                }
            }
            if (startResult.isSuccess) {
                startTrackFadeIn(track, startVol, gen)
                notifyPlaybackStarted(currentPosMsInternal)
            } else {
                synchronized(lock) {
                    if (!released && !errored && !completed) {
                        needsTrackRebuild = true
                        trackStartedFlag = false
                        currentTrackVolume = 0f
                        lock.notifyAll()
                    }
                }
            }
        }
    }

    fun release() {
        val toJoin: Thread?
        val track: AudioTrack?
        synchronized(lock) {
            if (released) return
            released = true
            paused = false
            volumeRampGeneration++
            track = audioTrackRef
            trackStartedFlag = false
            currentTrackVolume = 0f
            toJoin = workerThread
            workerThread = null
            lock.notifyAll()
        }
        if (toJoin != null && toJoin !== Thread.currentThread()) {
            runCatching { toJoin.interrupt() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Never stall the UI/RenderThread on AudioFlinger Binder IPC (setVolume/pause/flush)
            if (track != null) {
                teardownExecutor.execute {
                    runCatching {
                        track.setVolume(0f)
                        track.pause()
                        track.flush()
                    }
                }
            }
        } else {
            runCatching {
                track?.setVolume(0f)
                track?.pause()
                track?.flush()
            }
            if (toJoin != null && toJoin !== Thread.currentThread()) {
                try {
                    toJoin.join(120L)
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    private fun notifyPlaybackStarted(positionMs: Long) {
        if (released || paused) return
        val pos = positionMs.coerceAtLeast(0L)
        mainHandler.post {
            if (!released && !paused) {
                onPlaybackStarted(pos)
            }
        }
    }

    private fun startTrackFadeIn(track: AudioTrack, startGain: Float, gen: Long) {
        PlayFiVolumeRampScheduler.scheduleRamp(
            startGain = startGain,
            targetGain = 1f,
            durationMs = START_FADE_IN_MS,
            isStillValid = {
                gen == volumeRampGeneration && !paused && !released && audioTrackRef === track
            },
            onStep = { vol ->
                currentTrackVolume = vol
                runCatching { track.setVolume(vol) }
            },
        )
    }

    private fun runDecodeLoop() {
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        }
        workerAlive = true
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        var completedNormally = false

        try {
            val parsedUri = Uri.parse(uriString)
            extractor = MediaExtractor().apply {
                if (parsedUri.scheme.equals("file", ignoreCase = true) && !parsedUri.path.isNullOrBlank()) {
                    runCatching { setDataSource(parsedUri.path!!) }
                        .onFailure { setDataSource(context, parsedUri, null) }
                } else {
                    setDataSource(context, parsedUri, null)
                }
            }

            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || inputFormat == null) {
                if (videoSyncMode) {
                    mainHandler.post {
                        if (!released) onNoAudioTrack()
                    }
                    return
                }
                throw IllegalStateException("No audio track found in media")
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalStateException("Missing audio MIME type")
            val durationUs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inputFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            durationMsInternal = (durationUs / 1000L).toInt().coerceAtLeast(0)

            runCatching { inputFormat.setInteger(MediaFormat.KEY_PRIORITY, 0) }
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(inputFormat, null, null, 0)
                start()
            }

            var sampleRate = if (inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 192_000)
            } else {
                48_000
            }
            var channelCount = if (inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            } else {
                2
            }
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            var trackBufferBytes = 0
            var prefillBytes = 0
            var hasCapturedFirstPtsAfterFlush = false

            var inputEnvelope = TransportFadeEnvelope(sampleRate.toFloat(), INPUT_FADE_IN_MS, PAUSE_FADE_OUT_MS.toFloat())
            var lastAppliedDspConfig: AudioFxConfig? = null

            fun buildAudioTrack(sr: Int): Pair<AudioTrack, Int> {
                val minBuf = AudioTrack.getMinBufferSize(
                    sr,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(DSP_BLOCK_FRAMES * 4 * 4)
                // Music mode uses a ~2000 ms buffer cushion at <=48 kHz (384 KB @ 48 kHz; 1500 ms above 48 kHz)
                // to absorb multitasking CPU/GC/flash stalls when other apps load without bloating RAM.
                // Video sync mode uses a ~1000 ms cushion so H.264/HEVC decode bursts & GPU shaders never drain AudioTrack.
                val targetBuf = if (videoSyncMode) {
                    max(minBuf * 8, sr * 4)
                } else if (sr <= 48_000) {
                    max(minBuf * 8, sr * 8)
                } else {
                    max(minBuf * 8, sr * 6)
                }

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
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build(),
                    )
                    .setBufferSizeInBytes(targetBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)

                // Do NOT set PERFORMANCE_MODE_POWER_SAVING: OEM power-saving AudioFlinger threads
                // throttle scheduling/clocks and crackle when other foreground apps play audio or use heavy UI.
                val newTrack = builder.build()
                if (newTrack.state != AudioTrack.STATE_INITIALIZED) {
                    val state = newTrack.state
                    runCatching { newTrack.release() }
                    throw IllegalStateException("AudioTrack failed to initialize (state=$state, sr=$sr)")
                }

                // Always begin silently at 0f and ramp up after prefill + play()
                currentTrackVolume = 0f
                lastAppliedTrackSpeed = 1.0f
                lastPlaybackParamsUpdateNs = 0L
                pendingSpeedUpdate = false
                pendingDriftUpdate = false
                runCatching { newTrack.setVolume(0f) }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && targetSpeed != 1.0f) {
                    runCatching {
                        newTrack.playbackParams = PlaybackParams().setSpeed(targetSpeed).setPitch(1.0f)
                        lastAppliedTrackSpeed = targetSpeed
                        lastPlaybackParamsUpdateNs = System.nanoTime()
                    }
                }
                return newTrack to targetBuf
            }

            fun initTrackAndProcessor(sr: Int, ch: Int, enc: Int): AudioTrack {
                sampleRate = sr
                activeSampleRate = sr
                channelCount = ch
                pcmEncoding = enc
                val initCfg = currentConfig
                val dsp = PlayFiDspProcessor(sr.toFloat()).apply {
                    setHeadphonesConnected(headphonesConnected)
                    applyConfig(initCfg)
                }
                lastAppliedDspConfig = initCfg
                processor = dsp
                inputEnvelope = TransportFadeEnvelope(sr.toFloat(), INPUT_FADE_IN_MS, PAUSE_FADE_OUT_MS.toFloat())

                val (newTrack, targetBuf) = buildAudioTrack(sr)
                trackBufferBytes = targetBuf
                trackStartedFlag = false
                prefillBytes = 0
                framesWrittenSinceFlush = 0L
                basePtsMsAtFlush = currentPosMsInternal
                hasCapturedFirstPtsAfterFlush = false
                return newTrack
            }

            fun rebuildDeadTrack(): AudioTrack? {
                if (released) return null
                return runCatching {
                    val old = track
                    runCatching {
                        old?.setVolume(0f)
                        old?.pause()
                        old?.flush()
                        old?.release()
                    }
                    val (rebuilt, targetBuf) = buildAudioTrack(sampleRate)
                    track = rebuilt
                    audioTrackRef = rebuilt
                    trackBufferBytes = targetBuf
                    trackStartedFlag = false
                    prefillBytes = 0
                    framesWrittenSinceFlush = 0L
                    basePtsMsAtFlush = currentPosMsInternal
                    hasCapturedFirstPtsAfterFlush = false
                    inputEnvelope.resetSilent()
                    runCatching {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                    }
                    rebuilt
                }.getOrNull()
            }

            fun notifySeekPrefillReadyIfNeeded() {
                val cb: ((Long, Long) -> Unit)?
                val gen: Long
                val ptsMs: Long
                synchronized(lock) {
                    val execGen = activeExecSeekGen
                    if (!awaitingSyncedStart || prefillNotifiedGen == execGen || hasPendingSeek || released) {
                        return
                    }
                    prefillReadyForGen = execGen
                    prefillNotifiedGen = execGen
                    cb = onSeekPreparedCallback
                    gen = execGen
                    ptsMs = basePtsMsAtFlush
                }
                if (cb != null) {
                    mainHandler.post {
                        if (!released && !hasPendingSeek && activeExecSeekGen == gen) {
                            cb(gen, ptsMs)
                        }
                    }
                }
            }

            var trimBeforeUs = 0L
            var totalTrimmedFrames = 0L
            if (hasPendingSeek) {
                val seekUs = synchronized(lock) {
                    hasPendingSeek = false
                    activeExecSeekGen = pendingSeekGen
                    pendingSeekMs.toLong() * 1000L
                }
                if (seekUs > 0L) {
                    extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val landedUs = extractor.sampleTime
                    if (landedUs < 0L || (seekUs - landedUs) > MAX_TRIM_SECONDS * 1_000_000L) {
                        extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    }
                    trimBeforeUs = seekUs
                    totalTrimmedFrames = 0L
                }
            }

            track = initTrackAndProcessor(sampleRate, channelCount, pcmEncoding)
            audioTrackRef = track
            isPreparedInternal = true
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            }
            mainHandler.post {
                if (!released) onPrepared(durationMsInternal)
            }

            val bufferInfo = MediaCodec.BufferInfo()
            val audioTimestamp = android.media.AudioTimestamp()
            var inputEos = false
            var outputEos = false
            var smoothGain = targetGain
            var stereoFloatScratch = FloatArray(DSP_BLOCK_FRAMES * 2)
            var pcmOutScratch = ShortArray(DSP_BLOCK_FRAMES * 2)
            var byteReadScratch = ByteArray(DSP_BLOCK_FRAMES * 8 * 2)
            var cachedDuckSr = -1
            var cachedDuckAlpha = 0.004f
            var lastHeadQueryNs = 0L
            var lastUnderrunQueryNs = 0L
            var lastCachedHeadFrames = 0L
            var headOffsetFrames = 0L
            var lastUnderrunCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching { track?.underrunCount ?: 0 }.getOrDefault(0)
            } else {
                0
            }
            var eosStallCount = 0
            var codecStallCount = 0

            while (!released) {
                // Keep video audio thread alive after audio EOS so backward seeks restore audio seamlessly
                if (outputEos && videoSyncMode) {
                    notifySeekPrefillReadyIfNeeded()
                    val activeTrack = track
                    if (!trackStartedFlag && !paused && !awaitingSyncedStart && activeTrack != null && prefillBytes > 0) {
                        val startGen = synchronized(lock) {
                            if (paused || released || awaitingSyncedStart) null else {
                                currentTrackVolume = 0f
                                val ok = runCatching {
                                    activeTrack.setVolume(0f)
                                    activeTrack.play()
                                    applyTrackPlaybackSpeed(activeTrack, targetSpeed)
                                    true
                                }.getOrDefault(false)
                                if (ok) {
                                    trackStartedFlag = true
                                    ++volumeRampGeneration
                                } else {
                                    null
                                }
                            }
                        }
                        if (startGen != null) {
                            startTrackFadeIn(activeTrack, 0f, startGen)
                        }
                    }
                    synchronized(lock) {
                        while (outputEos && !released && !hasPendingSeek) {
                            try {
                                lock.wait(100L)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                    }
                    if (released) break
                }

                // Drain queued PCM in music mode at EOS while respecting pause & backward seek
                if (outputEos && !videoSyncMode) {
                    val activeTrack = track
                    if (!trackStartedFlag && !released && !paused && !awaitingSyncedStart && activeTrack != null && prefillBytes > 0) {
                        val startGen = synchronized(lock) {
                            if (paused || released || awaitingSyncedStart) null else {
                                currentTrackVolume = 0f
                                val ok = runCatching {
                                    activeTrack.setVolume(0f)
                                    activeTrack.play()
                                    applyTrackPlaybackSpeed(activeTrack, targetSpeed)
                                    true
                                }.getOrDefault(false)
                                if (ok) {
                                    trackStartedFlag = true
                                    ++volumeRampGeneration
                                } else {
                                    null
                                }
                            }
                        }
                        if (startGen != null) {
                            startTrackFadeIn(activeTrack, 0f, startGen)
                            notifyPlaybackStarted(currentPosMsInternal)
                        }
                    }

                    if (!released && !hasPendingSeek) {
                        val queuedForDrain = if (activeTrack != null &&
                            activeTrack.state == AudioTrack.STATE_INITIALIZED &&
                            trackStartedFlag &&
                            framesWrittenSinceFlush > 0L
                        ) {
                            val rawHead = runCatching {
                                activeTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                            }.getOrDefault(framesWrittenSinceFlush + headOffsetFrames)
                            if (rawHead > framesWrittenSinceFlush + headOffsetFrames && headOffsetFrames == 0L) {
                                headOffsetFrames = rawHead
                            } else if (rawHead < headOffsetFrames) {
                                headOffsetFrames = 0L
                            }
                            val halConsumed = (rawHead - headOffsetFrames).coerceAtLeast(0L)
                            (framesWrittenSinceFlush - halConsumed).coerceIn(0L, (trackBufferBytes / 4).toLong())
                        } else {
                            0L
                        }
                        val effSpeed = (targetSpeed * driftCompensationRatio).coerceIn(0.25f, 3.0f)
                        val maxDrainWaitMs = if (queuedForDrain > 0L) {
                            ((queuedForDrain * 1000.0) / (activeSampleRate.coerceAtLeast(8_000) * effSpeed))
                                .toLong()
                                .coerceIn(0L, 2_000L)
                        } else {
                            0L
                        }
                        var waitedPlayingMs = 0L
                        while (!released && !hasPendingSeek) {
                            if (paused) {
                                synchronized(lock) {
                                    while (paused && !released && !hasPendingSeek) {
                                        try {
                                            lock.wait(60L)
                                        } catch (_: InterruptedException) {
                                            break
                                        }
                                    }
                                }
                                continue
                            }
                            if (waitedPlayingMs >= maxDrainWaitMs) break
                            if (activeTrack == null || activeTrack.state != AudioTrack.STATE_INITIALIZED) break
                            val rawHead = runCatching {
                                activeTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                            }.getOrDefault(framesWrittenSinceFlush + headOffsetFrames)
                            if (rawHead > framesWrittenSinceFlush + headOffsetFrames && headOffsetFrames == 0L) {
                                headOffsetFrames = rawHead
                            } else if (rawHead < headOffsetFrames) {
                                headOffsetFrames = 0L
                            }
                            val halConsumed = (rawHead - headOffsetFrames).coerceAtLeast(0L)
                            if (halConsumed >= framesWrittenSinceFlush) break
                            val slice = minOf(40L, maxDrainWaitMs - waitedPlayingMs).coerceAtLeast(1L)
                            synchronized(lock) {
                                if (!paused && !released && !hasPendingSeek) {
                                    try {
                                        lock.wait(slice)
                                    } catch (_: InterruptedException) {
                                        break
                                    }
                                }
                            }
                            if (!paused) {
                                waitedPlayingMs += slice
                            }
                        }
                    }

                    if (released) break
                    if (!hasPendingSeek) break
                }

                // Wait cleanly while paused unless pre-decoding for an active seek barrier
                synchronized(lock) {
                    while (paused && !released && !hasPendingSeek &&
                        (!awaitingSyncedStart || prefillNotifiedGen == activeExecSeekGen)
                    ) {
                        try {
                            lock.wait(60L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
                if (released) break

                // Rebuild AudioTrack immediately only when active (never fight AudioFlinger while paused by another app)
                if (needsTrackRebuild && (!paused || (awaitingSyncedStart && prefillNotifiedGen != activeExecSeekGen))) {
                    needsTrackRebuild = false
                    val rebuilt = rebuildDeadTrack()
                    if (rebuilt == null) {
                        throw IllegalStateException("AudioTrack rebuild after resume failed")
                    }
                    lastCachedHeadFrames = 0L
                    lastHeadQueryNs = 0L
                    headOffsetFrames = 0L
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                    }
                }

                // Handle seek cleanly with immediate flush + codec flush + DSP state reset + sample-exact trim
                val seekTargetPair: Pair<Int, Long>? = synchronized(lock) {
                    if (hasPendingSeek) {
                        hasPendingSeek = false
                        pendingSeekMs to pendingSeekGen
                    } else {
                        null
                    }
                }
                if (seekTargetPair != null) {
                    val (seekTargetMs, seekGen) = seekTargetPair
                    activeExecSeekGen = seekGen
                    prefillReadyForGen = -1L
                    prefillNotifiedGen = -1L
                    val activeTrack = track
                    if (activeTrack != null) {
                        synchronized(lock) {
                            ++volumeRampGeneration
                            trackStartedFlag = false
                        }
                        currentTrackVolume = 0f
                        runCatching {
                            activeTrack.setVolume(0f)
                            activeTrack.pause()
                            activeTrack.flush()
                        }
                    } else {
                        synchronized(lock) { trackStartedFlag = false }
                    }
                    val seekUs = seekTargetMs.toLong() * 1000L
                    extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    if (seekUs > 0L) {
                        val landedUs = extractor.sampleTime
                        if (landedUs < 0L || (seekUs - landedUs) > MAX_TRIM_SECONDS * 1_000_000L) {
                            extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        }
                    }
                    codec.flush()
                    processor?.resetStates()
                    inputEnvelope.resetSilent()
                    prefillBytes = 0
                    framesWrittenSinceFlush = 0L
                    lastCachedHeadFrames = 0L
                    lastHeadQueryNs = 0L
                    headOffsetFrames = 0L
                    driftCompensationRatio = 1.0f
                    pendingDriftUpdate = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        lastUnderrunCount = runCatching { track?.underrunCount ?: 0 }.getOrDefault(0)
                    }
                    basePtsMsAtFlush = seekTargetMs.toLong()
                    hasCapturedFirstPtsAfterFlush = false
                    trimBeforeUs = if (seekTargetMs > 0) seekUs else 0L
                    totalTrimmedFrames = 0L
                    inputEos = false
                    outputEos = false
                    eosStallCount = 0
                    codecStallCount = 0
                    currentPosMsInternal = seekTargetMs.toLong()
                    continue
                }

                // Apply any deferred speed or drift-compensation PlaybackParams exclusively on the audio worker thread
                val paramTrack = track
                if (paramTrack != null && trackStartedFlag && !paused) {
                    maybeApplyPendingPlaybackParams(paramTrack)
                }

                // 1. Feed compressed input packets non-blockingly so we NEVER stall draining output
                var madeProgress = false
                if (!inputEos) {
                    var fedCount = 0
                    while (fedCount < 4 && !released) {
                        val inIndex = codec.dequeueInputBuffer(0L)
                        if (inIndex < 0) break
                        madeProgress = true
                        fedCount++
                        val inBuf = codec.getInputBuffer(inIndex)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEos = true
                                break
                            } else {
                                codec.queueInputBuffer(
                                    inIndex,
                                    0,
                                    sampleSize,
                                    extractor.sampleTime.coerceAtLeast(0L),
                                    0,
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                // 2. Drain decoded PCM frames non-blockingly; wait only when both sides idle
                val outTimeout = if (madeProgress) 0L else IDLE_WAIT_US
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, outTimeout)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!paused) {
                            if (inputEos) {
                                eosStallCount++
                                if (eosStallCount >= EOS_STALL_LIMIT) {
                                    outputEos = true
                                }
                            } else if (!madeProgress) {
                                codecStallCount++
                                if (codecStallCount >= CODEC_STALL_LIMIT) {
                                    throw IllegalStateException("Audio MediaCodec decoder stalled")
                                }
                            } else {
                                codecStallCount = 0
                            }
                        } else {
                            eosStallCount = 0
                            codecStallCount = 0
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        eosStallCount = 0
                        codecStallCount = 0
                        val fmt = codec.outputFormat
                        val newSr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 192_000)
                        } else {
                            sampleRate
                        }
                        val newCh = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        } else {
                            channelCount
                        }
                        val newEnc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                            fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        ) {
                            fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else {
                            AudioFormat.ENCODING_PCM_16BIT
                        }
                        if (newSr != sampleRate) {
                            runCatching {
                                track?.pause()
                                track?.flush()
                                track?.release()
                            }
                            track = initTrackAndProcessor(newSr, newCh, newEnc)
                            audioTrackRef = track
                            lastCachedHeadFrames = 0L
                            lastHeadQueryNs = 0L
                            headOffsetFrames = 0L
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                lastUnderrunCount = runCatching { track?.underrunCount ?: 0 }.getOrDefault(0)
                            }
                        } else {
                            channelCount = newCh
                            pcmEncoding = newEnc
                        }
                    }

                    outIndex >= 0 -> {
                        eosStallCount = 0
                        codecStallCount = 0
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputEos = true
                        }
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0 && !released) {
                            val safeOffset = bufferInfo.offset.coerceIn(0, outBuf.capacity())
                            val safeEnd = (safeOffset + bufferInfo.size).coerceIn(safeOffset, outBuf.capacity())
                            outBuf.position(safeOffset)
                            outBuf.limit(safeEnd)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)

                            val bytesPerSample = when (pcmEncoding) {
                                AudioFormat.ENCODING_PCM_FLOAT, ENCODING_PCM_32BIT_COMPAT -> 4
                                ENCODING_PCM_24BIT_PACKED_COMPAT -> 3
                                else -> 2
                            }
                            val bytesPerFrame = bytesPerSample * channelCount
                            val totalFrames = if (bytesPerFrame > 0) outBuf.remaining() / bytesPerFrame else 0

                            if (totalFrames > 0) {
                                var startFrameOffset = 0
                                if (trimBeforeUs > 0L) {
                                    val skip = PlayFiVideoAudioSync.computeTrimSkipFrames(
                                        bufferPtsUs = bufferInfo.presentationTimeUs,
                                        frameCount = totalFrames,
                                        sampleRate = sampleRate,
                                        trimBeforeUs = trimBeforeUs,
                                    )
                                    val maxTrimFrames = sampleRate.toLong() * MAX_TRIM_SECONDS
                                    if (bufferInfo.presentationTimeUs < 0L || totalTrimmedFrames + skip > maxTrimFrames) {
                                        trimBeforeUs = 0L
                                        totalTrimmedFrames = 0L
                                    } else if (skip >= totalFrames) {
                                        totalTrimmedFrames += totalFrames
                                        codec.releaseOutputBuffer(outIndex, false)
                                        continue
                                    } else {
                                        if (skip > 0) {
                                            val newPos = (outBuf.position() + skip * bytesPerFrame).coerceIn(safeOffset, safeEnd)
                                            outBuf.position(newPos)
                                            startFrameOffset = skip
                                            totalTrimmedFrames += skip
                                        }
                                        trimBeforeUs = 0L
                                        totalTrimmedFrames = 0L
                                    }
                                }

                                if (!hasCapturedFirstPtsAfterFlush && bufferInfo.presentationTimeUs >= 0L) {
                                    hasCapturedFirstPtsAfterFlush = true
                                    val actualFirstMs = (bufferInfo.presentationTimeUs / 1000L) +
                                        ((startFrameOffset.toLong() * 1000L) / sampleRate.coerceAtLeast(8_000))
                                    basePtsMsAtFlush = actualFirstMs.coerceAtLeast(0L)
                                    currentPosMsInternal = basePtsMsAtFlush
                                }

                                val dsp = processor
                                val activeTrack = track
                                var frameOffset = startFrameOffset
                                while (frameOffset < totalFrames && !released && !hasPendingSeek) {
                                    if (paused) {
                                        synchronized(lock) {
                                            while (paused && !released && !hasPendingSeek) {
                                                try {
                                                    lock.wait(80L)
                                                } catch (_: InterruptedException) {
                                                    break
                                                }
                                            }
                                        }
                                        if (released || hasPendingSeek) break
                                    }

                                    val chunkFrames = minOf(DSP_BLOCK_FRAMES, totalFrames - frameOffset)
                                    val needed = chunkFrames * 2
                                    if (stereoFloatScratch.size < needed) {
                                        stereoFloatScratch = FloatArray(needed)
                                        pcmOutScratch = ShortArray(needed)
                                    }

                                    // Decode into interleaved stereo floats [-1, +1]
                                    // Bulk-read 16-bit PCM (dominant format) to cut per-sample ByteBuffer overhead
                                    if (pcmEncoding == AudioFormat.ENCODING_PCM_16BIT ||
                                        (pcmEncoding != AudioFormat.ENCODING_PCM_FLOAT &&
                                            pcmEncoding != ENCODING_PCM_32BIT_COMPAT &&
                                            pcmEncoding != ENCODING_PCM_24BIT_PACKED_COMPAT)
                                    ) {
                                        val availFrames = minOf(chunkFrames, outBuf.remaining() / bytesPerFrame)
                                        val samplesToRead = availFrames * channelCount
                                        val bytesToRead = samplesToRead * 2
                                        if (byteReadScratch.size < bytesToRead) {
                                            byteReadScratch = ByteArray(bytesToRead)
                                        }
                                        if (bytesToRead > 0) {
                                            outBuf.get(byteReadScratch, 0, bytesToRead)
                                        }
                                        var outI = 0
                                        var bI = 0
                                        for (f in 0 until availFrames) {
                                            var l = 0f
                                            var r = 0f
                                            when (channelCount) {
                                                1 -> {
                                                    val lo = byteReadScratch[bI].toInt() and 0xFF
                                                    val hi = byteReadScratch[bI + 1].toInt()
                                                    bI += 2
                                                    val m = ((hi shl 8) or lo).toShort() * INV_INT16
                                                    l = m
                                                    r = m
                                                }
                                                2 -> {
                                                    val loL = byteReadScratch[bI].toInt() and 0xFF
                                                    val hiL = byteReadScratch[bI + 1].toInt()
                                                    val loR = byteReadScratch[bI + 2].toInt() and 0xFF
                                                    val hiR = byteReadScratch[bI + 3].toInt()
                                                    bI += 4
                                                    l = ((hiL shl 8) or loL).toShort() * INV_INT16
                                                    r = ((hiR shl 8) or loR).toShort() * INV_INT16
                                                }
                                                else -> {
                                                    val loL = byteReadScratch[bI].toInt() and 0xFF
                                                    val hiL = byteReadScratch[bI + 1].toInt()
                                                    val loR = byteReadScratch[bI + 2].toInt() and 0xFF
                                                    val hiR = byteReadScratch[bI + 3].toInt()
                                                    bI += 4
                                                    l = ((hiL shl 8) or loL).toShort() * INV_INT16
                                                    r = ((hiR shl 8) or loR).toShort() * INV_INT16
                                                    val extra = channelCount - 2
                                                    var sumExtra = 0f
                                                    for (c in 0 until extra) {
                                                        val loE = byteReadScratch[bI].toInt() and 0xFF
                                                        val hiE = byteReadScratch[bI + 1].toInt()
                                                        bI += 2
                                                        sumExtra += ((hiE shl 8) or loE).toShort() * INV_INT16
                                                    }
                                                    val fold = sumExtra * (0.5f / extra)
                                                    l = (l + fold) * 0.85f
                                                    r = (r + fold) * 0.85f
                                                }
                                            }
                                            val envGain = inputEnvelope.nextGain()
                                            stereoFloatScratch[outI] = (l.coerceIn(-1f, 1f) * envGain)
                                            stereoFloatScratch[outI + 1] = (r.coerceIn(-1f, 1f) * envGain)
                                            outI += 2
                                        }
                                        for (f in availFrames until chunkFrames) {
                                            stereoFloatScratch[outI] = 0f
                                            stereoFloatScratch[outI + 1] = 0f
                                            outI += 2
                                        }
                                    } else {
                                        var outI = 0
                                        for (f in 0 until chunkFrames) {
                                            if (outBuf.remaining() < bytesPerFrame) {
                                                stereoFloatScratch[outI] = 0f
                                                stereoFloatScratch[outI + 1] = 0f
                                                outI += 2
                                                continue
                                            }
                                            var l = 0f
                                            var r = 0f
                                            when (channelCount) {
                                                1 -> {
                                                    val m = readSampleAsFloat(outBuf, pcmEncoding)
                                                    l = m
                                                    r = m
                                                }
                                                2 -> {
                                                    l = readSampleAsFloat(outBuf, pcmEncoding)
                                                    r = readSampleAsFloat(outBuf, pcmEncoding)
                                                }
                                                else -> {
                                                    l = readSampleAsFloat(outBuf, pcmEncoding)
                                                    r = readSampleAsFloat(outBuf, pcmEncoding)
                                                    val extra = channelCount - 2
                                                    var sumExtra = 0f
                                                    for (c in 0 until extra) {
                                                        sumExtra += readSampleAsFloat(outBuf, pcmEncoding)
                                                    }
                                                    val fold = sumExtra * (0.5f / extra)
                                                    l = (l + fold) * 0.85f
                                                    r = (r + fold) * 0.85f
                                                }
                                            }
                                            val envGain = inputEnvelope.nextGain()
                                            stereoFloatScratch[outI] = if (l.isFinite()) (l.coerceIn(-1f, 1f) * envGain) else 0f
                                            stereoFloatScratch[outI + 1] = if (r.isFinite()) (r.coerceIn(-1f, 1f) * envGain) else 0f
                                            outI += 2
                                        }
                                    }

                                    // Apply live PlayFi DSP signal chain directly to the decoded audio block
                                    if (dsp != null) {
                                        val cfg = currentConfig
                                        if (lastAppliedDspConfig !== cfg) {
                                            dsp.applyConfig(cfg)
                                            lastAppliedDspConfig = cfg
                                        }
                                        dsp.processBlock(stereoFloatScratch, chunkFrames)
                                    }

                                    // Convert processed stereo float back to 16-bit PCM with sample-rate-normalized stereo ducking
                                    if (cachedDuckSr != sampleRate) {
                                        cachedDuckSr = sampleRate
                                        cachedDuckAlpha = (1.0 - kotlin.math.exp(-1.0 / (sampleRate.toDouble() * 0.006)))
                                            .toFloat().coerceIn(0.0005f, 0.02f)
                                    }
                                    val duckAlpha = cachedDuckAlpha
                                    val gTarget = targetGain
                                    for (f in 0 until chunkFrames) {
                                        smoothGain += (gTarget - smoothGain) * duckAlpha
                                        val base = f * 2
                                        val rawL = stereoFloatScratch[base] * smoothGain
                                        val rawR = stereoFloatScratch[base + 1] * smoothGain
                                        val lOut = if (rawL.isFinite()) rawL.coerceIn(-1f, 1f) else 0f
                                        val rOut = if (rawR.isFinite()) rawR.coerceIn(-1f, 1f) else 0f
                                        pcmOutScratch[base] = (lOut * 32767f).toInt().coerceIn(-32767, 32767).toShort()
                                        pcmOutScratch[base + 1] = (rOut * 32767f).toInt().coerceIn(-32767, 32767).toShort()
                                    }

                                    // Non-blocking write loop retains unwritten frames across pause/resume, never blocks
                                    // release()/seekTo() on a full buffer, and recovers cleanly from track/underrun errors.
                                    var targetTrack = track
                                    var deadRetries = 0
                                    var writeErrors = 0
                                    var zeroWriteStreak = 0
                                    var zeroWriteRefHead = 0L
                                    var written = 0
                                    while (written < needed && !released && !hasPendingSeek) {
                                        if (paused && (!awaitingSyncedStart || prefillNotifiedGen == activeExecSeekGen)) {
                                            zeroWriteStreak = 0
                                            synchronized(lock) {
                                                while (paused && !released && !hasPendingSeek &&
                                                    (!awaitingSyncedStart || prefillNotifiedGen == activeExecSeekGen)
                                                ) {
                                                    try {
                                                        lock.wait(60L)
                                                    } catch (_: InterruptedException) {
                                                        break
                                                    }
                                                }
                                            }
                                            if (released || hasPendingSeek) break
                                            targetTrack = track
                                            continue
                                        }
                                        val curTrack = targetTrack ?: break
                                        val res = try {
                                            curTrack.write(
                                                pcmOutScratch,
                                                written,
                                                needed - written,
                                                AudioTrack.WRITE_NON_BLOCKING,
                                            )
                                        } catch (_: RuntimeException) {
                                            if (released || hasPendingSeek) break
                                            AudioTrack.ERROR_DEAD_OBJECT
                                        }
                                        val pausedForCaller = paused && (!awaitingSyncedStart || prefillNotifiedGen == activeExecSeekGen)
                                        if (res == AudioTrack.ERROR_DEAD_OBJECT) {
                                            zeroWriteStreak = 0
                                            if (pausedForCaller) {
                                                // Another app likely reclaimed the audio HAL during focus loss;
                                                // defer track rebuild until PlayFi actually resumes.
                                                synchronized(lock) {
                                                    if (!released && !errored && !completed) {
                                                        needsTrackRebuild = true
                                                        trackStartedFlag = false
                                                        currentTrackVolume = 0f
                                                    }
                                                }
                                                break
                                            }
                                            if (deadRetries < 3) {
                                                deadRetries++
                                                val rebuilt = rebuildDeadTrack() ?: break
                                                lastCachedHeadFrames = 0L
                                                lastHeadQueryNs = 0L
                                                headOffsetFrames = 0L
                                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                                    lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                                }
                                                targetTrack = rebuilt
                                                continue
                                            }
                                            throw IllegalStateException("AudioTrack dead object recovery failed")
                                        }
                                        if (res < 0) {
                                            zeroWriteStreak = 0
                                            if (pausedForCaller) {
                                                synchronized(lock) {
                                                    if (!released && !errored && !completed) {
                                                        needsTrackRebuild = true
                                                        trackStartedFlag = false
                                                        currentTrackVolume = 0f
                                                    }
                                                }
                                                break
                                            }
                                            writeErrors++
                                            try {
                                                Thread.sleep(5L)
                                            } catch (_: InterruptedException) {
                                                break
                                            }
                                            if (writeErrors >= 3 && deadRetries < 3) {
                                                writeErrors = 0
                                                deadRetries++
                                                val rebuilt = rebuildDeadTrack() ?: break
                                                lastCachedHeadFrames = 0L
                                                lastHeadQueryNs = 0L
                                                headOffsetFrames = 0L
                                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                                    lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                                }
                                                targetTrack = rebuilt
                                                continue
                                            }
                                            if (writeErrors >= 10) {
                                                throw IllegalStateException("AudioTrack write failed repeatedly (code=$res)")
                                            }
                                            continue
                                        }
                                        writeErrors = 0
                                        if (res == 0) {
                                            if (awaitingSyncedStart && prefillBytes > 0) {
                                                notifySeekPrefillReadyIfNeeded()
                                                break
                                            }
                                            // If AudioTrack buffer is full before play() was called, start playing immediately
                                            // instead of waiting forever on a paused/stopped buffer that cannot drain.
                                            if (!trackStartedFlag && !paused && !awaitingSyncedStart &&
                                                (prefillBytes > 0 || framesWrittenSinceFlush > 0L)
                                            ) {
                                                val canStart = synchronized(lock) {
                                                    !paused && !released && !awaitingSyncedStart && track === curTrack
                                                }
                                                var startGen: Long? = null
                                                if (canStart) {
                                                    val playOk = runCatching {
                                                        if (curTrack.state != AudioTrack.STATE_INITIALIZED) {
                                                            throw IllegalStateException("AudioTrack uninitialized")
                                                        }
                                                        curTrack.setVolume(0f)
                                                        curTrack.play()
                                                        applyTrackPlaybackSpeed(curTrack, targetSpeed)
                                                        true
                                                    }.getOrDefault(false)
                                                    if (playOk) {
                                                        var rollbackPause = false
                                                        startGen = synchronized(lock) {
                                                            if (paused || released || awaitingSyncedStart || track !== curTrack) {
                                                                rollbackPause = true
                                                                null
                                                            } else {
                                                                currentTrackVolume = 0f
                                                                trackStartedFlag = true
                                                                ++volumeRampGeneration
                                                            }
                                                        }
                                                        if (rollbackPause) {
                                                            runCatching { curTrack.pause() }
                                                        }
                                                    }
                                                }
                                                if (startGen != null) {
                                                    startTrackFadeIn(curTrack, 0f, startGen)
                                                    notifyPlaybackStarted(currentPosMsInternal)
                                                    zeroWriteStreak = 0
                                                    continue
                                                } else if (!paused && !released && !awaitingSyncedStart && deadRetries < 3) {
                                                    deadRetries++
                                                    val rebuilt = rebuildDeadTrack() ?: break
                                                    lastCachedHeadFrames = 0L
                                                    lastHeadQueryNs = 0L
                                                    headOffsetFrames = 0L
                                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                                        lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                                    }
                                                    targetTrack = rebuilt
                                                    continue
                                                }
                                            } else if (trackStartedFlag && !paused && !awaitingSyncedStart) {
                                                if (zeroWriteStreak == 0) {
                                                    zeroWriteRefHead = runCatching {
                                                        curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                                    }.getOrDefault(0L)
                                                }
                                                zeroWriteStreak++
                                                if (zeroWriteStreak % 5 == 0) {
                                                    val state = runCatching { curTrack.state }.getOrDefault(AudioTrack.STATE_UNINITIALIZED)
                                                    val playState = runCatching { curTrack.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED)
                                                    if (state != AudioTrack.STATE_INITIALIZED) {
                                                        if (paused) {
                                                            synchronized(lock) {
                                                                if (!released && !errored && !completed) {
                                                                    needsTrackRebuild = true
                                                                    trackStartedFlag = false
                                                                    currentTrackVolume = 0f
                                                                }
                                                            }
                                                            break
                                                        }
                                                        if (deadRetries < 3) {
                                                            deadRetries++
                                                            zeroWriteStreak = 0
                                                            val rebuilt = rebuildDeadTrack() ?: break
                                                            lastCachedHeadFrames = 0L
                                                            lastHeadQueryNs = 0L
                                                            headOffsetFrames = 0L
                                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                                                lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                                            }
                                                            targetTrack = rebuilt
                                                            continue
                                                        }
                                                    } else if (playState != AudioTrack.PLAYSTATE_PLAYING) {
                                                        val canRecover = synchronized(lock) {
                                                            !paused && !released && !awaitingSyncedStart && track === curTrack
                                                        }
                                                        var recoveredGen: Long? = null
                                                        if (canRecover) {
                                                            val ok = runCatching {
                                                                curTrack.setVolume(0f)
                                                                curTrack.play()
                                                                applyTrackPlaybackSpeed(curTrack, targetSpeed)
                                                                true
                                                            }.getOrDefault(false)
                                                            if (ok) {
                                                                var rollbackPause = false
                                                                recoveredGen = synchronized(lock) {
                                                                    if (paused || released || awaitingSyncedStart || track !== curTrack) {
                                                                        rollbackPause = true
                                                                        null
                                                                    } else {
                                                                        currentTrackVolume = 0f
                                                                        ++volumeRampGeneration
                                                                    }
                                                                }
                                                                if (rollbackPause) {
                                                                    runCatching { curTrack.pause() }
                                                                }
                                                            }
                                                        }
                                                        if (recoveredGen != null) {
                                                            startTrackFadeIn(curTrack, 0f, recoveredGen)
                                                            zeroWriteStreak = 0
                                                            continue
                                                        }
                                                    } else if (zeroWriteStreak >= STUCK_ZERO_WRITE_LIMIT) {
                                                        if (paused) {
                                                            zeroWriteStreak = 0
                                                            break
                                                        }
                                                        val curHead = runCatching {
                                                            curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                                        }.getOrDefault(zeroWriteRefHead)
                                                        zeroWriteStreak = 0
                                                        if (curHead == zeroWriteRefHead && deadRetries < 3) {
                                                            deadRetries++
                                                            val rebuilt = rebuildDeadTrack() ?: break
                                                            lastCachedHeadFrames = 0L
                                                            lastHeadQueryNs = 0L
                                                            headOffsetFrames = 0L
                                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                                                lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                                            }
                                                            targetTrack = rebuilt
                                                            continue
                                                        }
                                                        zeroWriteRefHead = curHead
                                                    }
                                                }
                                            }
                                            synchronized(lock) {
                                                if (!paused && !released && !hasPendingSeek) {
                                                    try {
                                                        lock.wait(if (videoSyncMode) 4L else 16L)
                                                    } catch (_: InterruptedException) {
                                                        break
                                                    }
                                                }
                                            }
                                        } else {
                                            zeroWriteStreak = 0
                                            written += res
                                            framesWrittenSinceFlush += (res / 2).toLong()
                                        }
                                        // Prefill cleanly and either notify seek barrier or fade in immediately
                                        if (!trackStartedFlag && !released) {
                                            prefillBytes += res * 2
                                            val extraPrefillMs = underrunMonitor.adaptiveExtraPrefillMs
                                            val prefillThreshold = if (videoSyncMode) {
                                                // Tight prefill absorbs H.264/HEVC decode bursts while keeping seek barrier snappy
                                                ((sampleRate.toLong() * 4L * (VIDEO_PREFILL_MS + extraPrefillMs)) / 1000L).toInt()
                                                    .coerceAtLeast(DSP_BLOCK_FRAMES * 4 * 2)
                                                    .coerceAtMost(trackBufferBytes / 2)
                                            } else {
                                                ((sampleRate.toLong() * 4L * (AUDIO_PREFILL_MS + extraPrefillMs)) / 1000L).toInt()
                                                    .coerceAtLeast(DSP_BLOCK_FRAMES * 4 * 4)
                                                    .coerceAtMost((trackBufferBytes * 2) / 3)
                                            }
                                            if (prefillBytes >= prefillThreshold) {
                                                if (awaitingSyncedStart) {
                                                    notifySeekPrefillReadyIfNeeded()
                                                    if (paused) break
                                                } else if (!paused) {
                                                    val canStart = synchronized(lock) {
                                                        !paused && !released && !awaitingSyncedStart && track === curTrack
                                                    }
                                                    var startGen: Long? = null
                                                    if (canStart) {
                                                        val playOk = runCatching {
                                                            if (curTrack.state != AudioTrack.STATE_INITIALIZED) {
                                                                throw IllegalStateException("AudioTrack uninitialized")
                                                            }
                                                            curTrack.setVolume(0f)
                                                            curTrack.play()
                                                            applyTrackPlaybackSpeed(curTrack, targetSpeed)
                                                            true
                                                        }.getOrDefault(false)
                                                        if (playOk) {
                                                            var rollbackPause = false
                                                            startGen = synchronized(lock) {
                                                                if (paused || released || awaitingSyncedStart || track !== curTrack) {
                                                                    rollbackPause = true
                                                                    null
                                                                } else {
                                                                    currentTrackVolume = 0f
                                                                    trackStartedFlag = true
                                                                    ++volumeRampGeneration
                                                                }
                                                            }
                                                            if (rollbackPause) {
                                                                runCatching { curTrack.pause() }
                                                            }
                                                        }
                                                    }
                                                    if (startGen != null) {
                                                        startTrackFadeIn(curTrack, 0f, startGen)
                                                        notifyPlaybackStarted(currentPosMsInternal)
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    val activeTrackForPos = track
                                    val headFrames = if (trackStartedFlag && activeTrackForPos != null && !hasPendingSeek) {
                                        val nowNs = System.nanoTime()
                                        val headIntervalNs = if (videoSyncMode) HEAD_QUERY_INTERVAL_NS else HEAD_QUERY_INTERVAL_AUDIO_NS
                                        if (nowNs - lastHeadQueryNs >= headIntervalNs) {
                                            lastHeadQueryNs = nowNs
                                            val rawHead = runCatching {
                                                activeTrackForPos.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                            }.getOrDefault(framesWrittenSinceFlush + headOffsetFrames)
                                            if (rawHead > framesWrittenSinceFlush + headOffsetFrames && headOffsetFrames == 0L) {
                                                headOffsetFrames = rawHead
                                            } else if (rawHead < headOffsetFrames) {
                                                // HAL finally reset its playback head asynchronously after flush
                                                headOffsetFrames = 0L
                                            }
                                            val halConsumedFrames = (rawHead - headOffsetFrames).coerceAtLeast(0L)
                                            // Only query expensive AudioTimestamp HAL IPC in video sync mode where tight A/V lip-sync matters.
                                            val sinkPresentedFrames = if (videoSyncMode &&
                                                runCatching { activeTrackForPos.getTimestamp(audioTimestamp) }.getOrDefault(false)
                                            ) {
                                                val tsAgeNs = nowNs - audioTimestamp.nanoTime
                                                val relTsFrame = audioTimestamp.framePosition - headOffsetFrames
                                                if (tsAgeNs in 0L..250_000_000L && relTsFrame in 0L..framesWrittenSinceFlush) {
                                                    val effSpeedForTs = (targetSpeed * driftCompensationRatio).coerceIn(0.25f, 3.0f)
                                                    val elapsedAudioFrames = ((tsAgeNs.toDouble() * activeSampleRate * effSpeedForTs) / 1_000_000_000.0).toLong()
                                                    val rawSinkFrames = (relTsFrame + elapsedAudioFrames).coerceIn(0L, halConsumedFrames)
                                                    maxOf(lastCachedHeadFrames.coerceAtMost(halConsumedFrames), rawSinkFrames)
                                                } else {
                                                    maxOf(lastCachedHeadFrames.coerceAtMost(halConsumedFrames), halConsumedFrames)
                                                }
                                            } else {
                                                maxOf(lastCachedHeadFrames.coerceAtMost(halConsumedFrames), halConsumedFrames)
                                            }
                                            lastCachedHeadFrames = sinkPresentedFrames
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                                                nowNs - lastUnderrunQueryNs >= UNDERRUN_QUERY_INTERVAL_NS
                                            ) {
                                                lastUnderrunQueryNs = nowNs
                                                val underruns = runCatching { activeTrackForPos.underrunCount }.getOrDefault(lastUnderrunCount)
                                                if (underruns > lastUnderrunCount) {
                                                    val delta = underruns - lastUnderrunCount
                                                    lastUnderrunCount = underruns
                                                    underrunCountObserved = underruns
                                                    if (underrunMonitor.recordUnderruns(delta)) {
                                                        underrunRecoveryCount = underrunMonitor.recoveryCount
                                                        val queuedFrames = (framesWrittenSinceFlush - lastCachedHeadFrames).coerceAtLeast(0L)
                                                        val minSafeFrames = (activeSampleRate.toLong() * REBUFFER_MIN_SAFE_MS) / 1000L
                                                        val isPlayingState = runCatching {
                                                            activeTrackForPos.playState == AudioTrack.PLAYSTATE_PLAYING
                                                        }.getOrDefault(true)
                                                        val bufferCapacityFrames = (trackBufferBytes / 4L).coerceAtLeast(1L)
                                                        if (!videoSyncMode && !outputEos && !paused && !released &&
                                                            underrunMonitor.shouldPauseAndRebuffer(
                                                                nowMs = nowNs / 1_000_000L,
                                                                delta = delta,
                                                                queuedFrames = queuedFrames,
                                                                minSafeFrames = minSafeFrames,
                                                                bufferCapacityFrames = bufferCapacityFrames,
                                                                isPlayingState = isPlayingState,
                                                            )
                                                        ) {
                                                            val didTransition = synchronized(lock) {
                                                                if (!paused && !released && track === activeTrackForPos) {
                                                                    ++volumeRampGeneration
                                                                    currentTrackVolume = 0f
                                                                    trackStartedFlag = false
                                                                    prefillBytes = (queuedFrames * 4L)
                                                                        .coerceIn(0L, (trackBufferBytes / 2).toLong())
                                                                        .toInt()
                                                                    true
                                                                } else {
                                                                    false
                                                                }
                                                            }
                                                            // Binder IPC outside lock so pause/resume/seek/release never stall on HAL
                                                            if (didTransition) {
                                                                inputEnvelope.resetSilent()
                                                                runCatching {
                                                                    activeTrackForPos.setVolume(0f)
                                                                    activeTrackForPos.pause()
                                                                }
                                                            }
                                                        } else {
                                                            runCatching {
                                                                if (!paused && activeTrackForPos.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                                                    inputEnvelope.beginFadeIn()
                                                                    activeTrackForPos.setVolume(0f)
                                                                    activeTrackForPos.play()
                                                                    applyTrackPlaybackSpeed(activeTrackForPos, targetSpeed)
                                                                    startTrackFadeIn(activeTrackForPos, 0f, synchronized(lock) { ++volumeRampGeneration })
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        lastCachedHeadFrames
                                    } else {
                                        framesWrittenSinceFlush
                                    }

                                    // Update audible timestamp per chunk (bufferInfo.presentationTimeUs is relative to frame 0)
                                    val chunkEndPtsMs = if (bufferInfo.presentationTimeUs >= 0L) {
                                        (bufferInfo.presentationTimeUs / 1000L) +
                                            (((frameOffset + chunkFrames).toLong() * 1000L) /
                                                activeSampleRate.coerceAtLeast(8_000))
                                    } else {
                                        -1L
                                    }
                                    if (chunkEndPtsMs >= 0L && !hasPendingSeek && trackStartedFlag) {
                                        val audibleMs = PlayFiVideoAudioSync.computeAudiblePositionMs(
                                            chunkPtsMs = chunkEndPtsMs,
                                            framesWrittenSinceFlush = framesWrittenSinceFlush,
                                            playbackHeadFrames = headFrames,
                                            bufferCapacityFrames = (trackBufferBytes / 4).toLong(),
                                            sampleRate = activeSampleRate,
                                            basePtsMsAtFlush = basePtsMsAtFlush,
                                            durationMs = durationMsInternal.toLong(),
                                            trackStarted = trackStartedFlag,
                                        )
                                        currentPosMsInternal = audibleMs
                                    }
                                    frameOffset += chunkFrames
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                }
            }

            completedNormally = outputEos && !released && !videoSyncMode
            if (completedNormally) {
                completed = true
            }
        } catch (t: Throwable) {
            errored = true
            if (!released) {
                mainHandler.post {
                    if (!released) onError(t)
                }
            }
        } finally {
            workerAlive = false
            audioTrackRef = null
            trackStartedFlag = false
            currentTrackVolume = 0f
            runCatching {
                track?.setVolume(0f)
                track?.pause()
                track?.flush()
                track?.release()
            }
            runCatching {
                codec?.stop()
                codec?.release()
            }
            runCatching {
                extractor?.release()
            }
            if (completedNormally && !released) {
                mainHandler.post {
                    if (!released) onCompletion()
                }
            }
        }
    }

    private fun readSampleAsFloat(buf: java.nio.ByteBuffer, encoding: Int): Float = when (encoding) {
        AudioFormat.ENCODING_PCM_FLOAT -> buf.float
        ENCODING_PCM_32BIT_COMPAT -> buf.int * INV_INT32
        ENCODING_PCM_24BIT_PACKED_COMPAT -> {
            val b0 = buf.get().toInt() and 0xFF
            val b1 = buf.get().toInt() and 0xFF
            val b2 = buf.get().toInt() // signed MSB
            ((b2 shl 16) or (b1 shl 8) or b0) * INV_INT24
        }
        else -> buf.short * INV_INT16
    }

    private fun applyTrackPlaybackSpeed(track: AudioTrack, speed: Float) {
        val effective = (speed * driftCompensationRatio).coerceIn(0.25f, 3.0f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            kotlin.math.abs(effective - lastAppliedTrackSpeed) > 1e-4f
        ) {
            runCatching {
                track.playbackParams = PlaybackParams()
                    .setSpeed(effective)
                    .setPitch(1.0f)
                lastAppliedTrackSpeed = effective
                lastPlaybackParamsUpdateNs = System.nanoTime()
                pendingSpeedUpdate = false
                pendingDriftUpdate = false
            }
        }
    }

    companion object {
        // 1024 frames (~21.3 ms at 48 kHz) halves scheduler wakeups & Binder overhead on Android 9+ low-end CPUs
        private const val DSP_BLOCK_FRAMES = 1024
        private const val IDLE_WAIT_US = 6_000L
        private const val INPUT_FADE_IN_MS = 18f
        private const val START_FADE_IN_MS = 24
        private const val PAUSE_FADE_OUT_MS = 14
        private const val AUDIO_PREFILL_MS = 450L
        private const val VIDEO_PREFILL_MS = 220L
        private const val REBUFFER_MIN_SAFE_MS = 160L
        private const val HEAD_QUERY_INTERVAL_NS = 50_000_000L
        private const val HEAD_QUERY_INTERVAL_AUDIO_NS = 120_000_000L
        private const val UNDERRUN_QUERY_INTERVAL_NS = 250_000_000L
        private const val PLAYBACK_PARAMS_MIN_INTERVAL_NS = 450_000_000L
        private const val DRIFT_UPDATE_MIN_DELTA = 0.005f
        private const val MAX_TRIM_SECONDS = 15L
        private const val EOS_STALL_LIMIT = 350
        private const val CODEC_STALL_LIMIT = 850
        private const val STUCK_ZERO_WRITE_LIMIT = 200
        private const val ENCODING_PCM_24BIT_PACKED_COMPAT = 21
        private const val ENCODING_PCM_32BIT_COMPAT = 22
        private const val INV_INT16 = 1f / 32768f
        private const val INV_INT24 = 1f / 8388608f
        private const val INV_INT32 = 1f / 2147483648f
        private val teardownExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread({
                runCatching {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                }
                runnable.run()
            }, "PlayFi-AudioTeardown").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    }
}

/**
 * Pure, testable helpers for sample-accurate video audio trimming and A/V drift correction.
 */
object PlayFiVideoAudioSync {
    const val SEEK_ALIGN_TOLERANCE_MS = 60L
    const val DRIFT_RESYNC_THRESHOLD_MS = 120L
    const val DRIFT_RESYNC_COOLDOWN_MS = 1_200L

    // Tuned video-playback hysteresis constants: avoids seek-thrashing caused by normal
    // speaker/Bluetooth AudioTrack output latency (80–350 ms) while still catching true drift.
    const val VIDEO_DRIFT_RESYNC_THRESHOLD_MS = 450L
    const val VIDEO_DRIFT_RESYNC_COOLDOWN_MS = 2_500L
    const val VIDEO_DRIFT_STARTUP_GRACE_MS = 1_000L
    const val VIDEO_DRIFT_CONFIRM_COUNT = 2

    fun computeTrimSkipFrames(
        bufferPtsUs: Long,
        frameCount: Int,
        sampleRate: Int,
        trimBeforeUs: Long,
    ): Int {
        if (trimBeforeUs <= 0L || frameCount <= 0 || sampleRate <= 0 || bufferPtsUs < 0L) return 0
        if (bufferPtsUs >= trimBeforeUs) return 0
        val deltaUs = trimBeforeUs - bufferPtsUs
        val skipFrames = (deltaUs * sampleRate.toLong()) / 1_000_000L
        return skipFrames.coerceIn(0L, frameCount.toLong()).toInt()
    }

    /**
     * Computes the audible media timestamp from the decoded chunk end PTS and queued AudioTrack frames.
     * Both [framesWrittenSinceFlush] and [playbackHeadFrames] are in media-timeline frames, so buffered
     * media duration does NOT scale with playback speed.
     */
    fun computeAudiblePositionMs(
        chunkPtsMs: Long,
        framesWrittenSinceFlush: Long,
        playbackHeadFrames: Long,
        bufferCapacityFrames: Long,
        sampleRate: Int,
        basePtsMsAtFlush: Long,
        durationMs: Long,
        trackStarted: Boolean,
    ): Long {
        if (chunkPtsMs < 0L) return basePtsMsAtFlush.coerceAtLeast(0L)
        val bufferedMs = if (trackStarted && sampleRate > 0 && bufferCapacityFrames > 0L) {
            val queuedFrames = (framesWrittenSinceFlush - playbackHeadFrames)
                .coerceIn(0L, bufferCapacityFrames)
            (queuedFrames * 1000L) / sampleRate.toLong()
        } else {
            0L
        }
        val audibleMs = (chunkPtsMs - bufferedMs).coerceAtLeast(basePtsMsAtFlush.coerceAtLeast(0L))
        return if (durationMs > 0L) audibleMs.coerceIn(0L, durationMs) else audibleMs
    }

    fun shouldResyncAudio(
        videoPosMs: Long,
        audioPosMs: Long,
        lastResyncElapsedMs: Long,
        nowElapsedMs: Long,
        driftThresholdMs: Long = DRIFT_RESYNC_THRESHOLD_MS,
        cooldownMs: Long = DRIFT_RESYNC_COOLDOWN_MS,
    ): Boolean {
        if (videoPosMs < 0L || audioPosMs < 0L) return false
        if (nowElapsedMs - lastResyncElapsedMs < cooldownMs) return false
        return kotlin.math.abs(videoPosMs - audioPosMs) > driftThresholdMs
    }

    /**
     * Smooth pitch-locked micro playback-rate adjustment for moderate A/V drift ([140..900] ms)
     * so AudioTrack converges seamlessly without hard seekTo()/resetStates() cracks in DSP audio.
     */
    fun computeDriftRateCompensation(
        videoPosMs: Long,
        audioPosMs: Long,
        currentRatio: Float = 1.0f,
    ): Float {
        if (videoPosMs < 0L || audioPosMs < 0L) return 1.0f
        val diffMs = videoPosMs - audioPosMs // +ve => audio lags behind video -> speed up slightly
        val absDiff = kotlin.math.abs(diffMs)
        if (absDiff < DRIFT_CONVERGED_MS) return 1.0f
        if (absDiff < DRIFT_RATE_NUDGE_THRESHOLD_MS && kotlin.math.abs(currentRatio - 1.0f) < 0.002f) {
            return 1.0f
        }
        val gain = (diffMs.toFloat() / 6_000f).coerceIn(-0.025f, 0.025f)
        return (1.0f + gain).coerceIn(0.975f, 1.025f)
    }

    /**
     * Smooth, pitch-locked playback-rate compensation for live video playback.
     * Triggers above 90 ms drift, converges cleanly below 35 ms without audible warble,
     * and avoids aggressive time-stretcher jumps that crackle on OEM AudioTrack HALs.
     */
    fun computeTightVideoDriftRateCompensation(
        videoPosMs: Long,
        audioPosMs: Long,
        currentRatio: Float = 1.0f,
    ): Float {
        if (videoPosMs < 0L || audioPosMs < 0L) return 1.0f
        val diffMs = videoPosMs - audioPosMs // +ve => audio lags behind video -> speed up slightly
        val absDiff = kotlin.math.abs(diffMs)
        if (absDiff < TIGHT_DRIFT_CONVERGED_MS) return 1.0f
        if (absDiff < TIGHT_DRIFT_NUDGE_THRESHOLD_MS && kotlin.math.abs(currentRatio - 1.0f) < 0.005f) {
            return 1.0f
        }
        val gain = (diffMs.toFloat() / 6_000f).coerceIn(-0.025f, 0.025f)
        return (1.0f + gain).coerceIn(0.975f, 1.025f)
    }

    const val DRIFT_CONVERGED_MS = 75L
    const val DRIFT_RATE_NUDGE_THRESHOLD_MS = 220L
    const val DRIFT_HARD_SEEK_THRESHOLD_MS = 900L

    const val TIGHT_DRIFT_CONVERGED_MS = 35L
    const val TIGHT_DRIFT_NUDGE_THRESHOLD_MS = 90L
    const val TIGHT_DRIFT_HARD_RESYNC_MS = 900L
    const val TIGHT_DRIFT_COOLDOWN_MS = 3_000L
    const val POST_SEEK_SETTLE_MS = 800L
}

enum class SeekBarrierDecision {
    IGNORE_OBSOLETE,
    WAIT_FOR_PEER,
    REALIGN_AUDIO_TO_VIDEO,
    RELEASE_SYNCED,
}

/**
 * Deterministic single-source-of-truth seek & barrier state machine coordinating video
 * (MediaPlayer) and audio (PlayFiPcmAudioPlayer) decoders across rapid skips, swipes,
 * and continuous timeline seeks. Ensures obsolete seek completions never overwrite
 * newer seeks and playback resumes only when both decoders stand at the same timestamp.
 */
class PlayFiSeekCoordinator {
    var activeSeekGen: Long = 0L
        private set
    var targetPositionMs: Long = 0L
        private set
    var isSeeking: Boolean = false
        private set
    var videoCompletedGen: Long = -1L
        private set
    var videoLandedMs: Long = 0L
        private set
    var audioPreparedGen: Long = -1L
        private set
    var audioPreparedPtsMs: Long = 0L
        private set
    private var realignedAudioGen: Long = -1L

    @Synchronized
    fun beginSeek(targetMs: Long): Long {
        activeSeekGen++
        targetPositionMs = targetMs.coerceAtLeast(0L)
        isSeeking = true
        videoCompletedGen = -1L
        audioPreparedGen = -1L
        realignedAudioGen = -1L
        return activeSeekGen
    }

    @Synchronized
    fun accumulateDelta(deltaMs: Long, currentLiveMs: Long, durationMs: Long): Long {
        val base = if (isSeeking) targetPositionMs else currentLiveMs.coerceAtLeast(0L)
        val raw = base + deltaMs
        val clamped = if (durationMs > 0L) raw.coerceIn(0L, durationMs) else raw.coerceAtLeast(0L)
        targetPositionMs = clamped
        return clamped
    }

    @Synchronized
    fun authoritativePositionMs(liveClockMs: Long): Long {
        return if (isSeeking) targetPositionMs else liveClockMs.coerceAtLeast(0L)
    }

    @Synchronized
    fun onVideoSeekComplete(gen: Long, actualVideoMs: Long, audioRequired: Boolean): SeekBarrierDecision {
        if (gen != activeSeekGen || !isSeeking) return SeekBarrierDecision.IGNORE_OBSOLETE
        videoCompletedGen = gen
        videoLandedMs = actualVideoMs.coerceAtLeast(0L)
        return evaluateBarrier(gen, audioRequired)
    }

    @Synchronized
    fun onAudioSeekPrepared(gen: Long, actualAudioPtsMs: Long, audioRequired: Boolean): SeekBarrierDecision {
        if (gen != activeSeekGen || !isSeeking) return SeekBarrierDecision.IGNORE_OBSOLETE
        audioPreparedGen = gen
        audioPreparedPtsMs = actualAudioPtsMs.coerceAtLeast(0L)
        return evaluateBarrier(gen, audioRequired)
    }

    @Synchronized
    fun markAudioRealigned(gen: Long) {
        realignedAudioGen = gen
        audioPreparedGen = -1L
    }

    @Synchronized
    fun forceCompleteOnTimeout(gen: Long): Boolean {
        if (gen != activeSeekGen || !isSeeking) return false
        isSeeking = false
        return true
    }

    @Synchronized
    fun reset() {
        activeSeekGen++
        targetPositionMs = 0L
        isSeeking = false
        videoCompletedGen = -1L
        videoLandedMs = 0L
        audioPreparedGen = -1L
        audioPreparedPtsMs = 0L
        realignedAudioGen = -1L
    }

    private fun evaluateBarrier(gen: Long, audioRequired: Boolean): SeekBarrierDecision {
        if (videoCompletedGen != gen) return SeekBarrierDecision.WAIT_FOR_PEER
        if (!audioRequired) {
            isSeeking = false
            return SeekBarrierDecision.RELEASE_SYNCED
        }
        if (audioPreparedGen != gen) return SeekBarrierDecision.WAIT_FOR_PEER
        if (realignedAudioGen != gen &&
            kotlin.math.abs(videoLandedMs - audioPreparedPtsMs) > PlayFiVideoAudioSync.SEEK_ALIGN_TOLERANCE_MS
        ) {
            return SeekBarrierDecision.REALIGN_AUDIO_TO_VIDEO
        }
        isSeeking = false
        return SeekBarrierDecision.RELEASE_SYNCED
    }
}

/**
 * Pure, testable AudioTrack underrun monitor providing adaptive prefill jitter cushion
 * expansion and recovery accounting without dropping healthy playback frames.
 */
class PlayFiUnderrunMonitor(
    private val stepMs: Long = 40L,
    private val maxExtraPrefillMs: Long = 180L,
) {
    @Volatile
    var totalUnderruns: Int = 0
        private set

    @Volatile
    var recoveryCount: Int = 0
        private set

    @Volatile
    var adaptiveExtraPrefillMs: Long = 0L
        private set

    @Volatile
    private var lastUnderrunTimestampMs: Long = -1L

    fun recordUnderruns(delta: Int): Boolean {
        if (delta <= 0) return false
        totalUnderruns += delta
        recoveryCount++
        adaptiveExtraPrefillMs = (adaptiveExtraPrefillMs + stepMs).coerceAtMost(maxExtraPrefillMs)
        return true
    }

    fun shouldPauseAndRebuffer(
        nowMs: Long,
        delta: Int,
        queuedFrames: Long,
        minSafeFrames: Long,
        bufferCapacityFrames: Long,
        isPlayingState: Boolean,
    ): Boolean {
        val wantsRebuffer = shouldRebufferOnUnderrun(
            nowMs = nowMs,
            delta = delta,
            queuedFrames = queuedFrames,
            minSafeFrames = minSafeFrames,
            isPlayingState = isPlayingState,
        )
        if (!wantsRebuffer) return false
        // Never pause and mute a healthy, playing AudioTrack while more than minSafeFrames remain
        // buffered; doing so turns a brief multitasking HAL glitch into a 300-600 ms audible freeze.
        if (isPlayingState && queuedFrames > minSafeFrames) return false
        // Also never pause without flushing when >= half the buffer is still queued (prevents stall deadlock).
        return bufferCapacityFrames <= 0L || queuedFrames < (bufferCapacityFrames / 2L)
    }

    fun shouldRebufferOnUnderrun(
        nowMs: Long,
        delta: Int,
        queuedFrames: Long,
        minSafeFrames: Long,
        isPlayingState: Boolean,
    ): Boolean {
        if (delta <= 0) return false
        val prevMs = lastUnderrunTimestampMs
        lastUnderrunTimestampMs = nowMs
        if (!isPlayingState) return true
        if (delta >= 2) return true
        if (queuedFrames <= minSafeFrames) return true
        return prevMs >= 0L && (nowMs - prevMs) in 0L..3_000L
    }

    fun resetSession() {
        totalUnderruns = 0
        recoveryCount = 0
        adaptiveExtraPrefillMs = 0L
        lastUnderrunTimestampMs = -1L
    }
}
