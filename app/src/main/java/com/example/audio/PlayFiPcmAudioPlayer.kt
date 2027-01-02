package com.example.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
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
import android.util.Log
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/**
 * Lock-free, preallocated single-producer / single-consumer (SPSC) stereo float PCM ring buffer
 * with generation fencing and sparse primitive PTS checkpoint tracking.
 *
 * Isolates real-time DSP + AudioTrack writes from storage FUSE I/O and MediaCodec Binder stalls
 * without any per-block heap allocations or coarse lock contention on steady-state reads/writes.
 */
internal class PlayFiStereoPcmRingBuffer(initialCapacityFrames: Int) {
    class PopMeta {
        @JvmField var framesRead: Int = 0
        @JvmField var endPtsMs: Long = -1L
        @JvmField var firstPtsMs: Long = -1L
    }

    private val resetLock = Any()
    private val ptsLock = Any()
    private val spaceSignalLock = Object()
    private val dataSignalLock = Object()

    private val producerWaiting = AtomicBoolean(false)
    private val consumerWaiting = AtomicBoolean(false)

    private val writeCursor = AtomicLong(0L)
    private val readCursor = AtomicLong(0L)
    private val generation = AtomicLong(0L)
    private val eosGeneration = AtomicLong(-1L)

    @Volatile
    var capacityFrames: Int = initialCapacityFrames.coerceAtLeast(2_048)
        private set

    @Volatile
    private var data: FloatArray = FloatArray(this.capacityFrames * 2)

    // Preallocated primitive circular PTS marker buffer (zero per-packet heap allocations)
    private val markerCapacity = 1_024
    private val markerStartFrame = LongArray(markerCapacity)
    private val markerStartPtsUs = LongArray(markerCapacity)
    private val markerSampleRate = IntArray(markerCapacity)
    private var markerHead = 0
    private var markerCount = 0
    private var lastKnownPtsUs = -1L
    private var lastKnownPtsFrame = 0L
    private var lastKnownSampleRate = 48_000

    fun currentGeneration(): Long = generation.get()

    fun currentWriteCursor(): Long = writeCursor.get()

    fun currentReadCursor(): Long = readCursor.get()

    fun availableFramesFor(gen: Long): Int {
        if (generation.get() != gen) return 0
        val w = writeCursor.get()
        val r = readCursor.get()
        return (w - r).coerceAtLeast(0L).toInt().coerceAtMost(capacityFrames)
    }

    fun freeFramesFor(gen: Long): Int {
        if (generation.get() != gen) return 0
        val w = writeCursor.get()
        val r = readCursor.get()
        return (capacityFrames - (w - r)).coerceIn(0L, capacityFrames.toLong()).toInt()
    }

    fun isEndOfStream(gen: Long): Boolean = generation.get() == gen && eosGeneration.get() == gen

    fun markEndOfStream(gen: Long) {
        synchronized(resetLock) {
            if (generation.get() == gen) {
                eosGeneration.set(gen)
            }
        }
        wakeConsumer()
    }

    fun fenceToGeneration(nextGen: Long) {
        generation.set(nextGen)
        wakeAll()
    }

    fun resetForGeneration(nextGen: Long, newCapacityFrames: Int = capacityFrames) {
        synchronized(resetLock) {
            val targetCap = newCapacityFrames.coerceAtLeast(2_048)
            generation.set(nextGen)
            eosGeneration.set(-1L)
            writeCursor.set(0L)
            readCursor.set(0L)
            if (targetCap != capacityFrames) {
                capacityFrames = targetCap
                data = FloatArray(targetCap * 2)
            }
            synchronized(ptsLock) {
                markerHead = 0
                markerCount = 0
                lastKnownPtsUs = -1L
                lastKnownPtsFrame = 0L
            }
        }
        wakeAll()
    }

    /**
     * Pushes up to [frameCount] interleaved stereo floats from [src] at offset [srcFrameOffset]
     * under [expectedGen]. Returns frames actually pushed, 0 if buffer is full, or -1 if fenced.
     */
    fun pushFrames(
        src: FloatArray,
        srcFrameOffset: Int,
        frameCount: Int,
        firstFramePtsUs: Long,
        sampleRate: Int,
        expectedGen: Long,
    ): Int {
        if (frameCount <= 0) return 0
        if (generation.get() != expectedGen) return -1
        val cap = capacityFrames
        val buf = data
        val w = writeCursor.get()
        val r = readCursor.get()
        val free = (cap - (w - r)).toInt()
        if (free <= 0) return 0

        val toWrite = minOf(frameCount, free)
        val writeIdx = (w % cap).toInt()
        val firstPart = minOf(toWrite, cap - writeIdx)
        val srcStartFloat = srcFrameOffset * 2
        System.arraycopy(src, srcStartFloat, buf, writeIdx * 2, firstPart * 2)
        val secondPart = toWrite - firstPart
        if (secondPart > 0) {
            System.arraycopy(src, srcStartFloat + firstPart * 2, buf, 0, secondPart * 2)
        }

        if (firstFramePtsUs >= 0L) {
            synchronized(ptsLock) {
                if (markerCount == markerCapacity) {
                    markerHead = (markerHead + 1) % markerCapacity
                    markerCount--
                }
                val tail = (markerHead + markerCount) % markerCapacity
                markerStartFrame[tail] = w
                markerStartPtsUs[tail] = firstFramePtsUs
                markerSampleRate[tail] = sampleRate.coerceAtLeast(8_000)
                markerCount++
            }
        }

        if (generation.get() != expectedGen) return -1
        writeCursor.set(w + toWrite)
        if (consumerWaiting.get()) {
            wakeConsumer()
        }
        return toWrite
    }

    /**
     * Pops up to [maxFrames] interleaved stereo floats into [dst] for [expectedGen].
     * Returns false if generation changed (seek/format barrier), true otherwise.
     */
    fun popBlock(
        dst: FloatArray,
        maxFrames: Int,
        expectedGen: Long,
        outMeta: PopMeta,
    ): Boolean {
        outMeta.framesRead = 0
        outMeta.endPtsMs = -1L
        outMeta.firstPtsMs = -1L
        if (maxFrames <= 0) return true
        if (generation.get() != expectedGen) return false

        val cap = capacityFrames
        val buf = data
        val r = readCursor.get()
        val w = writeCursor.get()
        val avail = (w - r).toInt()
        if (avail <= 0) return generation.get() == expectedGen

        val toRead = minOf(maxFrames, avail)
        val readIdx = (r % cap).toInt()
        val firstPart = minOf(toRead, cap - readIdx)
        System.arraycopy(buf, readIdx * 2, dst, 0, firstPart * 2)
        val secondPart = toRead - firstPart
        if (secondPart > 0) {
            System.arraycopy(buf, 0, dst, firstPart * 2, secondPart * 2)
        }

        val endFrame = r + toRead
        var firstMs = -1L
        var endMs = -1L
        synchronized(ptsLock) {
            while (markerCount > 0) {
                val headIdx = markerHead
                val mStart = markerStartFrame[headIdx]
                if (mStart <= r) {
                    lastKnownPtsUs = markerStartPtsUs[headIdx]
                    lastKnownPtsFrame = mStart
                    lastKnownSampleRate = markerSampleRate[headIdx]
                    markerHead = (headIdx + 1) % markerCapacity
                    markerCount--
                } else {
                    break
                }
            }
            if (lastKnownPtsUs >= 0L) {
                val sr = lastKnownSampleRate.coerceAtLeast(8_000).toLong()
                val startDeltaUs = ((r - lastKnownPtsFrame).coerceAtLeast(0L) * 1_000_000L) / sr
                firstMs = (lastKnownPtsUs + startDeltaUs) / 1_000L
            }
            while (markerCount > 0) {
                val headIdx = markerHead
                val mStart = markerStartFrame[headIdx]
                if (mStart < endFrame) {
                    lastKnownPtsUs = markerStartPtsUs[headIdx]
                    lastKnownPtsFrame = mStart
                    lastKnownSampleRate = markerSampleRate[headIdx]
                    markerHead = (headIdx + 1) % markerCapacity
                    markerCount--
                } else {
                    break
                }
            }
            if (lastKnownPtsUs >= 0L) {
                val sr = lastKnownSampleRate.coerceAtLeast(8_000).toLong()
                val endDeltaUs = ((endFrame - lastKnownPtsFrame).coerceAtLeast(0L) * 1_000_000L) / sr
                endMs = (lastKnownPtsUs + endDeltaUs) / 1_000L
            }
        }

        if (generation.get() != expectedGen) return false
        readCursor.set(endFrame)
        outMeta.framesRead = toRead
        outMeta.firstPtsMs = firstMs
        outMeta.endPtsMs = endMs
        if (producerWaiting.get()) {
            wakeProducer()
        }
        return true
    }

    fun waitForSpace(expectedGen: Long, timeoutMs: Long, shouldStop: () -> Boolean) {
        if (shouldStop() || generation.get() != expectedGen) return
        if (freeFramesFor(expectedGen) > 0) return
        synchronized(spaceSignalLock) {
            producerWaiting.set(true)
            try {
                if (!shouldStop() && generation.get() == expectedGen && freeFramesFor(expectedGen) <= 0) {
                    try {
                        spaceSignalLock.wait(timeoutMs.coerceAtLeast(1L))
                    } catch (_: InterruptedException) {
                    }
                }
            } finally {
                producerWaiting.set(false)
            }
        }
    }

    fun waitForData(expectedGen: Long, timeoutMs: Long, shouldStop: () -> Boolean) {
        if (shouldStop() || generation.get() != expectedGen) return
        if (availableFramesFor(expectedGen) > 0 || isEndOfStream(expectedGen)) return
        synchronized(dataSignalLock) {
            consumerWaiting.set(true)
            try {
                if (!shouldStop() &&
                    generation.get() == expectedGen &&
                    availableFramesFor(expectedGen) <= 0 &&
                    !isEndOfStream(expectedGen)
                ) {
                    try {
                        dataSignalLock.wait(timeoutMs.coerceAtLeast(1L))
                    } catch (_: InterruptedException) {
                    }
                }
            } finally {
                consumerWaiting.set(false)
            }
        }
    }

    fun wakeProducer() {
        synchronized(spaceSignalLock) {
            spaceSignalLock.notifyAll()
        }
    }

    fun wakeConsumer() {
        synchronized(dataSignalLock) {
            dataSignalLock.notifyAll()
        }
    }

    fun wakeAll() {
        wakeProducer()
        wakeConsumer()
    }
}

/**
 * Real-time decoupled 2-thread software-DSP audio player for device audio files
 * (MP3, FLAC, WAV, AAC, M4A, OGG, etc.).
 *
 * Engineered to eliminate stuttering, cracking, and stalls during background multitasking:
 *  - Dedicated Producer thread (`PlayFi-Decoder`, `THREAD_PRIORITY_AUDIO`) isolates
 *    MediaExtractor (storage FUSE I/O) and MediaCodec (Binder IPC) into a ~2.5s preallocated
 *    lock-free SPSC stereo float lookahead ring buffer, releasing codec buffers immediately.
 *  - Dedicated Consumer thread (`PlayFi-PCM-DSP`, `THREAD_PRIORITY_URGENT_AUDIO`) runs the full
 *    zero-allocation PlayFiDspProcessor (10-band EQ, Reverb, Sub Bass, Treble, Channel, Adjust)
 *    and continuously feeds the ~2.0s AudioTrack HAL buffer without blocking on disk/codec stalls.
 *  - Zero per-block / per-update heap allocations (reusable PlaybackParams & fixed scratch arrays).
 *  - Off-main-thread resume HAL play() and non-destructive transient underrun recovery.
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
    private data class FormatChangeBarrier(
        val generation: Long,
        val newSampleRate: Int,
        val newChannelCount: Int,
        val newPcmEncoding: Int,
        val atWriteFrame: Long,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Object()
    private val trackTeardownLock = Any()

    @Volatile
    private var currentConfig: AudioFxConfig = initialConfig

    @Volatile
    private var processor: PlayFiDspProcessor? = null

    @Volatile
    private var headphonesConnected: Boolean = true

    @Volatile
    private var preferredOutputRoute: AudioOutputRoute = AudioOutputRoute.UNKNOWN

    @Volatile
    private var preferredSpeakerDevice: AudioDeviceInfo? = null

    @Volatile
    private var pendingRouteRecovery: Boolean = false

    @Volatile
    private var routeRecoveryRecheckAtNs: Long = 0L

    @Volatile
    internal var routeRecoveryCount: Int = 0
        private set

    @Volatile
    private var released = false

    @Volatile
    private var paused = startPaused

    @Volatile
    private var pendingTrackResume = false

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

    private val reusablePlaybackParams: PlaybackParams? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PlaybackParams() else null

    @Volatile
    private var targetGain = if (initialDucked) 0.28f else 1.0f

    // Strictly monotonic internal coordination seek sequence (never collides across seeks)
    @Volatile
    private var requestedSeekSeq: Long = 0L

    @Volatile
    private var requestedSeekMs: Int = startPositionMs.coerceAtLeast(0)

    @Volatile
    private var decoderExecSeq: Long = 0L

    @Volatile
    private var outputExecSeq: Long = 0L

    // External PlayFiSeekCoordinator generation for video sync callbacks
    @Volatile
    private var pendingCallbackSeekGen: Long = 0L

    @Volatile
    private var activeCallbackSeekGen: Long = 0L

    @Volatile
    private var prefillReadyForCallbackGen: Long = -1L

    @Volatile
    private var prefillNotifiedCallbackGen: Long = -1L

    @Volatile
    private var initialSeekLatched: Boolean = false

    @Volatile
    private var awaitingSyncedStart: Boolean = false

    @Volatile
    private var onSeekPreparedCallback: ((Long, Long) -> Unit)? = null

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
    private var lastFadeStartNs: Long = 0L

    @Volatile
    private var lastTrackHealthCheckNs: Long = 0L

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
    private var hasCapturedFirstPtsAfterFlush: Boolean = false

    @Volatile
    private var activeSampleRate: Int = 48_000

    @Volatile
    private var ringBufferRef: PlayFiStereoPcmRingBuffer? = null

    @Volatile
    private var pendingFormatBarrier: FormatChangeBarrier? = null

    private val decoderFailure = AtomicReference<Throwable?>(null)

    @Volatile
    var underrunCountObserved: Int = 0
        private set

    @Volatile
    var underrunRecoveryCount: Int = 0
        private set

    @Volatile
    private var framesDecodedTotal: Long = 0L

    @Volatile
    private var framesWrittenTotal: Long = 0L

    @Volatile
    private var lastRawHeadQueried: Long = -1L

    @Volatile
    private var lastHeadAdvanceNs: Long = 0L

    @Volatile
    private var lastHeadQueryOk: Boolean = true

    @Volatile
    private var lastTrackPlayState: Int = AudioTrack.PLAYSTATE_STOPPED

    @Volatile
    private var routedDeviceTypeObserved: Int = -1

    @Volatile
    private var zeroWriteTotalStartNs: Long = 0L

    @Volatile
    private var consecutiveWriteErrorTotal: Int = 0

    @Volatile
    private var globalHeadStallRebuilds: Int = 0

    @Volatile
    private var routeVerifyPending: Boolean = false

    @Volatile
    private var routeVerifyRefHalFrames: Long = 0L

    @Volatile
    private var routeVerifyDeadlineNs: Long = 0L

    @Volatile
    private var lastInputBlockRms: Float = 0f

    @Volatile
    private var lastOutputBlockRms: Float = 0f

    @Volatile
    private var dspSilenceCollapseStartNs: Long = 0L

    @Volatile
    private var playingUnpausedSinceNs: Long = 0L

    @Volatile
    private var outputStalledFatal: Boolean = false

    @Volatile
    private var outputHealthReason: String = "init"

    private val underrunMonitor = PlayFiUnderrunMonitor()

    private var workerThread: Thread? = null

    @Volatile
    private var decoderThreadRef: Thread? = null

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

    fun evaluateOutputHealth(nowNs: Long = System.nanoTime(), isVideoPlaying: Boolean = !paused): AudioOutputHealthStatus {
        if (released) return AudioOutputHealthStatus.HEALTHY
        if (errored || outputStalledFatal) return AudioOutputHealthStatus.ERRORED
        if (paused || awaitingSyncedStart || !isVideoPlaying) return AudioOutputHealthStatus.HEALTHY
        val activeStartNs = playingUnpausedSinceNs
        val activeMs = if (activeStartNs > 0L) ((nowNs - activeStartNs) / 1_000_000L).coerceAtLeast(0L) else 0L
        val headStallMs = if (trackStartedFlag && framesWrittenSinceFlush > 0L && lastHeadAdvanceNs > 0L) {
            ((nowNs - lastHeadAdvanceNs) / 1_000_000L).coerceAtLeast(0L)
        } else {
            0L
        }
        val zeroWriteStallMs = if (zeroWriteTotalStartNs > 0L) {
            ((nowNs - zeroWriteTotalStartNs) / 1_000_000L).coerceAtLeast(0L)
        } else {
            0L
        }
        val dspCollapseMs = if (dspSilenceCollapseStartNs > 0L) {
            ((nowNs - dspSilenceCollapseStartNs) / 1_000_000L).coerceAtLeast(0L)
        } else {
            0L
        }
        return PlayFiAudioOutputHealth.evaluate(
            isErrored = errored || outputStalledFatal,
            isPaused = paused,
            awaitingSyncedStart = awaitingSyncedStart,
            trackStarted = trackStartedFlag,
            framesWrittenSinceFlush = framesWrittenSinceFlush,
            activePlayingMs = activeMs,
            headStallMs = headStallMs,
            zeroWriteStallMs = zeroWriteStallMs,
            consecutiveWriteErrors = consecutiveWriteErrorTotal,
            dspSilenceCollapseMs = dspCollapseMs,
            isAtEndOfStream = completed,
        )
    }

    fun isOutputHealthyForSync(nowNs: Long = System.nanoTime()): Boolean {
        val status = evaluateOutputHealth(nowNs = nowNs, isVideoPlaying = !paused)
        return status == AudioOutputHealthStatus.HEALTHY || status == AudioOutputHealthStatus.STARTING
    }

    fun diagnosticStatus(): String =
        "prepared=$isPreparedInternal started=$trackStartedFlag paused=$paused syncWait=$awaitingSyncedStart " +
            "errored=$errored fatal=$outputStalledFatal reason=$outputHealthReason " +
            "playState=$lastTrackPlayState vol=$currentTrackVolume decoded=$framesDecodedTotal " +
            "written=$framesWrittenTotal writtenFlush=$framesWrittenSinceFlush headOk=$lastHeadQueryOk " +
            "rawHead=$lastRawHeadQueried routedType=$routedDeviceTypeObserved " +
            "inRms=${"%.4f".format(lastInputBlockRms)} outRms=${"%.4f".format(lastOutputBlockRms)} " +
            "route=$preferredOutputRoute routeRecoveries=$routeRecoveryCount headRebuilds=$globalHeadStallRebuilds"

    fun start() {
        synchronized(lock) {
            if (workerThread != null || released) return
            workerThread = Thread(
                { runAudioPipeline() },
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

    /**
     * Updates the physical output route and requests a non-destructive AudioTrack routing/health
     * check on the audio worker thread so wired/USB disconnections continue seamlessly through
     * the built-in speaker without pausing, muting, or restarting playback.
     */
    fun onOutputRouteChanged(
        route: AudioOutputRoute,
        preferredDevice: AudioDeviceInfo? = null,
        forceRecovery: Boolean = false,
    ) {
        if (route == AudioOutputRoute.UNKNOWN && !forceRecovery) return
        val connected = route == AudioOutputRoute.WIRED_OR_USB
        val prevRoute = preferredOutputRoute
        val routeChanged = route != AudioOutputRoute.UNKNOWN && prevRoute != route
        val deviceChanged = preferredSpeakerDevice?.id != preferredDevice?.id
        synchronized(lock) {
            if (released) return
            if (route != AudioOutputRoute.UNKNOWN) {
                preferredOutputRoute = route
                headphonesConnected = connected
                preferredSpeakerDevice = if (route == AudioOutputRoute.INBUILT_SPEAKER) preferredDevice else null
            }
            val actualTransition = prevRoute != AudioOutputRoute.UNKNOWN && (routeChanged || deviceChanged)
            if (actualTransition || forceRecovery) {
                pendingRouteRecovery = true
                routeRecoveryRecheckAtNs = System.nanoTime() + ROUTE_RECHECK_DELAY_NS
                lock.notifyAll()
            }
        }
        if (route != AudioOutputRoute.UNKNOWN) {
            processor?.setHeadphonesConnected(connected)
        }
        ringBufferRef?.wakeConsumer()
        Log.i(TAG, "onOutputRouteChanged route=$route prev=$prevRoute force=$forceRecovery video=$videoSyncMode")
    }

    internal fun currentPreferredOutputRoute(): AudioOutputRoute = preferredOutputRoute

    internal fun hasPendingRouteRecovery(): Boolean = pendingRouteRecovery

    internal fun isPausedForTest(): Boolean = paused

    internal fun isAwaitingSyncedStartForTest(): Boolean = awaitingSyncedStart

    private fun applyPreferredDeviceToTrack(track: AudioTrack) {
        val targetDevice = if (preferredOutputRoute == AudioOutputRoute.INBUILT_SPEAKER) {
            preferredSpeakerDevice
        } else {
            null
        }
        runCatching {
            val accepted = track.setPreferredDevice(targetDevice)
            if (!accepted && targetDevice != null) {
                // Fall back to default system output routing (built-in speaker after unplug).
                Log.w(TAG, "setPreferredDevice rejected id=${targetDevice.id}; clearing to default")
                track.setPreferredDevice(null)
            }
        }.onFailure { err ->
            Log.w(TAG, "setPreferredDevice failed: ${err.message}")
            if (targetDevice != null) {
                runCatching { track.setPreferredDevice(null) }
            }
        }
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
        val effectiveSpeed = if (videoSyncMode && kotlin.math.abs(targetSpeed - 1.0f) < 1e-4f) {
            // Avoid mutating AudioTrack.playbackParams at 1.0x speed during video playback;
            // continuous micro drift nudging causes stalls/frame-freezes on OEM AudioFlinger HALs.
            1.0f
        } else {
            (targetSpeed * driftCompensationRatio).coerceIn(0.25f, 3.0f)
        }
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
        val params = reusablePlaybackParams ?: return
        runCatching {
            params.setSpeed(effectiveSpeed).setPitch(1.0f)
            track.playbackParams = params
            lastAppliedTrackSpeed = effectiveSpeed
            lastPlaybackParamsUpdateNs = nowNs
            pendingSpeedUpdate = false
            pendingDriftUpdate = false
            if (paused && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
            }
        }.onFailure { err ->
            Log.w(TAG, "setPlaybackParams($effectiveSpeed) failed: ${err.message}")
        }
    }

    fun seekTo(positionMs: Int) {
        val clamped = if (durationMsInternal > 0) {
            positionMs.coerceIn(0, durationMsInternal)
        } else {
            positionMs.coerceAtLeast(0)
        }
        val ring: PlayFiStereoPcmRingBuffer?
        val nextSeq: Long
        synchronized(lock) {
            if (released) return
            nextSeq = requestedSeekSeq + 1L
            requestedSeekMs = clamped
            requestedSeekSeq = nextSeq
            awaitingSyncedStart = false
            onSeekPreparedCallback = null
            prefillReadyForCallbackGen = -1L
            prefillNotifiedCallbackGen = -1L
            currentPosMsInternal = clamped.toLong()
            ring = ringBufferRef
            lock.notifyAll()
        }
        ring?.fenceToGeneration(nextSeq)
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
            pendingTrackResume = false
            awaitingSyncedStart = true
            playingUnpausedSinceNs = 0L
            zeroWriteTotalStartNs = 0L
            dspSilenceCollapseStartNs = 0L
            ++volumeRampGeneration
            currentTrackVolume = 0f
            track = audioTrackRef
            trackStartedFlag = false
            lock.notifyAll()
        }
        // Only mute on the caller thread; never call AudioTrack.pause()/flush() synchronously
        // on the Main thread where PlayFi-PCM-DSP may be inside write()/play(). The worker owns flush().
        if (track != null) {
            runCatching { track.setVolume(0f) }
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
        val ring: PlayFiStereoPcmRingBuffer?
        val nextSeq: Long
        synchronized(lock) {
            if (released) return
            val attachWithoutFlush = !initialSeekLatched &&
                outputExecSeq == 0L &&
                requestedSeekSeq == 0L &&
                !trackStartedFlag &&
                pendingCallbackSeekGen == 0L &&
                clamped == requestedSeekMs
            if (attachWithoutFlush) {
                nextSeq = requestedSeekSeq
                pendingCallbackSeekGen = seekGen
                this.awaitingSyncedStart = awaitSyncedStart
                this.onSeekPreparedCallback = onPreparedForGen
                prefillReadyForCallbackGen = -1L
                prefillNotifiedCallbackGen = -1L
                if (awaitSyncedStart) {
                    paused = true
                    pendingTrackResume = false
                }
                lock.notifyAll()
                return
            }
            nextSeq = requestedSeekSeq + 1L
            requestedSeekMs = clamped
            requestedSeekSeq = nextSeq
            pendingCallbackSeekGen = seekGen
            this.awaitingSyncedStart = awaitSyncedStart
            this.onSeekPreparedCallback = onPreparedForGen
            prefillReadyForCallbackGen = -1L
            prefillNotifiedCallbackGen = -1L
            if (awaitSyncedStart) {
                paused = true
                pendingTrackResume = false
            }
            ++volumeRampGeneration
            currentTrackVolume = 0f
            track = audioTrackRef
            trackStartedFlag = false
            currentPosMsInternal = clamped.toLong()
            ring = ringBufferRef
            lock.notifyAll()
        }
        ring?.fenceToGeneration(nextSeq)
        if (track != null) {
            // Avoid calling track.flush() on the Main thread while PlayFi-PCM-DSP may be inside
            // track.write()/play(). The consumer loop owns flush() once outputExecSeq != requestedSeekSeq.
            runCatching {
                track.setVolume(0f)
                track.pause()
            }
        }
    }

    /**
     * Releases the prefilled audio buffer for [seekGen] at the exact instant the video decoder
     * starts presenting its matching frame. Obsolete generations are safely ignored.
     */
    fun resumeSynced(seekGen: Long) {
        val track: AudioTrack?
        val alreadyStarted: Boolean
        val startVol: Float
        synchronized(lock) {
            if (released || errored) return
            val matchesLatched = outputExecSeq == requestedSeekSeq && activeCallbackSeekGen == seekGen
            val matchesPending = pendingCallbackSeekGen == seekGen &&
                (outputExecSeq != requestedSeekSeq || !initialSeekLatched)
            if (!matchesLatched && !matchesPending) return
            awaitingSyncedStart = false
            paused = false
            val nowNs = System.nanoTime()
            playingUnpausedSinceNs = nowNs
            lastHeadAdvanceNs = nowNs
            zeroWriteTotalStartNs = 0L
            dspSilenceCollapseStartNs = 0L
            track = audioTrackRef
            val readyPrebufferedNow =
                matchesLatched && track != null && !trackStartedFlag && prefillReadyForCallbackGen == seekGen
            pendingTrackResume = readyPrebufferedNow || trackStartedFlag
            alreadyStarted = trackStartedFlag
            startVol = if (alreadyStarted) currentTrackVolume.coerceIn(0f, 1f) else 0f
            ++volumeRampGeneration
            lock.notifyAll()
        }
        ringBufferRef?.wakeConsumer()
        if (track != null && alreadyStarted && startVol < 0.99f) {
            synchronized(lock) {
                if (!paused && !released && !awaitingSyncedStart && audioTrackRef === track) {
                    currentTrackVolume = 1f
                    ++volumeRampGeneration
                }
            }
            runCatching { track.setVolume(1f) }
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
            pendingTrackResume = false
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
        synchronized(lock) {
            if (released || errored || completed) return
            if (!paused && !awaitingSyncedStart) return
            awaitingSyncedStart = false
            paused = false
            val nowNs = System.nanoTime()
            playingUnpausedSinceNs = nowNs
            lastHeadAdvanceNs = nowNs
            zeroWriteTotalStartNs = 0L
            dspSilenceCollapseStartNs = 0L
            // Delegate AudioFlinger Binder IPC (playState / play()) to the waking URGENT_AUDIO
            // output worker so Main/MediaSession callers never block under multitasking load.
            if ((trackStartedFlag || prefillReadyForCallbackGen >= 0L) && outputExecSeq == requestedSeekSeq) {
                pendingTrackResume = true
            }
            ++volumeRampGeneration
            lock.notifyAll()
        }
        ringBufferRef?.wakeConsumer()
    }

    /**
     * Immediately zeroes output gain, marks released, interrupts threads, and releases AudioTrack
     * off the Main thread so switching to fallback MediaPlayer audio never overlaps duplicate sound.
     */
    fun silenceAndReleaseForFallback() {
        val track: AudioTrack?
        val toJoin: Thread?
        val decoderToJoin: Thread?
        val ring: PlayFiStereoPcmRingBuffer?
        synchronized(lock) {
            if (released) return
            released = true
            paused = true
            targetGain = 0f
            pendingTrackResume = false
            awaitingSyncedStart = false
            volumeRampGeneration++
            track = audioTrackRef
            trackStartedFlag = false
            currentTrackVolume = 0f
            toJoin = workerThread
            decoderToJoin = decoderThreadRef
            ring = ringBufferRef
            workerThread = null
            lock.notifyAll()
        }
        ring?.wakeAll()
        if (decoderToJoin != null && decoderToJoin !== Thread.currentThread()) {
            runCatching { decoderToJoin.interrupt() }
        }
        if (toJoin != null && toJoin !== Thread.currentThread()) {
            runCatching { toJoin.interrupt() }
        }
        if (track != null) {
            // Immediate volume zero prevents duplicate audio overlap with unmuted fallback MediaPlayer.
            runCatching { track.setVolume(0f) }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                teardownExecutor.execute {
                    runCatching {
                        track.setVolume(0f)
                        track.pause()
                        track.flush()
                    }
                }
            } else {
                runCatching {
                    track.pause()
                    track.flush()
                }
            }
        }
    }

    fun release() {
        val toJoin: Thread?
        val decoderToJoin: Thread?
        val track: AudioTrack?
        val ring: PlayFiStereoPcmRingBuffer?
        synchronized(lock) {
            if (released) return
            released = true
            paused = false
            pendingTrackResume = false
            volumeRampGeneration++
            track = audioTrackRef
            trackStartedFlag = false
            currentTrackVolume = 0f
            toJoin = workerThread
            decoderToJoin = decoderThreadRef
            ring = ringBufferRef
            workerThread = null
            lock.notifyAll()
        }
        ring?.wakeAll()
        if (decoderToJoin != null && decoderToJoin !== Thread.currentThread()) {
            runCatching { decoderToJoin.interrupt() }
        }
        if (toJoin != null && toJoin !== Thread.currentThread()) {
            runCatching { toJoin.interrupt() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Never stall the UI/RenderThread on AudioFlinger Binder IPC (setVolume/pause/flush)
            if (track != null) {
                teardownExecutor.execute {
                    synchronized(trackTeardownLock) {
                        runCatching {
                            if (track.state == AudioTrack.STATE_INITIALIZED) {
                                track.setVolume(0f)
                                track.pause()
                                track.flush()
                            }
                        }
                    }
                }
            }
        } else {
            synchronized(trackTeardownLock) {
                runCatching {
                    if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                        track.setVolume(0f)
                        track.pause()
                        track.flush()
                    }
                }
            }
            if (toJoin != null && toJoin !== Thread.currentThread()) {
                try {
                    toJoin.join(150L)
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
                try {
                    onPlaybackStarted(pos)
                } catch (t: Throwable) {
                    Log.e(TAG, "onPlaybackStarted callback failed", t)
                }
            }
        }
    }

    private fun startTrackFadeIn(track: AudioTrack, startGain: Float, gen: Long) {
        lastFadeStartNs = System.nanoTime()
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

    private fun computeLookaheadCapacityFrames(sr: Int): Int {
        val safeSr = sr.coerceIn(8_000, 192_000)
        return if (videoSyncMode) {
            ((safeSr.toLong() * VIDEO_LOOKAHEAD_RING_MS) / 1_000L).toInt().coerceIn(24_576, 96_000)
        } else {
            ((safeSr.toLong() * AUDIO_LOOKAHEAD_RING_MS) / 1_000L).toInt().coerceIn(65_536, 384_000)
        }
    }

    private fun runAudioPipeline() {
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        }
        workerAlive = true
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        var decoderThread: Thread? = null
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
                    Log.w(TAG, "No audio track detected by MediaExtractor (tracks=${extractor.trackCount} uri=$uriString)")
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
            val initialChannels = if (inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            } else {
                2
            }
            var trackBufferBytes = 0
            var prefillBytes = 0

            var inputEnvelope = TransportFadeEnvelope(sampleRate.toFloat(), INPUT_FADE_IN_MS, PAUSE_FADE_OUT_MS.toFloat())
            var lastAppliedDspConfig: AudioFxConfig? = null

            fun buildAudioTrack(sr: Int): Pair<AudioTrack, Int> {
                val minBuf = AudioTrack.getMinBufferSize(
                    sr,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(DSP_BLOCK_FRAMES * 4 * 4)
                val targetBuf = if (videoSyncMode) {
                    max(minBuf * 8, sr * 4)
                } else if (sr <= 48_000) {
                    max(minBuf * 8, sr * 8)
                } else {
                    max(minBuf * 8, sr * 6)
                }

                val midBuf = if (videoSyncMode) {
                    targetBuf
                } else {
                    max(minBuf * 6, sr * 5).coerceAtMost(targetBuf)
                }
                val fallbackBuf = if (videoSyncMode) {
                    max(minBuf * 4, sr * 2).coerceAtMost(targetBuf)
                } else {
                    max(minBuf * 4, sr * 3).coerceAtMost(midBuf)
                }
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val audioFormat = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()

                fun tryCreate(bufBytes: Int): AudioTrack = AudioTrack.Builder()
                    .setAudioAttributes(audioAttrs)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                var chosenBuf = targetBuf
                var newTrack = tryCreate(chosenBuf)
                if (newTrack.state != AudioTrack.STATE_INITIALIZED && midBuf < chosenBuf) {
                    runCatching { newTrack.release() }
                    chosenBuf = midBuf
                    newTrack = tryCreate(chosenBuf)
                }
                if (newTrack.state != AudioTrack.STATE_INITIALIZED && fallbackBuf < chosenBuf) {
                    runCatching { newTrack.release() }
                    chosenBuf = fallbackBuf
                    newTrack = tryCreate(chosenBuf)
                }
                if (newTrack.state != AudioTrack.STATE_INITIALIZED) {
                    val state = newTrack.state
                    runCatching { newTrack.release() }
                    throw IllegalStateException("AudioTrack failed to initialize (state=$state, sr=$sr)")
                }

                currentTrackVolume = 1f
                lastAppliedTrackSpeed = 1.0f
                lastPlaybackParamsUpdateNs = 0L
                pendingSpeedUpdate = false
                pendingDriftUpdate = false
                runCatching { newTrack.setVolume(1f) }
                    .onFailure { err -> Log.w(TAG, "initial setVolume(1f) failed: ${err.message}") }
                Log.i(
                    TAG,
                    "AudioTrack initialized sr=$sr bufBytes=$chosenBuf state=${newTrack.state} " +
                        "session=${newTrack.audioSessionId} video=$videoSyncMode route=$preferredOutputRoute",
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && targetSpeed != 1.0f) {
                    reusablePlaybackParams?.let { params ->
                        runCatching {
                            params.setSpeed(targetSpeed).setPitch(1.0f)
                            newTrack.playbackParams = params
                            lastAppliedTrackSpeed = targetSpeed
                            lastPlaybackParamsUpdateNs = System.nanoTime()
                        }.onFailure { err ->
                            Log.w(TAG, "initial setPlaybackParams($targetSpeed) failed: ${err.message}")
                        }
                    }
                }
                return newTrack to chosenBuf
            }

            fun initTrackAndProcessor(sr: Int): AudioTrack {
                sampleRate = sr
                activeSampleRate = sr
                val initCfg = currentConfig
                val dsp = PlayFiDspProcessor(sr.toFloat()).apply {
                    setHeadphonesConnected(headphonesConnected)
                    applyConfig(initCfg)
                }
                lastAppliedDspConfig = initCfg
                val previousDsp = processor
                processor = dsp
                runCatching { previousDsp?.release() }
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
                    applyPreferredDeviceToTrack(rebuilt)
                    track = rebuilt
                    audioTrackRef = rebuilt
                    trackBufferBytes = targetBuf
                    trackStartedFlag = false
                    prefillBytes = 0
                    framesWrittenSinceFlush = 0L
                    basePtsMsAtFlush = currentPosMsInternal
                    hasCapturedFirstPtsAfterFlush = false
                    lastRawHeadQueried = -1L
                    lastHeadAdvanceNs = System.nanoTime()
                    zeroWriteTotalStartNs = 0L
                    routeVerifyPending = false
                    dspSilenceCollapseStartNs = 0L
                    inputEnvelope.resetSilent()
                    runCatching {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                    }
                    rebuilt
                }.onFailure { err ->
                    Log.e(TAG, "rebuildDeadTrack failed (sr=$sampleRate): ${err.message}", err)
                }.getOrNull()
            }

            fun notifySeekPrefillReadyIfNeeded() {
                val cb: ((Long, Long) -> Unit)?
                val gen: Long
                val ptsMs: Long
                synchronized(lock) {
                    val cbGen = activeCallbackSeekGen
                    if (!awaitingSyncedStart ||
                        prefillNotifiedCallbackGen == cbGen ||
                        outputExecSeq != requestedSeekSeq ||
                        released
                    ) {
                        return
                    }
                    prefillReadyForCallbackGen = cbGen
                    prefillNotifiedCallbackGen = cbGen
                    cb = onSeekPreparedCallback
                    gen = cbGen
                    ptsMs = basePtsMsAtFlush
                }
                if (cb != null) {
                    val execSeqAtPost = outputExecSeq
                    mainHandler.post {
                        if (!released && outputExecSeq == requestedSeekSeq && execSeqAtPost == requestedSeekSeq && activeCallbackSeekGen == gen) {
                            cb(gen, ptsMs)
                        }
                    }
                }
            }

            // Apply initial startPositionMs seek before launching producer
            val initialTrimBeforeUs: Long
            synchronized(lock) {
                val initSeq = requestedSeekSeq
                decoderExecSeq = initSeq
                outputExecSeq = initSeq
                activeCallbackSeekGen = pendingCallbackSeekGen
                initialSeekLatched = true
                val initMs = requestedSeekMs
                initialTrimBeforeUs = if (initMs > 0) initMs.toLong() * 1_000L else 0L
            }
            if (initialTrimBeforeUs > 0L) {
                extractor.seekTo(initialTrimBeforeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val landedUs = extractor.sampleTime
                if (landedUs < 0L || (initialTrimBeforeUs - landedUs) > MAX_TRIM_SECONDS * 1_000_000L) {
                    extractor.seekTo(initialTrimBeforeUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                }
            }

            val ring = PlayFiStereoPcmRingBuffer(computeLookaheadCapacityFrames(sampleRate))
            ring.resetForGeneration(decoderExecSeq)
            ringBufferRef = ring

            track = initTrackAndProcessor(sampleRate)
            audioTrackRef = track
            isPreparedInternal = true
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            }
            mainHandler.post {
                if (!released) onPrepared(durationMsInternal)
            }

            // Launch dedicated Decoder Producer Thread (sole owner of MediaExtractor & MediaCodec)
            val prodExtractor = extractor
            val prodCodec = codec
            val createdDecoder = Thread(
                {
                    runDecoderProducer(
                        extractor = prodExtractor,
                        codec = prodCodec,
                        ring = ring,
                        initialSampleRate = sampleRate,
                        initialChannelCount = initialChannels,
                        initialTrimBeforeUs = initialTrimBeforeUs,
                    )
                },
                "PlayFi-Decoder",
            ).apply {
                priority = Thread.MAX_PRIORITY - 1
                isDaemon = true
                start()
            }
            decoderThread = createdDecoder
            decoderThreadRef = createdDecoder

            val audioTimestamp = android.media.AudioTimestamp()
            val popMeta = PlayFiStereoPcmRingBuffer.PopMeta()
            val outputFloatScratch = FloatArray(DSP_BLOCK_FRAMES * 2)
            val outputPcmScratch = ShortArray(DSP_BLOCK_FRAMES * 2)
            var smoothGain = targetGain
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

            fun checkAndHandlePendingResume(activeTrack: AudioTrack?) {
                if (!pendingTrackResume || activeTrack == null || paused || released || awaitingSyncedStart) return
                val startInfo = synchronized(lock) {
                    if (!pendingTrackResume || paused || released || awaitingSyncedStart || track !== activeTrack) {
                        null
                    } else {
                        pendingTrackResume = false
                        val needsPlay = runCatching { activeTrack.playState != AudioTrack.PLAYSTATE_PLAYING }.getOrDefault(true)
                        val startVol = if (needsPlay) 0f else currentTrackVolume
                        needsPlay to startVol
                    }
                } ?: return
                val (needsPlay, _) = startInfo
                val ok = runCatching {
                    if (activeTrack.state != AudioTrack.STATE_INITIALIZED) {
                        throw IllegalStateException("AudioTrack uninitialized")
                    }
                    if (needsPlay) {
                        inputEnvelope.beginFadeIn()
                        activeTrack.setVolume(1f)
                        activeTrack.play()
                        if (activeTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            throw IllegalStateException("AudioTrack failed PLAYSTATE_PLAYING (state=${activeTrack.playState})")
                        }
                        pendingSpeedUpdate = true
                    } else if (currentTrackVolume < 0.99f) {
                        activeTrack.setVolume(1f)
                    }
                    true
                }.onFailure { err ->
                    Log.e(TAG, "checkAndHandlePendingResume failed: ${err.message}", err)
                }.getOrDefault(false)
                if (ok) {
                    val nowNs = System.nanoTime()
                    synchronized(lock) {
                        currentTrackVolume = 1f
                        trackStartedFlag = true
                        if (playingUnpausedSinceNs == 0L) playingUnpausedSinceNs = nowNs
                        lastHeadAdvanceNs = nowNs
                        zeroWriteTotalStartNs = 0L
                        consecutiveWriteErrorTotal = 0
                        ++volumeRampGeneration
                    }
                    notifyPlaybackStarted(currentPosMsInternal)
                } else {
                    synchronized(lock) {
                        if (!released && !errored && !completed) {
                            needsTrackRebuild = true
                            trackStartedFlag = false
                            currentTrackVolume = 0f
                        }
                    }
                }
            }

            fun checkAndHandlePendingRouteRecovery(activeTrack: AudioTrack?) {
                val nowNs = System.nanoTime()
                val shouldCheckNow = pendingRouteRecovery ||
                    (routeRecoveryRecheckAtNs != 0L && nowNs >= routeRecoveryRecheckAtNs)
                if (!shouldCheckNow || activeTrack == null || released) return

                val isFollowUp = !pendingRouteRecovery
                synchronized(lock) {
                    if (released) return
                    pendingRouteRecovery = false
                    if (isFollowUp) {
                        routeRecoveryRecheckAtNs = 0L
                    }
                }
                routeRecoveryCount++

                val state = runCatching { activeTrack.state }.getOrDefault(AudioTrack.STATE_UNINITIALIZED)
                if (state != AudioTrack.STATE_INITIALIZED) {
                    if (!paused || (awaitingSyncedStart && prefillNotifiedCallbackGen != activeCallbackSeekGen)) {
                        val rebuilt = rebuildDeadTrack()
                        if (rebuilt != null) {
                            lastCachedHeadFrames = 0L
                            lastHeadQueryNs = 0L
                            headOffsetFrames = 0L
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                            }
                        }
                    } else {
                        synchronized(lock) {
                            if (!released && !errored && !completed) {
                                needsTrackRebuild = true
                                trackStartedFlag = false
                                currentTrackVolume = 0f
                            }
                        }
                    }
                    return
                }

                // Force AudioTrack onto the active route (built-in speaker on unplug, null/auto on wired/USB connect).
                applyPreferredDeviceToTrack(activeTrack)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    routedDeviceTypeObserved = runCatching { activeTrack.routedDevice?.type ?: -1 }.getOrDefault(-1)
                }

                if (paused || awaitingSyncedStart || !trackStartedFlag) return

                // Arm post-route HAL head advancement verification so a dead post-unplug speaker mix
                // (reporting PLAYSTATE_PLAYING while frozen) triggers a clean AudioTrack rebuild.
                if (!routeVerifyPending) {
                    routeVerifyPending = true
                    routeVerifyRefHalFrames = lastCachedHeadFrames
                    routeVerifyDeadlineNs = nowNs + ROUTE_HEAD_VERIFY_TIMEOUT_NS
                }

                val playState = runCatching { activeTrack.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED)
                lastTrackPlayState = playState
                if (playState != AudioTrack.PLAYSTATE_PLAYING) {
                    Log.w(TAG, "routeRecovery restarting non-playing track (playState=$playState route=$preferredOutputRoute)")
                    val canRestart = synchronized(lock) {
                        !paused && !released && !awaitingSyncedStart && track === activeTrack
                    }
                    if (canRestart) {
                        val ok = runCatching {
                            inputEnvelope.beginFadeIn()
                            activeTrack.setVolume(1f)
                            activeTrack.play()
                            if (activeTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                throw IllegalStateException("AudioTrack failed PLAYSTATE_PLAYING (state=${activeTrack.playState})")
                            }
                            applyTrackPlaybackSpeed(activeTrack, targetSpeed)
                            true
                        }.onFailure { err ->
                            Log.e(TAG, "routeRecovery play() failed: ${err.message}", err)
                        }.getOrDefault(false)
                        if (ok) {
                            var rollbackPause = false
                            synchronized(lock) {
                                if (paused || released || awaitingSyncedStart || track !== activeTrack) {
                                    rollbackPause = true
                                } else {
                                    currentTrackVolume = 1f
                                    ++volumeRampGeneration
                                }
                            }
                            if (rollbackPause) {
                                runCatching { activeTrack.pause() }
                            }
                        } else {
                            val rebuilt = rebuildDeadTrack()
                            if (rebuilt != null) {
                                lastCachedHeadFrames = 0L
                                lastHeadQueryNs = 0L
                                headOffsetFrames = 0L
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                    lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                }
                            }
                        }
                    }
                } else if (currentTrackVolume < 0.99f) {
                    val restored = synchronized(lock) {
                        if (paused || released || awaitingSyncedStart || track !== activeTrack) {
                            false
                        } else {
                            ++volumeRampGeneration
                            currentTrackVolume = 1f
                            true
                        }
                    }
                    if (restored) {
                        runCatching { activeTrack.setVolume(1f) }
                    }
                }
            }

            while (!released) {
                decoderFailure.get()?.let { throw it }

                // 1. Handle Seek Synchronization with Decoder
                val seekTargetPair: Triple<Int, Long, Long>? = synchronized(lock) {
                    if (outputExecSeq != requestedSeekSeq) {
                        Triple(requestedSeekMs, requestedSeekSeq, pendingCallbackSeekGen)
                    } else {
                        null
                    }
                }
                if (seekTargetPair != null) {
                    val (seekTargetMs, seekSeq, cbGen) = seekTargetPair
                    val activeTrack = track
                    if (activeTrack != null) {
                        synchronized(lock) {
                            ++volumeRampGeneration
                            trackStartedFlag = false
                            pendingTrackResume = false
                        }
                        currentTrackVolume = 0f
                        runCatching {
                            activeTrack.setVolume(0f)
                            activeTrack.pause()
                            activeTrack.flush()
                        }
                    } else {
                        synchronized(lock) {
                            trackStartedFlag = false
                            pendingTrackResume = false
                        }
                    }
                    processor?.resetStates()
                    inputEnvelope.resetSilent()
                    prefillBytes = 0
                    framesWrittenSinceFlush = 0L
                    lastCachedHeadFrames = 0L
                    lastHeadQueryNs = 0L
                    headOffsetFrames = 0L
                    lastRawHeadQueried = -1L
                    lastHeadAdvanceNs = System.nanoTime()
                    zeroWriteTotalStartNs = 0L
                    dspSilenceCollapseStartNs = 0L
                    routeVerifyPending = false
                    driftCompensationRatio = 1.0f
                    pendingDriftUpdate = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        lastUnderrunCount = runCatching { track?.underrunCount ?: 0 }.getOrDefault(0)
                    }
                    basePtsMsAtFlush = seekTargetMs.toLong()
                    hasCapturedFirstPtsAfterFlush = false
                    currentPosMsInternal = seekTargetMs.toLong()
                    synchronized(lock) {
                        outputExecSeq = seekSeq
                        activeCallbackSeekGen = cbGen
                        prefillReadyForCallbackGen = -1L
                        prefillNotifiedCallbackGen = -1L
                    }
                    // Wait until Decoder completes flush and resets the ring to seekSeq
                    while (!released && requestedSeekSeq == seekSeq && ring.currentGeneration() != seekSeq) {
                        decoderFailure.get()?.let { throw it }
                        ring.waitForData(seekSeq, 10L) {
                            released || requestedSeekSeq != seekSeq
                        }
                    }
                    continue
                }

                // 2. Apply pending format change cleanly once pre-change ring frames are drained
                val fmtBarrier = pendingFormatBarrier
                if (fmtBarrier != null &&
                    fmtBarrier.generation == outputExecSeq &&
                    ring.currentReadCursor() >= fmtBarrier.atWriteFrame
                ) {
                    if (fmtBarrier.newSampleRate != sampleRate) {
                        runCatching {
                            track?.pause()
                            track?.flush()
                            track?.release()
                        }
                        ring.resetForGeneration(
                            nextGen = outputExecSeq,
                            newCapacityFrames = computeLookaheadCapacityFrames(fmtBarrier.newSampleRate),
                        )
                        track = initTrackAndProcessor(fmtBarrier.newSampleRate)
                        audioTrackRef = track
                        lastCachedHeadFrames = 0L
                        lastHeadQueryNs = 0L
                        headOffsetFrames = 0L
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            lastUnderrunCount = runCatching { track?.underrunCount ?: 0 }.getOrDefault(0)
                        }
                    }
                    pendingFormatBarrier = null
                    ring.wakeProducer()
                    continue
                }

                // 3. Wait cleanly while paused (unless prefilling for synced seek or rebuilding resume)
                val shouldHoldPaused = synchronized(lock) {
                    paused && !released && outputExecSeq == requestedSeekSeq &&
                        (!awaitingSyncedStart || prefillNotifiedCallbackGen == activeCallbackSeekGen)
                }
                if (shouldHoldPaused) {
                    synchronized(lock) {
                        while (paused && !released && outputExecSeq == requestedSeekSeq &&
                            (!awaitingSyncedStart || prefillNotifiedCallbackGen == activeCallbackSeekGen)
                        ) {
                            try {
                                lock.wait(60L)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                    }
                    continue
                }
                if (released) break
                if (outputExecSeq != requestedSeekSeq) continue

                // 4. Execute any off-main-thread resume() HAL start or track rebuild
                if (needsTrackRebuild && (!paused || (awaitingSyncedStart && prefillNotifiedCallbackGen != activeCallbackSeekGen))) {
                    needsTrackRebuild = false
                    val rebuilt = rebuildDeadTrack() ?: throw IllegalStateException("AudioTrack rebuild after resume failed")
                    lastCachedHeadFrames = 0L
                    lastHeadQueryNs = 0L
                    headOffsetFrames = 0L
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                    }
                }
                checkAndHandlePendingResume(track)
                checkAndHandlePendingRouteRecovery(track)

                // 5. Handle EOS when ring has drained cleanly for current generation
                val curGen = outputExecSeq
                val ringEmpty = ring.availableFramesFor(curGen) == 0
                val isEosForGen = ring.isEndOfStream(curGen) && pendingFormatBarrier == null
                if (ringEmpty && isEosForGen) {
                    val activeTrack = track
                    if (!trackStartedFlag && !released && !paused && !awaitingSyncedStart && activeTrack != null &&
                        (prefillBytes > 0 || framesWrittenSinceFlush > 0L || videoSyncMode)
                    ) {
                        val startedOk = synchronized(lock) {
                            if (paused || released || awaitingSyncedStart || outputExecSeq != requestedSeekSeq) false else {
                                inputEnvelope.beginFadeIn()
                                val ok = runCatching {
                                    activeTrack.setVolume(1f)
                                    activeTrack.play()
                                    if (activeTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                        throw IllegalStateException("AudioTrack failed PLAYSTATE_PLAYING (state=${activeTrack.playState})")
                                    }
                                    applyTrackPlaybackSpeed(activeTrack, targetSpeed)
                                    true
                                }.onFailure { err ->
                                    Log.e(TAG, "EOS-path play() failed: ${err.message}", err)
                                }.getOrDefault(false)
                                if (ok) {
                                    currentTrackVolume = 1f
                                    trackStartedFlag = true
                                    pendingTrackResume = false
                                    ++volumeRampGeneration
                                    true
                                } else {
                                    false
                                }
                            }
                        }
                        if (startedOk) {
                            notifyPlaybackStarted(currentPosMsInternal)
                        }
                    }

                    if (videoSyncMode) {
                        notifySeekPrefillReadyIfNeeded()
                        synchronized(lock) {
                            while (!released && outputExecSeq == requestedSeekSeq && ring.isEndOfStream(curGen)) {
                                if ((pendingTrackResume && !paused) ||
                                    (!trackStartedFlag && !paused && !awaitingSyncedStart &&
                                        activeTrack != null && (prefillBytes > 0 || framesWrittenSinceFlush > 0L || videoSyncMode))
                                ) {
                                    break
                                }
                                try {
                                    lock.wait(80L)
                                } catch (_: InterruptedException) {
                                    break
                                }
                            }
                        }
                        continue
                    } else {
                        // Music mode: drain queued AudioTrack HAL frames before completing track
                        if (!released && outputExecSeq == requestedSeekSeq) {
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
                                    .coerceIn(0L, 2_200L)
                            } else {
                                0L
                            }
                            var waitedPlayingMs = 0L
                            while (!released && outputExecSeq == requestedSeekSeq) {
                                if (paused) {
                                    synchronized(lock) {
                                        while (paused && !released && outputExecSeq == requestedSeekSeq) {
                                            try {
                                                lock.wait(60L)
                                            } catch (_: InterruptedException) {
                                                break
                                            }
                                        }
                                    }
                                    checkAndHandlePendingResume(track)
                                    continue
                                }
                                checkAndHandlePendingResume(track)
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
                                    if (!paused && !released && outputExecSeq == requestedSeekSeq) {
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
                        if (outputExecSeq != requestedSeekSeq) continue
                        completedNormally = true
                        break
                    }
                }

                // 6. Pop a pre-decoded block from the lookahead ring (lock-free fast path)
                val poppedValid = ring.popBlock(
                    dst = outputFloatScratch,
                    maxFrames = DSP_BLOCK_FRAMES,
                    expectedGen = curGen,
                    outMeta = popMeta,
                )
                if (!poppedValid || outputExecSeq != requestedSeekSeq) continue

                val chunkFrames = popMeta.framesRead
                if (chunkFrames <= 0) {
                    ring.waitForData(curGen, 8L) {
                        released || outputExecSeq != requestedSeekSeq || (paused && !awaitingSyncedStart)
                    }
                    continue
                }

                if (!hasCapturedFirstPtsAfterFlush && popMeta.firstPtsMs >= 0L) {
                    hasCapturedFirstPtsAfterFlush = true
                    basePtsMsAtFlush = popMeta.firstPtsMs.coerceAtLeast(0L)
                    currentPosMsInternal = basePtsMsAtFlush
                }

                // 7. Apply deferred PlaybackParams speed/drift using reusable PlaybackParams object
                val paramTrack = track
                if (paramTrack != null && trackStartedFlag && !paused) {
                    maybeApplyPendingPlaybackParams(paramTrack)
                }

                // 8. Apply per-frame transport fade-in envelope strictly on Consumer thread & measure input RMS
                var idx = 0
                val totalFloats = chunkFrames * 2
                var inEnergySum = 0.0
                while (idx < totalFloats) {
                    val envGain = inputEnvelope.nextGain()
                    val inL = outputFloatScratch[idx] * envGain
                    val inR = outputFloatScratch[idx + 1] * envGain
                    outputFloatScratch[idx] = inL
                    outputFloatScratch[idx + 1] = inR
                    inEnergySum += (inL * inL + inR * inR).toDouble()
                    idx += 2
                }
                val inRms = kotlin.math.sqrt(inEnergySum / totalFloats.coerceAtLeast(1)).toFloat()
                lastInputBlockRms = inRms

                // 9. Apply complete PlayFi DSP chain (EQ, Reverb, Sub Bass, Treble, Channel, Adjust)
                val dsp = processor
                if (dsp != null) {
                    val cfg = currentConfig
                    if (lastAppliedDspConfig !== cfg) {
                        dsp.applyConfig(cfg)
                        lastAppliedDspConfig = cfg
                    }
                    dsp.processBlock(outputFloatScratch, chunkFrames)
                }

                // 10. Convert processed stereo float -> 16-bit PCM with sample-rate-normalized stereo ducking
                if (cachedDuckSr != sampleRate) {
                    cachedDuckSr = sampleRate
                    cachedDuckAlpha = (1.0 - kotlin.math.exp(-1.0 / (sampleRate.toDouble() * 0.006)))
                        .toFloat().coerceIn(0.0005f, 0.02f)
                }
                val duckAlpha = cachedDuckAlpha
                val gTarget = targetGain
                var outEnergySum = 0.0
                for (f in 0 until chunkFrames) {
                    smoothGain += (gTarget - smoothGain) * duckAlpha
                    val base = f * 2
                    val rawL = outputFloatScratch[base] * smoothGain
                    val rawR = outputFloatScratch[base + 1] * smoothGain
                    val lOut = if (rawL.isFinite()) rawL.coerceIn(-1f, 1f) else 0f
                    val rOut = if (rawR.isFinite()) rawR.coerceIn(-1f, 1f) else 0f
                    outEnergySum += (lOut * lOut + rOut * rOut).toDouble()
                    outputPcmScratch[base] = (lOut * 32767f).toInt().coerceIn(-32767, 32767).toShort()
                    outputPcmScratch[base + 1] = (rOut * 32767f).toInt().coerceIn(-32767, 32767).toShort()
                }
                val outRms = kotlin.math.sqrt(outEnergySum / totalFloats.coerceAtLeast(1)).toFloat()
                lastOutputBlockRms = outRms
                if (trackStartedFlag && !paused && !awaitingSyncedStart && gTarget > 0.05f && inRms > 0.005f && outRms < 1e-5f) {
                    val nowNs = System.nanoTime()
                    if (dspSilenceCollapseStartNs == 0L) {
                        dspSilenceCollapseStartNs = nowNs
                    } else if (nowNs - dspSilenceCollapseStartNs >= DSP_SILENCE_COLLAPSE_TIMEOUT_NS) {
                        outputHealthReason = "dsp_collapsed_to_silence"
                        outputStalledFatal = true
                        throw IllegalStateException("DSP output collapsed to silence (inRms=$inRms outRms=$outRms)")
                    }
                } else {
                    dspSilenceCollapseStartNs = 0L
                }

                // 11. Feed AudioTrack cleanly without blocking Decoder or spamming HAL Binder IPC
                val needed = chunkFrames * 2
                var targetTrack = track
                var deadRetries = 0
                var writeErrors = 0
                var zeroWriteStartNs = 0L
                var zeroWriteRefHead = 0L
                var written = 0
                while (written < needed && !released && outputExecSeq == requestedSeekSeq) {
                    if (paused && (!awaitingSyncedStart || prefillNotifiedCallbackGen == activeCallbackSeekGen)) {
                        zeroWriteStartNs = 0L
                        synchronized(lock) {
                            while (paused && !released && outputExecSeq == requestedSeekSeq &&
                                (!awaitingSyncedStart || prefillNotifiedCallbackGen == activeCallbackSeekGen)
                            ) {
                                try {
                                    lock.wait(60L)
                                } catch (_: InterruptedException) {
                                    break
                                }
                            }
                        }
                        if (released || outputExecSeq != requestedSeekSeq) break
                        checkAndHandlePendingResume(track)
                        targetTrack = track
                        continue
                    }
                    val curTrack = targetTrack ?: if (paused || released || errored || completed) {
                        break
                    } else {
                        throw IllegalStateException("AudioTrack unavailable during active write")
                    }
                    val res = try {
                        curTrack.write(
                            outputPcmScratch,
                            written,
                            needed - written,
                            AudioTrack.WRITE_NON_BLOCKING,
                        )
                    } catch (_: RuntimeException) {
                        if (released || outputExecSeq != requestedSeekSeq) break
                        AudioTrack.ERROR_DEAD_OBJECT
                    }
                    val pausedForCaller = paused && (!awaitingSyncedStart || prefillNotifiedCallbackGen == activeCallbackSeekGen)
                    if (res == AudioTrack.ERROR_DEAD_OBJECT) {
                        zeroWriteStartNs = 0L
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
                        if (deadRetries < 3) {
                            deadRetries++
                            Log.w(TAG, "AudioTrack ERROR_DEAD_OBJECT; rebuilding (retry=$deadRetries)")
                            val rebuilt = rebuildDeadTrack()
                                ?: throw IllegalStateException("AudioTrack rebuild failed after ERROR_DEAD_OBJECT")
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
                        zeroWriteStartNs = 0L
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
                        consecutiveWriteErrorTotal++
                        try {
                            Thread.sleep(5L)
                        } catch (_: InterruptedException) {
                            break
                        }
                        if (writeErrors >= 3 && deadRetries < 3) {
                            writeErrors = 0
                            deadRetries++
                            Log.w(TAG, "AudioTrack write error code=$res; rebuilding (retry=$deadRetries)")
                            val rebuilt = rebuildDeadTrack()
                                ?: throw IllegalStateException("AudioTrack rebuild failed after write error $res")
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
                            outputHealthReason = "write_error_$res"
                            outputStalledFatal = true
                            throw IllegalStateException("AudioTrack write failed repeatedly (code=$res)")
                        }
                        continue
                    }
                    writeErrors = 0
                    consecutiveWriteErrorTotal = 0
                    if (res == 0) {
                        if (zeroWriteTotalStartNs == 0L && !paused && !awaitingSyncedStart) {
                            zeroWriteTotalStartNs = System.nanoTime()
                        }
                        if (pendingRouteRecovery) {
                            checkAndHandlePendingRouteRecovery(track)
                            targetTrack = track
                            zeroWriteStartNs = 0L
                            continue
                        }
                        if (awaitingSyncedStart && prefillBytes > 0) {
                            notifySeekPrefillReadyIfNeeded()
                            synchronized(lock) {
                                while (paused && awaitingSyncedStart && !released && outputExecSeq == requestedSeekSeq) {
                                    try {
                                        lock.wait(60L)
                                    } catch (_: InterruptedException) {
                                        break
                                    }
                                }
                            }
                            if (released || outputExecSeq != requestedSeekSeq) break
                            checkAndHandlePendingResume(track)
                            targetTrack = track
                            zeroWriteStartNs = 0L
                            continue
                        }
                        if (!trackStartedFlag && !paused && !awaitingSyncedStart) {
                            val nowNs = System.nanoTime()
                            if (zeroWriteStartNs == 0L) {
                                zeroWriteStartNs = nowNs
                            }
                            if (prefillBytes > 0 || framesWrittenSinceFlush > 0L ||
                                (nowNs - zeroWriteStartNs) >= 40_000_000L
                            ) {
                                val canStart = synchronized(lock) {
                                    !paused && !released && !awaitingSyncedStart && track === curTrack
                                }
                                var startedNow = false
                                if (canStart) {
                                    val playOk = runCatching {
                                        if (curTrack.state != AudioTrack.STATE_INITIALIZED) {
                                            throw IllegalStateException("AudioTrack uninitialized (state=${curTrack.state})")
                                        }
                                        curTrack.setVolume(1f)
                                        curTrack.play()
                                        if (curTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                            throw IllegalStateException("AudioTrack failed PLAYSTATE_PLAYING (state=${curTrack.playState})")
                                        }
                                        applyTrackPlaybackSpeed(curTrack, targetSpeed)
                                        true
                                    }.onFailure { err ->
                                        Log.e(TAG, "zero-write play() failed (retry=$deadRetries): ${err.message}", err)
                                    }.getOrDefault(false)
                                    if (playOk) {
                                        var rollbackPause = false
                                        val startNowNs = System.nanoTime()
                                        startedNow = synchronized(lock) {
                                            if (paused || released || awaitingSyncedStart || track !== curTrack) {
                                                rollbackPause = true
                                                false
                                            } else {
                                                currentTrackVolume = 1f
                                                trackStartedFlag = true
                                                if (playingUnpausedSinceNs == 0L) playingUnpausedSinceNs = startNowNs
                                                lastHeadAdvanceNs = startNowNs
                                                ++volumeRampGeneration
                                                true
                                            }
                                        }
                                        if (rollbackPause) {
                                            runCatching { curTrack.pause() }
                                        }
                                    }
                                }
                                if (startedNow) {
                                    Log.i(TAG, "AudioTrack started (zero-write path) prefillBytes=$prefillBytes video=$videoSyncMode")
                                    notifyPlaybackStarted(currentPosMsInternal)
                                    zeroWriteStartNs = 0L
                                    continue
                                } else if (!paused && !released && !awaitingSyncedStart) {
                                    if (deadRetries < 3) {
                                        deadRetries++
                                        val rebuilt = rebuildDeadTrack()
                                            ?: throw IllegalStateException("AudioTrack rebuild failed after play() failure")
                                        lastCachedHeadFrames = 0L
                                        lastHeadQueryNs = 0L
                                        headOffsetFrames = 0L
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                            lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                        }
                                        targetTrack = rebuilt
                                        continue
                                    }
                                    outputHealthReason = "zero_write_play_failed"
                                    outputStalledFatal = true
                                    throw IllegalStateException("AudioTrack failed to start playback after $deadRetries retries")
                                }
                            }
                        } else if (trackStartedFlag && !paused && !awaitingSyncedStart) {
                            val nowNs = System.nanoTime()
                            if (zeroWriteStartNs == 0L) {
                                zeroWriteStartNs = nowNs
                                zeroWriteRefHead = lastCachedHeadFrames
                            } else if (nowNs - zeroWriteStartNs >= STUCK_CHECK_INTERVAL_NS) {
                                val state = runCatching { curTrack.state }.getOrDefault(AudioTrack.STATE_UNINITIALIZED)
                                val playState = runCatching { curTrack.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED)
                                lastTrackPlayState = playState
                                if (state != AudioTrack.STATE_INITIALIZED) {
                                    if (deadRetries < 3) {
                                        deadRetries++
                                        zeroWriteStartNs = 0L
                                        Log.w(TAG, "AudioTrack became uninitialized; rebuilding (retry=$deadRetries)")
                                        val rebuilt = rebuildDeadTrack()
                                            ?: throw IllegalStateException("AudioTrack rebuild failed from uninitialized state")
                                        lastCachedHeadFrames = 0L
                                        lastHeadQueryNs = 0L
                                        headOffsetFrames = 0L
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                            lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                        }
                                        targetTrack = rebuilt
                                        continue
                                    }
                                    outputHealthReason = "track_uninitialized"
                                    outputStalledFatal = true
                                    throw IllegalStateException("AudioTrack uninitialized after $deadRetries retries")
                                } else if (playState != AudioTrack.PLAYSTATE_PLAYING) {
                                    val canRecover = synchronized(lock) {
                                        !paused && !released && !awaitingSyncedStart && track === curTrack
                                    }
                                    var recoveredNow = false
                                    if (canRecover) {
                                        val ok = runCatching {
                                            inputEnvelope.beginFadeIn()
                                            curTrack.setVolume(1f)
                                            curTrack.play()
                                            if (curTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                                throw IllegalStateException(
                                                    "AudioTrack recovery failed PLAYSTATE_PLAYING (state=${curTrack.playState})",
                                                )
                                            }
                                            applyTrackPlaybackSpeed(curTrack, targetSpeed)
                                            true
                                        }.onFailure { err ->
                                            Log.w(TAG, "stuck-check play() recovery failed: ${err.message}")
                                        }.getOrDefault(false)
                                        if (ok) {
                                            var rollbackPause = false
                                            recoveredNow = synchronized(lock) {
                                                if (paused || released || awaitingSyncedStart || track !== curTrack) {
                                                    rollbackPause = true
                                                    false
                                                } else {
                                                    currentTrackVolume = 1f
                                                    ++volumeRampGeneration
                                                    true
                                                }
                                            }
                                            if (rollbackPause) {
                                                runCatching { curTrack.pause() }
                                            }
                                        }
                                    }
                                    if (recoveredNow) {
                                        zeroWriteStartNs = 0L
                                        continue
                                    } else if (!paused && !released && !awaitingSyncedStart) {
                                        if (deadRetries < 3) {
                                            deadRetries++
                                            zeroWriteStartNs = 0L
                                            Log.w(TAG, "stuck-check rebuilding unplayable AudioTrack (retry=$deadRetries)")
                                            val rebuilt = rebuildDeadTrack()
                                                ?: throw IllegalStateException("AudioTrack rebuild failed after stuck-check play() failure")
                                            lastCachedHeadFrames = 0L
                                            lastHeadQueryNs = 0L
                                            headOffsetFrames = 0L
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                                lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                            }
                                            targetTrack = rebuilt
                                            continue
                                        }
                                        outputHealthReason = "stuck_check_play_failed"
                                        outputStalledFatal = true
                                        throw IllegalStateException("AudioTrack stuck-check recovery failed after $deadRetries retries")
                                    }
                                } else if (nowNs - zeroWriteStartNs >= STUCK_HEAD_TIMEOUT_NS) {
                                    val curHead = runCatching {
                                        curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                    }.getOrDefault(zeroWriteRefHead)
                                    zeroWriteStartNs = nowNs
                                    if (curHead == zeroWriteRefHead) {
                                        if (deadRetries < 3) {
                                            deadRetries++
                                            Log.w(TAG, "AudioTrack head stalled at $curHead; rebuilding (retry=$deadRetries)")
                                            val rebuilt = rebuildDeadTrack()
                                                ?: throw IllegalStateException("AudioTrack rebuild failed after head stall at $curHead")
                                            lastCachedHeadFrames = 0L
                                            lastHeadQueryNs = 0L
                                            headOffsetFrames = 0L
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                                lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                            }
                                            targetTrack = rebuilt
                                            continue
                                        }
                                        outputHealthReason = "head_stalled_at_$curHead"
                                        outputStalledFatal = true
                                        throw IllegalStateException("AudioTrack head permanently stalled at $curHead after $deadRetries retries")
                                    }
                                    zeroWriteRefHead = curHead
                                }
                            }
                        }
                        synchronized(lock) {
                            if (!paused && !released && outputExecSeq == requestedSeekSeq) {
                                try {
                                    lock.wait(if (videoSyncMode) 4L else 12L)
                                } catch (_: InterruptedException) {
                                    break
                                }
                            }
                        }
                    } else {
                        zeroWriteStartNs = 0L
                        zeroWriteTotalStartNs = 0L
                        written += res
                        val addedFrames = (res / 2).toLong()
                        framesWrittenSinceFlush += addedFrames
                        framesWrittenTotal += addedFrames
                    }
                    if (!trackStartedFlag && !released) {
                        prefillBytes += res * 2
                        val extraPrefillMs = underrunMonitor.adaptiveExtraPrefillMs
                        val prefillThreshold = if (videoSyncMode) {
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
                            } else if (!paused) {
                                val canStart = synchronized(lock) {
                                    !paused && !released && !awaitingSyncedStart && track === curTrack
                                }
                                var startedNow = false
                                if (canStart) {
                                    val playOk = runCatching {
                                        if (curTrack.state != AudioTrack.STATE_INITIALIZED) {
                                            throw IllegalStateException("AudioTrack uninitialized (state=${curTrack.state})")
                                        }
                                        curTrack.setVolume(1f)
                                        curTrack.play()
                                        if (curTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                            throw IllegalStateException("AudioTrack failed PLAYSTATE_PLAYING (state=${curTrack.playState})")
                                        }
                                        applyTrackPlaybackSpeed(curTrack, targetSpeed)
                                        true
                                    }.onFailure { err ->
                                        Log.e(TAG, "prefill play() failed (retry=$deadRetries): ${err.message}", err)
                                    }.getOrDefault(false)
                                    if (playOk) {
                                        var rollbackPause = false
                                        val startNowNs = System.nanoTime()
                                        startedNow = synchronized(lock) {
                                            if (paused || released || awaitingSyncedStart || track !== curTrack) {
                                                rollbackPause = true
                                                false
                                            } else {
                                                currentTrackVolume = 1f
                                                trackStartedFlag = true
                                                if (playingUnpausedSinceNs == 0L) playingUnpausedSinceNs = startNowNs
                                                lastHeadAdvanceNs = startNowNs
                                                ++volumeRampGeneration
                                                true
                                            }
                                        }
                                        if (rollbackPause) {
                                            runCatching { curTrack.pause() }
                                        }
                                    } else if (deadRetries < 3) {
                                        deadRetries++
                                        val rebuilt = rebuildDeadTrack()
                                            ?: throw IllegalStateException("AudioTrack rebuild failed after prefill play() failure")
                                        lastCachedHeadFrames = 0L
                                        lastHeadQueryNs = 0L
                                        headOffsetFrames = 0L
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                            lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                        }
                                        targetTrack = rebuilt
                                        continue
                                    } else {
                                        throw IllegalStateException("AudioTrack failed to start after prefill retries")
                                    }
                                }
                                if (startedNow) {
                                    Log.i(TAG, "AudioTrack started (prefill path) prefillBytes=$prefillBytes sr=$sampleRate video=$videoSyncMode")
                                    notifyPlaybackStarted(currentPosMsInternal)
                                }
                            }
                        }
                    }
                }

                // 12. Query AudioTrack playback head & monitor underruns without turning hiccups into freezes
                val activeTrackForPos = track
                val headFrames = if (trackStartedFlag && activeTrackForPos != null && outputExecSeq == requestedSeekSeq) {
                    val nowNs = System.nanoTime()
                    // Periodic guard: never leave an active playing track silently paused or stuck at 0f gain
                    if (!paused && !awaitingSyncedStart && !released &&
                        nowNs - lastTrackHealthCheckNs >= 150_000_000L
                    ) {
                        lastTrackHealthCheckNs = nowNs
                        val state = runCatching { activeTrackForPos.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED)
                        lastTrackPlayState = state
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            routedDeviceTypeObserved = runCatching { activeTrackForPos.routedDevice?.type ?: -1 }.getOrDefault(-1)
                        }
                        if (state != AudioTrack.PLAYSTATE_PLAYING) {
                            synchronized(lock) {
                                if (!paused && !awaitingSyncedStart && !released && track === activeTrackForPos) {
                                    pendingRouteRecovery = true
                                }
                            }
                        } else if (shouldForceRestoreVolume(
                                trackStarted = trackStartedFlag,
                                paused = paused,
                                awaitingSyncedStart = awaitingSyncedStart,
                                currentVolume = currentTrackVolume,
                                elapsedSinceFadeStartNs = nowNs - lastFadeStartNs,
                            )
                        ) {
                            // Force-restore straight to unity gain so cancelled fade-in ramps can never
                            // leave an active video/audio track permanently muted at 0f.
                            val restored = synchronized(lock) {
                                if (paused || awaitingSyncedStart || released || track !== activeTrackForPos) {
                                    false
                                } else {
                                    ++volumeRampGeneration
                                    currentTrackVolume = 1f
                                    true
                                }
                            }
                            if (restored) {
                                runCatching { activeTrackForPos.setVolume(1f) }
                            }
                        }
                    }
                    val headIntervalNs = if (videoSyncMode) HEAD_QUERY_INTERVAL_NS else HEAD_QUERY_INTERVAL_AUDIO_NS
                    if (nowNs - lastHeadQueryNs >= headIntervalNs) {
                        lastHeadQueryNs = nowNs
                        var headQuerySucceeded = false
                        val rawHead = try {
                            val h = activeTrackForPos.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                            headQuerySucceeded = true
                            h
                        } catch (_: RuntimeException) {
                            lastRawHeadQueried.coerceAtLeast(0L)
                        }
                        lastHeadQueryOk = headQuerySucceeded
                        if (headQuerySucceeded) {
                            if (rawHead > framesWrittenSinceFlush + headOffsetFrames && headOffsetFrames == 0L) {
                                headOffsetFrames = rawHead
                            } else if (rawHead < headOffsetFrames) {
                                headOffsetFrames = 0L
                            }
                        }
                        val halConsumedFrames = (rawHead - headOffsetFrames).coerceAtLeast(0L)
                        if (headQuerySucceeded && (lastRawHeadQueried < 0L || rawHead != lastRawHeadQueried)) {
                            lastRawHeadQueried = rawHead
                            lastHeadAdvanceNs = nowNs
                            globalHeadStallRebuilds = 0
                            if (routeVerifyPending && halConsumedFrames > routeVerifyRefHalFrames) {
                                routeVerifyPending = false
                            }
                        } else if (!paused && !awaitingSyncedStart && !released && framesWrittenSinceFlush > 0L) {
                            val routeTimedOut = routeVerifyPending && nowNs >= routeVerifyDeadlineNs &&
                                halConsumedFrames <= routeVerifyRefHalFrames
                            val globalHeadStalled = lastHeadAdvanceNs > 0L &&
                                (nowNs - lastHeadAdvanceNs) >= GLOBAL_HEAD_STALL_REBUILD_NS
                            if (routeTimedOut || globalHeadStalled) {
                                routeVerifyPending = false
                                if (globalHeadStallRebuilds < MAX_GLOBAL_HEAD_REBUILDS) {
                                    globalHeadStallRebuilds++
                                    Log.w(
                                        TAG,
                                        "HAL playbackHead stalled (routeTimedOut=$routeTimedOut rawHead=$rawHead " +
                                            "written=$framesWrittenSinceFlush route=$preferredOutputRoute); rebuilding " +
                                            "($globalHeadStallRebuilds/$MAX_GLOBAL_HEAD_REBUILDS)",
                                    )
                                    val rebuilt = rebuildDeadTrack()
                                    if (rebuilt != null) {
                                        track = rebuilt
                                        audioTrackRef = rebuilt
                                        lastCachedHeadFrames = 0L
                                        lastHeadQueryNs = 0L
                                        headOffsetFrames = 0L
                                        lastRawHeadQueried = -1L
                                        lastHeadAdvanceNs = nowNs
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                            lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                        }
                                        continue
                                    }
                                } else {
                                    outputHealthReason = if (routeTimedOut) {
                                        "post_route_head_stalled"
                                    } else {
                                        "global_head_stalled"
                                    }
                                    outputStalledFatal = true
                                    throw IllegalStateException("AudioTrack HAL playbackHead permanently stalled ($outputHealthReason)")
                                }
                            }
                        }
                        val sinkPresentedFrames = if (videoSyncMode && headQuerySucceeded &&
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
                                    val ringHasBufferedAudio = ring.availableFramesFor(curGen) > 0
                                    if (!isPlayingState && !paused && !released) {
                                        Log.w(TAG, "underrun recovery restarting stopped track (delta=$delta)")
                                        val restartedOk = runCatching {
                                            inputEnvelope.beginFadeIn()
                                            activeTrackForPos.setVolume(1f)
                                            activeTrackForPos.play()
                                            if (activeTrackForPos.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                                throw IllegalStateException(
                                                    "underrun recovery failed PLAYSTATE_PLAYING (state=${activeTrackForPos.playState})",
                                                )
                                            }
                                            applyTrackPlaybackSpeed(activeTrackForPos, targetSpeed)
                                            synchronized(lock) {
                                                currentTrackVolume = 1f
                                                ++volumeRampGeneration
                                            }
                                            true
                                        }.onFailure { err ->
                                            Log.e(TAG, "underrun recovery play() failed: ${err.message}", err)
                                        }.getOrDefault(false)
                                        if (!restartedOk && !paused && !released) {
                                            if (deadRetries < 3) {
                                                deadRetries++
                                                val rebuilt = rebuildDeadTrack()
                                                    ?: throw IllegalStateException("AudioTrack rebuild failed after underrun play() failure")
                                                lastCachedHeadFrames = 0L
                                                lastHeadQueryNs = 0L
                                                headOffsetFrames = 0L
                                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                                                    lastUnderrunCount = runCatching { rebuilt.underrunCount }.getOrDefault(0)
                                                }
                                                targetTrack = rebuilt
                                                continue
                                            }
                                            throw IllegalStateException("AudioTrack underrun recovery failed after $deadRetries retries")
                                        }
                                    } else if (!videoSyncMode && !paused && !released && !ringHasBufferedAudio &&
                                        queuedFrames <= (minSafeFrames / 2L) &&
                                        underrunMonitor.shouldPauseAndRebuffer(
                                            nowMs = nowNs / 1_000_000L,
                                            delta = delta,
                                            queuedFrames = queuedFrames,
                                            minSafeFrames = minSafeFrames,
                                            bufferCapacityFrames = bufferCapacityFrames,
                                            isPlayingState = isPlayingState,
                                        )
                                    ) {
                                        // Only rebuffer if BOTH lookahead ring & AudioTrack HAL completely ran dry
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
                                        if (didTransition) {
                                            inputEnvelope.resetSilent()
                                            runCatching {
                                                activeTrackForPos.setVolume(0f)
                                                activeTrackForPos.pause()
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

                // 13. Update audible media timestamp cleanly from PopMeta PTS
                if (popMeta.endPtsMs >= 0L && outputExecSeq == requestedSeekSeq && trackStartedFlag) {
                    val audibleMs = PlayFiVideoAudioSync.computeAudiblePositionMs(
                        chunkPtsMs = popMeta.endPtsMs,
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
            }

            if (completedNormally && !released && !videoSyncMode) {
                completed = true
            }
        } catch (t: Throwable) {
            errored = true
            Log.e(TAG, "runAudioPipeline failed (video=$videoSyncMode uri=$uriString): ${t.message}", t)
            if (!released) {
                mainHandler.post {
                    if (!released) {
                        try {
                            onError(t)
                        } catch (cbErr: Throwable) {
                            Log.e(TAG, "onError callback failed", cbErr)
                        }
                    }
                }
            }
        } finally {
            workerAlive = false
            ringBufferRef?.wakeAll()
            val toJoinDecoder = decoderThread
            if (toJoinDecoder != null) {
                runCatching { toJoinDecoder.interrupt() }
                runCatching { toJoinDecoder.join(400L) }
            }
            decoderThreadRef = null
            audioTrackRef = null
            trackStartedFlag = false
            currentTrackVolume = 0f
            synchronized(trackTeardownLock) {
                runCatching {
                    track?.setVolume(0f)
                    track?.pause()
                    track?.flush()
                    track?.release()
                }
            }
            runCatching {
                codec?.stop()
                codec?.release()
            }
            runCatching {
                extractor?.release()
            }
            val dspToRelease = processor
            processor = null
            runCatching {
                dspToRelease?.release()
            }
            if (completedNormally && !errored && !released) {
                mainHandler.post {
                    if (!released) {
                        try {
                            onCompletion()
                        } catch (cbErr: Throwable) {
                            Log.e(TAG, "onCompletion callback failed", cbErr)
                        }
                    }
                }
            }
        }
    }

    /**
     * Producer loop executing solely on `PlayFi-Decoder` (`THREAD_PRIORITY_AUDIO`).
     * Isolates all `MediaExtractor` storage/FUSE reads and `MediaCodec` Binder IPC into
     * [ring], releasing output buffers immediately so AudioTrack refills never stall.
     */
    private fun runDecoderProducer(
        extractor: MediaExtractor,
        codec: MediaCodec,
        ring: PlayFiStereoPcmRingBuffer,
        initialSampleRate: Int,
        initialChannelCount: Int,
        initialTrimBeforeUs: Long,
    ) {
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        }
        try {
            var decoderSr = initialSampleRate
            var decoderCh = initialChannelCount
            var decoderEnc = AudioFormat.ENCODING_PCM_16BIT
            var trimBeforeUs = initialTrimBeforeUs
            var totalTrimmedFrames = 0L
            var inputEos = false
            var outputEos = false
            var eosStallCount = 0
            var codecStallCount = 0
            val bufferInfo = MediaCodec.BufferInfo()
            var decoderFloatScratch = FloatArray(8_192 * 2)
            var byteReadScratch = ByteArray(8_192 * 8 * 2)

            while (!released && !Thread.currentThread().isInterrupted) {
                // 1. Apply any pending seek barrier deterministically on Producer side
                if (decoderExecSeq != requestedSeekSeq) {
                    val targetPair = synchronized(lock) {
                        requestedSeekMs to requestedSeekSeq
                    }
                    val (seekTargetMs, seekSeq) = targetPair
                    val seekUs = seekTargetMs.toLong() * 1_000L
                    ring.fenceToGeneration(seekSeq)
                    extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    if (seekUs > 0L) {
                        val landedUs = extractor.sampleTime
                        if (landedUs < 0L || (seekUs - landedUs) > MAX_TRIM_SECONDS * 1_000_000L) {
                            extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        }
                    }
                    codec.flush()
                    pendingFormatBarrier = null
                    ring.resetForGeneration(seekSeq, computeLookaheadCapacityFrames(decoderSr))
                    trimBeforeUs = if (seekTargetMs > 0) seekUs else 0L
                    totalTrimmedFrames = 0L
                    inputEos = false
                    outputEos = false
                    eosStallCount = 0
                    codecStallCount = 0
                    decoderExecSeq = seekSeq
                    ring.wakeConsumer()
                    continue
                }

                // 2. Wait cleanly if a sample-rate change barrier is waiting on Consumer drain
                val fmtWait = pendingFormatBarrier
                if (fmtWait != null) {
                    ring.waitForSpace(decoderExecSeq, 10L) {
                        released || decoderExecSeq != requestedSeekSeq || pendingFormatBarrier == null
                    }
                    if (pendingFormatBarrier == null && fmtWait.newSampleRate != decoderSr) {
                        decoderSr = fmtWait.newSampleRate
                    }
                    continue
                }

                // 3. Sleep cleanly once current generation reached EOS until seek/release
                if (outputEos) {
                    ring.waitForSpace(decoderExecSeq, 60L) {
                        released || decoderExecSeq != requestedSeekSeq
                    }
                    continue
                }

                // 4. Wait if lookahead ring (~2.5s) is already full
                val curGen = decoderExecSeq
                if (ring.freeFramesFor(curGen) <= 0) {
                    ring.waitForSpace(curGen, 25L) {
                        released || decoderExecSeq != requestedSeekSeq || ring.freeFramesFor(curGen) > 0
                    }
                    continue
                }

                // 5. Feed compressed input packets non-blockingly
                var madeProgress = false
                if (!inputEos) {
                    var fedCount = 0
                    while (fedCount < 4 && !released && decoderExecSeq == requestedSeekSeq) {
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

                // 6. Drain decoded PCM buffer and push directly to ring, freeing codec buffer immediately
                val outTimeout = if (madeProgress) 0L else IDLE_WAIT_US
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, outTimeout)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputEos) {
                            eosStallCount++
                            if (eosStallCount >= EOS_STALL_LIMIT) {
                                outputEos = true
                                ring.markEndOfStream(curGen)
                            }
                        } else if (!madeProgress) {
                            codecStallCount++
                            if (codecStallCount >= CODEC_STALL_LIMIT) {
                                throw IllegalStateException("Audio MediaCodec decoder stalled")
                            }
                        } else {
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
                            decoderSr
                        }
                        val newCh = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        } else {
                            decoderCh
                        }
                        val newEnc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                            fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        ) {
                            fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else {
                            decoderEnc
                        }
                        decoderCh = newCh
                        decoderEnc = newEnc
                        if (newSr != decoderSr) {
                            pendingFormatBarrier = FormatChangeBarrier(
                                generation = curGen,
                                newSampleRate = newSr,
                                newChannelCount = newCh,
                                newPcmEncoding = newEnc,
                                atWriteFrame = ring.currentWriteCursor(),
                            )
                            ring.wakeConsumer()
                        }
                    }
                    outIndex >= 0 -> {
                        eosStallCount = 0
                        codecStallCount = 0
                        val isEndFlag = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0 && !released && decoderExecSeq == requestedSeekSeq) {
                            val safeOffset = bufferInfo.offset.coerceIn(0, outBuf.capacity())
                            val safeEnd = (safeOffset + bufferInfo.size).coerceIn(safeOffset, outBuf.capacity())
                            outBuf.position(safeOffset)
                            outBuf.limit(safeEnd)
                            outBuf.order(ByteOrder.LITTLE_ENDIAN)

                            val bytesPerSample = when (decoderEnc) {
                                AudioFormat.ENCODING_PCM_FLOAT, ENCODING_PCM_32BIT_COMPAT -> 4
                                ENCODING_PCM_24BIT_PACKED_COMPAT -> 3
                                else -> 2
                            }
                            val bytesPerFrame = bytesPerSample * decoderCh
                            val totalFrames = if (bytesPerFrame > 0) outBuf.remaining() / bytesPerFrame else 0

                            if (totalFrames > 0) {
                                var startFrameOffset = 0
                                if (trimBeforeUs > 0L) {
                                    val skip = PlayFiVideoAudioSync.computeTrimSkipFrames(
                                        bufferPtsUs = bufferInfo.presentationTimeUs,
                                        frameCount = totalFrames,
                                        sampleRate = decoderSr,
                                        trimBeforeUs = trimBeforeUs,
                                    )
                                    val maxTrimFrames = decoderSr.toLong() * MAX_TRIM_SECONDS
                                    if (bufferInfo.presentationTimeUs < 0L || totalTrimmedFrames + skip > maxTrimFrames) {
                                        trimBeforeUs = 0L
                                        totalTrimmedFrames = 0L
                                    } else if (skip >= totalFrames) {
                                        totalTrimmedFrames += totalFrames
                                        codec.releaseOutputBuffer(outIndex, false)
                                        if (isEndFlag) {
                                            outputEos = true
                                            ring.markEndOfStream(curGen)
                                        }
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

                                val framesRemaining = totalFrames - startFrameOffset
                                if (framesRemaining > 0) {
                                    val neededFloats = framesRemaining * 2
                                    if (decoderFloatScratch.size < neededFloats) {
                                        decoderFloatScratch = FloatArray(neededFloats)
                                    }
                                    if (decoderEnc == AudioFormat.ENCODING_PCM_16BIT ||
                                        (decoderEnc != AudioFormat.ENCODING_PCM_FLOAT &&
                                            decoderEnc != ENCODING_PCM_32BIT_COMPAT &&
                                            decoderEnc != ENCODING_PCM_24BIT_PACKED_COMPAT)
                                    ) {
                                        val availFrames = minOf(framesRemaining, outBuf.remaining() / bytesPerFrame)
                                        val bytesToRead = availFrames * decoderCh * 2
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
                                            when (decoderCh) {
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
                                                    val extra = decoderCh - 2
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
                                            decoderFloatScratch[outI] = l.coerceIn(-1f, 1f)
                                            decoderFloatScratch[outI + 1] = r.coerceIn(-1f, 1f)
                                            outI += 2
                                        }
                                        for (f in availFrames until framesRemaining) {
                                            decoderFloatScratch[outI] = 0f
                                            decoderFloatScratch[outI + 1] = 0f
                                            outI += 2
                                        }
                                    } else {
                                        var outI = 0
                                        for (f in 0 until framesRemaining) {
                                            if (outBuf.remaining() < bytesPerFrame) {
                                                decoderFloatScratch[outI] = 0f
                                                decoderFloatScratch[outI + 1] = 0f
                                                outI += 2
                                                continue
                                            }
                                            var l = 0f
                                            var r = 0f
                                            when (decoderCh) {
                                                1 -> {
                                                    val m = readSampleAsFloat(outBuf, decoderEnc)
                                                    l = m
                                                    r = m
                                                }
                                                2 -> {
                                                    l = readSampleAsFloat(outBuf, decoderEnc)
                                                    r = readSampleAsFloat(outBuf, decoderEnc)
                                                }
                                                else -> {
                                                    l = readSampleAsFloat(outBuf, decoderEnc)
                                                    r = readSampleAsFloat(outBuf, decoderEnc)
                                                    val extra = decoderCh - 2
                                                    var sumExtra = 0f
                                                    for (c in 0 until extra) {
                                                        sumExtra += readSampleAsFloat(outBuf, decoderEnc)
                                                    }
                                                    val fold = sumExtra * (0.5f / extra)
                                                    l = (l + fold) * 0.85f
                                                    r = (r + fold) * 0.85f
                                                }
                                            }
                                            decoderFloatScratch[outI] = if (l.isFinite()) l.coerceIn(-1f, 1f) else 0f
                                            decoderFloatScratch[outI + 1] = if (r.isFinite()) r.coerceIn(-1f, 1f) else 0f
                                            outI += 2
                                        }
                                    }

                                    // Release MediaCodec output buffer IMMEDIATELY after copying PCM to scratch!
                                    codec.releaseOutputBuffer(outIndex, false)

                                    val packetFirstPtsUs = if (bufferInfo.presentationTimeUs >= 0L) {
                                        bufferInfo.presentationTimeUs +
                                            ((startFrameOffset.toLong() * 1_000_000L) / decoderSr.coerceAtLeast(8_000))
                                    } else {
                                        -1L
                                    }
                                    var pushedOffset = 0
                                    while (pushedOffset < framesRemaining && !released && decoderExecSeq == requestedSeekSeq) {
                                        val chunkPtsUs = if (packetFirstPtsUs >= 0L) {
                                            packetFirstPtsUs +
                                                ((pushedOffset.toLong() * 1_000_000L) / decoderSr.coerceAtLeast(8_000))
                                        } else {
                                            -1L
                                        }
                                        val pushed = ring.pushFrames(
                                            src = decoderFloatScratch,
                                            srcFrameOffset = pushedOffset,
                                            frameCount = framesRemaining - pushedOffset,
                                            firstFramePtsUs = chunkPtsUs,
                                            sampleRate = decoderSr,
                                            expectedGen = curGen,
                                        )
                                        if (pushed < 0) break // Seek fenced generation
                                        if (pushed == 0) {
                                            ring.waitForSpace(curGen, 20L) {
                                                released || decoderExecSeq != requestedSeekSeq || ring.freeFramesFor(curGen) > 0
                                            }
                                        } else {
                                            pushedOffset += pushed
                                            framesDecodedTotal += pushed.toLong()
                                        }
                                    }
                                } else {
                                    codec.releaseOutputBuffer(outIndex, false)
                                }
                            } else {
                                codec.releaseOutputBuffer(outIndex, false)
                            }
                        } else {
                            codec.releaseOutputBuffer(outIndex, false)
                        }
                        if (isEndFlag && decoderExecSeq == requestedSeekSeq) {
                            outputEos = true
                            ring.markEndOfStream(curGen)
                        }
                    }
                }
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            if (!released) {
                decoderFailure.compareAndSet(null, t)
                ring.wakeConsumer()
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
        val effective = if (videoSyncMode && kotlin.math.abs(speed - 1.0f) < 1e-4f) {
            1.0f
        } else {
            (speed * driftCompensationRatio).coerceIn(0.25f, 3.0f)
        }
        val params = reusablePlaybackParams ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            kotlin.math.abs(effective - lastAppliedTrackSpeed) > 1e-4f
        ) {
            runCatching {
                params.setSpeed(effective).setPitch(1.0f)
                track.playbackParams = params
                lastAppliedTrackSpeed = effective
                lastPlaybackParamsUpdateNs = System.nanoTime()
                pendingSpeedUpdate = false
                pendingDriftUpdate = false
            }.onFailure { err ->
                Log.w(TAG, "applyTrackPlaybackSpeed($effective) failed: ${err.message}")
            }
        }
    }

    companion object {
        private const val TAG = "PlayFiAudio"
        // 1024 frames (~21.3 ms at 48 kHz) halves scheduler wakeups & Binder overhead on Android 9+ low-end CPUs
        private const val DSP_BLOCK_FRAMES = 1024
        private const val AUDIO_LOOKAHEAD_RING_MS = 3_500L
        private const val VIDEO_LOOKAHEAD_RING_MS = 900L
        private const val IDLE_WAIT_US = 6_000L
        private const val INPUT_FADE_IN_MS = 18f
        private const val START_FADE_IN_MS = 24
        private const val PAUSE_FADE_OUT_MS = 14
        private const val AUDIO_PREFILL_MS = 520L
        private const val VIDEO_PREFILL_MS = 100L
        private const val REBUFFER_MIN_SAFE_MS = 160L
        private const val HEAD_QUERY_INTERVAL_NS = 50_000_000L
        private const val HEAD_QUERY_INTERVAL_AUDIO_NS = 120_000_000L
        private const val UNDERRUN_QUERY_INTERVAL_NS = 250_000_000L
        private const val STUCK_CHECK_INTERVAL_NS = 1_500_000_000L
        private const val STUCK_HEAD_TIMEOUT_NS = 5_000_000_000L
        private const val GLOBAL_HEAD_STALL_REBUILD_NS = 4_500_000_000L
        private const val ROUTE_HEAD_VERIFY_TIMEOUT_NS = 1_800_000_000L
        private const val DSP_SILENCE_COLLAPSE_TIMEOUT_NS = 1_500_000_000L
        private const val MAX_GLOBAL_HEAD_REBUILDS = 3
        private const val ROUTE_RECHECK_DELAY_NS = 320_000_000L
        private const val PLAYBACK_PARAMS_MIN_INTERVAL_NS = 450_000_000L
        private const val DRIFT_UPDATE_MIN_DELTA = 0.005f
        private const val MAX_TRIM_SECONDS = 15L
        private const val EOS_STALL_LIMIT = 450
        private const val CODEC_STALL_LIMIT = 1_500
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
        internal const val STUCK_VOLUME_RESTORE_NS = 150_000_000L

        internal fun shouldForceRestoreVolume(
            trackStarted: Boolean,
            paused: Boolean,
            awaitingSyncedStart: Boolean,
            currentVolume: Float,
            elapsedSinceFadeStartNs: Long,
        ): Boolean =
            trackStarted &&
                !paused &&
                !awaitingSyncedStart &&
                currentVolume < 0.99f &&
                elapsedSinceFadeStartNs >= STUCK_VOLUME_RESTORE_NS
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
    const val TIGHT_DRIFT_HARD_RESYNC_MS = 1_800L
    const val TIGHT_DRIFT_COOLDOWN_MS = 5_000L
    const val POST_SEEK_SETTLE_MS = 1_200L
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

enum class AudioOutputHealthStatus {
    STARTING,
    HEALTHY,
    STARTUP_TIMEOUT,
    HEAD_STALLED,
    WRITE_STALLED,
    DSP_COLLAPSED_TO_SILENCE,
    ERRORED,
}

/**
 * Pure, testable health classifier for decoupled PCM AudioTrack playback.
 * Never treats `PLAYSTATE_PLAYING` or `trackStartedFlag` alone as proof of audible output:
 * detects dead routing (stalled HAL playbackHeadPosition), write stalls/errors, startup
 * timeouts, and DSP silence collapse while never false-triggering on legitimately silent video.
 */
object PlayFiAudioOutputHealth {
    const val STARTUP_TIMEOUT_MS = 4_000L
    const val HEAD_STALL_FALLBACK_MS = 2_600L
    const val WRITE_STALL_FALLBACK_MS = 2_500L
    const val WRITE_ERROR_FALLBACK_COUNT = 6
    const val DSP_SILENCE_COLLAPSE_FALLBACK_MS = 1_500L

    fun evaluate(
        isErrored: Boolean,
        isPaused: Boolean,
        awaitingSyncedStart: Boolean,
        trackStarted: Boolean,
        framesWrittenSinceFlush: Long,
        activePlayingMs: Long,
        headStallMs: Long,
        zeroWriteStallMs: Long,
        consecutiveWriteErrors: Int,
        dspSilenceCollapseMs: Long,
        isAtEndOfStream: Boolean,
    ): AudioOutputHealthStatus {
        if (isErrored) return AudioOutputHealthStatus.ERRORED
        if (isPaused || awaitingSyncedStart || isAtEndOfStream) return AudioOutputHealthStatus.HEALTHY
        if (!trackStarted) {
            return if (activePlayingMs >= STARTUP_TIMEOUT_MS) {
                AudioOutputHealthStatus.STARTUP_TIMEOUT
            } else {
                AudioOutputHealthStatus.STARTING
            }
        }
        if (dspSilenceCollapseMs >= DSP_SILENCE_COLLAPSE_FALLBACK_MS) {
            return AudioOutputHealthStatus.DSP_COLLAPSED_TO_SILENCE
        }
        if (consecutiveWriteErrors >= WRITE_ERROR_FALLBACK_COUNT ||
            zeroWriteStallMs >= WRITE_STALL_FALLBACK_MS
        ) {
            return AudioOutputHealthStatus.WRITE_STALLED
        }
        if (framesWrittenSinceFlush > 0L && headStallMs >= HEAD_STALL_FALLBACK_MS) {
            return AudioOutputHealthStatus.HEAD_STALLED
        }
        return AudioOutputHealthStatus.HEALTHY
    }
}
