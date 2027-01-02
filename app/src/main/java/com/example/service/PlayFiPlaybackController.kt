package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxRepository
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.PlayFiAudioEngine
import com.example.audio.PlayFiPcmAudioPlayer
import com.example.audio.PlayFiSessionAudioFx
import com.example.audio.PlayFiVolumeRampScheduler
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.PlaybackDirection
import com.example.model.RepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * Tracks why playback is currently paused so PlayFi strictly respects user intent,
 * transient vs. permanent audio-focus changes, headphone disconnection, and app lifecycle.
 */
enum class PauseReason {
    NONE,
    USER_PAUSE,
    AUDIO_FOCUS_TRANSIENT,
    AUDIO_FOCUS_PERMANENT,
    BECOMING_NOISY,
    LIFECYCLE_BACKGROUND,
    STOPPED,
}

/**
 * Authoritative playback state shared across PlayFiPlaybackService and PlayFiViewModel.
 * Survives Activity destruction, configuration changes, and Recent Apps dismissal while the
 * Foreground Service remains active.
 */
data class PlaybackSnapshot(
    val currentAudioId: String = "",
    val activeVideoOverlayId: String? = null,
    val currentItem: MediaItem? = null,
    val isPlaying: Boolean = false,
    val isSessionStopped: Boolean = true,
    val stoppedAtBoundary: Boolean = false,
    val pauseReason: PauseReason = PauseReason.STOPPED,
    val positionSeconds: Int = 0,
    val positionMs: Long = 0L,
    val activeDurationMs: Long = 0L,
    val seekRequestSeq: Long = 0L,
    val playbackAnchorSeq: Long = 0L,
    val queueIds: List<String> = emptyList(),
    val shuffledQueueIds: List<String> = emptyList(),
    val shuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val playbackDirection: PlaybackDirection = PlaybackDirection.FORWARD,
    val cycleStartId: String = "",
    val playbackSpeed: Float = 1.0f,
    val isDucked: Boolean = false,
    val catalog: List<MediaItem> = emptyList(),
) {
    val activeMediaItem: MediaItem?
        get() = activeVideoOverlayId?.let { id ->
            catalog.firstOrNull { it.id == id }
        } ?: catalog.firstOrNull { it.id == currentAudioId }
            ?: currentItem

    val isAudioBackgroundPlayback: Boolean
        get() = activeVideoOverlayId == null

    /**
     * True while the session should keep its service, MediaSession, and notification alive.
     * Natural playlist-boundary stops remain alive so PlayFi is never closed automatically
     * and the user can press Play to replay from 00:00.
     */
    val hasLiveSession: Boolean
        get() = !isSessionStopped || stoppedAtBoundary
}

/**
 * Process-scoped singleton controller ensuring:
 *  - Real offline PCM-DSP audio playback for device storageUri audio files (with MediaPlayer fallback).
 *  - Exactly ONE playback engine, ticker, and AudioFocusRequest exist in the entire process.
 *  - Playback position (millisecond-accurate), current track/video, queue, shuffle/repeat,
 *    AudioFX config, and speed persist seamlessly across app switching, external video playback,
 *    audio-focus changes, screen lock, Activity recreation, and Recent Apps removal.
 *  - Permanent audio-focus loss pauses playback cleanly without terminating PlayFi or auto-resuming.
 */
object PlayFiPlaybackController {

    private const val PREFS_NAME = "playfi_playback_session"
    private const val KEY_CURRENT_AUDIO_ID = "current_audio_id"
    private const val KEY_POSITION_SECONDS = "position_seconds"
    private const val KEY_POSITION_MS = "position_ms"
    private const val KEY_QUEUE_IDS = "queue_ids"
    private const val KEY_SHUFFLED_QUEUE_IDS = "shuffled_queue_ids"
    private const val KEY_SHUFFLE = "shuffle_enabled"
    private const val KEY_REPEAT = "repeat_mode"
    private const val KEY_PLAYBACK_DIRECTION = "playback_direction"
    private const val KEY_CYCLE_START_ID = "cycle_start_id"
    private const val KEY_SPEED = "playback_speed"
    private const val KEY_VIDEO_RESUME_MAP = "video_resume_positions_ms"
    private const val KEY_LAST_VIDEO_ID = "last_video_id"
    private const val KEY_IS_SESSION_STOPPED = "is_session_stopped"
    private const val KEY_PAUSE_REASON = "pause_reason"
    private const val KEY_CURRENT_AUDIO_ITEM_JSON = "current_audio_item_json"
    private const val KEY_QUEUE_ITEMS_JSON = "queue_items_json"
    private const val MAX_PERSISTED_QUEUE_ITEMS = 120
    private const val FALLBACK_FADE_IN_MS = 24
    private const val FALLBACK_FADE_OUT_MS = 14
    private const val VIDEO_RESUME_MIN_MS = 1_000L
    private const val VIDEO_RESUME_END_MARGIN_MS = 2_000L
    private const val MAX_SAVED_VIDEO_POSITIONS = 100
    private const val ROUTE_SETTLE_REFRESH_MS = 180L
    private const val ROUTE_SETTLE_FOLLOWUP_MS = 450L

    private val playbackLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val persistExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            }
            r.run()
        }, "PlayFi-Persist").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private val releaseExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            }
            r.run()
        }, "PlayFi-MediaRelease").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private val persistWriteLock = Any()
    @Volatile
    private var persistSeq: Long = 0L
    @Volatile
    private var latestPersistedSeq: Long = 0L
    @Volatile
    private var lastPersistedCatalogKey: String = ""
    @Volatile
    private var lastPersistedItemJson: String = ""
    @Volatile
    private var lastPersistedQueueJson: String = ""
    @Volatile
    private var lastPersistedQueueIdsList: List<String>? = null
    @Volatile
    private var lastPersistedQueueIdsStr: String = ""
    @Volatile
    private var lastPersistedShuffledIdsList: List<String>? = null
    @Volatile
    private var lastPersistedShuffledIdsStr: String = ""
    @Volatile
    private var lastPersistedVideoMap: Map<String, Long>? = null
    @Volatile
    private var lastPersistedVideoMapJson: String = "{}"
    @Volatile
    private var audioEngineInstance: PlayFiAudioEngine? = null

    private fun getOrCreateAudioEngine(): PlayFiAudioEngine {
        audioEngineInstance?.let { return it }
        return synchronized(playbackLock) {
            audioEngineInstance ?: PlayFiAudioEngine().also { created ->
                created.applyConfig(_audioFxConfig.value)
                created.setHeadphonesConnected(_headphonesConnected.value)
                created.setDucking(_state.value.isDucked)
                audioEngineInstance = created
            }
        }
    }
    interface ExternalVideoAudioSink {
        fun applyConfig(config: AudioFxConfig)
        fun onOutputRouteChanged(
            route: AudioOutputRoute,
            preferredDevice: AudioDeviceInfo?,
            forceRecovery: Boolean,
        )
        fun setDucking(ducked: Boolean)
    }

    @Volatile
    private var externalVideoAudioSink: ExternalVideoAudioSink? = null

    fun registerExternalVideoAudioSink(sink: ExternalVideoAudioSink) {
        externalVideoAudioSink = sink
        sink.applyConfig(_audioFxConfig.value)
        val route = _activeOutputRoute.value
        if (route != AudioOutputRoute.UNKNOWN) {
            sink.onOutputRouteChanged(
                route = route,
                preferredDevice = preferredOutputDeviceFor(route),
                forceRecovery = false,
            )
        }
        sink.setDucking(_state.value.isDucked)
    }

    fun unregisterExternalVideoAudioSink(sink: ExternalVideoAudioSink) {
        if (externalVideoAudioSink === sink) {
            externalVideoAudioSink = null
        }
    }

    private val fallbackSessionFx = PlayFiSessionAudioFx()
    private var pcmAudioPlayer: PlayFiPcmAudioPlayer? = null
    private var pcmAudioUri: String? = null
    private var mediaPlayer: MediaPlayer? = null
    private var mediaPlayerPrepared: Boolean = false
    private var mediaPlayerUri: String? = null

    @Volatile
    private var fallbackRampGeneration: Long = 0L

    @Volatile
    private var fallbackTransportScale: Float = 1.0f
    private var pendingSeekMs: Int = 0
    private var tickerJob: Job? = null
    private var appContext: Context? = null

    // Single process-wide AudioFocus manager (prevents audio/video self-contention & ticker spam)
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private val MEDIA_ROUTE_AUDIO_ATTRIBUTES: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }

    @Volatile
    private var hasAudioFocus: Boolean = false

    @Volatile
    private var hasDelayedFocusRequest: Boolean = false

    @Volatile
    private var resumeOnFocusGain: Boolean = false

    @Volatile
    private var pendingCatalogHydration: Boolean = false

    // Persisted video resume positions (videoId -> positionMs)
    private val videoResumePositionsMs = LinkedHashMap<String, Long>()
    private var lastVideoPersistMs = 0L
    private var lastVideoPersistId: String = ""

    @Volatile
    private var lastLiveVideoId: String? = null

    @Volatile
    private var lastLiveVideoPositionMs: Long = 0L

    // Preserved strictly for audio playback so opening/seeking/killing during a video never wipes audio resume position
    @Volatile
    private var savedAudioPositionMs: Long = 0L

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { handleAudioFocusChange(focusChange) }
        } else {
            mainHandler.post { runCatching { handleAudioFocusChange(focusChange) } }
        }
    }

    private val destinationConfigsLock = Any()
    @Volatile
    private var activeAudioFxDestination: AudioFxDestination = AudioFxDestination.AUDIO
    private val destinationConfigs = java.util.EnumMap<AudioFxDestination, AudioFxConfig>(AudioFxDestination::class.java)
    private val _audioFxConfig = MutableStateFlow(BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO))
    val audioFxConfig: StateFlow<AudioFxConfig> = _audioFxConfig.asStateFlow()

    private val _activeOutputRoute = MutableStateFlow(AudioOutputRoute.UNKNOWN)
    val activeOutputRoute: StateFlow<AudioOutputRoute> = _activeOutputRoute.asStateFlow()
    private val _headphonesConnected = MutableStateFlow(false)
    val headphonesConnected: StateFlow<Boolean> = _headphonesConnected.asStateFlow()
    private val _inbuiltSpeakerActive = MutableStateFlow(false)
    val inbuiltSpeakerActive: StateFlow<Boolean> = _inbuiltSpeakerActive.asStateFlow()
    private val _outputRouteChangeSeq = MutableStateFlow(0L)
    val outputRouteChangeSeq: StateFlow<Long> = _outputRouteChangeSeq.asStateFlow()
    @Volatile
    internal var controllerEpoch: Long = 0L
    @Volatile
    private var lastAppliedLiveDspConfig: AudioFxConfig? = null
    private var audioDeviceCallbackRegistered = false
    private var outputBroadcastReceiverRegistered = false
    private val routeSettleRunnable = Runnable {
        refreshHeadphonesConnected(forceRouteRecovery = true)
    }
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            handleAudioDevicesChanged()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            handleAudioDevicesRemoved(removedDevices)
        }
    }
    private val audioOutputReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                AudioManager.ACTION_AUDIO_BECOMING_NOISY -> handleOutputBecomingNoisy()
                Intent.ACTION_HEADSET_PLUG -> {
                    val state = intent.getIntExtra("state", -1)
                    if (state == 0) {
                        handleWiredHeadsetDisconnected()
                    } else if (state == 1) {
                        handleAudioDevicesChanged()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> handleUsbDeviceDetached(intent)
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> handleAudioDevicesChanged()
            }
        }
    }

    @Volatile
    var isInitialized: Boolean = false
        private set

    @Volatile
    var isServiceRunning: Boolean = false
        internal set

    private val _state = MutableStateFlow(PlaybackSnapshot())
    val state: StateFlow<PlaybackSnapshot> = _state.asStateFlow()

    @Volatile
    private var lastPersistPositionSeconds = -1

    fun ensureInitialized(
        context: Context,
        initialCatalog: List<MediaItem>? = null,
        preloadedDestinationConfigs: Map<AudioFxDestination, AudioFxConfig>? = null,
        preloadedActiveDestination: AudioFxDestination? = null,
    ) {
        synchronized(playbackLock) {
            val ctx = context.applicationContext
            if (appContext == null) {
                appContext = ctx
                audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            }
            registerHeadphoneDetection()
            if (!isInitialized) {
                isInitialized = true
                runCatching {
                    val repo by lazy(LazyThreadSafetyMode.NONE) { AudioFxRepository(ctx) }
                    val loadedByDest = preloadedDestinationConfigs?.takeIf { it.isNotEmpty() }
                        ?: AudioFxDestination.entries.associateWith { repo.loadConfig(it) }
                    val persistedDest = preloadedActiveDestination ?: repo.loadActiveDestination()
                    val effectiveDest = persistedDest
                    val savedFx = loadedByDest[effectiveDest] ?: BuiltInPresets.defaultConfigFor(effectiveDest)
                    val liveDspFx = resolveLiveDspConfig(
                        destination = effectiveDest,
                        config = savedFx,
                        route = _activeOutputRoute.value,
                        fallbackSpeakerConfig = loadedByDest[AudioFxDestination.SPEAKER],
                    )
                    synchronized(destinationConfigsLock) {
                        destinationConfigs.clear()
                        destinationConfigs.putAll(loadedByDest)
                        activeAudioFxDestination = effectiveDest
                        lastAppliedLiveDspConfig = liveDspFx
                    }
                    _audioFxConfig.value = liveDspFx
                    audioEngineInstance?.applyConfig(liveDspFx)
                    fallbackSessionFx.applyConfig(liveDspFx)
                }
                val persisted = loadPersistedSession(ctx)
                synchronized(videoResumePositionsMs) {
                    videoResumePositionsMs.clear()
                    videoResumePositionsMs.putAll(persisted.videoResumeMap)
                }
                val catalog = initialCatalog.orEmpty()
                val hasCatalog = catalog.isNotEmpty()
                pendingCatalogHydration = !hasCatalog && persisted.currentAudioId.isNotBlank()

                val persistedAudioItems = buildList {
                    persisted.currentItem?.let { add(it) }
                    addAll(persisted.queueItems)
                }.distinctBy { it.id }

                val effectiveCatalog = if (hasCatalog) {
                    val catalogIds = catalog.asSequence().map { it.id }.toSet()
                    val missingPersisted = persistedAudioItems.filter { it.id !in catalogIds }
                    if (missingPersisted.isEmpty()) catalog else catalog + missingPersisted
                } else {
                    persistedAudioItems
                }

                val resolvedAudioId = when {
                    !hasCatalog -> persisted.currentAudioId
                    persisted.currentAudioId.isNotBlank() &&
                        effectiveCatalog.any { it.id == persisted.currentAudioId && it.type == MediaType.AUDIO } -> persisted.currentAudioId
                    else -> effectiveCatalog.firstOrNull { it.type == MediaType.AUDIO }?.id.orEmpty()
                }
                val resolvedItem = effectiveCatalog.firstOrNull { it.id == resolvedAudioId }
                    ?: persisted.currentItem?.takeIf { it.id == resolvedAudioId || resolvedAudioId.isBlank() }
                val resolvedQueue = when {
                    !hasCatalog -> persisted.queueIds
                    else -> persisted.queueIds
                        .filter { qid -> catalog.any { it.id == qid && it.type == MediaType.AUDIO } }
                        .distinct()
                        .ifEmpty { catalog.filter { it.type == MediaType.AUDIO }.map { it.id } }
                }
                val resolvedShuffledQueue = when {
                    !persisted.shuffleEnabled -> emptyList()
                    !hasCatalog -> persisted.shuffledQueueIds
                    else -> reconcileShuffledOrder(
                        baseQueue = resolvedQueue,
                        existingShuffled = persisted.shuffledQueueIds,
                        anchorId = resolvedAudioId,
                    )
                }
                val restoredPosMs = if (resolvedItem != null && resolvedItem.durationSeconds > 0) {
                    persisted.positionMs.coerceIn(0L, resolvedItem.durationSeconds.toLong() * 1000L)
                } else {
                    // Preserve persisted position while device media catalog is still scanning on cold start!
                    persisted.positionMs.coerceAtLeast(0L)
                }
                val restoredPosSec = (restoredPosMs / 1000L).toInt()
                savedAudioPositionMs = restoredPosMs

                val canRestorePausedSession = !persisted.isSessionStopped && resolvedItem != null
                val restoredPauseReason = if (canRestorePausedSession) {
                    when (persisted.pauseReason) {
                        PauseReason.AUDIO_FOCUS_PERMANENT -> PauseReason.AUDIO_FOCUS_PERMANENT
                        PauseReason.BECOMING_NOISY -> PauseReason.BECOMING_NOISY
                        else -> PauseReason.USER_PAUSE
                    }
                } else {
                    PauseReason.STOPPED
                }

                val resolvedCycleStartId = persisted.cycleStartId
                    .takeIf { it.isNotBlank() && (resolvedQueue.isEmpty() || it in resolvedQueue) }
                    ?: resolvedAudioId

                _state.value = PlaybackSnapshot(
                    currentAudioId = resolvedAudioId,
                    activeVideoOverlayId = null,
                    currentItem = resolvedItem,
                    isPlaying = false,
                    isSessionStopped = !canRestorePausedSession,
                    pauseReason = restoredPauseReason,
                    positionSeconds = restoredPosSec,
                    positionMs = restoredPosMs,
                    activeDurationMs = (resolvedItem?.durationSeconds?.coerceAtLeast(0) ?: 0).toLong() * 1000L,
                    queueIds = resolvedQueue,
                    shuffledQueueIds = resolvedShuffledQueue,
                    shuffleEnabled = persisted.shuffleEnabled,
                    repeatMode = persisted.repeatMode,
                    playbackDirection = persisted.playbackDirection,
                    cycleStartId = resolvedCycleStartId,
                    playbackSpeed = persisted.playbackSpeed,
                    catalog = effectiveCatalog,
                )
                lastPersistPositionSeconds = restoredPosSec
            } else if (!initialCatalog.isNullOrEmpty()) {
                updateCatalog(initialCatalog)
            }
        }
    }

    fun updateCatalog(items: List<MediaItem>) {
        if (items.isEmpty()) return
        synchronized(playbackLock) {
            val wasHydrating = pendingCatalogHydration
            _state.update { s ->
                if (!wasHydrating && items == s.catalog) {
                    return@update s
                }
                val currentAudioStillExists = s.currentAudioId.isNotBlank() &&
                    items.any { it.id == s.currentAudioId && it.type == MediaType.AUDIO }
                val resolvedAudioId = when {
                    currentAudioStillExists -> s.currentAudioId
                    s.currentAudioId.isNotBlank() -> s.currentAudioId // Keep saved ID while external/SD scans complete
                    else -> items.firstOrNull { it.type == MediaType.AUDIO }?.id.orEmpty()
                }
                val audioIdsSet = items.asSequence().filter { it.type == MediaType.AUDIO }.map { it.id }.toSet()
                val resolvedQueue = when {
                    wasHydrating -> {
                        s.queueIds.filter { it in audioIdsSet }.distinct()
                            .ifEmpty { items.filter { it.type == MediaType.AUDIO }.map { it.id } }
                    }
                    else -> s.queueIds
                }
                val resolvedShuffled = when {
                    wasHydrating && s.shuffleEnabled -> reconcileShuffledOrder(resolvedQueue, s.shuffledQueueIds, resolvedAudioId)
                    else -> s.shuffledQueueIds
                }
                val current = s.activeVideoOverlayId?.let { id -> items.firstOrNull { it.id == id } }
                    ?: items.firstOrNull { it.id == resolvedAudioId }
                    ?: s.currentItem
                val itemsById = items.associateBy { it.id }
                val missingSaved = s.catalog.filter { it.id !in itemsById && (it.id == resolvedAudioId || it.id in resolvedQueue) }
                val mergedCatalog = if (missingSaved.isEmpty()) items else items + missingSaved
                val maxDurMs = current?.durationSeconds?.takeIf { it > 0 }?.toLong()?.times(1000L)
                val preservedPosMs = when {
                    !currentAudioStillExists && s.activeVideoOverlayId == null && s.isSessionStopped && resolvedAudioId != s.currentAudioId -> 0L
                    maxDurMs != null -> s.positionMs.coerceIn(0L, maxDurMs)
                    else -> s.positionMs.coerceAtLeast(0L)
                }
                val preservedPosSec = (preservedPosMs / 1000L).toInt()
                if (s.activeVideoOverlayId == null) {
                    savedAudioPositionMs = preservedPosMs
                }
                val resolvedCycleStartId = s.cycleStartId
                    .takeIf { it.isNotBlank() && (resolvedQueue.isEmpty() || it in resolvedQueue) }
                    ?: resolvedAudioId
                s.copy(
                    catalog = mergedCatalog,
                    currentAudioId = resolvedAudioId,
                    currentItem = current,
                    queueIds = resolvedQueue,
                    shuffledQueueIds = resolvedShuffled,
                    cycleStartId = resolvedCycleStartId,
                    positionMs = preservedPosMs,
                    positionSeconds = preservedPosSec,
                )
            }
            if (wasHydrating) {
                pendingCatalogHydration = false
            }
        }
    }

    fun updateDestinationConfig(destination: AudioFxDestination, config: AudioFxConfig) {
        synchronized(destinationConfigsLock) {
            destinationConfigs[destination] = config
        }
    }

    private fun resolveLiveDspConfig(
        destination: AudioFxDestination,
        config: AudioFxConfig,
        route: AudioOutputRoute,
        fallbackSpeakerConfig: AudioFxConfig?,
    ): AudioFxConfig = config

    fun applyAudioFxConfig(destination: AudioFxDestination, config: AudioFxConfig) {
        val liveDspConfig: AudioFxConfig
        val changed: Boolean
        synchronized(destinationConfigsLock) {
            activeAudioFxDestination = destination
            AudioFxDestination.entries.forEach { dest ->
                destinationConfigs[dest] = config
            }
            liveDspConfig = resolveLiveDspConfig(
                destination = destination,
                config = config,
                route = _activeOutputRoute.value,
                fallbackSpeakerConfig = destinationConfigs[AudioFxDestination.SPEAKER],
            )
            changed = _audioFxConfig.value != liveDspConfig || lastAppliedLiveDspConfig != liveDspConfig
            if (changed) {
                lastAppliedLiveDspConfig = liveDspConfig
            }
        }
        if (!changed) return
        _audioFxConfig.value = liveDspConfig
        audioEngineInstance?.applyConfig(liveDspConfig)
        pcmAudioPlayer?.applyConfig(liveDspConfig)
        externalVideoAudioSink?.applyConfig(liveDspConfig)
        fallbackSessionFx.applyConfig(liveDspConfig)
    }

    fun applyAudioFxConfig(config: AudioFxConfig) {
        applyAudioFxConfig(activeAudioFxDestination, config)
    }

    private fun registerHeadphoneDetection() {
        val am = audioManager
        if (am != null) {
            refreshHeadphonesConnected()
            if (!audioDeviceCallbackRegistered) {
                runCatching {
                    am.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
                    audioDeviceCallbackRegistered = true
                }
            }
        }
        val ctx = appContext
        if (ctx != null && !outputBroadcastReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                addAction(Intent.ACTION_HEADSET_PLUG)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            }
            runCatching {
                ContextCompat.registerReceiver(
                    ctx,
                    audioOutputReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                outputBroadcastReceiverRegistered = true
            }
        }
    }

    private fun scheduleRouteSettleRefresh(delayMs: Long = ROUTE_SETTLE_REFRESH_MS) {
        mainHandler.removeCallbacks(routeSettleRunnable)
        mainHandler.postDelayed(routeSettleRunnable, delayMs)
    }

    internal fun handleAudioDevicesChanged() {
        refreshHeadphonesConnected(forceRouteRecovery = true)
        scheduleRouteSettleRefresh(ROUTE_SETTLE_REFRESH_MS)
    }

    internal fun handleAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
        val removedIds = HashSet<Int>()
        var removedWiredOrUsb = false
        if (removedDevices != null) {
            for (device in removedDevices) {
                removedIds.add(device.id)
                if (isWiredOrUsbType(device.type)) {
                    removedWiredOrUsb = true
                }
            }
        }
        val detected = detectActiveOutputRoute(
            am = audioManager,
            excludedDeviceIds = removedIds,
        )
        val resolved = when {
            detected != AudioOutputRoute.UNKNOWN -> detected
            removedWiredOrUsb -> AudioOutputRoute.INBUILT_SPEAKER
            else -> AudioOutputRoute.UNKNOWN
        }
        setActiveOutputRouteInternal(resolved, forceRouteRecovery = true)
        scheduleRouteSettleRefresh(ROUTE_SETTLE_REFRESH_MS)
    }

    internal fun handleWiredHeadsetDisconnected() {
        val excluded = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        )
        val detected = detectActiveOutputRoute(
            am = audioManager,
            excludedTypes = excluded,
        )
        val resolved = if (detected == AudioOutputRoute.UNKNOWN) {
            AudioOutputRoute.INBUILT_SPEAKER
        } else {
            detected
        }
        setActiveOutputRouteInternal(resolved, forceRouteRecovery = true)
        scheduleRouteSettleRefresh(ROUTE_SETTLE_REFRESH_MS)
    }

    internal fun handleUsbDeviceDetached(intent: Intent?) {
        val detachedDevice: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
        val likelyAudioUsb = detachedDevice == null || isLikelyUsbAudioDevice(detachedDevice)
        if (!likelyAudioUsb) return
        val usbTypes = buildSet {
            add(AudioDeviceInfo.TYPE_USB_DEVICE)
            add(AudioDeviceInfo.TYPE_USB_ACCESSORY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(AudioDeviceInfo.TYPE_USB_HEADSET)
            }
        }
        val detected = detectActiveOutputRoute(
            am = audioManager,
            excludedTypes = usbTypes,
        )
        val resolved = if (detected == AudioOutputRoute.UNKNOWN) {
            AudioOutputRoute.INBUILT_SPEAKER
        } else {
            detected
        }
        setActiveOutputRouteInternal(resolved, forceRouteRecovery = true)
        scheduleRouteSettleRefresh(ROUTE_SETTLE_REFRESH_MS)
    }

    /**
     * Handles ACTION_AUDIO_BECOMING_NOISY when wired earphones or USB audio disconnect.
     * PlayFi continues playback seamlessly through the built-in speaker (or any remaining
     * active external device) with the appropriate AudioFX configuration rather than pausing
     * or muting.
     */
    internal fun handleOutputBecomingNoisy() {
        val detected = detectActiveOutputRoute(audioManager)
        val resolved = when (detected) {
            AudioOutputRoute.OTHER_EXTERNAL -> AudioOutputRoute.OTHER_EXTERNAL
            AudioOutputRoute.INBUILT_SPEAKER -> AudioOutputRoute.INBUILT_SPEAKER
            // Becoming noisy may arrive milliseconds before AudioManager drops the unplugged
            // wired/USB device (or with an empty device list during HAL teardown). Switch
            // immediately to the built-in speaker and let the settle refresh re-confirm.
            AudioOutputRoute.WIRED_OR_USB,
            AudioOutputRoute.UNKNOWN,
            -> AudioOutputRoute.INBUILT_SPEAKER
        }
        Log.i("PlayFiAudioFx", "handleOutputBecomingNoisy detected=$detected resolved=$resolved")
        setActiveOutputRouteInternal(resolved, forceRouteRecovery = true)
        scheduleRouteSettleRefresh(ROUTE_SETTLE_FOLLOWUP_MS)
    }

    internal fun refreshHeadphonesConnected(forceRouteRecovery: Boolean = false) {
        val route = detectActiveOutputRoute(audioManager)
        setActiveOutputRouteInternal(route, forceRouteRecovery = forceRouteRecovery)
    }

    internal fun setHeadphonesConnectedInternal(
        connected: Boolean,
        inbuiltSpeakerActive: Boolean = !connected,
    ) {
        val route = when {
            connected -> AudioOutputRoute.WIRED_OR_USB
            inbuiltSpeakerActive -> AudioOutputRoute.INBUILT_SPEAKER
            else -> AudioOutputRoute.UNKNOWN
        }
        setActiveOutputRouteInternal(route)
    }

    internal fun preferredOutputDeviceFor(route: AudioOutputRoute): AudioDeviceInfo? {
        // Return null so AudioTrack/MediaPlayer clears any stale wired/USB binding and lets
        // Android route cleanly to the active default media output (built-in speaker after
        // unplug, Bluetooth if connected, or emulator virtual audio sink). Pinning a raw
        // TYPE_BUILTIN_SPEAKER AudioDeviceInfo can silently route audio to a dead sink.
        return null
    }

    private fun dispatchRouteToLivePlayers(route: AudioOutputRoute, forceRecovery: Boolean) {
        val preferred = preferredOutputDeviceFor(route)
        val connected = route == AudioOutputRoute.WIRED_OR_USB
        Log.i(
            "PlayFiAudioFx",
            "dispatchRouteToLivePlayers route=$route force=$forceRecovery " +
                "hasAudio=${pcmAudioPlayer != null} hasVideoSink=${externalVideoAudioSink != null} hasFallbackMp=${mediaPlayer != null}",
        )
        audioEngineInstance?.setHeadphonesConnected(connected)
        pcmAudioPlayer?.onOutputRouteChanged(
            route = route,
            preferredDevice = preferred,
            forceRecovery = forceRecovery,
        )
        externalVideoAudioSink?.onOutputRouteChanged(
            route = route,
            preferredDevice = preferred,
            forceRecovery = forceRecovery,
        )
        applyFallbackMediaPlayerRoute(
            mp = mediaPlayer,
            route = route,
            preferredDevice = preferred,
            forceRecovery = forceRecovery,
        )
        if (forceRecovery) {
            _outputRouteChangeSeq.update { it + 1L }
        }
    }

    private fun applyFallbackMediaPlayerRoute(
        mp: MediaPlayer?,
        route: AudioOutputRoute,
        preferredDevice: AudioDeviceInfo?,
        forceRecovery: Boolean,
    ) {
        if (mp == null || !mediaPlayerPrepared) return
        if ((forceRecovery || preferredDevice != null) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val ok = mp.setPreferredDevice(preferredDevice)
                if (!ok && preferredDevice != null) {
                    mp.setPreferredDevice(null)
                }
            }.onFailure {
                if (preferredDevice != null) {
                    runCatching { mp.setPreferredDevice(null) }
                }
            }
        }
        if (!forceRecovery) return
        val snap = _state.value
        if (snap.isPlaying && snap.activeVideoOverlayId == null) {
            runCatching {
                if (!mp.isPlaying) {
                    mp.start()
                }
            }
            if (fallbackTransportScale < 0.99f) {
                val gen = ++fallbackRampGeneration
                startFallbackFadeIn(mp, fallbackTransportScale.coerceIn(0f, 1f), gen)
            }
        }
    }

    internal fun setActiveOutputRouteInternal(
        route: AudioOutputRoute,
        forceRouteRecovery: Boolean = false,
    ) {
        // Ignore transient empty-output callback frames so track transitions/handoffs never flip presets.
        if (route == AudioOutputRoute.UNKNOWN) {
            return
        }
        val prevRoute = _activeOutputRoute.value
        val connected = route == AudioOutputRoute.WIRED_OR_USB
        val speakerActive = route == AudioOutputRoute.INBUILT_SPEAKER
        if (prevRoute == route) {
            dispatchRouteToLivePlayers(route, forceRecovery = forceRouteRecovery)
            return
        }
        _activeOutputRoute.value = route
        _headphonesConnected.value = connected
        _inbuiltSpeakerActive.value = speakerActive
        val shouldForceRecovery = forceRouteRecovery || prevRoute != AudioOutputRoute.UNKNOWN
        dispatchRouteToLivePlayers(route, forceRecovery = shouldForceRecovery)
        // Unified AudioFX: never bypass DSP or swap presets when the output route changes.
        // Re-assert the current active AudioFX configuration on every live engine so speaker,
        // earphones, and external routes all continue processing identically.
        val activeCfg = _audioFxConfig.value
        audioEngineInstance?.applyConfig(activeCfg)
        pcmAudioPlayer?.applyConfig(activeCfg)
        externalVideoAudioSink?.applyConfig(activeCfg)
        fallbackSessionFx.applyConfig(activeCfg)
    }

    private fun applyLiveDspOnly(config: AudioFxConfig) {
        synchronized(destinationConfigsLock) {
            if (_audioFxConfig.value == config && lastAppliedLiveDspConfig == config) return
            lastAppliedLiveDspConfig = config
        }
        _audioFxConfig.value = config
        audioEngineInstance?.applyConfig(config)
        pcmAudioPlayer?.applyConfig(config)
        externalVideoAudioSink?.applyConfig(config)
        fallbackSessionFx.applyConfig(config)
    }

    private fun loadCachedOrRepoConfig(ctx: Context, destination: AudioFxDestination): AudioFxConfig {
        val cached = synchronized(destinationConfigsLock) { destinationConfigs[destination] }
        if (cached != null) return cached
        return runCatching {
            AudioFxRepository(ctx).loadConfig(destination)
        }.getOrElse { BuiltInPresets.defaultConfigFor(destination) }
    }

    private fun applyDestinationConfigFromLiveOrRepo(ctx: Context, destination: AudioFxDestination) {
        val cfg = loadCachedOrRepoConfig(ctx, destination)
        applyAudioFxConfig(destination, cfg)
    }

    private fun isWiredOrUsbType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && type == AudioDeviceInfo.TYPE_USB_HEADSET)

    private fun isLikelyUsbAudioDevice(device: UsbDevice): Boolean {
        if (device.deviceClass == UsbConstants.USB_CLASS_AUDIO) return true
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_AUDIO) {
                return true
            }
        }
        return false
    }

    internal fun detectActiveOutputRoute(
        am: AudioManager?,
        excludedDeviceIds: Set<Int> = emptySet(),
        excludedTypes: Set<Int> = emptySet(),
    ): AudioOutputRoute {
        if (am == null) return AudioOutputRoute.UNKNOWN
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val activeDevices = runCatching {
                am.getAudioDevicesForAttributes(MEDIA_ROUTE_AUDIO_ATTRIBUTES)
            }.getOrNull()
            if (!activeDevices.isNullOrEmpty()) {
                val activeRoute = classifyOutputDevices(
                    devices = activeDevices,
                    excludedDeviceIds = excludedDeviceIds,
                    excludedTypes = excludedTypes,
                    ignorePassiveCodecLinesWhenSpeakerPresent = false,
                )
                if (activeRoute != AudioOutputRoute.UNKNOWN) {
                    return activeRoute
                }
            }
        }
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
            ?: return AudioOutputRoute.UNKNOWN
        if (outputs.isEmpty()) return AudioOutputRoute.UNKNOWN
        return classifyOutputDevices(
            devices = outputs.asList(),
            excludedDeviceIds = excludedDeviceIds,
            excludedTypes = excludedTypes,
            ignorePassiveCodecLinesWhenSpeakerPresent = true,
        )
    }

    private fun classifyOutputDevices(
        devices: List<AudioDeviceInfo>,
        excludedDeviceIds: Set<Int>,
        excludedTypes: Set<Int>,
        ignorePassiveCodecLinesWhenSpeakerPresent: Boolean,
    ): AudioOutputRoute {
        var hasWiredOrUsb = false
        var hasActiveExternal = false
        var hasPassiveLineOut = false
        var hasBuiltinSpeaker = false
        for (device in devices) {
            if (device.id in excludedDeviceIds) continue
            val type = device.type
            if (type in excludedTypes) continue
            when {
                isWiredOrUsbType(type) -> {
                    hasWiredOrUsb = true
                }
                type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    type == AudioDeviceInfo.TYPE_HDMI ||
                    type == AudioDeviceInfo.TYPE_HDMI_ARC ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && type == AudioDeviceInfo.TYPE_HEARING_AID) ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                            type == AudioDeviceInfo.TYPE_HDMI_EARC)) ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        type == AudioDeviceInfo.TYPE_BLE_BROADCAST) -> {
                    hasActiveExternal = true
                }
                type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
                    type == AudioDeviceInfo.TYPE_LINE_DIGITAL -> {
                    hasPassiveLineOut = true
                }
                type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                    type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE) -> {
                    hasBuiltinSpeaker = true
                }
            }
        }
        val treatPassiveLineAsExternal = hasPassiveLineOut &&
            (!ignorePassiveCodecLinesWhenSpeakerPresent || !hasBuiltinSpeaker)
        return when {
            hasWiredOrUsb -> AudioOutputRoute.WIRED_OR_USB
            hasActiveExternal || treatPassiveLineAsExternal -> AudioOutputRoute.OTHER_EXTERNAL
            hasBuiltinSpeaker -> AudioOutputRoute.INBUILT_SPEAKER
            else -> AudioOutputRoute.UNKNOWN
        }
    }

    fun setDucking(ducked: Boolean) {
        if (_state.value.isDucked == ducked) return
        audioEngineInstance?.setDucking(ducked)
        pcmAudioPlayer?.setDucking(ducked)
        externalVideoAudioSink?.setDucking(ducked)
        fallbackSessionFx.setDucking(ducked)
        _state.update { it.copy(isDucked = ducked) }
    }

    /**
     * Centralized AudioFocus state machine invoked by Android's OnAudioFocusChangeListener
     * (and directly testable in Robolectric unit tests).
     *
     * Rules:
     *  - AUDIOFOCUS_GAIN: restore volume from ducking; auto-resume ONLY if paused for
     *    AUDIO_FOCUS_TRANSIENT or waiting on delayed focus. Never override USER_PAUSE,
     *    AUDIO_FOCUS_PERMANENT, BECOMING_NOISY, or STOPPED.
     *  - AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: smoothly lower volume without pausing or stopping.
     *  - AUDIOFOCUS_LOSS_TRANSIENT: save exact position, pause cleanly, mark resumable on gain.
     *  - AUDIOFOCUS_LOSS: save exact position, pause cleanly, clear auto-resume flag, and
     *    NEVER terminate PlayFi or stop the session.
     */
    internal fun handleAudioFocusChange(focusChange: Int) {
        var serviceActionToNotify: String? = null
        synchronized(playbackLock) {
            when (focusChange) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasAudioFocus = true
                    val hadDelayedPlay = hasDelayedFocusRequest && resumeOnFocusGain
                    hasDelayedFocusRequest = false
                    if (_state.value.isDucked) {
                        setDucking(false)
                    }
                    val snap = _state.value
                    val shouldAutoResume = !snap.isPlaying &&
                        !snap.isSessionStopped &&
                        (hadDelayedPlay || (resumeOnFocusGain && snap.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT))
                    if (shouldAutoResume) {
                        resumeOnFocusGain = false
                        resumePlayback(notifyService = false, userInitiated = false)
                        if (_state.value.isPlaying && snap.isAudioBackgroundPlayback) {
                            serviceActionToNotify = PlayFiPlaybackService.ACTION_SYNC
                        }
                    } else {
                        resumeOnFocusGain = false
                    }
                }

                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    val snap = _state.value
                    if (snap.isPlaying && !snap.isDucked) {
                        setDucking(true)
                    }
                }

                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    hasAudioFocus = false
                    val snap = _state.value
                    if (snap.isPlaying) {
                        resumeOnFocusGain = true
                        pausePlaybackInternal(
                            fromUserStop = false,
                            reason = PauseReason.AUDIO_FOCUS_TRANSIENT,
                        )
                    } else if (snap.pauseReason == PauseReason.LIFECYCLE_BACKGROUND) {
                        // Video already paused for backgrounding; remember interruption won't discard saved pos
                        resumeOnFocusGain = false
                    }
                }

                AudioManager.AUDIOFOCUS_LOSS -> {
                    hasAudioFocus = false
                    hasDelayedFocusRequest = false
                    resumeOnFocusGain = false
                    val snap = _state.value
                    if (snap.isPlaying) {
                        // Pause FIRST before clearing ducking so output never briefly spikes back to full volume
                        pausePlaybackInternal(
                            fromUserStop = false,
                            reason = PauseReason.AUDIO_FOCUS_PERMANENT,
                        )
                        if (_state.value.isDucked) {
                            setDucking(false)
                        }
                    } else {
                        if (snap.isDucked) {
                            setDucking(false)
                        }
                        if (snap.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT ||
                            snap.pauseReason == PauseReason.LIFECYCLE_BACKGROUND
                        ) {
                            // Upgrade transient/lifecycle pause to permanent loss so returning later does NOT auto-resume
                            _state.update { it.copy(pauseReason = PauseReason.AUDIO_FOCUS_PERMANENT) }
                            persistSession(synchronous = false)
                        }
                    }
                }
            }
        }
        serviceActionToNotify?.let { action ->
            if (!Thread.holdsLock(playbackLock)) {
                ensureServiceStarted(action)
            }
        }
    }

    /**
     * Requests audio focus once using the single process-wide AudioFocusRequest.
     * Returns [AudioManager.AUDIOFOCUS_REQUEST_GRANTED], [AUDIOFOCUS_REQUEST_DELAYED], or [AUDIOFOCUS_REQUEST_FAILED].
     */
    fun requestAudioFocus(): Int {
        synchronized(playbackLock) {
            if (hasAudioFocus) return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            val am = audioManager ?: return AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            return try {
                val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val request = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build(),
                        )
                        .setAcceptsDelayedFocusGain(true)
                        .setWillPauseWhenDucked(false)
                        .setOnAudioFocusChangeListener(audioFocusListener, mainHandler)
                        .build()
                        .also { audioFocusRequest = it }
                    am.requestAudioFocus(request)
                } else {
                    @Suppress("DEPRECATION")
                    am.requestAudioFocus(
                        audioFocusListener,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN,
                    )
                }
                when (result) {
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                        hasAudioFocus = true
                        hasDelayedFocusRequest = false
                    }
                    AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                        hasAudioFocus = false
                        hasDelayedFocusRequest = true
                    }
                    else -> {
                        hasAudioFocus = false
                        hasDelayedFocusRequest = false
                    }
                }
                result
            } catch (_: Throwable) {
                hasAudioFocus = false
                hasDelayedFocusRequest = false
                AudioManager.AUDIOFOCUS_REQUEST_FAILED
            }
        }
    }

    fun abandonAudioFocus() {
        synchronized(playbackLock) {
            val am = audioManager ?: run {
                hasAudioFocus = false
                hasDelayedFocusRequest = false
                return
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                } else {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(audioFocusListener)
                }
            } catch (_: Throwable) {
            } finally {
                hasAudioFocus = false
                hasDelayedFocusRequest = false
            }
        }
    }

    fun getSavedVideoResumePositionMs(videoId: String): Long {
        if (videoId.isBlank()) return 0L
        return synchronized(videoResumePositionsMs) {
            videoResumePositionsMs[videoId] ?: 0L
        }
    }

    fun getSavedVideoResumePositionSeconds(videoId: String): Int =
        (getSavedVideoResumePositionMs(videoId) / 1000L).toInt().coerceAtLeast(0)

    fun saveVideoResumePositionMs(
        videoId: String,
        positionMs: Long,
        durationMs: Long = 0L,
        synchronous: Boolean = false,
        flushToDisk: Boolean = true,
    ) {
        if (videoId.isBlank()) return
        val safePos = positionMs.coerceAtLeast(0L)
        val shouldClear = safePos < VIDEO_RESUME_MIN_MS ||
            (durationMs > 0L && safePos >= (durationMs - VIDEO_RESUME_END_MARGIN_MS).coerceAtLeast(VIDEO_RESUME_MIN_MS))
        synchronized(videoResumePositionsMs) {
            if (shouldClear) {
                videoResumePositionsMs.remove(videoId)
            } else {
                videoResumePositionsMs.remove(videoId)
                videoResumePositionsMs[videoId] = safePos
                while (videoResumePositionsMs.size > MAX_SAVED_VIDEO_POSITIONS) {
                    val eldestKey = videoResumePositionsMs.entries.firstOrNull()?.key ?: break
                    videoResumePositionsMs.remove(eldestKey)
                }
            }
        }
        lastVideoPersistId = videoId
        lastVideoPersistMs = safePos
        persistSession(synchronous = synchronous, flushToDisk = flushToDisk)
    }

    fun clearVideoResumePosition(videoId: String) {
        if (videoId.isBlank()) return
        val removed = synchronized(videoResumePositionsMs) {
            videoResumePositionsMs.remove(videoId) != null
        }
        if (removed) {
            persistSession(synchronous = false)
        }
    }

    fun playMedia(
        item: MediaItem,
        startPositionSeconds: Int = 0,
        requestService: Boolean = true,
        queueIdsOverride: List<String>? = null,
        startPositionMsOverride: Long? = null,
        playbackDirectionOverride: PlaybackDirection? = null,
        resetCycleAnchor: Boolean = true,
    ) {
        synchronized(playbackLock) {
            registerHeadphoneDetection()
            val maxDurMs = item.durationSeconds.coerceAtLeast(0).toLong() * 1000L
            val rawStartMs = startPositionMsOverride ?: (startPositionSeconds.coerceAtLeast(0).toLong() * 1000L)
            val clampedMs = if (maxDurMs > 0L) rawStartMs.coerceIn(0L, maxDurMs) else rawStartMs.coerceAtLeast(0L)
            val clampedSec = (clampedMs / 1000L).toInt()

            val focusResult = requestAudioFocus()
            val canStartNow = focusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            val holdReason = when (focusResult) {
                AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> PauseReason.AUDIO_FOCUS_TRANSIENT
                AudioManager.AUDIOFOCUS_REQUEST_FAILED -> PauseReason.AUDIO_FOCUS_PERMANENT
                else -> PauseReason.NONE
            }
            resumeOnFocusGain = focusResult == AudioManager.AUDIOFOCUS_REQUEST_DELAYED

            // Snapshot live audio position before switching into a video overlay so audio resume is never clobbered
            if (item.type == MediaType.VIDEO && _state.value.activeVideoOverlayId == null) {
                captureLiveAudioPositionLocked()
                savedAudioPositionMs = _state.value.positionMs.coerceAtLeast(0L)
            } else if (item.type == MediaType.AUDIO) {
                savedAudioPositionMs = clampedMs
            }
            if (item.type == MediaType.VIDEO) {
                lastLiveVideoId = item.id
                lastLiveVideoPositionMs = clampedMs
            } else {
                lastLiveVideoId = null
                lastLiveVideoPositionMs = 0L
            }

            _state.update { s ->
                val mergedCatalog = if (s.catalog.any { it.id == item.id }) {
                    s.catalog.map { if (it.id == item.id) item else it }
                } else {
                    s.catalog + item
                }
                if (item.type == MediaType.VIDEO) {
                    s.copy(
                        catalog = mergedCatalog,
                        activeVideoOverlayId = item.id,
                        currentItem = item,
                        positionSeconds = clampedSec,
                        positionMs = clampedMs,
                        activeDurationMs = maxDurMs,
                        isPlaying = canStartNow,
                        isSessionStopped = false,
                        stoppedAtBoundary = false,
                        pauseReason = holdReason,
                        isDucked = false,
                    )
                } else {
                    val updatedQueue = if (queueIdsOverride != null) {
                        val dedupedOverride = queueIdsOverride.filter { it.isNotBlank() }.distinct()
                        if (item.id in dedupedOverride) dedupedOverride else dedupedOverride + item.id
                    } else {
                        if (item.id in s.queueIds) s.queueIds.distinct() else (s.queueIds + item.id).distinct()
                    }
                    val updatedShuffledQueue = if (!s.shuffleEnabled) {
                        emptyList()
                    } else {
                        val sameQueueSet = updatedQueue.size == s.queueIds.size &&
                            updatedQueue.toSet() == s.queueIds.toSet()
                        if (sameQueueSet && s.shuffledQueueIds.isNotEmpty() && item.id in s.shuffledQueueIds) {
                            reconcileShuffledOrder(
                                baseQueue = updatedQueue,
                                existingShuffled = s.shuffledQueueIds,
                                anchorId = item.id,
                            )
                        } else if (queueIdsOverride != null && !sameQueueSet) {
                            buildShuffledOrder(updatedQueue, item.id)
                        } else {
                            reconcileShuffledOrder(
                                baseQueue = updatedQueue,
                                existingShuffled = s.shuffledQueueIds,
                                anchorId = item.id,
                            )
                        }
                    }
                    val nextDirection = playbackDirectionOverride ?: PlaybackDirection.FORWARD
                    val nextCycleStartId = if (resetCycleAnchor || s.cycleStartId.isBlank() || s.cycleStartId !in updatedQueue) {
                        item.id
                    } else {
                        s.cycleStartId
                    }
                    s.copy(
                        catalog = mergedCatalog,
                        currentAudioId = item.id,
                        activeVideoOverlayId = null,
                        currentItem = item,
                        queueIds = updatedQueue,
                        shuffledQueueIds = updatedShuffledQueue,
                        playbackDirection = nextDirection,
                        cycleStartId = nextCycleStartId,
                        positionSeconds = clampedSec,
                        positionMs = clampedMs,
                        activeDurationMs = maxDurMs,
                        seekRequestSeq = s.seekRequestSeq + 1L,
                        playbackAnchorSeq = s.playbackAnchorSeq + 1L,
                        isPlaying = canStartNow,
                        isSessionStopped = false,
                        stoppedAtBoundary = false,
                        pauseReason = holdReason,
                        isDucked = false,
                    )
                }
            }
            persistSession(synchronous = false)
            if (item.type == MediaType.AUDIO && !item.storageUri.isNullOrBlank()) {
                audioEngineInstance?.stopAndReset()
                prepareAndPlayRealAudio(item, clampedMs, startPaused = !canStartNow)
            } else if (item.type == MediaType.VIDEO && !item.storageUri.isNullOrBlank()) {
                // VideoPlayerScreen renders and plays real video files with PlayFiSessionAudioFx attached
                releaseRealAudioPlayers()
                audioEngineInstance?.stopAndReset()
            } else {
                releaseRealAudioPlayers()
                val engine = getOrCreateAudioEngine()
                engine.applyConfig(_audioFxConfig.value)
                engine.setPlaying(canStartNow)
            }
            if (canStartNow) {
                startTicker()
            } else {
                stopEngineAndTicker(keepWarm = true)
            }
        }
        if (requestService && item.type == MediaType.AUDIO && !Thread.holdsLock(playbackLock)) {
            ensureServiceStarted(PlayFiPlaybackService.ACTION_SYNC)
        }
    }

    fun pausePlayback(
        fromUserStop: Boolean = false,
        reason: PauseReason = if (fromUserStop) PauseReason.STOPPED else PauseReason.USER_PAUSE,
    ) {
        synchronized(playbackLock) {
            if (reason != PauseReason.AUDIO_FOCUS_TRANSIENT) {
                resumeOnFocusGain = false
            }
            pausePlaybackInternal(fromUserStop = fromUserStop, reason = reason)
        }
    }

    private fun pausePlaybackInternal(fromUserStop: Boolean, reason: PauseReason) {
        // Capture the most accurate live audio position BEFORE pausing/releasing players
        captureLiveAudioPositionLocked()

        val snapBefore = _state.value
        val wasDucked = snapBefore.isDucked
        _state.update { s ->
            s.copy(
                isPlaying = false,
                isSessionStopped = fromUserStop,
                stoppedAtBoundary = false,
                pauseReason = if (fromUserStop) PauseReason.STOPPED else reason,
                isDucked = if (fromUserStop) false else s.isDucked,
            )
        }

        // Persist exact video resume position whenever a video is paused or interrupted
        if (snapBefore.activeVideoOverlayId != null) {
            val vidId = snapBefore.activeVideoOverlayId
            val livePos = if (lastLiveVideoId == vidId) lastLiveVideoPositionMs else snapBefore.positionMs
            if (livePos > 0L) {
                val durMs = (snapBefore.activeMediaItem?.durationSeconds ?: 0).toLong() * 1000L
                saveVideoResumePositionMs(vidId, livePos, durMs, synchronous = true, flushToDisk = false)
            }
        }

        if (fromUserStop) {
            fallbackRampGeneration++
            runCatching { releaseRealAudioPlayers() }
            runCatching { audioEngineInstance?.stopAndReset() }
            runCatching { abandonAudioFocus() }
            if (wasDucked) runCatching { audioEngineInstance?.setDucking(false) }
        } else {
            runCatching { pcmAudioPlayer?.pause() }
            val mp = mediaPlayer
            if (mp != null && mediaPlayerPrepared) {
                val gen = ++fallbackRampGeneration
                val startScale = fallbackTransportScale
                val isPlayingNow = try { mp.isPlaying } catch (_: Throwable) { false }
                if (isPlayingNow && startScale > 0.01f) {
                    PlayFiVolumeRampScheduler.scheduleRamp(
                        startGain = startScale,
                        targetGain = 0f,
                        durationMs = FALLBACK_FADE_OUT_MS,
                        isStillValid = {
                            gen == fallbackRampGeneration && mediaPlayer === mp && !_state.value.isPlaying
                        },
                        onStep = { s ->
                            fallbackTransportScale = s
                            fallbackSessionFx.setTransportScale(s)
                        },
                        onComplete = {
                            synchronized(playbackLock) {
                                if (gen == fallbackRampGeneration && mediaPlayer === mp && !_state.value.isPlaying) {
                                    fallbackTransportScale = 0f
                                    fallbackSessionFx.setTransportScale(0f)
                                    try {
                                        if (mediaPlayerPrepared && mp.isPlaying) mp.pause()
                                    } catch (_: Throwable) {
                                    }
                                }
                            }
                        },
                    )
                } else {
                    fallbackTransportScale = 0f
                    fallbackSessionFx.setTransportScale(0f)
                    try {
                        if (isPlayingNow) mp.pause()
                    } catch (_: Throwable) {
                    }
                }
            }
            if (reason == PauseReason.AUDIO_FOCUS_PERMANENT || reason == PauseReason.BECOMING_NOISY) {
                // Keep service & saved state alive; only release focus ownership on explicit stop or permanent loss
                hasAudioFocus = false
            }
        }
        stopEngineAndTicker(keepWarm = !fromUserStop)
        persistSession(synchronous = true, flushToDisk = false)
    }

    fun resumePlayback(notifyService: Boolean = true, userInitiated: Boolean = true) {
        var shouldNotifyService = false
        synchronized(playbackLock) {
            val s = _state.value
            val activeItem = s.activeMediaItem ?: return
            val maxDurMs = effectiveDurationMsLocked(s, activeItem)
            val resumePosMs = if (s.stoppedAtBoundary || (maxDurMs > 0L && s.positionMs >= maxDurMs)) {
                0L
            } else {
                s.positionMs.coerceAtLeast(0L)
            }
            val resumePosSec = (resumePosMs / 1000L).toInt()

            val focusResult = requestAudioFocus()
            if (focusResult == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
                // Wait cleanly for AUDIOFOCUS_GAIN before outputting audio so we never fight another app
                resumeOnFocusGain = true
                _state.update {
                    it.copy(
                        currentItem = activeItem,
                        positionSeconds = resumePosSec,
                        positionMs = resumePosMs,
                        isPlaying = false,
                        isSessionStopped = false,
                        stoppedAtBoundary = false,
                        pauseReason = PauseReason.AUDIO_FOCUS_TRANSIENT,
                    )
                }
                persistSession(synchronous = false)
                return
            }
            if (focusResult == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
                hasAudioFocus = false
                resumeOnFocusGain = false
                _state.update {
                    it.copy(
                        currentItem = activeItem,
                        positionSeconds = resumePosSec,
                        positionMs = resumePosMs,
                        isPlaying = false,
                        isSessionStopped = false,
                        stoppedAtBoundary = false,
                        pauseReason = PauseReason.AUDIO_FOCUS_PERMANENT,
                    )
                }
                persistSession(synchronous = false)
                return
            }
            if (userInitiated) {
                resumeOnFocusGain = false
            }

            if (activeItem.type == MediaType.AUDIO) {
                savedAudioPositionMs = resumePosMs
            }
            if (s.isDucked) {
                audioEngineInstance?.setDucking(false)
                pcmAudioPlayer?.setDucking(false)
                fallbackSessionFx.setDucking(false)
            }
            val restartingAfterStop = s.isSessionStopped && activeItem.type == MediaType.AUDIO
            _state.update {
                it.copy(
                    currentItem = activeItem,
                    positionSeconds = resumePosSec,
                    positionMs = resumePosMs,
                    cycleStartId = if (restartingAfterStop || it.cycleStartId.isBlank()) activeItem.id else it.cycleStartId,
                    isPlaying = true,
                    isSessionStopped = false,
                    stoppedAtBoundary = false,
                    pauseReason = PauseReason.NONE,
                    isDucked = false,
                )
            }
            persistSession(synchronous = false)
            if (activeItem.type == MediaType.AUDIO && !activeItem.storageUri.isNullOrBlank()) {
                val activePcm = pcmAudioPlayer
                val mp = mediaPlayer
                if (activePcm != null &&
                    pcmAudioUri == activeItem.storageUri &&
                    activePcm.isAlive &&
                    !activePcm.isReleased &&
                    !activePcm.isErrored &&
                    !activePcm.isCompleted
                ) {
                    if (resumePosMs == 0L && s.positionMs >= maxDurMs && maxDurMs > 0L) {
                        activePcm.seekTo(0)
                    }
                    activePcm.resume()
                } else if (mp != null && mediaPlayerUri == activeItem.storageUri) {
                    if (mediaPlayerPrepared) {
                        try {
                            if (resumePosMs == 0L && s.positionMs >= maxDurMs && maxDurMs > 0L) {
                                mp.seekTo(0)
                            }
                            val gen = ++fallbackRampGeneration
                            val wasPlaying = mp.isPlaying
                            val startScale = if (!wasPlaying) 0f else fallbackTransportScale
                            if (!wasPlaying) {
                                fallbackTransportScale = 0f
                                fallbackSessionFx.setTransportScale(0f)
                                mp.start()
                            }
                            startFallbackFadeIn(mp, startScale, gen)
                        } catch (_: Throwable) {
                            prepareAndPlayRealAudio(activeItem, resumePosMs, startPaused = false)
                        }
                    }
                    // else: MediaPlayer is preparing asynchronously and onPrepared checks _state.value.isPlaying
                } else {
                    // Recreate cleanly at the exact preserved millisecond position (never restart from 0!)
                    prepareAndPlayRealAudio(activeItem, resumePosMs, startPaused = false)
                }
            } else if (activeItem.type == MediaType.VIDEO && !activeItem.storageUri.isNullOrBlank()) {
                releaseRealAudioPlayers()
                audioEngineInstance?.stopAndReset()
            } else {
                val engine = getOrCreateAudioEngine()
                engine.applyConfig(_audioFxConfig.value)
                engine.setPlaying(true)
            }
            startTicker()
            val shouldNotify = notifyService && _state.value.isAudioBackgroundPlayback
            shouldNotifyService = shouldNotify
        }
        if (shouldNotifyService && !Thread.holdsLock(playbackLock)) {
            ensureServiceStarted(PlayFiPlaybackService.ACTION_SYNC)
        }
    }

    /**
     * Called when PlayFi leaves the foreground (ON_STOP) while not in Picture-in-Picture.
     * Audio continues seamlessly in the background; active video pauses cleanly with its exact
     * position saved so it can restore/resume without restarting or leaking playback sessions.
     */
    fun onAppPaused() {
        var shouldPersistAudio = false
        var vidToSave: String? = null
        var vidLivePos = 0L
        var vidDurMs = 0L
        synchronized(playbackLock) {
            val s = _state.value
            if (s.activeVideoOverlayId == null) {
                captureLiveAudioPositionLocked()
                shouldPersistAudio = true
            } else {
                val vidId = s.activeVideoOverlayId
                val livePos = if (lastLiveVideoId == vidId) lastLiveVideoPositionMs else s.positionMs
                val durMs = (s.activeMediaItem?.durationSeconds ?: 0).toLong() * 1000L
                if (livePos > 0L) {
                    vidToSave = vidId
                    vidLivePos = livePos
                    vidDurMs = durMs
                }
            }
        }
        if (shouldPersistAudio) {
            // Update SharedPreferences in-memory state synchronously without Main-thread flash fsync().
            persistSession(synchronous = true, flushToDisk = false)
        } else if (vidToSave != null) {
            saveVideoResumePositionMs(
                vidToSave!!,
                vidLivePos,
                vidDurMs,
                synchronous = true,
                flushToDisk = false,
            )
        }
    }

    fun onVideoAppBackgrounded(isInPip: Boolean, isConfigChange: Boolean) {
        if (isInPip || isConfigChange) return
        var shouldPersistAudio = false
        var vidToSave: String? = null
        var vidLivePos = 0L
        var vidDurMs = 0L
        synchronized(playbackLock) {
            val s = _state.value
            if (s.activeVideoOverlayId == null) {
                captureLiveAudioPositionLocked()
                shouldPersistAudio = true
            } else {
                val vidId = s.activeVideoOverlayId
                val livePos = if (lastLiveVideoId == vidId) lastLiveVideoPositionMs else s.positionMs
                val durMs = (s.activeMediaItem?.durationSeconds ?: 0).toLong() * 1000L
                if (livePos > 0L) {
                    vidToSave = vidId
                    vidLivePos = livePos
                    vidDurMs = durMs
                }
                if (s.isPlaying) {
                    resumeOnFocusGain = false
                    pausePlaybackInternal(
                        fromUserStop = false,
                        reason = PauseReason.LIFECYCLE_BACKGROUND,
                    )
                }
            }
        }
        if (shouldPersistAudio) {
            persistSession(synchronous = true, flushToDisk = false)
            val snap = _state.value
            if (snap.isPlaying && snap.isAudioBackgroundPlayback) {
                ensureServiceStarted(PlayFiPlaybackService.ACTION_SYNC)
            }
        } else if (vidToSave != null) {
            saveVideoResumePositionMs(
                vidToSave!!,
                vidLivePos,
                vidDurMs,
                synchronous = true,
                flushToDisk = false,
            )
        }
    }

    /**
     * Called when PlayFi returns to the foreground (ON_RESUME).
     * Automatically resumes video ONLY if it was paused strictly by backgrounding (never
     * overrides user pause, permanent audio-focus loss, or becoming noisy).
     */
    fun onVideoAppForegrounded() {
        synchronized(playbackLock) {
            val s = _state.value
            if (s.activeVideoOverlayId == null) return
            if (!s.isPlaying && !s.isSessionStopped && s.pauseReason == PauseReason.LIFECYCLE_BACKGROUND) {
                resumePlayback(notifyService = false, userInitiated = false)
            }
        }
    }

    fun togglePlayPause() {
        // Release playbackLock before calling resumePlayback so ensureServiceStarted()
        // is not skipped by the !Thread.holdsLock(playbackLock) guard.
        val shouldPause = synchronized(playbackLock) { _state.value.isPlaying }
        if (shouldPause) {
            pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
        } else {
            resumePlayback(userInitiated = true)
        }
    }

    fun stopAndCloseSession() {
        val ctxToStop: Context?
        synchronized(playbackLock) {
            pausePlayback(fromUserStop = true, reason = PauseReason.STOPPED)
            ctxToStop = appContext
        }
        if (ctxToStop != null && !Thread.holdsLock(playbackLock)) {
            PlayFiPlaybackService.cancelNotificationAndStopSession(ctxToStop)
        }
    }

    fun closeVideoOverlay() {
        synchronized(playbackLock) {
            val snap = _state.value
            val activeVidId = snap.activeVideoOverlayId
            if (activeVidId != null) {
                val livePos = if (lastLiveVideoId == activeVidId) lastLiveVideoPositionMs else snap.positionMs
                if (livePos > 0L) {
                    val durMs = (snap.activeMediaItem?.durationSeconds ?: 0).toLong() * 1000L
                    saveVideoResumePositionMs(activeVidId, livePos, durMs, synchronous = true, flushToDisk = false)
                }
            }
            lastLiveVideoId = null
            lastLiveVideoPositionMs = 0L
            val restoredAudioPosMs = savedAudioPositionMs.coerceAtLeast(0L)
            val restoredAudioPosSec = (restoredAudioPosMs / 1000L).toInt()
            _state.update { s ->
                val audioItem = s.catalog.firstOrNull { it.id == s.currentAudioId && it.type == MediaType.AUDIO }
                    ?: s.currentItem?.takeIf { it.id == s.currentAudioId && it.type == MediaType.AUDIO }
                s.copy(
                    activeVideoOverlayId = null,
                    currentItem = audioItem,
                    positionMs = restoredAudioPosMs,
                    positionSeconds = restoredAudioPosSec,
                    activeDurationMs = (audioItem?.durationSeconds?.coerceAtLeast(0) ?: 0).toLong() * 1000L,
                    seekRequestSeq = s.seekRequestSeq + 1L,
                    isPlaying = false,
                    isSessionStopped = s.currentAudioId.isBlank(),
                    stoppedAtBoundary = false,
                    pauseReason = if (s.currentAudioId.isNotBlank()) PauseReason.USER_PAUSE else PauseReason.STOPPED,
                )
            }
            stopEngineAndTicker(keepWarm = true)
            persistSession(synchronous = true, flushToDisk = false)
        }
    }

    fun seekTo(seconds: Int) {
        seekToMs(seconds.coerceAtLeast(0).toLong() * 1000L)
    }

    fun seekToMs(positionMs: Long) {
        synchronized(playbackLock) {
            val s = _state.value
            val item = s.activeMediaItem ?: return
            val maxDurMs = effectiveDurationMsLocked(s, item)
            val clampedMs = if (maxDurMs > 0L) positionMs.coerceIn(0L, maxDurMs) else positionMs.coerceAtLeast(0L)
            val clampedSec = (clampedMs / 1000L).toInt()
            if (item.type == MediaType.AUDIO) {
                savedAudioPositionMs = clampedMs
            }
            _state.update {
                it.copy(
                    positionSeconds = clampedSec,
                    positionMs = clampedMs,
                    seekRequestSeq = it.seekRequestSeq + 1L,
                )
            }
            val activePcm = pcmAudioPlayer
            if (item.type == MediaType.AUDIO && activePcm != null && pcmAudioUri == item.storageUri && activePcm.isAlive) {
                activePcm.seekTo(clampedMs.toInt())
            } else if (item.type == MediaType.AUDIO && mediaPlayer != null && mediaPlayerPrepared && mediaPlayerUri == item.storageUri) {
                try {
                    mediaPlayer?.seekTo(clampedMs.toInt())
                } catch (_: Throwable) {
                }
            } else if (item.type == MediaType.AUDIO && !item.storageUri.isNullOrBlank()) {
                pendingSeekMs = clampedMs.toInt()
            }
            if (item.type == MediaType.VIDEO && s.activeVideoOverlayId != null) {
                lastLiveVideoId = s.activeVideoOverlayId
                lastLiveVideoPositionMs = clampedMs
                saveVideoResumePositionMs(s.activeVideoOverlayId, clampedMs, maxDurMs, synchronous = false)
            } else {
                persistSession(synchronous = false)
            }
        }
    }

    fun updateVideoPositionFromPlayer(seconds: Int) {
        updateVideoPositionMsFromPlayer(seconds.coerceAtLeast(0).toLong() * 1000L, persist = false)
    }

    fun updateVideoPositionMsFromPlayer(
        positionMs: Long,
        persist: Boolean = false,
        expectedSeekSeq: Long = -1L,
    ) {
        synchronized(playbackLock) {
            val s = _state.value
            val videoId = s.activeVideoOverlayId ?: return
            if (expectedSeekSeq >= 0L && expectedSeekSeq != s.seekRequestSeq) {
                return
            }
            val maxMs = (s.activeMediaItem?.durationSeconds?.coerceAtLeast(0) ?: 0).toLong() * 1000L
            val clampedMs = if (maxMs > 0L) positionMs.coerceIn(0L, maxMs) else positionMs.coerceAtLeast(0L)
            val clampedSec = (clampedMs / 1000L).toInt()
            lastLiveVideoId = videoId
            lastLiveVideoPositionMs = clampedMs
            // Emit StateFlow updates on whole-second boundaries or explicit persist/flush calls
            // to avoid sub-second full-screen recomposition storms during video playback.
            val shouldEmitState = if (persist) {
                clampedMs != s.positionMs || clampedSec != s.positionSeconds
            } else {
                clampedSec != s.positionSeconds
            }
            if (shouldEmitState) {
                _state.update { it.copy(positionMs = clampedMs, positionSeconds = clampedSec) }
            }
            val shouldPersistPeriodic = videoId != lastVideoPersistId ||
                kotlin.math.abs(clampedMs - lastVideoPersistMs) >= 3_000L
            if (persist || shouldPersistPeriodic) {
                saveVideoResumePositionMs(videoId, clampedMs, maxMs)
            }
        }
    }

    fun updateVideoDurationFromPlayer(durationSeconds: Int) {
        if (durationSeconds <= 0) return
        val s = _state.value
        val activeId = s.activeVideoOverlayId ?: return
        val current = s.activeMediaItem ?: return
        if (current.id == activeId && current.durationSeconds != durationSeconds) {
            val formatted = com.example.model.formatVideoDurationHms(durationSeconds)
            val updated = current.copy(durationSeconds = durationSeconds, duration = formatted)
            _state.update { state ->
                state.copy(
                    currentItem = if (state.currentItem?.id == activeId) updated else state.currentItem,
                    catalog = state.catalog.map { if (it.id == activeId) updated else it },
                )
            }
        }
    }

    fun skipBy(deltaSeconds: Int) {
        synchronized(playbackLock) {
            val s = _state.value
            val basePosMs = if (s.activeVideoOverlayId != null && lastLiveVideoId == s.activeVideoOverlayId) {
                lastLiveVideoPositionMs
            } else {
                s.positionMs
            }
            seekToMs(basePosMs + deltaSeconds.toLong() * 1000L)
        }
    }

    fun nextTrack(notifyService: Boolean = true) {
        var shouldNotifyService = false
        synchronized(playbackLock) {
            val s = _state.value
            if (s.activeVideoOverlayId != null) {
                nextVideo()
                return
            }
            val audioCatalog = s.catalog.filter { it.type == MediaType.AUDIO }
            val order = activePlaybackOrder(s)
            if (order.isEmpty()) return

            val idx = order.indexOf(s.currentAudioId)
            val nextIndex = if (idx == -1) 0 else nextCycleIndex(idx, order.size, PlaybackDirection.FORWARD)
            val nextItem = audioCatalog.firstOrNull { it.id == order[nextIndex] } ?: return
            playMedia(
                item = nextItem,
                startPositionSeconds = 0,
                requestService = false,
                playbackDirectionOverride = PlaybackDirection.FORWARD,
                resetCycleAnchor = s.isSessionStopped,
            )
            shouldNotifyService = notifyService
        }
        if (shouldNotifyService && !Thread.holdsLock(playbackLock)) {
            ensureServiceStarted(PlayFiPlaybackService.ACTION_SYNC)
        }
    }

    fun previousTrack(notifyService: Boolean = true) {
        var shouldNotifyService = false
        synchronized(playbackLock) {
            val s = _state.value
            if (s.activeVideoOverlayId != null) {
                previousVideo()
                return
            }
            val audioCatalog = s.catalog.filter { it.type == MediaType.AUDIO }
            val order = activePlaybackOrder(s)
            if (order.isEmpty()) return

            val idx = order.indexOf(s.currentAudioId)
            val prevIndex = if (idx == -1) order.lastIndex else nextCycleIndex(idx, order.size, PlaybackDirection.REVERSE)
            val prevItem = audioCatalog.firstOrNull { it.id == order[prevIndex] } ?: return
            playMedia(
                item = prevItem,
                startPositionSeconds = 0,
                requestService = false,
                playbackDirectionOverride = PlaybackDirection.REVERSE,
                resetCycleAnchor = s.isSessionStopped,
            )
            shouldNotifyService = notifyService
        }
        if (shouldNotifyService && !Thread.holdsLock(playbackLock)) {
            ensureServiceStarted(PlayFiPlaybackService.ACTION_SYNC)
        }
    }

    fun nextVideo() {
        synchronized(playbackLock) {
            val s = _state.value
            val videos = s.catalog.filter { it.type == MediaType.VIDEO }
            if (videos.isEmpty()) return
            val currentId = s.activeVideoOverlayId ?: return
            val idx = videos.indexOfFirst { it.id == currentId }
            val nextIdx = idx + 1
            if (idx < 0 || nextIdx !in videos.indices) {
                seekTo(0)
                return
            }
            clearVideoResumePosition(currentId)
            playMedia(videos[nextIdx], startPositionSeconds = 0, requestService = false)
        }
    }

    fun previousVideo() {
        synchronized(playbackLock) {
            val s = _state.value
            if (s.positionSeconds > 4) {
                seekTo(0)
                return
            }
            val videos = s.catalog.filter { it.type == MediaType.VIDEO }
            if (videos.isEmpty()) return
            val currentId = s.activeVideoOverlayId ?: return
            val idx = videos.indexOfFirst { it.id == currentId }
            val prevIdx = idx - 1
            if (idx < 0 || prevIdx !in videos.indices) {
                seekTo(0)
                return
            }
            playMedia(videos[prevIdx], startPositionSeconds = 0, requestService = false)
        }
    }

    fun toggleShuffle() {
        synchronized(playbackLock) {
            _state.update { s ->
                val enabling = !s.shuffleEnabled
                if (enabling) {
                    val baseQueue = validAudioQueueIds(s)
                    val shuffled = buildShuffledOrder(baseQueue, s.currentAudioId)
                    s.copy(
                        shuffleEnabled = true,
                        shuffledQueueIds = shuffled,
                        cycleStartId = s.currentAudioId.ifBlank { shuffled.firstOrNull().orEmpty() },
                    )
                } else {
                    s.copy(
                        shuffleEnabled = false,
                        shuffledQueueIds = emptyList(),
                        cycleStartId = s.cycleStartId.takeIf { it.isNotBlank() && it in s.queueIds }
                            ?: s.currentAudioId,
                    )
                }
            }
            persistSession(synchronous = false)
        }
    }

    fun cycleRepeatMode() {
        synchronized(playbackLock) {
            _state.update {
                val next = when (it.repeatMode) {
                    RepeatMode.OFF -> RepeatMode.ONE
                    RepeatMode.ONE, RepeatMode.ALL -> RepeatMode.OFF
                }
                it.copy(repeatMode = next)
            }
            persistSession(synchronous = false)
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        synchronized(playbackLock) {
            val clamped = speed.coerceIn(0.25f, 3.0f)
            if (_state.value.playbackSpeed == clamped) return
            _state.update { it.copy(playbackSpeed = clamped) }
            pcmAudioPlayer?.setPlaybackSpeed(clamped)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && mediaPlayerPrepared) {
                try {
                    mediaPlayer?.playbackParams = PlaybackParams().setSpeed(clamped).setPitch(1.0f)
                    if (!_state.value.isPlaying && mediaPlayer?.isPlaying == true) {
                        mediaPlayer?.pause()
                    }
                } catch (_: Throwable) {
                }
            }
            persistSession(synchronous = false)
        }
    }

    fun addToQueue(item: MediaItem) {
        synchronized(playbackLock) {
            _state.update { s ->
                val updatedCatalog = if (s.catalog.any { it.id == item.id }) s.catalog else s.catalog + item
                val updatedQueue = if (item.id in s.queueIds) s.queueIds else s.queueIds + item.id
                val updatedShuffled = if (s.shuffleEnabled) {
                    if (item.id in s.shuffledQueueIds) s.shuffledQueueIds else s.shuffledQueueIds + item.id
                } else {
                    emptyList()
                }
                s.copy(
                    catalog = updatedCatalog,
                    queueIds = updatedQueue,
                    shuffledQueueIds = updatedShuffled,
                )
            }
            persistSession(synchronous = false)
        }
    }

    fun setQueue(queueIds: List<String>) {
        synchronized(playbackLock) {
            _state.update { s ->
                val deduped = queueIds.distinct()
                val updatedShuffled = if (s.shuffleEnabled) {
                    buildShuffledOrder(deduped, s.currentAudioId)
                } else {
                    emptyList()
                }
                val nextCycleStartId = s.cycleStartId
                    .takeIf { it.isNotBlank() && it in deduped }
                    ?: s.currentAudioId.takeIf { it in deduped }
                    ?: deduped.firstOrNull().orEmpty()
                s.copy(
                    queueIds = deduped,
                    shuffledQueueIds = updatedShuffled,
                    cycleStartId = nextCycleStartId,
                )
            }
            persistSession(synchronous = false)
        }
    }

    fun handleItemDeleted(itemId: String, updatedCatalog: List<MediaItem>) {
        synchronized(playbackLock) {
            clearVideoResumePosition(itemId)
            var shouldStopVideo = false
            var shouldStopAudio = false
            _state.update { s ->
                val updatedQueue = s.queueIds.filterNot { it == itemId }
                val updatedShuffled = if (s.shuffleEnabled) {
                    s.shuffledQueueIds.filterNot { it == itemId }
                } else {
                    emptyList()
                }
                val nextVideoId = if (s.activeVideoOverlayId == itemId) {
                    shouldStopVideo = true
                    null
                } else {
                    s.activeVideoOverlayId
                }
                val nextAudioId = if (s.currentAudioId == itemId) {
                    shouldStopAudio = true
                    updatedQueue.firstOrNull { id -> updatedCatalog.any { it.id == id && it.type == MediaType.AUDIO } }
                        ?: updatedCatalog.firstOrNull { it.type == MediaType.AUDIO }?.id
                        ?: ""
                } else {
                    s.currentAudioId
                }
                val nextItem = nextVideoId?.let { vid -> updatedCatalog.firstOrNull { it.id == vid } }
                    ?: updatedCatalog.firstOrNull { it.id == nextAudioId }
                val nextCycleStartId = when {
                    s.cycleStartId == itemId -> nextAudioId
                    s.cycleStartId.isNotBlank() && s.cycleStartId in updatedQueue -> s.cycleStartId
                    else -> nextAudioId
                }
                s.copy(
                    catalog = updatedCatalog,
                    queueIds = updatedQueue,
                    shuffledQueueIds = updatedShuffled,
                    activeVideoOverlayId = nextVideoId,
                    currentAudioId = nextAudioId,
                    cycleStartId = nextCycleStartId,
                    currentItem = nextItem,
                    activeDurationMs = if (shouldStopAudio || shouldStopVideo) {
                        (nextItem?.durationSeconds?.coerceAtLeast(0) ?: 0).toLong() * 1000L
                    } else {
                        s.activeDurationMs
                    },
                    seekRequestSeq = if (shouldStopAudio || shouldStopVideo) s.seekRequestSeq + 1L else s.seekRequestSeq,
                    isPlaying = if (shouldStopVideo || shouldStopAudio) false else s.isPlaying,
                    positionSeconds = if (shouldStopAudio || shouldStopVideo) 0 else s.positionSeconds,
                    positionMs = if (shouldStopAudio || shouldStopVideo) 0L else s.positionMs,
                )
            }
            if (shouldStopAudio) {
                savedAudioPositionMs = 0L
            }
            if (shouldStopVideo || shouldStopAudio) {
                releaseRealAudioPlayers()
                stopEngineAndTicker(keepWarm = false)
            }
            persistSession(synchronous = true, flushToDisk = false)
        }
    }

    fun ensureServiceStarted(action: String = PlayFiPlaybackService.ACTION_SYNC) {
        if (isServiceRunning && action == PlayFiPlaybackService.ACTION_SYNC) return
        val ctx = appContext ?: return
        val intent = Intent(ctx, PlayFiPlaybackService::class.java).apply {
            this.action = action
        }
        try {
            if (!isServiceRunning) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(ctx, intent)
                } else {
                    ctx.startService(intent)
                }
            } else {
                ctx.startService(intent)
            }
        } catch (_: Throwable) {
        }
    }

    private fun effectiveDurationMsLocked(snapshot: PlaybackSnapshot, item: MediaItem): Long {
        return if (snapshot.activeDurationMs > 0L && snapshot.activeMediaItem?.id == item.id) {
            snapshot.activeDurationMs
        } else {
            item.durationSeconds.coerceAtLeast(0).toLong() * 1000L
        }
    }

    internal fun handleRealPlayerPlaybackStarted(itemId: String, uriString: String?, actualPosMs: Long) {
        synchronized(playbackLock) {
            val s = _state.value
            val active = s.activeMediaItem ?: return
            if (!s.isPlaying || s.activeVideoOverlayId != null || active.id != itemId) return
            if (uriString != null && active.storageUri != uriString) return
            val maxDurMs = effectiveDurationMsLocked(s, active)
            val clampedMs = if (maxDurMs > 0L) actualPosMs.coerceIn(0L, maxDurMs) else actualPosMs.coerceAtLeast(0L)
            val clampedSec = (clampedMs / 1000L).toInt()
            savedAudioPositionMs = clampedMs
            _state.update {
                it.copy(
                    positionMs = clampedMs,
                    positionSeconds = clampedSec,
                    playbackAnchorSeq = it.playbackAnchorSeq + 1L,
                )
            }
        }
    }

    private fun captureLiveAudioPositionLocked() {
        val s = _state.value
        val active = s.activeMediaItem ?: return
        if (active.type != MediaType.AUDIO || active.storageUri.isNullOrBlank()) return
        val activePcm = pcmAudioPlayer
        val liveMs = when {
            activePcm != null &&
                pcmAudioUri == active.storageUri &&
                activePcm.isPrepared &&
                !activePcm.isReleased &&
                !activePcm.isErrored &&
                !activePcm.isCompleted -> activePcm.currentPositionMs.toLong()
            mediaPlayerPrepared && mediaPlayerUri == active.storageUri ->
                runCatching { mediaPlayer?.currentPosition?.toLong() }.getOrNull()
            else -> null
        } ?: return
        if (liveMs >= 0L) {
            val maxDurMs = effectiveDurationMsLocked(s, active)
            val clampedMs = if (maxDurMs > 0L) liveMs.coerceIn(0L, maxDurMs) else liveMs
            val clampedSec = (clampedMs / 1000L).toInt()
            savedAudioPositionMs = clampedMs
            if (clampedMs != s.positionMs || clampedSec != s.positionSeconds) {
                _state.update { it.copy(positionMs = clampedMs, positionSeconds = clampedSec) }
            }
        }
    }

    private fun prepareAndPlayRealAudio(item: MediaItem, startPositionMs: Long, startPaused: Boolean) {
        val ctx = appContext ?: return
        val uriString = item.storageUri ?: return
        releaseRealAudioPlayers()

        // Primary path: real-time software DSP (MediaExtractor -> MediaCodec -> PlayFiDspProcessor -> AudioTrack)
        // Guarantees 100% authentic 10-band EQ, isolated Sub, Treble, Stereo/Mono, and L/C/R Adjust.
        pcmAudioUri = uriString
        lateinit var pcmPlayer: PlayFiPcmAudioPlayer
        pcmPlayer = PlayFiPcmAudioPlayer(
            context = ctx,
            uriString = uriString,
            initialConfig = _audioFxConfig.value,
            startPositionMs = startPositionMs.toInt().coerceAtLeast(0),
            initialSpeed = _state.value.playbackSpeed,
            initialDucked = _state.value.isDucked,
            startPaused = startPaused,
            onPrepared = { durMs ->
                if (durMs > 0) {
                    mainHandler.post {
                        updateAudioDurationFromPlayer(item.id, durMs)
                    }
                }
            },
            onCompletion = {
                handleAudioTrackCompleted(expectedPcmPlayer = pcmPlayer)
            },
            onError = {
                synchronized(playbackLock) {
                    if (pcmAudioPlayer !== pcmPlayer) return@synchronized
                    // Always clear the dead/errored player reference (even if paused!) so the next
                    // notification Play cleanly recreates the player at the saved position instead of hanging.
                    val fallbackPosMs = _state.value.positionMs
                    val stillActive = _state.value.activeMediaItem?.id == item.id && _state.value.isPlaying
                    pcmAudioPlayer = null
                    pcmAudioUri = null
                    runCatching { pcmPlayer.release() }
                    if (stillActive) {
                        prepareAndPlayFallbackMediaPlayer(item, fallbackPosMs)
                    }
                }
            },
            onPlaybackStarted = { startedPosMs ->
                handleRealPlayerPlaybackStarted(item.id, uriString, startedPosMs)
            },
        )
        pcmAudioPlayer = pcmPlayer
        // Re-sync in case applyAudioFxConfig ran between capturing initialConfig and publishing pcmAudioPlayer.
        pcmPlayer.applyConfig(_audioFxConfig.value)
        val currentRoute = _activeOutputRoute.value
        if (currentRoute != AudioOutputRoute.UNKNOWN) {
            pcmPlayer.onOutputRouteChanged(
                route = currentRoute,
                preferredDevice = preferredOutputDeviceFor(currentRoute),
                forceRecovery = false,
            )
        } else {
            pcmPlayer.setHeadphonesConnected(_headphonesConnected.value)
        }
        if (startPaused) {
            pcmPlayer.pause()
        }
        pcmPlayer.start()
    }

    private fun prepareAndPlayFallbackMediaPlayer(item: MediaItem, startPositionMs: Long) {
        val ctx = appContext ?: return
        val uriString = item.storageUri ?: return
        releaseMediaPlayerOnly()
        mediaPlayerUri = uriString
        mediaPlayerPrepared = false
        pendingSeekMs = startPositionMs.toInt().coerceAtLeast(0)
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                setDataSource(ctx, Uri.parse(uriString))
                // Begin muted until effects attach and playback starts so AudioFlinger cannot spike
                runCatching { setVolume(0f, 0f) }
                setOnPreparedListener { player ->
                    synchronized(playbackLock) {
                        if (mediaPlayer !== player) return@synchronized
                        mediaPlayerPrepared = true
                        val currentRoute = _activeOutputRoute.value
                        if (currentRoute != AudioOutputRoute.UNKNOWN) {
                            applyFallbackMediaPlayerRoute(
                                mp = player,
                                route = currentRoute,
                                preferredDevice = preferredOutputDeviceFor(currentRoute),
                                forceRecovery = false,
                            )
                        }
                        fallbackTransportScale = 0f
                        fallbackSessionFx.attach(
                            mediaPlayer = player,
                            initialConfig = _audioFxConfig.value,
                            ducked = _state.value.isDucked,
                            initialTransportScale = 0f,
                        )
                        val dur = runCatching { player.duration }.getOrDefault(0)
                        if (dur > 0) {
                            updateAudioDurationFromPlayer(item.id, dur)
                        }
                        if (pendingSeekMs > 0 && (dur <= 0 || pendingSeekMs < dur)) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                runCatching { player.seekTo(pendingSeekMs.toLong(), MediaPlayer.SEEK_CLOSEST_SYNC) }
                                    .onFailure { runCatching { player.seekTo(pendingSeekMs) } }
                            } else {
                                runCatching { player.seekTo(pendingSeekMs) }
                            }
                        }
                        pendingSeekMs = 0
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            val speed = _state.value.playbackSpeed.coerceIn(0.25f, 3.0f)
                            if (speed != 1.0f) {
                                runCatching { player.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1.0f) }
                            }
                        }
                        if (_state.value.isPlaying && _state.value.activeVideoOverlayId == null) {
                            val gen = ++fallbackRampGeneration
                            runCatching { player.start() }
                                .onSuccess {
                                    startFallbackFadeIn(player, 0f, gen)
                                    val startedPos = runCatching { player.currentPosition.toLong() }
                                        .getOrDefault(_state.value.positionMs)
                                    handleRealPlayerPlaybackStarted(item.id, uriString, startedPos)
                                }
                                .onFailure {
                                    _state.update { it.copy(isPlaying = false, pauseReason = PauseReason.USER_PAUSE) }
                                    stopEngineAndTicker(keepWarm = true)
                                }
                        } else if (runCatching { player.isPlaying }.getOrDefault(false)) {
                            runCatching { player.pause() }
                        }
                    }
                }
                setOnSeekCompleteListener { player ->
                    synchronized(playbackLock) {
                        if (mediaPlayer !== player) return@synchronized
                        val landedMs = runCatching { player.currentPosition.toLong() }.getOrDefault(-1L)
                        if (landedMs < 0L) return@synchronized
                        if (_state.value.isPlaying) {
                            handleRealPlayerPlaybackStarted(item.id, uriString, landedMs)
                        } else {
                            val s = _state.value
                            val active = s.activeMediaItem ?: return@synchronized
                            if (active.id != item.id || s.activeVideoOverlayId != null) return@synchronized
                            val maxDurMs = effectiveDurationMsLocked(s, active)
                            val clampedMs = if (maxDurMs > 0L) landedMs.coerceIn(0L, maxDurMs) else landedMs
                            val clampedSec = (clampedMs / 1000L).toInt()
                            savedAudioPositionMs = clampedMs
                            _state.update { it.copy(positionMs = clampedMs, positionSeconds = clampedSec) }
                        }
                    }
                }
                setOnCompletionListener { player ->
                    handleAudioTrackCompleted(expectedMediaPlayer = player)
                }
                setOnErrorListener { player, _, _ ->
                    synchronized(playbackLock) {
                        if (mediaPlayer !== player) return@synchronized true
                        mediaPlayerPrepared = false
                        releaseMediaPlayerOnly()
                        _state.update { it.copy(isPlaying = false, pauseReason = PauseReason.USER_PAUSE) }
                        stopEngineAndTicker(keepWarm = true)
                    }
                    true
                }
                prepareAsync()
            }
            mediaPlayer = mp
        } catch (_: Throwable) {
            releaseMediaPlayerOnly()
            _state.update { it.copy(isPlaying = false, pauseReason = PauseReason.USER_PAUSE) }
        }
    }

    private fun startFallbackFadeIn(mp: MediaPlayer?, startScale: Float, gen: Long) {
        if (mp == null) return
        PlayFiVolumeRampScheduler.scheduleRamp(
            startGain = startScale,
            targetGain = 1f,
            durationMs = FALLBACK_FADE_IN_MS,
            isStillValid = {
                gen == fallbackRampGeneration && mediaPlayer === mp && _state.value.isPlaying
            },
            onStep = { s ->
                fallbackTransportScale = s
                fallbackSessionFx.setTransportScale(s)
            },
        )
    }

    internal fun activePlaybackOrder(snapshot: PlaybackSnapshot): List<String> {
        val baseQueue = validAudioQueueIds(snapshot)
        if (baseQueue.isEmpty()) return emptyList()
        if (!snapshot.shuffleEnabled) return baseQueue
        return reconcileShuffledOrder(
            baseQueue = baseQueue,
            existingShuffled = snapshot.shuffledQueueIds,
            anchorId = snapshot.currentAudioId,
        )
    }

    private fun validAudioQueueIds(snapshot: PlaybackSnapshot): List<String> {
        val audioIds = snapshot.catalog
            .asSequence()
            .filter { it.type == MediaType.AUDIO }
            .map { it.id }
            .toSet()
        return snapshot.queueIds.filter { it in audioIds }.distinct()
    }

    private fun buildShuffledOrder(baseQueue: List<String>, anchorId: String): List<String> {
        val deduped = baseQueue.distinct()
        if (deduped.size <= 1) return deduped
        return if (anchorId in deduped) {
            listOf(anchorId) + deduped.filterNot { it == anchorId }.shuffled(Random.Default)
        } else {
            deduped.shuffled(Random.Default)
        }
    }

    private fun reconcileShuffledOrder(
        baseQueue: List<String>,
        existingShuffled: List<String>,
        anchorId: String,
    ): List<String> {
        if (baseQueue.isEmpty()) return emptyList()
        val baseSet = baseQueue.toSet()
        val kept = existingShuffled.filter { it in baseSet }.distinct()
        if (kept.isEmpty()) return buildShuffledOrder(baseQueue, anchorId)
        val missing = baseQueue.filterNot { it in kept }
        return if (missing.isEmpty()) kept else kept + missing
    }

    private fun nextCycleIndex(currentIndex: Int, size: Int, direction: PlaybackDirection): Int {
        if (size <= 1) return 0
        return if (direction == PlaybackDirection.REVERSE) {
            (currentIndex - 1 + size) % size
        } else {
            (currentIndex + 1) % size
        }
    }

    internal fun handleAudioTrackCompleted(
        expectedPcmPlayer: PlayFiPcmAudioPlayer? = null,
        expectedMediaPlayer: MediaPlayer? = null,
    ) {
        var shouldNotifyService = false
        try {
            synchronized(playbackLock) {
                if (expectedPcmPlayer != null && pcmAudioPlayer !== expectedPcmPlayer) return
                if (expectedMediaPlayer != null && mediaPlayer !== expectedMediaPlayer) return
                val s = _state.value
                if (s.activeVideoOverlayId != null) return
                if (s.isSessionStopped && s.stoppedAtBoundary && !s.isPlaying) return
                val active = s.activeMediaItem
                val direction = s.playbackDirection

                if (s.repeatMode == RepeatMode.ONE) {
                    if (active != null && active.type == MediaType.AUDIO) {
                        playMedia(
                            item = active,
                            startPositionSeconds = 0,
                            requestService = false,
                            playbackDirectionOverride = direction,
                            resetCycleAnchor = false,
                        )
                        shouldNotifyService = true
                    } else {
                        seekTo(0)
                    }
                } else {
                    // Single-pass folder playback cycle: wraps seamlessly between first and last song
                    // in the chosen direction and stops only after every song in the folder has played once.
                    val order = activePlaybackOrder(s)
                    val currentIndex = order.indexOf(s.currentAudioId)
                    var advanced = false
                    if (order.isNotEmpty() && currentIndex >= 0) {
                        val effectiveCycleStartId = s.cycleStartId
                            .takeIf { it.isNotBlank() && it in order }
                            ?: order[currentIndex]
                        val nextIndex = nextCycleIndex(currentIndex, order.size, direction)
                        val nextId = order[nextIndex]
                        if (nextId != effectiveCycleStartId) {
                            val nextItem = s.catalog.firstOrNull { it.id == nextId && it.type == MediaType.AUDIO }
                            if (nextItem != null) {
                                playMedia(
                                    item = nextItem,
                                    startPositionSeconds = 0,
                                    requestService = false,
                                    playbackDirectionOverride = direction,
                                    resetCycleAnchor = false,
                                )
                                shouldNotifyService = true
                                advanced = true
                            }
                        }
                    }
                    if (!advanced) {
                        stopAtPlaylistBoundaryLocked(active = active, currentSnapshot = s)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e("PlayFiPlayback", "Audio completion handling failed safely; keeping session open", t)
            runCatching {
                synchronized(playbackLock) {
                    val s = _state.value
                    if (s.activeVideoOverlayId == null) {
                        stopAtPlaylistBoundaryLocked(active = s.activeMediaItem, currentSnapshot = s)
                    }
                }
            }
            shouldNotifyService = false
        }
        if (shouldNotifyService && !Thread.holdsLock(playbackLock)) {
            ensureServiceStarted(PlayFiPlaybackService.ACTION_SYNC)
        }
    }

    fun stopPlaybackAtBoundary() {
        synchronized(playbackLock) {
            val s = _state.value
            stopAtPlaylistBoundaryLocked(active = s.activeMediaItem, currentSnapshot = s)
        }
    }

    private fun stopAtPlaylistBoundaryLocked(active: MediaItem?, currentSnapshot: PlaybackSnapshot) {
        val durMs = active?.let { effectiveDurationMsLocked(currentSnapshot, it) }
            ?: (currentSnapshot.positionSeconds.coerceAtLeast(0).toLong() * 1000L)
        val durSec = if (durMs > 0L) {
            ((durMs + 500L) / 1000L).toInt().coerceAtLeast(1)
        } else {
            (active?.durationSeconds ?: currentSnapshot.positionSeconds).coerceAtLeast(0)
        }
        if (currentSnapshot.activeVideoOverlayId == null) {
            savedAudioPositionMs = durMs
        }
        resumeOnFocusGain = false
        val wasDucked = currentSnapshot.isDucked
        fallbackRampGeneration++
        // Tear down playback resources cleanly BEFORE emitting isSessionStopped so
        // PlayFiPlaybackService's Immediate observer never runs stopSelf() mid-teardown.
        runCatching { releaseRealAudioPlayers() }
        runCatching { audioEngineInstance?.stopAndReset() }
        runCatching { abandonAudioFocus() }
        if (wasDucked) {
            runCatching { audioEngineInstance?.setDucking(false) }
        }
        runCatching { stopEngineAndTicker(keepWarm = false) }
        _state.update {
            it.copy(
                isPlaying = false,
                isSessionStopped = true,
                stoppedAtBoundary = true,
                pauseReason = PauseReason.STOPPED,
                isDucked = false,
                positionSeconds = durSec,
                positionMs = durMs,
                activeDurationMs = durMs,
            )
        }
        runCatching { persistSession(synchronous = true, flushToDisk = false) }
    }

    private fun releaseRealAudioPlayers() {
        pcmAudioPlayer?.release()
        pcmAudioPlayer = null
        pcmAudioUri = null
        releaseMediaPlayerOnly()
    }

    private fun releaseMediaPlayerOnly() {
        fallbackRampGeneration++
        fallbackTransportScale = 0f
        mediaPlayerPrepared = false
        mediaPlayerUri = null
        pendingSeekMs = 0
        fallbackSessionFx.setTransportScale(0f)
        fallbackSessionFx.release()
        val oldMp = mediaPlayer
        mediaPlayer = null
        if (oldMp != null) {
            runCatching { oldMp.setVolume(0f, 0f) }
            releaseExecutor.execute {
                runCatching { oldMp.stop() }
                runCatching { oldMp.release() }
            }
        }
    }

    private fun updateAudioDurationFromPlayer(itemId: String, durationMs: Int) {
        if (durationMs <= 0) return
        val durMsLong = durationMs.toLong()
        val durSec = ((durMsLong + 500L) / 1000L).toInt().coerceAtLeast(1)
        synchronized(playbackLock) {
            val s = _state.value
            val target = s.catalog.firstOrNull { it.id == itemId && it.type == MediaType.AUDIO }
                ?: s.currentItem?.takeIf { it.id == itemId && it.type == MediaType.AUDIO }
                ?: return
            val isActive = s.activeVideoOverlayId == null && s.currentAudioId == itemId
            val needsCatalogUpdate = target.durationSeconds <= 0 || target.durationSeconds != durSec
            val needsActiveDurUpdate = isActive && s.activeDurationMs != durMsLong
            if (!needsCatalogUpdate && !needsActiveDurUpdate) return
            val updated = if (needsCatalogUpdate) {
                target.copy(
                    durationSeconds = durSec,
                    duration = com.example.model.formatDurationSeconds(durSec),
                )
            } else {
                target
            }
            _state.update { state ->
                state.copy(
                    activeDurationMs = if (state.activeVideoOverlayId == null && state.currentAudioId == itemId) {
                        durMsLong
                    } else {
                        state.activeDurationMs
                    },
                    currentItem = if (needsCatalogUpdate && state.currentItem?.id == itemId) updated else state.currentItem,
                    catalog = if (needsCatalogUpdate) {
                        state.catalog.map { if (it.id == itemId) updated else it }
                    } else {
                        state.catalog
                    },
                )
            }
        }
    }

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            var lastSampleTickElapsedMs = SystemClock.elapsedRealtime()
            var lastSampleTrackId = ""
            var lastSampleSeekSeq = -1L
            while (true) {
                val speed = _state.value.playbackSpeed.coerceIn(0.25f, 3.0f)
                val stepMs = 250L
                delay(stepMs)
                val nowElapsedMs = SystemClock.elapsedRealtime()
                val s = _state.value
                if (!s.isPlaying) break
                val active = s.activeMediaItem ?: break

                // Real audio player (PCM DSP primary or MediaPlayer fallback) drives authoritative elapsed position
                if (active.type == MediaType.AUDIO && !active.storageUri.isNullOrBlank()) {
                    lastSampleTrackId = ""
                    lastSampleSeekSeq = -1L
                    lastSampleTickElapsedMs = nowElapsedMs
                    var activePcm = pcmAudioPlayer?.takeIf { pcmAudioUri == active.storageUri }
                    var mp = mediaPlayer?.takeIf { mediaPlayerUri == active.storageUri }
                    if ((activePcm == null && mp == null) ||
                        (activePcm != null && !activePcm.isAlive && !activePcm.isReleased &&
                            !activePcm.isCompleted && !activePcm.isErrored && mp == null)
                    ) {
                        synchronized(playbackLock) {
                            val latest = _state.value
                            val latestActive = latest.activeMediaItem
                            val curPcm = pcmAudioPlayer
                            if (latest.isPlaying &&
                                latestActive?.id == active.id &&
                                !latestActive.storageUri.isNullOrBlank() &&
                                ((curPcm == null && mediaPlayer == null) ||
                                    (curPcm != null && !curPcm.isAlive && !curPcm.isReleased &&
                                        !curPcm.isCompleted && !curPcm.isErrored && mediaPlayer == null))
                            ) {
                                prepareAndPlayRealAudio(latestActive, latest.positionMs, startPaused = false)
                            }
                            activePcm = pcmAudioPlayer?.takeIf { pcmAudioUri == active.storageUri }
                            mp = mediaPlayer?.takeIf { mediaPlayerUri == active.storageUri }
                        }
                    }
                    val rawPosMs = when {
                        activePcm != null &&
                            activePcm.isPrepared &&
                            !activePcm.isReleased &&
                            !activePcm.isErrored &&
                            !activePcm.isCompleted -> activePcm.currentPositionMs.toLong()
                        mediaPlayerPrepared && mp != null -> try {
                            mp.currentPosition.toLong()
                        } catch (_: Throwable) {
                            null
                        }
                        else -> null
                    } ?: continue
                    val maxDurMs = if (s.activeDurationMs > 0L && s.activeMediaItem?.id == active.id) {
                        s.activeDurationMs
                    } else {
                        active.durationSeconds.coerceAtLeast(0).toLong() * 1000L
                    }
                    val posMs = if (maxDurMs > 0L) rawPosMs.coerceIn(0L, maxDurMs) else rawPosMs.coerceAtLeast(0L)
                    val posSec = (posMs / 1000L).toInt()
                    val latestFast = _state.value
                    if (latestFast.isPlaying &&
                        latestFast.activeVideoOverlayId == s.activeVideoOverlayId &&
                        latestFast.currentAudioId == s.currentAudioId &&
                        latestFast.seekRequestSeq == s.seekRequestSeq &&
                        posSec == latestFast.positionSeconds &&
                        kotlin.math.abs(posMs - latestFast.positionMs) < 1_000L
                    ) {
                        savedAudioPositionMs = posMs
                        continue
                    }
                    var shouldPersist = false
                    synchronized(playbackLock) {
                        val latest = _state.value
                        if (!latest.isPlaying ||
                            latest.activeVideoOverlayId != s.activeVideoOverlayId ||
                            latest.currentAudioId != s.currentAudioId ||
                            latest.seekRequestSeq != s.seekRequestSeq
                        ) {
                            return@synchronized
                        }
                        savedAudioPositionMs = posMs
                        if (posSec != latest.positionSeconds || kotlin.math.abs(posMs - latest.positionMs) >= 1_000L) {
                            _state.update { it.copy(positionMs = posMs, positionSeconds = posSec) }
                            if (kotlin.math.abs(posSec - lastPersistPositionSeconds) >= 30) {
                                shouldPersist = true
                            }
                        }
                    }
                    if (shouldPersist) {
                        persistSession(synchronous = false)
                    }
                    continue
                }

                // Real video files report progress via VideoPlayerScreen callback
                if (active.type == MediaType.VIDEO && !active.storageUri.isNullOrBlank()) {
                    lastSampleTrackId = ""
                    lastSampleSeekSeq = -1L
                    lastSampleTickElapsedMs = nowElapsedMs
                    continue
                }

                val durationSec = active.durationSeconds
                if (durationSec <= 0) {
                    lastSampleTickElapsedMs = nowElapsedMs
                    continue
                }
                val durationMs = durationSec.toLong() * 1000L
                val isFreshAnchor = active.id != lastSampleTrackId || s.seekRequestSeq != lastSampleSeekSeq
                if (isFreshAnchor) {
                    lastSampleTrackId = active.id
                    lastSampleSeekSeq = s.seekRequestSeq
                    lastSampleTickElapsedMs = nowElapsedMs
                    continue
                }
                val elapsedDeltaMs = (nowElapsedMs - lastSampleTickElapsedMs).coerceIn(0L, 2_000L)
                lastSampleTickElapsedMs = nowElapsedMs
                val advancedMs = (elapsedDeltaMs * s.playbackSpeed.coerceIn(0.25f, 3.0f)).toLong()
                if (advancedMs <= 0L) continue
                val nextPosMs = (s.positionMs + advancedMs).coerceAtMost(durationMs)
                if (nextPosMs < durationMs) {
                    val nextPosSec = (nextPosMs / 1000L).toInt()
                    var shouldPersist = false
                    synchronized(playbackLock) {
                        val latest = _state.value
                        if (!latest.isPlaying ||
                            latest.activeVideoOverlayId != s.activeVideoOverlayId ||
                            latest.currentAudioId != s.currentAudioId ||
                            latest.seekRequestSeq != s.seekRequestSeq
                        ) {
                            return@synchronized
                        }
                        if (latest.activeVideoOverlayId == null) {
                            savedAudioPositionMs = nextPosMs
                        }
                        _state.update { it.copy(positionSeconds = nextPosSec, positionMs = nextPosMs) }
                        if (kotlin.math.abs(nextPosSec - lastPersistPositionSeconds) >= 30) {
                            shouldPersist = true
                        }
                    }
                    if (shouldPersist) {
                        persistSession(synchronous = false)
                    }
                } else if (s.activeVideoOverlayId != null) {
                    clearVideoResumePosition(s.activeVideoOverlayId)
                    pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
                    seekTo(0)
                    break
                } else {
                    handleAudioTrackCompleted()
                    if (!_state.value.isPlaying) break
                }
            }
        }
    }

    private fun stopEngineAndTicker(keepWarm: Boolean = true) {
        tickerJob?.cancel()
        tickerJob = null
        if (keepWarm) {
            audioEngineInstance?.setPlaying(false)
        } else {
            audioEngineInstance?.stopAndReset()
        }
    }

    internal fun persistSession(synchronous: Boolean = true, flushToDisk: Boolean = true) {
        val ctx = appContext ?: return
        val s = _state.value
        val audioPosMsToSave = if (s.activeVideoOverlayId == null) s.positionMs else savedAudioPositionMs
        val audioPosSecToSave = (audioPosMsToSave / 1000L).toInt().coerceAtLeast(0)
        lastPersistPositionSeconds = audioPosSecToSave
        val videoResumeSnapshot = synchronized(videoResumePositionsMs) {
            val cached = lastPersistedVideoMap
            if (cached != null && cached == videoResumePositionsMs) {
                cached
            } else {
                LinkedHashMap(videoResumePositionsMs)
            }
        }
        val catalogSnapshot = s.catalog
        val currentItemSnapshot = s.currentItem
        val currentAudioIdSnapshot = s.currentAudioId
        val queueIdsSnapshot = s.queueIds
        val shuffledQueueIdsSnapshot = s.shuffledQueueIds
        val shuffleEnabledSnapshot = s.shuffleEnabled
        val repeatModeSnapshot = s.repeatMode
        val playbackDirectionSnapshot = s.playbackDirection
        val cycleStartIdSnapshot = s.cycleStartId
        val playbackSpeedSnapshot = s.playbackSpeed
        val activeVideoOverlayIdSnapshot = s.activeVideoOverlayId
        val isSessionStoppedSnapshot = s.isSessionStopped
        val pauseReasonSnapshot = s.pauseReason

        val seq = synchronized(persistWriteLock) { ++persistSeq }
        val writeTask = {
            synchronized(persistWriteLock) {
                if (seq < latestPersistedSeq) return@synchronized
                latestPersistedSeq = seq
                val audioItemToPersist = catalogSnapshot.firstOrNull {
                    it.id == currentAudioIdSnapshot && it.type == MediaType.AUDIO
                } ?: currentItemSnapshot?.takeIf { it.type == MediaType.AUDIO }
                val queueIdsStr = if (queueIdsSnapshot == lastPersistedQueueIdsList) {
                    lastPersistedQueueIdsStr
                } else {
                    queueIdsSnapshot.joinToString(",").also {
                        lastPersistedQueueIdsList = queueIdsSnapshot
                        lastPersistedQueueIdsStr = it
                    }
                }
                val shuffledIdsStr = if (shuffledQueueIdsSnapshot == lastPersistedShuffledIdsList) {
                    lastPersistedShuffledIdsStr
                } else {
                    shuffledQueueIdsSnapshot.joinToString(",").also {
                        lastPersistedShuffledIdsList = shuffledQueueIdsSnapshot
                        lastPersistedShuffledIdsStr = it
                    }
                }
                val queueCacheKey = "$currentAudioIdSnapshot|${audioItemToPersist?.storageUri.orEmpty()}|${audioItemToPersist?.title.orEmpty()}|${audioItemToPersist?.durationSeconds ?: 0}|$queueIdsStr"
                val (itemJsonToSave, queueJsonToSave) = if (queueCacheKey == lastPersistedCatalogKey &&
                    (lastPersistedItemJson.isNotEmpty() || audioItemToPersist == null)
                ) {
                    lastPersistedItemJson to lastPersistedQueueJson
                } else {
                    val itemStr = audioItemToPersist?.let { encodeMediaItem(it).toString() }.orEmpty()
                    val byId = catalogSnapshot.associateBy { it.id }
                    val audioItemsInQueue = queueIdsSnapshot.asSequence()
                        .mapNotNull { byId[it] }
                        .filter { it.type == MediaType.AUDIO }
                        .toList()
                    val persistedSlice = if (audioItemsInQueue.size <= MAX_PERSISTED_QUEUE_ITEMS) {
                        audioItemsInQueue
                    } else {
                        val anchorIdx = audioItemsInQueue.indexOfFirst { it.id == currentAudioIdSnapshot }
                        if (anchorIdx < 0) {
                            audioItemsInQueue.take(MAX_PERSISTED_QUEUE_ITEMS)
                        } else {
                            val half = MAX_PERSISTED_QUEUE_ITEMS / 2
                            val start = (anchorIdx - half).coerceIn(0, audioItemsInQueue.size - MAX_PERSISTED_QUEUE_ITEMS)
                            audioItemsInQueue.subList(start, start + MAX_PERSISTED_QUEUE_ITEMS)
                        }
                    }
                    val queueArr = JSONArray()
                    persistedSlice.forEach { queueArr.put(encodeMediaItem(it)) }
                    val queueStr = queueArr.toString()
                    lastPersistedCatalogKey = queueCacheKey
                    lastPersistedItemJson = itemStr
                    lastPersistedQueueJson = queueStr
                    itemStr to queueStr
                }
                val videoMapJson = if (videoResumeSnapshot === lastPersistedVideoMap) {
                    lastPersistedVideoMapJson
                } else {
                    JSONObject().apply {
                        for (entry in videoResumeSnapshot.entries) {
                            put(entry.key, entry.value)
                        }
                    }.toString().also {
                        lastPersistedVideoMap = videoResumeSnapshot
                        lastPersistedVideoMapJson = it
                    }
                }
                val editor = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(KEY_CURRENT_AUDIO_ID, currentAudioIdSnapshot)
                    .putInt(KEY_POSITION_SECONDS, audioPosSecToSave)
                    .putLong(KEY_POSITION_MS, audioPosMsToSave)
                    .putString(KEY_QUEUE_IDS, queueIdsStr)
                    .putString(KEY_SHUFFLED_QUEUE_IDS, shuffledIdsStr)
                    .putBoolean(KEY_SHUFFLE, shuffleEnabledSnapshot)
                    .putString(KEY_REPEAT, repeatModeSnapshot.name)
                    .putString(KEY_PLAYBACK_DIRECTION, playbackDirectionSnapshot.name)
                    .putString(KEY_CYCLE_START_ID, cycleStartIdSnapshot)
                    .putFloat(KEY_SPEED, playbackSpeedSnapshot)
                    .putString(KEY_VIDEO_RESUME_MAP, videoMapJson)
                    .putString(KEY_LAST_VIDEO_ID, activeVideoOverlayIdSnapshot.orEmpty())
                    .putBoolean(KEY_IS_SESSION_STOPPED, isSessionStoppedSnapshot)
                    .putString(KEY_PAUSE_REASON, pauseReasonSnapshot.name)
                    .putString(KEY_CURRENT_AUDIO_ITEM_JSON, itemJsonToSave)
                    .putString(KEY_QUEUE_ITEMS_JSON, queueJsonToSave)
                if (synchronous && flushToDisk) {
                    editor.commit()
                } else {
                    editor.apply()
                }
            }
        }
        if (synchronous) {
            writeTask()
        } else {
            persistExecutor.execute { runCatching { writeTask() } }
        }
    }

    private fun encodeMediaItem(item: MediaItem): JSONObject = JSONObject().apply {
        put("id", item.id)
        put("title", item.title)
        put("date", item.date)
        put("fileSize", item.fileSize)
        put("sizeBytesMb", item.sizeBytesMb.toDouble())
        put("format", item.format)
        put("duration", item.duration)
        put("durationSeconds", item.durationSeconds)
        put("type", item.type.name)
        put("thumbnailRes", item.thumbnailRes)
        put("isFavorite", item.isFavorite)
        put("folder", item.folder)
        put("artistOrChannel", item.artistOrChannel)
        put("storageUri", item.storageUri.orEmpty())
        put("mimeType", item.mimeType.orEmpty())
    }

    private fun decodeMediaItem(obj: JSONObject): MediaItem? {
        val id = obj.optString("id", "")
        if (id.isBlank()) return null
        val type = runCatching { MediaType.valueOf(obj.optString("type", MediaType.AUDIO.name)) }
            .getOrDefault(MediaType.AUDIO)
        val uri = obj.optString("storageUri", "").ifBlank { null }
        val mime = obj.optString("mimeType", "").ifBlank { null }
        return MediaItem(
            id = id,
            title = obj.optString("title", "Audio"),
            date = obj.optString("date", ""),
            fileSize = obj.optString("fileSize", "Unavailable"),
            sizeBytesMb = obj.optDouble("sizeBytesMb", 0.0).toFloat(),
            format = obj.optString("format", "Audio"),
            duration = obj.optString("duration", "00:00"),
            durationSeconds = obj.optInt("durationSeconds", 0).coerceAtLeast(0),
            type = type,
            thumbnailRes = obj.optInt("thumbnailRes", 0),
            isFavorite = obj.optBoolean("isFavorite", false),
            folder = obj.optString("folder", "Media"),
            artistOrChannel = obj.optString("artistOrChannel", "Unknown"),
            storageUri = uri,
            mimeType = mime,
        )
    }

    private data class PersistedSession(
        val currentAudioId: String,
        val positionMs: Long,
        val queueIds: List<String>,
        val shuffledQueueIds: List<String>,
        val shuffleEnabled: Boolean,
        val repeatMode: RepeatMode,
        val playbackDirection: PlaybackDirection,
        val cycleStartId: String,
        val playbackSpeed: Float,
        val videoResumeMap: Map<String, Long>,
        val isSessionStopped: Boolean,
        val pauseReason: PauseReason,
        val currentItem: MediaItem?,
        val queueItems: List<MediaItem>,
    )

    private fun loadPersistedSession(ctx: Context): PersistedSession {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val audioId = prefs.getString(KEY_CURRENT_AUDIO_ID, "").orEmpty()
        val legacyPosSec = prefs.getInt(KEY_POSITION_SECONDS, 0).coerceAtLeast(0)
        val posMs = if (prefs.contains(KEY_POSITION_MS)) {
            prefs.getLong(KEY_POSITION_MS, legacyPosSec.toLong() * 1000L).coerceAtLeast(0L)
        } else {
            legacyPosSec.toLong() * 1000L
        }
        val queueRaw = prefs.getString(KEY_QUEUE_IDS, null)
        val queue = if (queueRaw.isNullOrBlank()) {
            emptyList()
        } else {
            queueRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        }
        val shuffledRaw = prefs.getString(KEY_SHUFFLED_QUEUE_IDS, null)
        val shuffledQueue = if (shuffledRaw.isNullOrBlank()) {
            emptyList()
        } else {
            shuffledRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        }
        val shuffle = prefs.getBoolean(KEY_SHUFFLE, false)
        val rawRepeat = runCatching {
            RepeatMode.valueOf(prefs.getString(KEY_REPEAT, RepeatMode.OFF.name) ?: RepeatMode.OFF.name)
        }.getOrDefault(RepeatMode.OFF)
        val repeat = if (rawRepeat == RepeatMode.ALL) RepeatMode.OFF else rawRepeat
        val direction = runCatching {
            PlaybackDirection.valueOf(
                prefs.getString(KEY_PLAYBACK_DIRECTION, PlaybackDirection.FORWARD.name)
                    ?: PlaybackDirection.FORWARD.name,
            )
        }.getOrDefault(PlaybackDirection.FORWARD)
        val cycleStartId = prefs.getString(KEY_CYCLE_START_ID, "").orEmpty()
        val speed = prefs.getFloat(KEY_SPEED, 1.0f).coerceIn(0.25f, 3.0f)
        val isSessionStopped = prefs.getBoolean(KEY_IS_SESSION_STOPPED, true)
        val pauseReason = runCatching {
            PauseReason.valueOf(prefs.getString(KEY_PAUSE_REASON, PauseReason.STOPPED.name) ?: PauseReason.STOPPED.name)
        }.getOrDefault(PauseReason.STOPPED)
        val currentItem = prefs.getString(KEY_CURRENT_AUDIO_ITEM_JSON, null)?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { decodeMediaItem(JSONObject(raw)) }.getOrNull()
        }
        val queueItems = buildList {
            val rawQueueItems = prefs.getString(KEY_QUEUE_ITEMS_JSON, null)
            if (!rawQueueItems.isNullOrBlank()) {
                runCatching {
                    val arr = JSONArray(rawQueueItems)
                    for (i in 0 until arr.length()) {
                        val decoded = decodeMediaItem(arr.getJSONObject(i))
                        if (decoded != null) add(decoded)
                    }
                }
            }
        }
        val videoMap = LinkedHashMap<String, Long>()
        val rawMap = prefs.getString(KEY_VIDEO_RESUME_MAP, null)
        if (!rawMap.isNullOrBlank()) {
            runCatching {
                val obj = JSONObject(rawMap)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = obj.optLong(key, 0L)
                    if (key.isNotBlank() && value >= VIDEO_RESUME_MIN_MS) {
                        videoMap[key] = value
                    }
                }
            }
        }
        return PersistedSession(
            currentAudioId = audioId,
            positionMs = posMs,
            queueIds = queue,
            shuffledQueueIds = shuffledQueue,
            shuffleEnabled = shuffle,
            repeatMode = repeat,
            playbackDirection = direction,
            cycleStartId = cycleStartId,
            playbackSpeed = speed,
            videoResumeMap = videoMap,
            isSessionStopped = isSessionStopped,
            pauseReason = pauseReason,
            currentItem = currentItem,
            queueItems = queueItems,
        )
    }

    internal val hasFocusForTesting: Boolean
        get() = hasAudioFocus

    internal val isResumeOnFocusGainForTesting: Boolean
        get() = resumeOnFocusGain

    internal val isPcmPlayerAttachedForTesting: Boolean
        get() = pcmAudioPlayer != null

    /**
     * Resets singleton state strictly for isolated JVM unit tests.
     */
    internal fun resetForTesting(context: Context, clearPersistedPrefs: Boolean = true) {
        synchronized(playbackLock) {
            externalVideoAudioSink = null
            releaseRealAudioPlayers()
            stopEngineAndTicker(keepWarm = false)
            abandonAudioFocus()
            controllerEpoch += 1L
            isInitialized = false
            isServiceRunning = false
            pendingCatalogHydration = false
            resumeOnFocusGain = false
            hasAudioFocus = false
            hasDelayedFocusRequest = false
            synchronized(videoResumePositionsMs) {
                videoResumePositionsMs.clear()
            }
            lastVideoPersistId = ""
            lastVideoPersistMs = 0L
            lastLiveVideoId = null
            lastLiveVideoPositionMs = 0L
            savedAudioPositionMs = 0L
            lastPersistPositionSeconds = -1
            lastPersistedCatalogKey = ""
            lastPersistedItemJson = ""
            lastPersistedQueueJson = ""
            lastPersistedQueueIdsList = null
            lastPersistedQueueIdsStr = ""
            lastPersistedShuffledIdsList = null
            lastPersistedShuffledIdsStr = ""
            lastPersistedVideoMap = null
            lastPersistedVideoMapJson = "{}"
            PlayFiMediaSessionHost.releaseForTesting()
            mainHandler.removeCallbacks(routeSettleRunnable)
            val prevCtx = appContext
            if (outputBroadcastReceiverRegistered && prevCtx != null) {
                runCatching { prevCtx.unregisterReceiver(audioOutputReceiver) }
            }
            outputBroadcastReceiverRegistered = false
            appContext = context.applicationContext
            val oldAm = audioManager
            if (audioDeviceCallbackRegistered && oldAm != null) {
                runCatching { oldAm.unregisterAudioDeviceCallback(audioDeviceCallback) }
            }
            audioDeviceCallbackRegistered = false
            audioManager = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (clearPersistedPrefs) {
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
            }
            _state.value = PlaybackSnapshot()
            synchronized(destinationConfigsLock) {
                activeAudioFxDestination = AudioFxDestination.AUDIO
                destinationConfigs.clear()
            }
            _audioFxConfig.value = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
            lastAppliedLiveDspConfig = null
            _activeOutputRoute.value = AudioOutputRoute.UNKNOWN
            _headphonesConnected.value = false
            _inbuiltSpeakerActive.value = false
            _outputRouteChangeSeq.value = 0L
            audioEngineInstance?.setHeadphonesConnected(false)
            audioEngineInstance?.setDucking(false)
        }
    }
}
