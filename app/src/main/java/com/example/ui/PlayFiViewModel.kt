package com.example.ui

import android.app.Application
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.audio.AdjustPosition
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxElement
import com.example.audio.AudioFxPreset
import com.example.audio.AudioFxRepository
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.EqualizerState
import com.example.audio.ReverbState
import com.example.data.AudioLibraryRepository
import com.example.data.DeleteFileResult
import com.example.data.DeviceMediaScanner
import com.example.data.MediaMetadataHelper
import com.example.data.VideoLibraryRepository
import com.example.service.PlayFiPlaybackController
import com.example.model.AudioLibraryState
import com.example.model.AudioLibraryTab
import com.example.model.AudioPlaylist
import com.example.model.CastDevice
import com.example.model.LibraryFilter
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.PlayFiTab
import com.example.model.PlayFiUiState
import com.example.model.PlaybackDirection
import com.example.model.RepeatMode
import com.example.model.SortOption
import com.example.model.VideoColorAdjustState
import com.example.model.VideoLibraryState
import com.example.model.VideoLibraryTab
import com.example.model.VideoPlaylist
import com.example.model.VideoSizeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class PlayFiViewModel(application: Application) : AndroidViewModel(application) {

    private val audioFxRepository = AudioFxRepository(application.applicationContext)
    private val videoLibraryRepository = VideoLibraryRepository(application.applicationContext)
    private val audioLibraryRepository = AudioLibraryRepository(application.applicationContext)

    private val _uiState = MutableStateFlow(loadInitialState())
    val uiState: StateFlow<PlayFiUiState> = _uiState.asStateFlow()

    private var previousAudioFxDestination: AudioFxDestination? = null
    private var videoPlaybackDirection: PlaybackDirection = PlaybackDirection.FORWARD
    private val enrichedAudioMetadataKeys = ConcurrentHashMap.newKeySet<String>()
    private var mediaStoreRefreshJob: Job? = null
    private var openMediaProbeJob: Job? = null
    private var saveAudioFxJob: Job? = null
    private val audioFxSaveLock = Any()
    private val audioFxWriteLock = Any()
    private val audioFxSaveRevisions = java.util.EnumMap<AudioFxDestination, Long>(AudioFxDestination::class.java)
    private val pendingAudioFxSaves = java.util.EnumMap<AudioFxDestination, Pair<Long, AudioFxConfig>>(AudioFxDestination::class.java)
    private var lastCatalogSyncState: PlayFiUiState? = null
    @Volatile
    private var isAppInBackground: Boolean = false
    @Volatile
    private var pendingStorageRefreshOnForeground: Boolean = false
    private val mediaStoreObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            scheduleStorageRefresh()
        }
    }

    init {
        val initial = _uiState.value
        PlayFiPlaybackController.ensureInitialized(
            context = application.applicationContext,
            initialCatalog = initial.mediaItems,
            preloadedDestinationConfigs = initial.destinationConfigs,
            preloadedActiveDestination = initial.activeAudioFxDestination,
        )
        val initialRoute = PlayFiPlaybackController.activeOutputRoute.value
        val initialDest = when {
            initialRoute == AudioOutputRoute.INBUILT_SPEAKER &&
                initial.activeAudioFxDestination == AudioFxDestination.AUDIO -> AudioFxDestination.SPEAKER
            initialRoute == AudioOutputRoute.WIRED_OR_USB &&
                initial.activeAudioFxDestination == AudioFxDestination.SPEAKER -> AudioFxDestination.AUDIO
            else -> initial.activeAudioFxDestination
        }
        val initialAudioFxCfg = initial.destinationConfigs[initialDest]
            ?: BuiltInPresets.defaultConfigFor(initialDest)
        initial.destinationConfigs.forEach { (dest, cfg) ->
            PlayFiPlaybackController.updateDestinationConfig(dest, cfg)
        }
        if (PlayFiPlaybackController.audioFxConfig.value != initialAudioFxCfg) {
            PlayFiPlaybackController.applyAudioFxConfig(initialDest, initialAudioFxCfg)
        }
        // Reconnect UI state immediately to any active background playback session
        val snap = PlayFiPlaybackController.state.value
        _uiState.update { state ->
            state.copy(
                currentAudioId = snap.currentAudioId,
                activeVideoOverlayId = snap.activeVideoOverlayId,
                activeAudioFxDestination = initialDest,
                activeOutputRoute = initialRoute,
                isPlaying = snap.isPlaying,
                positionSeconds = snap.positionSeconds,
                queueIds = snap.queueIds,
                shuffleEnabled = snap.shuffleEnabled,
                repeatMode = snap.repeatMode,
                playbackDirection = snap.playbackDirection,
                playbackSpeed = snap.playbackSpeed,
            )
        }
        val initControllerEpoch = PlayFiPlaybackController.controllerEpoch
        var lastObservedRoute = initialRoute
        viewModelScope.launch {
            PlayFiPlaybackController.activeOutputRoute.collect { route ->
                if (PlayFiPlaybackController.controllerEpoch != initControllerEpoch) {
                    coroutineContext[Job]?.cancel()
                    return@collect
                }
                if (route == lastObservedRoute) return@collect
                lastObservedRoute = route
                _uiState.update { it.copy(activeOutputRoute = route) }
                val current = _uiState.value
                if (current.activeVideoOverlayId != null || current.activeAudioFxDestination == AudioFxDestination.VIDEO) {
                    return@collect
                }
                when (route) {
                    AudioOutputRoute.INBUILT_SPEAKER -> {
                        flushPendingAudioFxSave()
                        val speakerCfg = _uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]
                            ?: BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER)
                        audioFxRepository.saveActiveDestination(AudioFxDestination.SPEAKER)
                        PlayFiPlaybackController.applyAudioFxConfig(AudioFxDestination.SPEAKER, speakerCfg)
                        _uiState.update { it.copy(activeAudioFxDestination = AudioFxDestination.SPEAKER) }
                    }
                    AudioOutputRoute.WIRED_OR_USB -> {
                        if (current.activeAudioFxDestination == AudioFxDestination.SPEAKER) {
                            flushPendingAudioFxSave()
                            val audioCfg = _uiState.value.destinationConfigs[AudioFxDestination.AUDIO]
                                ?: BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
                            audioFxRepository.saveActiveDestination(AudioFxDestination.AUDIO)
                            PlayFiPlaybackController.applyAudioFxConfig(AudioFxDestination.AUDIO, audioCfg)
                            _uiState.update { it.copy(activeAudioFxDestination = AudioFxDestination.AUDIO) }
                        }
                    }
                    AudioOutputRoute.OTHER_EXTERNAL,
                    AudioOutputRoute.UNKNOWN -> Unit
                }
            }
        }
        viewModelScope.launch {
            PlayFiPlaybackController.state.collect { playback ->
                if (PlayFiPlaybackController.controllerEpoch != initControllerEpoch) {
                    coroutineContext[Job]?.cancel()
                    return@collect
                }
                val prevAudioId = _uiState.value.currentAudioId
                _uiState.update { state ->
                    if (
                        state.currentAudioId == playback.currentAudioId &&
                        state.activeVideoOverlayId == playback.activeVideoOverlayId &&
                        state.isPlaying == playback.isPlaying &&
                        state.positionSeconds == playback.positionSeconds &&
                        state.queueIds == playback.queueIds &&
                        state.shuffleEnabled == playback.shuffleEnabled &&
                        state.repeatMode == playback.repeatMode &&
                        state.playbackDirection == playback.playbackDirection &&
                        state.playbackSpeed == playback.playbackSpeed
                    ) {
                        state
                    } else {
                        state.copy(
                            currentAudioId = playback.currentAudioId,
                            activeVideoOverlayId = playback.activeVideoOverlayId,
                            isPlaying = playback.isPlaying,
                            positionSeconds = playback.positionSeconds,
                            queueIds = playback.queueIds,
                            shuffleEnabled = playback.shuffleEnabled,
                            repeatMode = playback.repeatMode,
                            playbackDirection = playback.playbackDirection,
                            playbackSpeed = playback.playbackSpeed,
                        )
                    }
                }
                if (playback.currentAudioId.isNotBlank() && playback.currentAudioId != prevAudioId) {
                    enrichAudioMetadataIfNeeded(playback.currentAudioId)
                }
            }
        }
        // Automatically fetch real device audios & videos when storage permission is granted
        if (_uiState.value.hasMediaPermission) {
            refreshDeviceMedia()
        }
        // Observe MediaStore changes so newly added/modified files appear in Recent & storage tabs automatically
        registerMediaStoreObservers()
        // Refresh previously granted external SD / SAF folders if still mounted & persisted
        refreshSavedExternalTrees()
    }

    private fun registerMediaStoreObservers() {
        val resolver = getApplication<Application>().contentResolver
        runCatching {
            resolver.registerContentObserver(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                true,
                mediaStoreObserver,
            )
            resolver.registerContentObserver(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                true,
                mediaStoreObserver,
            )
        }
    }

    private fun unregisterMediaStoreObservers() {
        runCatching {
            getApplication<Application>().contentResolver.unregisterContentObserver(mediaStoreObserver)
        }
    }

    private fun scheduleStorageRefresh(debounceMs: Long = 600L) {
        if (isAppInBackground) {
            pendingStorageRefreshOnForeground = true
            return
        }
        mediaStoreRefreshJob?.cancel()
        mediaStoreRefreshJob = viewModelScope.launch {
            delay(debounceMs)
            onStorageChanged()
        }
    }

    fun onStorageChanged() {
        val app = getApplication<Application>()
        val volumes = DeviceMediaScanner.detectRemovableVolumes(app)
        _uiState.update { state ->
            val validVolNames = volumes.map { it.volumeName.lowercase() }.toSet()
            state.copy(
                videoLibrary = state.videoLibrary.copy(
                    externalVolumes = volumes,
                    hasRemovableExternalVolume = volumes.isNotEmpty(),
                    selectedExternalVolumeName = state.videoLibrary.selectedExternalVolumeName
                        ?.takeIf { it.lowercase() in validVolNames },
                ),
                audioLibrary = state.audioLibrary.copy(
                    externalVolumes = volumes,
                    hasRemovableExternalVolume = volumes.isNotEmpty(),
                    selectedExternalVolumeName = state.audioLibrary.selectedExternalVolumeName
                        ?.takeIf { it.lowercase() in validVolNames },
                ),
            )
        }
        if (DeviceMediaScanner.hasAnyMediaPermission(app)) {
            refreshDeviceMedia()
        }
        refreshSavedExternalTrees()
    }

    private fun refreshSavedExternalTrees() {
        val savedExtUri = _uiState.value.videoLibrary.externalTreeUri
        val savedExtLabel = _uiState.value.videoLibrary.externalTreeLabel ?: "External Storage"
        if (!savedExtUri.isNullOrBlank()) {
            scanExternalTreeAsync(Uri.parse(savedExtUri), savedExtLabel)
        }
        val savedExtAudUri = _uiState.value.audioLibrary.externalTreeUri
        val savedExtAudLabel = _uiState.value.audioLibrary.externalTreeLabel ?: "External Storage"
        if (!savedExtAudUri.isNullOrBlank()) {
            scanExternalAudioTreeAsync(Uri.parse(savedExtAudUri), savedExtAudLabel)
        }
    }

    fun onMediaPermissionChanged() {
        val granted = DeviceMediaScanner.hasAnyMediaPermission(getApplication())
        _uiState.update { it.copy(hasMediaPermission = granted) }
        if (granted) {
            refreshDeviceMedia()
        }
    }

    fun refreshDeviceMedia() {
        val app = getApplication<Application>()
        val granted = DeviceMediaScanner.hasAnyMediaPermission(app)
        if (!granted) {
            _uiState.update { it.copy(hasMediaPermission = false, isScanningDeviceMedia = false) }
            return
        }
        _uiState.update { it.copy(hasMediaPermission = true, isScanningDeviceMedia = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val scan = DeviceMediaScanner.scanDeviceMedia(app)
            val savedFavs = videoLibraryRepository.loadFavoriteIds().orEmpty()
            val deletedIds = videoLibraryRepository.loadDeletedIds()
            val discovered = scan.allItems
                .filterNot { it.id in deletedIds }
                .map { item -> item.copy(isFavorite = item.id in savedFavs) }
            val audioIds = discovered.filter { it.type == MediaType.AUDIO }.map { it.id }
            val validVolNames = scan.removableVolumes.map { it.volumeName.lowercase() }.toSet()
            _uiState.update { state ->
                val controllerAudioId = PlayFiPlaybackController.state.value.currentAudioId
                val resolvedAudioId = when {
                    state.currentAudioId.isNotBlank() &&
                        discovered.any { it.id == state.currentAudioId && it.type == MediaType.AUDIO } -> state.currentAudioId
                    controllerAudioId.isNotBlank() &&
                        discovered.any { it.id == controllerAudioId && it.type == MediaType.AUDIO } -> controllerAudioId
                    state.audioLibrary.internalImportedAudios.any { it.id == state.currentAudioId } -> state.currentAudioId
                    state.audioLibrary.externalAudios.any { it.id == state.currentAudioId } -> state.currentAudioId
                    controllerAudioId.isNotBlank() -> controllerAudioId
                    else -> audioIds.firstOrNull().orEmpty()
                }
                val mergedQueue = if (state.queueIds.any { qid -> qid in audioIds }) {
                    state.queueIds.filter { qid -> qid in audioIds } +
                        audioIds.filterNot { it in state.queueIds }
                } else {
                    audioIds
                }
                state.copy(
                    mediaItems = discovered,
                    hasMediaPermission = true,
                    isScanningDeviceMedia = false,
                    currentAudioId = resolvedAudioId,
                    queueIds = mergedQueue,
                    videoLibrary = state.videoLibrary.copy(
                        externalVolumes = scan.removableVolumes,
                        hasRemovableExternalVolume = scan.removableVolumes.isNotEmpty(),
                        selectedExternalVolumeName = state.videoLibrary.selectedExternalVolumeName
                            ?.takeIf { it.lowercase() in validVolNames },
                    ),
                    audioLibrary = state.audioLibrary.copy(
                        externalVolumes = scan.removableVolumes,
                        hasRemovableExternalVolume = scan.removableVolumes.isNotEmpty(),
                        selectedExternalVolumeName = state.audioLibrary.selectedExternalVolumeName
                            ?.takeIf { it.lowercase() in validVolNames },
                    ),
                )
            }
            val latest = _uiState.value
            PlayFiPlaybackController.updateCatalog(latest.allPlayableAudios + latest.allPlayableVideos)
            if (PlayFiPlaybackController.state.value.queueIds.isEmpty() && latest.queueIds.isNotEmpty()) {
                PlayFiPlaybackController.setQueue(latest.queueIds)
            }
            if (latest.currentAudioId.isNotBlank()) {
                enrichAudioMetadataIfNeeded(latest.currentAudioId)
            }
        }
    }

    fun openAudioPlayerFromNotification() {
        _uiState.update { it.copy(currentTab = PlayFiTab.AUDIO_PLAYER, activeVideoOverlayId = null) }
        val activeId = _uiState.value.currentAudioId
        if (activeId.isNotBlank()) {
            enrichAudioMetadataIfNeeded(activeId)
        }
    }

    private fun enrichAudioMetadataIfNeeded(audioId: String) {
        if (audioId.isBlank()) return
        val target = _uiState.value.allPlayableAudios.firstOrNull { it.id == audioId } ?: return
        if (!MediaMetadataHelper.audioNeedsMetadataEnrichment(target)) return
        val uri = target.storageUri ?: return
        val cacheKey = "$audioId|$uri"
        if (!enrichedAudioMetadataKeys.add(cacheKey)) return
        viewModelScope.launch(Dispatchers.IO) {
            val enriched = MediaMetadataHelper.enrichAudioItem(getApplication(), target)
            if (enriched == target) return@launch
            _uiState.update { state ->
                val updatedMedia = state.mediaItems.map { item ->
                    if (item.id == audioId && item.storageUri == uri) enriched else item
                }
                val updatedInternalImported = state.audioLibrary.internalImportedAudios.map { item ->
                    if (item.id == audioId && item.storageUri == uri) enriched else item
                }
                val updatedExternal = state.audioLibrary.externalAudios.map { item ->
                    if (item.id == audioId && item.storageUri == uri) enriched else item
                }
                state.copy(
                    mediaItems = updatedMedia,
                    audioLibrary = state.audioLibrary.copy(
                        internalImportedAudios = updatedInternalImported,
                        externalAudios = updatedExternal,
                    ),
                )
            }
            val latest = _uiState.value
            PlayFiPlaybackController.updateCatalog(latest.allPlayableAudios + latest.allPlayableVideos)
        }
    }

    private fun loadInitialState(): PlayFiUiState {
        val activeDest = audioFxRepository.loadActiveDestination()
        val destConfigs = AudioFxDestination.entries.associateWith { dest ->
            audioFxRepository.loadConfig(dest)
        }
        val customDefaultDests = audioFxRepository.loadCustomDefaultDestinations()
        val customPresets = audioFxRepository.loadCustomPresets()
        val (extUri, extLabel) = videoLibraryRepository.loadExternalTreeUri()
        val (extAudUri, extAudLabel) = audioLibraryRepository.loadExternalTreeUri()
        val hasPerm = DeviceMediaScanner.hasAnyMediaPermission(getApplication())
        return PlayFiUiState(
            currentTab = PlayFiTab.HOME,
            mediaItems = emptyList(),
            hasMediaPermission = hasPerm,
            isScanningDeviceMedia = hasPerm,
            currentAudioId = "",
            isPlaying = false,
            positionSeconds = 0,
            queueIds = emptyList(),
            activeAudioFxDestination = activeDest,
            destinationConfigs = destConfigs,
            customDefaultDestinations = customDefaultDests,
            customPresets = customPresets,
            videoLibrary = VideoLibraryState(
                recentAccessOrder = videoLibraryRepository.loadRecentOrder(),
                playlists = videoLibraryRepository.loadPlaylists(),
                externalTreeUri = extUri,
                externalTreeLabel = extLabel,
                hasRemovableExternalVolume = videoLibraryRepository.hasRemovableExternalVolume(),
            ),
            audioLibrary = AudioLibraryState(
                recentAccessOrder = audioLibraryRepository.loadRecentOrder(),
                playlists = audioLibraryRepository.loadPlaylists(),
                externalTreeUri = extAudUri,
                externalTreeLabel = extAudLabel,
                hasRemovableExternalVolume = audioLibraryRepository.hasRemovableExternalVolume(),
            ),
        )
    }

    fun selectTab(tab: PlayFiTab) {
        _uiState.update { state ->
            state.copy(
                currentTab = tab,
                activeVideoOverlayId = if (state.isVideoMinimizedInApp) state.activeVideoOverlayId else null,
            )
        }
    }

    fun openMedia(item: MediaItem) {
        if (item.type == MediaType.VIDEO) {
            videoPlaybackDirection = PlaybackDirection.FORWARD
        }
        openMediaInternal(item, queueIdsOverride = null)
    }

    fun openMediaWithQueue(item: MediaItem, orderedQueueIds: List<String>) {
        if (item.type == MediaType.VIDEO) {
            videoPlaybackDirection = PlaybackDirection.FORWARD
        }
        val cleaned = orderedQueueIds.filter { it.isNotBlank() }.distinct()
        openMediaInternal(item, queueIdsOverride = cleaned.ifEmpty { null })
    }

    private fun syncCatalogIfChanged(state: PlayFiUiState) {
        val prev = lastCatalogSyncState
        if (prev != null &&
            prev.mediaItems === state.mediaItems &&
            prev.sortOption == state.sortOption &&
            prev.audioLibrary.internalImportedAudios === state.audioLibrary.internalImportedAudios &&
            prev.audioLibrary.externalAudios === state.audioLibrary.externalAudios &&
            prev.videoLibrary.internalImportedVideos === state.videoLibrary.internalImportedVideos &&
            prev.videoLibrary.externalVideos === state.videoLibrary.externalVideos
        ) {
            return
        }
        val catalog = state.allPlayableAudios + state.allPlayableVideos
        if (catalog.isNotEmpty()) {
            lastCatalogSyncState = state
            PlayFiPlaybackController.updateCatalog(catalog)
        }
    }

    private fun openMediaInternal(
        item: MediaItem,
        queueIdsOverride: List<String>?,
        resumeVideoIfSaved: Boolean = true,
    ) {
        openMediaProbeJob?.cancel()
        val storageUri = item.storageUri
        if (storageUri != null) {
            openMediaProbeJob = viewModelScope.launch {
                val check = withContext(Dispatchers.IO) {
                    MediaMetadataHelper.probePlayability(getApplication(), storageUri)
                }
                if (!check.isPlayable) {
                    _uiState.update {
                        it.copy(
                            statusMessage = "Unable to play \"${item.title}\": ${check.reason ?: "unsupported or corrupted file"}",
                        )
                    }
                    return@launch
                }
                startOpenedMediaPlayback(item, queueIdsOverride, resumeVideoIfSaved)
            }
            return
        }
        startOpenedMediaPlayback(item, queueIdsOverride, resumeVideoIfSaved)
    }

    private fun startOpenedMediaPlayback(
        item: MediaItem,
        queueIdsOverride: List<String>?,
        resumeVideoIfSaved: Boolean,
    ) {
        if (item.type == MediaType.VIDEO) {
            val currentState = _uiState.value
            // Re-opening the already active minimized video should simply expand it without restarting
            if (currentState.activeVideoOverlayId == item.id && currentState.isVideoMinimizedInApp) {
                expandVideoFromFloatingPlayer()
                return
            }
            flushPendingAudioFxSave()
            PlayFiPlaybackController.refreshHeadphonesConnected()
            val freshRoute = PlayFiPlaybackController.activeOutputRoute.value
            val currentDest = currentState.activeAudioFxDestination
            if (currentDest != AudioFxDestination.VIDEO && previousAudioFxDestination == null) {
                previousAudioFxDestination = currentDest
            }
            val videoCfg = _uiState.value.destinationConfigs[AudioFxDestination.VIDEO]
                ?: BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)
            if (freshRoute == AudioOutputRoute.INBUILT_SPEAKER) {
                val speakerCfg = _uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]
                    ?: BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER)
                PlayFiPlaybackController.updateDestinationConfig(AudioFxDestination.SPEAKER, speakerCfg)
            }
            audioFxRepository.saveActiveDestination(AudioFxDestination.VIDEO)
            PlayFiPlaybackController.applyAudioFxConfig(AudioFxDestination.VIDEO, videoCfg)

            val savedMs = if (resumeVideoIfSaved) {
                PlayFiPlaybackController.getSavedVideoResumePositionMs(item.id)
            } else {
                0L
            }
            val maxDurMs = item.durationSeconds.coerceAtLeast(0).toLong() * 1000L
            val startMs = if (maxDurMs > 0L && savedMs >= (maxDurMs - 2_000L).coerceAtLeast(1_000L)) {
                0L
            } else {
                savedMs.coerceAtLeast(0L)
            }
            val startSec = (startMs / 1000L).toInt()

            var updatedRecentToSave: List<String> = emptyList()
            _uiState.update { state ->
                val updatedRecent = (listOf(item.id) + state.videoLibrary.recentAccessOrder.filterNot { it == item.id }).take(100)
                updatedRecentToSave = updatedRecent
                state.copy(
                    activeVideoOverlayId = item.id,
                    activeAudioFxDestination = AudioFxDestination.VIDEO,
                    activeOutputRoute = freshRoute,
                    videoLibrary = state.videoLibrary.copy(recentAccessOrder = updatedRecent),
                    isPlaying = true,
                    positionSeconds = startSec,
                    isSearchVisible = false,
                    isVideoMinimizedInApp = false,
                )
            }
            viewModelScope.launch(Dispatchers.IO) {
                videoLibraryRepository.saveRecentOrder(updatedRecentToSave)
            }
            syncCatalogIfChanged(_uiState.value)
            PlayFiPlaybackController.playMedia(
                item = item,
                startPositionSeconds = startSec,
                requestService = false,
                startPositionMsOverride = startMs,
            )
        } else {
            flushPendingAudioFxSave()
            val isSpeakerActive = PlayFiPlaybackController.inbuiltSpeakerActive.value
            val prevDest = previousAudioFxDestination
            val restoreDest = when {
                isSpeakerActive -> AudioFxDestination.SPEAKER
                prevDest != null && prevDest != AudioFxDestination.VIDEO -> prevDest
                _uiState.value.activeAudioFxDestination == AudioFxDestination.VIDEO -> AudioFxDestination.AUDIO
                _uiState.value.activeAudioFxDestination == AudioFxDestination.SPEAKER &&
                    PlayFiPlaybackController.headphonesConnected.value -> AudioFxDestination.AUDIO
                else -> _uiState.value.activeAudioFxDestination
            }
            previousAudioFxDestination = null
            val audioCfg = _uiState.value.destinationConfigs[restoreDest]
                ?: BuiltInPresets.defaultConfigFor(restoreDest)
            audioFxRepository.saveActiveDestination(restoreDest)
            PlayFiPlaybackController.applyAudioFxConfig(restoreDest, audioCfg)
            val curSnap = PlayFiPlaybackController.state.value
            val maxDurMs = item.durationSeconds.coerceAtLeast(0).toLong() * 1000L
            val canResumeSameAudio = item.id == curSnap.currentAudioId &&
                !curSnap.isPlaying &&
                curSnap.activeVideoOverlayId == null &&
                curSnap.positionMs > 0L &&
                (maxDurMs <= 0L || curSnap.positionMs < (maxDurMs - 1_500L).coerceAtLeast(0L))
            val audioStartMs = if (canResumeSameAudio) curSnap.positionMs else 0L
            val audioStartSec = (audioStartMs / 1000L).toInt()
            var updatedRecentAudioToSave: List<String> = emptyList()
            _uiState.update { state ->
                val updatedRecentAudio = (listOf(item.id) + state.audioLibrary.recentAccessOrder.filterNot { it == item.id }).take(100)
                updatedRecentAudioToSave = updatedRecentAudio
                state.copy(
                    currentAudioId = item.id,
                    currentTab = PlayFiTab.AUDIO_PLAYER,
                    activeVideoOverlayId = null,
                    activeAudioFxDestination = restoreDest,
                    audioLibrary = state.audioLibrary.copy(recentAccessOrder = updatedRecentAudio),
                    isPlaying = true,
                    positionSeconds = audioStartSec,
                    isSearchVisible = false,
                    isVideoMinimizedInApp = false,
                )
            }
            viewModelScope.launch(Dispatchers.IO) {
                audioLibraryRepository.saveRecentOrder(updatedRecentAudioToSave)
            }
            syncCatalogIfChanged(_uiState.value)
            PlayFiPlaybackController.playMedia(
                item = item,
                startPositionSeconds = audioStartSec,
                requestService = true,
                queueIdsOverride = queueIdsOverride,
                startPositionMsOverride = audioStartMs,
            )
            enrichAudioMetadataIfNeeded(item.id)
        }
    }

    fun closeVideoOverlay() {
        flushPendingAudioFxSave()
        val isSpeakerActive = PlayFiPlaybackController.inbuiltSpeakerActive.value
        val prevDest = previousAudioFxDestination
        val restoreDest = when {
            isSpeakerActive -> AudioFxDestination.SPEAKER
            prevDest != null && prevDest != AudioFxDestination.VIDEO -> prevDest
            _uiState.value.activeAudioFxDestination == AudioFxDestination.VIDEO -> AudioFxDestination.AUDIO
            else -> _uiState.value.activeAudioFxDestination
        }
        previousAudioFxDestination = null
        val restoreCfg = _uiState.value.destinationConfigs[restoreDest]
            ?: BuiltInPresets.defaultConfigFor(restoreDest)
        audioFxRepository.saveActiveDestination(restoreDest)
        PlayFiPlaybackController.applyAudioFxConfig(restoreDest, restoreCfg)
        _uiState.update {
            it.copy(
                activeVideoOverlayId = null,
                activeAudioFxDestination = restoreDest,
                isPlaying = false,
                isVideoMinimizedInApp = false,
                isInPictureInPicture = false,
            )
        }
        PlayFiPlaybackController.closeVideoOverlay()
    }

    fun minimizeVideoToFloatingPlayer() {
        _uiState.update { state ->
            if (state.activeVideoOverlayId == null) state
            else state.copy(isVideoMinimizedInApp = true)
        }
    }

    fun expandVideoFromFloatingPlayer() {
        _uiState.update { state ->
            if (state.activeVideoOverlayId == null) state
            else state.copy(isVideoMinimizedInApp = false, isAudioFxScreenVisible = false)
        }
    }

    fun setInPictureInPicture(inPip: Boolean) {
        _uiState.update { state ->
            state.copy(
                isInPictureInPicture = inPip,
                isVideoMinimizedInApp = if (inPip) false else state.isVideoMinimizedInApp,
            )
        }
    }

    fun onAppPaused() {
        flushPendingAudioFxSave()
        PlayFiPlaybackController.onAppPaused()
    }

    fun onAppBackgrounded(isInPip: Boolean, isConfigChange: Boolean) {
        if (!isConfigChange) {
            isAppInBackground = true
        }
        flushPendingAudioFxSave()
        PlayFiPlaybackController.onVideoAppBackgrounded(
            isInPip = isInPip,
            isConfigChange = isConfigChange,
        )
    }

    fun onAppForegrounded() {
        isAppInBackground = false
        PlayFiPlaybackController.onVideoAppForegrounded()
        PlayFiPlaybackController.refreshHeadphonesConnected()
        if (pendingStorageRefreshOnForeground) {
            pendingStorageRefreshOnForeground = false
            scheduleStorageRefresh(250L)
        }
    }

    fun nextVideo() {
        videoPlaybackDirection = PlaybackDirection.FORWARD
        val state = _uiState.value
        val videos = state.allPlayableVideos
        if (videos.isEmpty()) return
        val currentId = state.activeVideoOverlayId ?: return
        val idx = videos.indexOfFirst { it.id == currentId }
        val nextIdx = idx + 1
        if (idx < 0 || nextIdx !in videos.indices) {
            seekTo(0)
            return
        }
        PlayFiPlaybackController.clearVideoResumePosition(currentId)
        openMediaInternal(videos[nextIdx], queueIdsOverride = null, resumeVideoIfSaved = false)
    }

    fun previousVideo(forcePrevious: Boolean = false) {
        val state = _uiState.value
        if (!forcePrevious && state.positionSeconds > 4) {
            seekTo(0)
            return
        }
        videoPlaybackDirection = PlaybackDirection.REVERSE
        val videos = state.allPlayableVideos
        if (videos.isEmpty()) return
        val currentId = state.activeVideoOverlayId ?: return
        val idx = videos.indexOfFirst { it.id == currentId }
        val prevIdx = idx - 1
        if (idx < 0 || prevIdx !in videos.indices) {
            seekTo(0)
            return
        }
        openMediaInternal(videos[prevIdx], queueIdsOverride = null, resumeVideoIfSaved = false)
    }

    fun onVideoCompleted() {
        val state = _uiState.value
        val videos = state.allPlayableVideos
        val currentId = state.activeVideoOverlayId ?: return
        val idx = videos.indexOfFirst { it.id == currentId }
        val nextIdx = if (videoPlaybackDirection == PlaybackDirection.REVERSE) idx - 1 else idx + 1
        if (idx >= 0 && nextIdx in videos.indices) {
            if (videoPlaybackDirection == PlaybackDirection.REVERSE) {
                previousVideo(forcePrevious = true)
            } else {
                nextVideo()
            }
        } else {
            PlayFiPlaybackController.clearVideoResumePosition(currentId)
            PlayFiPlaybackController.stopPlaybackAtBoundary()
        }
    }

    fun setVideoSizeMode(mode: VideoSizeMode) {
        _uiState.update { it.copy(videoSizeMode = mode) }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 3.0f)
        _uiState.update { it.copy(playbackSpeed = clamped) }
        PlayFiPlaybackController.setPlaybackSpeed(clamped)
    }

    fun toggleClosedCaptions() {
        _uiState.update { it.copy(closedCaptionsEnabled = !it.closedCaptionsEnabled) }
    }

    fun updateVideoColorAdjust(transform: (VideoColorAdjustState) -> VideoColorAdjustState) {
        _uiState.update { it.copy(videoColorAdjust = transform(it.videoColorAdjust)) }
    }

    fun resetVideoColorAdjust() {
        _uiState.update { it.copy(videoColorAdjust = VideoColorAdjustState()) }
    }

    fun togglePlayPause() {
        syncCatalogIfChanged(_uiState.value)
        PlayFiPlaybackController.togglePlayPause()
    }

    fun seekTo(seconds: Int) {
        PlayFiPlaybackController.seekTo(seconds)
    }

    fun seekToMs(positionMs: Long) {
        PlayFiPlaybackController.seekToMs(positionMs)
    }

    fun skipBy(deltaSeconds: Int) {
        PlayFiPlaybackController.skipBy(deltaSeconds)
    }

    fun nextTrack() {
        syncCatalogIfChanged(_uiState.value)
        PlayFiPlaybackController.nextTrack()
    }

    fun previousTrack() {
        syncCatalogIfChanged(_uiState.value)
        PlayFiPlaybackController.previousTrack()
    }

    fun toggleShuffle() {
        PlayFiPlaybackController.toggleShuffle()
    }

    fun cycleRepeatMode() {
        PlayFiPlaybackController.cycleRepeatMode()
    }

    fun toggleFavorite(itemId: String) {
        var added = false
        var title = ""
        _uiState.update { state ->
            val updatedMedia = state.mediaItems.map { item ->
                if (item.id == itemId) {
                    added = !item.isFavorite
                    title = item.title
                    item.copy(isFavorite = !item.isFavorite)
                } else {
                    item
                }
            }
            val updatedImported = state.videoLibrary.internalImportedVideos.map { item ->
                if (item.id == itemId) {
                    added = !item.isFavorite
                    title = item.title
                    item.copy(isFavorite = !item.isFavorite)
                } else {
                    item
                }
            }
            val updatedExternal = state.videoLibrary.externalVideos.map { item ->
                if (item.id == itemId) {
                    added = !item.isFavorite
                    title = item.title
                    item.copy(isFavorite = !item.isFavorite)
                } else {
                    item
                }
            }
            val updatedImportedAudios = state.audioLibrary.internalImportedAudios.map { item ->
                if (item.id == itemId) {
                    added = !item.isFavorite
                    title = item.title
                    item.copy(isFavorite = !item.isFavorite)
                } else {
                    item
                }
            }
            val updatedExternalAudios = state.audioLibrary.externalAudios.map { item ->
                if (item.id == itemId) {
                    added = !item.isFavorite
                    title = item.title
                    item.copy(isFavorite = !item.isFavorite)
                } else {
                    item
                }
            }
            val favIds = (updatedMedia + updatedImported + updatedExternal + updatedImportedAudios + updatedExternalAudios)
                .filter { it.isFavorite }
                .map { it.id }
                .toSet()
            videoLibraryRepository.saveFavoriteIds(favIds)
            state.copy(
                mediaItems = updatedMedia,
                videoLibrary = state.videoLibrary.copy(
                    internalImportedVideos = updatedImported,
                    externalVideos = updatedExternal,
                ),
                audioLibrary = state.audioLibrary.copy(
                    internalImportedAudios = updatedImportedAudios,
                    externalAudios = updatedExternalAudios,
                ),
                statusMessage = if (added) "Added \"$title\" to Favorites" else "Removed \"$title\" from Favorites",
            )
        }
    }

    fun addToQueue(item: MediaItem) {
        PlayFiPlaybackController.addToQueue(item)
        _uiState.update { state ->
            val updatedQueue = if (state.queueIds.contains(item.id)) state.queueIds else state.queueIds + item.id
            state.copy(
                queueIds = updatedQueue,
                statusMessage = "Queued \"${item.title}\"",
            )
        }
    }

    fun setAddToPlaylistDialogVisible(visible: Boolean) {
        _uiState.update { it.copy(isAddToPlaylistDialogVisible = visible) }
    }

    fun toggleTrackInPlaylist(playlistName: String, item: MediaItem) {
        var added = false
        _uiState.update { state ->
            val current = state.playlistTracks[playlistName].orEmpty()
            val updated = if (current.contains(item.id)) {
                added = false
                current - item.id
            } else {
                added = true
                current + item.id
            }
            state.copy(
                playlistTracks = state.playlistTracks + (playlistName to updated),
                statusMessage = if (added) "Added to \"$playlistName\"" else "Removed from \"$playlistName\"",
            )
        }
    }

    fun createPlaylistAndAdd(rawName: String, item: MediaItem) {
        val name = rawName.trim()
        if (name.isEmpty()) return
        _uiState.update { state ->
            val updatedNames = if (state.playlists.any { it.equals(name, ignoreCase = true) }) {
                state.playlists
            } else {
                state.playlists + name
            }
            val current = state.playlistTracks[name].orEmpty()
            state.copy(
                playlists = updatedNames,
                playlistTracks = state.playlistTracks + (name to (current + item.id)),
                isAddToPlaylistDialogVisible = false,
                statusMessage = "Added \"${item.title}\" to \"$name\"",
            )
        }
    }

    fun openDetails(itemId: String) {
        _uiState.update { it.copy(detailsItemId = itemId) }
        enrichAudioMetadataIfNeeded(itemId)
    }

    fun closeDetails() {
        _uiState.update { it.copy(detailsItemId = null) }
    }

    fun setVideoFormatFilter(format: String) {
        _uiState.update { it.copy(videoFilterFormat = format) }
    }

    fun setLibraryFilter(filter: LibraryFilter) {
        _uiState.update { it.copy(libraryFilter = filter) }
    }

    fun openSeeAllVideos() {
        _uiState.update { it.copy(currentTab = PlayFiTab.VIDEOS, videoFilterFormat = "All") }
    }

    fun openSeeAllAudios() {
        _uiState.update { state ->
            state.copy(
                currentTab = PlayFiTab.LIBRARY,
                libraryFilter = LibraryFilter.AUDIOS,
                audioLibrary = state.audioLibrary.copy(selectedTab = AudioLibraryTab.RECENT),
            )
        }
    }

    fun openSeeAllFavorites() {
        _uiState.update { state ->
            state.copy(
                currentTab = PlayFiTab.LIBRARY,
                libraryFilter = LibraryFilter.FAVORITES,
                audioLibrary = state.audioLibrary.copy(selectedTab = AudioLibraryTab.FAVORITE),
            )
        }
    }

    fun setSearchVisible(visible: Boolean) {
        _uiState.update {
            it.copy(
                isSearchVisible = visible,
                searchQuery = if (visible) it.searchQuery else "",
            )
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    // -------------------------------------------------------------------------
    // AudioFX Screen Navigation & Independent DSP Module Controls
    // -------------------------------------------------------------------------

    fun setAudioFxScreenVisible(visible: Boolean) {
        if (visible) {
            PlayFiPlaybackController.refreshHeadphonesConnected()
            val freshRoute = PlayFiPlaybackController.activeOutputRoute.value
            val current = _uiState.value
            val isInVideoContext = current.activeVideoOverlayId != null ||
                current.isVideoLibraryVisible ||
                current.currentTab == PlayFiTab.VIDEOS
            val isInAudioContext = current.activeVideoOverlayId == null &&
                !current.isVideoLibraryVisible &&
                (current.currentTab == PlayFiTab.AUDIO_PLAYER || current.currentTab == PlayFiTab.LIBRARY)
            when {
                isInVideoContext && current.activeAudioFxDestination != AudioFxDestination.VIDEO -> {
                    flushPendingAudioFxSave()
                    val videoCfg = _uiState.value.destinationConfigs[AudioFxDestination.VIDEO]
                        ?: BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)
                    if (previousAudioFxDestination == null) {
                        previousAudioFxDestination = current.activeAudioFxDestination
                    }
                    audioFxRepository.saveActiveDestination(AudioFxDestination.VIDEO)
                    PlayFiPlaybackController.applyAudioFxConfig(AudioFxDestination.VIDEO, videoCfg)
                    _uiState.update {
                        it.copy(
                            activeAudioFxDestination = AudioFxDestination.VIDEO,
                            activeOutputRoute = freshRoute,
                            isAudioFxScreenVisible = true,
                        )
                    }
                }
                isInAudioContext && current.activeAudioFxDestination == AudioFxDestination.VIDEO -> {
                    flushPendingAudioFxSave()
                    val targetDest = if (freshRoute == AudioOutputRoute.INBUILT_SPEAKER) {
                        AudioFxDestination.SPEAKER
                    } else {
                        AudioFxDestination.AUDIO
                    }
                    val targetCfg = _uiState.value.destinationConfigs[targetDest]
                        ?: BuiltInPresets.defaultConfigFor(targetDest)
                    previousAudioFxDestination = null
                    audioFxRepository.saveActiveDestination(targetDest)
                    PlayFiPlaybackController.applyAudioFxConfig(targetDest, targetCfg)
                    _uiState.update {
                        it.copy(
                            activeAudioFxDestination = targetDest,
                            activeOutputRoute = freshRoute,
                            isAudioFxScreenVisible = true,
                        )
                    }
                }
                isInAudioContext &&
                    freshRoute == AudioOutputRoute.INBUILT_SPEAKER &&
                    current.activeAudioFxDestination != AudioFxDestination.SPEAKER -> {
                    flushPendingAudioFxSave()
                    val speakerCfg = _uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]
                        ?: BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER)
                    audioFxRepository.saveActiveDestination(AudioFxDestination.SPEAKER)
                    PlayFiPlaybackController.applyAudioFxConfig(AudioFxDestination.SPEAKER, speakerCfg)
                    _uiState.update {
                        it.copy(
                            activeAudioFxDestination = AudioFxDestination.SPEAKER,
                            activeOutputRoute = freshRoute,
                            isAudioFxScreenVisible = true,
                        )
                    }
                }
                isInAudioContext &&
                    freshRoute == AudioOutputRoute.WIRED_OR_USB &&
                    current.activeAudioFxDestination == AudioFxDestination.SPEAKER -> {
                    flushPendingAudioFxSave()
                    val audioCfg = _uiState.value.destinationConfigs[AudioFxDestination.AUDIO]
                        ?: BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
                    audioFxRepository.saveActiveDestination(AudioFxDestination.AUDIO)
                    PlayFiPlaybackController.applyAudioFxConfig(AudioFxDestination.AUDIO, audioCfg)
                    _uiState.update {
                        it.copy(
                            activeAudioFxDestination = AudioFxDestination.AUDIO,
                            activeOutputRoute = freshRoute,
                            isAudioFxScreenVisible = true,
                        )
                    }
                }
                else -> _uiState.update {
                    it.copy(
                        activeOutputRoute = freshRoute,
                        isAudioFxScreenVisible = true,
                    )
                }
            }
        } else {
            val current = _uiState.value
            flushPendingAudioFxSave()
            val restoreDest = previousAudioFxDestination
            if (current.activeVideoOverlayId == null &&
                restoreDest != null &&
                current.activeAudioFxDestination == AudioFxDestination.VIDEO
            ) {
                previousAudioFxDestination = null
                val restoreCfg = _uiState.value.destinationConfigs[restoreDest]
                    ?: BuiltInPresets.defaultConfigFor(restoreDest)
                audioFxRepository.saveActiveDestination(restoreDest)
                PlayFiPlaybackController.applyAudioFxConfig(restoreDest, restoreCfg)
                _uiState.update {
                    it.copy(
                        activeAudioFxDestination = restoreDest,
                        isAudioFxScreenVisible = false,
                    )
                }
            } else {
                _uiState.update { it.copy(isAudioFxScreenVisible = false) }
            }
        }
    }

    fun setAudioFxSaveDialogVisible(visible: Boolean) {
        _uiState.update { it.copy(isAudioFxSaveDialogVisible = visible) }
    }

    fun selectAudioFxElement(element: AudioFxElement) {
        _uiState.update { it.copy(activeAudioFxElement = element) }
    }

    fun toggleMasterAudioFx() {
        mutateActiveConfig { it.copy(masterEnabled = !it.masterEnabled) }
    }

    // Applies full preset configuration (EQ + Reverb, Sub, Treble, Channel, Adjust when specified)
    fun selectPreset(preset: AudioFxPreset) {
        val state = _uiState.value
        val activeDest = state.activeAudioFxDestination
        val isVideoPlayback = state.activeVideoOverlayId != null || activeDest == AudioFxDestination.VIDEO
        val reason = preset.incompatibilityReason(activeDest, state.activeOutputRoute, isVideoPlayback)
        if (reason != null) {
            _uiState.update { it.copy(statusMessage = reason) }
            return
        }
        val targets: List<AudioFxDestination> = when {
            activeDest == AudioFxDestination.VIDEO &&
                state.activeOutputRoute == AudioOutputRoute.INBUILT_SPEAKER &&
                AudioFxDestination.SPEAKER in preset.compatibleDestinations ->
                listOf(AudioFxDestination.SPEAKER)
            preset.compatibleDestinations == setOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO) ->
                listOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO)
            else -> listOf(activeDest)
        }
        val updatedMap = LinkedHashMap<AudioFxDestination, AudioFxConfig>(targets.size)
        targets.forEach { dest ->
            val existingDestCfg = state.destinationConfigs[dest]
                ?: BuiltInPresets.defaultConfigFor(dest)
            val nextCfg = existingDestCfg.copy(
                masterEnabled = true,
                selectedPresetId = preset.id,
                equalizer = existingDestCfg.equalizer.copy(
                    enabled = true,
                    gainDb = preset.gainDb.coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB),
                    bandsDb = preset.bandsDb.map { it.coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB) },
                ),
                reverb = preset.reverb ?: existingDestCfg.reverb,
                sub = preset.sub ?: existingDestCfg.sub,
                treble = preset.treble ?: existingDestCfg.treble,
                channel = preset.channel ?: existingDestCfg.channel,
                adjust = preset.adjust ?: existingDestCfg.adjust,
            )
            updatedMap[dest] = nextCfg
        }
        // Commit atomically under write lock with bumped revisions so stale IO saves cannot overwrite.
        updatedMap.forEach { (dest, cfg) ->
            commitConfigForDestination(
                dest = dest,
                config = cfg,
                saveAsDefault = false,
            )
            PlayFiPlaybackController.updateDestinationConfig(dest, cfg)
        }
        val isVideoOnSpeaker = activeDest == AudioFxDestination.VIDEO &&
            state.activeOutputRoute == AudioOutputRoute.INBUILT_SPEAKER &&
            AudioFxDestination.SPEAKER in updatedMap
        if (isVideoOnSpeaker) {
            val preservedVideoCfg = state.destinationConfigs[AudioFxDestination.VIDEO]
                ?: BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)
            PlayFiPlaybackController.applyAudioFxConfig(AudioFxDestination.VIDEO, preservedVideoCfg)
        } else {
            val activeUpdated = updatedMap[activeDest]
            if (activeUpdated != null) {
                PlayFiPlaybackController.applyAudioFxConfig(activeDest, activeUpdated)
            }
        }
        _uiState.update { cur ->
            cur.copy(
                destinationConfigs = cur.destinationConfigs + updatedMap,
            )
        }
    }

    fun updateEqGain(gainDb: Float) {
        mutateActiveConfig { cfg ->
            cfg.copy(
                selectedPresetId = "custom",
                equalizer = cfg.equalizer.copy(
                    enabled = true,
                    gainDb = gainDb.coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB),
                ),
            )
        }
    }

    fun updateEqBand(index: Int, valueDb: Float) {
        mutateActiveConfig { cfg ->
            val updated = cfg.equalizer.bandsDb.toMutableList()
            if (index in updated.indices) {
                updated[index] = valueDb.coerceIn(EqualizerState.MIN_DB, EqualizerState.MAX_DB)
            }
            cfg.copy(
                selectedPresetId = "custom",
                equalizer = cfg.equalizer.copy(enabled = true, bandsDb = updated),
            )
        }
    }

    // Reverb module ONLY (never mutates EQ, Sub, Treble, Channel, or Adjust)
    fun toggleReverbEnabled() {
        mutateActiveConfig { cfg ->
            cfg.copy(reverb = cfg.reverb.copy(enabled = !cfg.reverb.enabled))
        }
    }

    fun selectReverbAlgorithm(algorithmId: Int) {
        val algo = com.example.audio.PlayFiReverbAlgorithm.fromId(algorithmId)
        mutateActiveConfig { cfg ->
            cfg.copy(
                reverb = cfg.reverb.copy(
                    algorithmId = algo.id,
                    spreadPercent = algo.spreadPercent,
                    distancePercent = algo.distancePercent,
                ),
            )
        }
    }

    fun updateReverbVolume(percent: Float) {
        val clamped = if (percent.isFinite()) {
            percent.coerceIn(ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        } else {
            ReverbState.DEFAULT_VOLUME_PERCENT
        }
        mutateActiveConfig { cfg ->
            cfg.copy(reverb = cfg.reverb.copy(volumePercent = clamped))
        }
    }

    fun updateReverbDistance(percent: Float) {
        val clamped = if (percent.isFinite()) {
            percent.coerceIn(ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        } else {
            ReverbState.DEFAULT_DISTANCE_PERCENT
        }
        mutateActiveConfig { cfg ->
            cfg.copy(reverb = cfg.reverb.copy(distancePercent = clamped))
        }
    }

    fun updateReverbSpread(percent: Float) {
        val clamped = if (percent.isFinite()) {
            percent.coerceIn(ReverbState.MIN_PERCENT, ReverbState.MAX_PERCENT)
        } else {
            ReverbState.DEFAULT_SPREAD_PERCENT
        }
        mutateActiveConfig { cfg ->
            cfg.copy(reverb = cfg.reverb.copy(spreadPercent = clamped))
        }
    }

    // Sub module ONLY (never mutates EQ, Reverb, Treble, Channel, or Adjust)
    fun toggleSubEnabled() {
        mutateActiveConfig { cfg ->
            cfg.copy(sub = cfg.sub.copy(enabled = !cfg.sub.enabled))
        }
    }

    fun toggleMonoSubEnabled() {
        mutateActiveConfig { cfg ->
            cfg.copy(sub = cfg.sub.copy(monoSubEnabled = !cfg.sub.monoSubEnabled))
        }
    }

    fun updateSubVolume(db: Float) {
        mutateActiveConfig { cfg ->
            cfg.copy(sub = cfg.sub.copy(volumeDb = db.coerceIn(com.example.audio.SubState.MIN_VOLUME_DB, com.example.audio.SubState.MAX_VOLUME_DB)))
        }
    }

    fun updateSub32Hz(db: Float) {
        mutateActiveConfig { cfg ->
            cfg.copy(sub = cfg.sub.copy(gain32HzDb = db.coerceIn(com.example.audio.SubState.MIN_GAIN_DB, com.example.audio.SubState.MAX_GAIN_DB)))
        }
    }

    fun updateSub42Hz(db: Float) {
        mutateActiveConfig { cfg ->
            cfg.copy(sub = cfg.sub.copy(gain42HzDb = db.coerceIn(com.example.audio.SubState.MIN_GAIN_DB, com.example.audio.SubState.MAX_GAIN_DB)))
        }
    }

    fun updateSub52Hz(db: Float) {
        mutateActiveConfig { cfg ->
            cfg.copy(sub = cfg.sub.copy(gain52HzDb = db.coerceIn(com.example.audio.SubState.MIN_GAIN_DB, com.example.audio.SubState.MAX_GAIN_DB)))
        }
    }

    // Treble module ONLY (never mutates EQ, Sub, Channel, or Adjust)
    fun toggleTrebleEnabled() {
        mutateActiveConfig { cfg ->
            cfg.copy(treble = cfg.treble.copy(enabled = !cfg.treble.enabled))
        }
    }

    fun updateTrebleGain(db: Float) {
        mutateActiveConfig { cfg ->
            cfg.copy(treble = cfg.treble.copy(gainDb = db.coerceIn(com.example.audio.TrebleState.MIN_DB, com.example.audio.TrebleState.MAX_DB)))
        }
    }

    // Channel module ONLY (never mutates EQ, Sub, Treble, or Adjust)
    fun toggleChannelEnabled() {
        mutateActiveConfig { cfg ->
            cfg.copy(channel = cfg.channel.copy(enabled = !cfg.channel.enabled))
        }
    }

    fun selectChannelMode(mode: ChannelMode) {
        mutateActiveConfig { cfg ->
            cfg.copy(channel = cfg.channel.copy(enabled = true, mode = mode))
        }
    }

    // Adjust module ONLY (never mutates EQ, Sub, Treble, or Channel)
    fun toggleAdjustEnabled() {
        mutateActiveConfig { cfg ->
            cfg.copy(adjust = cfg.adjust.copy(enabled = !cfg.adjust.enabled))
        }
    }

    fun selectAdjustPosition(position: AdjustPosition) {
        mutateActiveConfig { cfg ->
            cfg.copy(adjust = cfg.adjust.copy(enabled = true, position = position))
        }
    }

    // Save & load independent configurations per destination
    fun switchDestination(destination: AudioFxDestination) {
        flushPendingAudioFxSave()
        val loadedConfig = _uiState.value.destinationConfigs[destination]
            ?: audioFxRepository.loadConfig(destination)
        audioFxRepository.saveActiveDestination(destination)
        PlayFiPlaybackController.applyAudioFxConfig(destination, loadedConfig)
        _uiState.update { state ->
            state.copy(
                activeAudioFxDestination = destination,
                statusMessage = "Loaded AudioFX: ${destination.label}",
            )
        }
    }

    fun saveCurrentToDestination(destination: AudioFxDestination) {
        flushPendingAudioFxSave()
        val currentConfig = _uiState.value.displayedAudioFxConfig
        commitConfigForDestination(destination, currentConfig, saveAsDefault = false)
        audioFxRepository.saveActiveDestination(destination)
        PlayFiPlaybackController.applyAudioFxConfig(destination, currentConfig)
        _uiState.update { state ->
            state.copy(
                activeAudioFxDestination = destination,
                destinationConfigs = state.destinationConfigs + (destination to currentConfig),
                isAudioFxSaveDialogVisible = false,
                statusMessage = "Saved AudioFX ${destination.label}",
            )
        }
    }

    fun saveAudioFxPreset(
        rawName: String,
        destinations: Set<AudioFxDestination>,
        saveAsDefault: Boolean = false,
    ) {
        flushPendingAudioFxSave()
        val name = rawName.trim()
        val currentState = _uiState.value
        val effectiveDest = currentState.effectiveAudioFxDestination
        val targets = destinations.ifEmpty { setOf(effectiveDest) }
        if (saveAsDefault && targets.size > 1) {
            _uiState.update {
                it.copy(statusMessage = "Save as default applies to one destination at a time")
            }
            return
        }

        var updatedPresets = currentState.customPresets
        var configToSave = currentState.displayedAudioFxConfig
        if (name.isNotEmpty()) {
            val curCfg = currentState.displayedAudioFxConfig
            val eq = curCfg.equalizer
            val existingByName = updatedPresets.firstOrNull { it.name.equals(name, ignoreCase = true) }
            val id = existingByName?.id ?: run {
                val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "preset" }
                val baseId = "custom_$slug"
                val existingIds = updatedPresets.map { it.id }.toSet()
                if (baseId !in existingIds) {
                    baseId
                } else {
                    var suffix = 2
                    while ("${baseId}_$suffix" in existingIds) suffix++
                    "${baseId}_$suffix"
                }
            }
            val supportsAudio = AudioFxDestination.AUDIO in targets
            val supportsVideo = AudioFxDestination.VIDEO in targets
            val supportsSpeaker = AudioFxDestination.SPEAKER in targets
            val speakerOnly = targets == setOf(AudioFxDestination.SPEAKER)
            val audioOnly = targets == setOf(AudioFxDestination.AUDIO)
            val videoOnly = targets == setOf(AudioFxDestination.VIDEO)
            val newPreset = AudioFxPreset(
                id = id,
                name = name,
                gainDb = eq.gainDb,
                bandsDb = eq.bandsDb.toList(),
                isCustom = true,
                audioOnly = audioOnly,
                videoOnly = videoOnly,
                speakerOnly = speakerOnly,
                supportsAudio = supportsAudio,
                supportsVideo = supportsVideo,
                supportsSpeaker = supportsSpeaker,
                saveForAudioAndVideo = supportsAudio && supportsVideo,
                saveForAllDestinations = supportsAudio && supportsVideo && supportsSpeaker,
                saveAsDefaultForAllDestinations = false,
                showCompatibilityIcons = true,
                reverb = curCfg.reverb,
                sub = curCfg.sub,
                treble = curCfg.treble,
                channel = curCfg.channel,
                adjust = curCfg.adjust,
            )
            updatedPresets = if (existingByName != null) {
                updatedPresets.map { if (it.id == id) newPreset else it }
            } else {
                updatedPresets + newPreset
            }
            audioFxRepository.saveCustomPresets(updatedPresets)
            configToSave = configToSave.copy(selectedPresetId = id)
        }

        val configByDest = targets.associateWith { dest ->
            normalizePresetIdForDestination(dest, configToSave, updatedPresets)
        }
        configByDest.forEach { (dest, cfg) ->
            commitConfigForDestination(dest, cfg, saveAsDefault = saveAsDefault)
            PlayFiPlaybackController.updateDestinationConfig(dest, cfg)
        }
        val isVideoOnSpeaker = currentState.activeAudioFxDestination == AudioFxDestination.VIDEO &&
            currentState.activeOutputRoute == AudioOutputRoute.INBUILT_SPEAKER
        if (isVideoOnSpeaker && AudioFxDestination.SPEAKER in targets) {
            val preservedVideoCfg = configByDest[AudioFxDestination.VIDEO]
                ?: currentState.destinationConfigs[AudioFxDestination.VIDEO]
                ?: BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)
            PlayFiPlaybackController.applyAudioFxConfig(AudioFxDestination.VIDEO, preservedVideoCfg)
        } else if (currentState.activeAudioFxDestination in targets) {
            PlayFiPlaybackController.applyAudioFxConfig(
                currentState.activeAudioFxDestination,
                configByDest[currentState.activeAudioFxDestination] ?: configToSave,
            )
        }

        val targetLabels = AudioFxDestination.entries
            .filter { it in targets }
            .joinToString(", ") { it.shortLabel }
        val message = when {
            saveAsDefault && name.isNotEmpty() -> "Saved \"$name\" as default for $targetLabels"
            saveAsDefault -> "Saved AudioFX as default for $targetLabels"
            name.isNotEmpty() -> "Saved \"$name\" for $targetLabels"
            else -> "Saved AudioFX for $targetLabels"
        }

        _uiState.update { state ->
            val updatedDestMap = state.destinationConfigs.toMutableMap().apply {
                configByDest.forEach { (dest, cfg) -> put(dest, cfg) }
            }
            val updatedDefaults = if (saveAsDefault) {
                state.customDefaultDestinations + targets
            } else {
                state.customDefaultDestinations
            }
            state.copy(
                customPresets = updatedPresets,
                destinationConfigs = updatedDestMap,
                customDefaultDestinations = updatedDefaults,
                isAudioFxSaveDialogVisible = false,
                statusMessage = message,
            )
        }
    }

    private fun normalizePresetIdForDestination(
        destination: AudioFxDestination,
        config: AudioFxConfig,
        customPresets: List<AudioFxPreset> = _uiState.value.customPresets,
    ): AudioFxConfig {
        val presetId = config.selectedPresetId
        if (presetId == "custom") return config
        val match = BuiltInPresets.list.firstOrNull { it.id == presetId }
            ?: customPresets.firstOrNull { it.id == presetId }
        return if (match != null && !match.isCompatibleWithDestination(destination)) {
            config.copy(selectedPresetId = "custom")
        } else {
            config
        }
    }

    fun saveCustomPreset(rawName: String) {
        val name = rawName.trim()
        if (name.isEmpty()) return
        flushPendingAudioFxSave()
        val curCfg = _uiState.value.displayedAudioFxConfig
        val eq = curCfg.equalizer
        _uiState.update { state ->
            val existingByName = state.customPresets.firstOrNull { it.name.equals(name, ignoreCase = true) }
            val id = existingByName?.id ?: run {
                val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "preset" }
                val baseId = "custom_$slug"
                val existingIds = state.customPresets.map { it.id }.toSet()
                if (baseId !in existingIds) {
                    baseId
                } else {
                    var suffix = 2
                    while ("${baseId}_$suffix" in existingIds) suffix++
                    "${baseId}_$suffix"
                }
            }
            val dest = state.effectiveAudioFxDestination
            val speakerOnly = dest == AudioFxDestination.SPEAKER
            val audioOnly = dest == AudioFxDestination.AUDIO
            val videoOnly = dest == AudioFxDestination.VIDEO
            val newPreset = AudioFxPreset(
                id = id,
                name = name,
                gainDb = eq.gainDb,
                bandsDb = eq.bandsDb.toList(),
                isCustom = true,
                audioOnly = audioOnly,
                videoOnly = videoOnly,
                speakerOnly = speakerOnly,
                supportsAudio = audioOnly,
                supportsVideo = videoOnly,
                supportsSpeaker = speakerOnly,
                saveForAudioAndVideo = false,
                saveForAllDestinations = false,
                saveAsDefaultForAllDestinations = false,
                showCompatibilityIcons = true,
                reverb = curCfg.reverb,
                sub = curCfg.sub,
                treble = curCfg.treble,
                channel = curCfg.channel,
                adjust = curCfg.adjust,
            )
            val updatedList = if (existingByName != null) {
                state.customPresets.map { if (it.id == id) newPreset else it }
            } else {
                state.customPresets + newPreset
            }
            audioFxRepository.saveCustomPresets(updatedList)
            val updatedConfig = state.displayedAudioFxConfig.copy(selectedPresetId = id)
            commitConfigForDestination(dest, updatedConfig, saveAsDefault = false)
            applyEffectiveConfigToController(state, dest, updatedConfig)
            state.copy(
                customPresets = updatedList,
                destinationConfigs = state.destinationConfigs + (dest to updatedConfig),
                isAudioFxSaveDialogVisible = false,
                statusMessage = if (existingByName != null) {
                    "Updated preset \"$name\""
                } else {
                    "Saved preset \"$name\""
                },
            )
        }
    }

    fun updateCustomPreset(presetId: String) {
        val currentState = _uiState.value
        val target = currentState.customPresets.firstOrNull { it.isCustom && it.id == presetId } ?: return
        flushPendingAudioFxSave()
        val curCfg = currentState.displayedAudioFxConfig
        val eq = curCfg.equalizer
        val updatedPreset = target.copy(
            gainDb = eq.gainDb,
            bandsDb = eq.bandsDb.toList(),
            isCustom = true,
            reverb = curCfg.reverb,
            sub = curCfg.sub,
            treble = curCfg.treble,
            channel = curCfg.channel,
            adjust = curCfg.adjust,
        )
        _uiState.update { state ->
            val effectiveDest = state.effectiveAudioFxDestination
            val updatedList = state.customPresets.map { if (it.id == presetId) updatedPreset else it }
            audioFxRepository.saveCustomPresets(updatedList)
            val updatedConfig = normalizePresetIdForDestination(
                effectiveDest,
                state.displayedAudioFxConfig.copy(selectedPresetId = presetId),
                updatedList,
            )
            commitConfigForDestination(effectiveDest, updatedConfig, saveAsDefault = false)
            applyEffectiveConfigToController(state, effectiveDest, updatedConfig)
            state.copy(
                customPresets = updatedList,
                destinationConfigs = state.destinationConfigs + (effectiveDest to updatedConfig),
                isAudioFxSaveDialogVisible = false,
                statusMessage = "Updated preset \"${target.name}\"",
            )
        }
    }

    fun renameCustomPreset(presetId: String, rawName: String): Boolean {
        val newName = rawName.trim()
        if (newName.isEmpty()) return false
        val currentState = _uiState.value
        val target = currentState.customPresets.firstOrNull { it.isCustom && it.id == presetId } ?: return false
        if (newName == target.name) return true
        val duplicateExists = currentState.allPresets.any {
            it.id != presetId && it.name.equals(newName, ignoreCase = true)
        }
        if (duplicateExists) {
            _uiState.update { it.copy(statusMessage = "Preset \"$newName\" already exists") }
            return false
        }
        flushPendingAudioFxSave()
        _uiState.update { state ->
            val updatedList = state.customPresets.map {
                if (it.id == presetId) it.copy(name = newName) else it
            }
            audioFxRepository.saveCustomPresets(updatedList)
            state.copy(
                customPresets = updatedList,
                statusMessage = "Renamed preset to \"$newName\"",
            )
        }
        return true
    }

    fun resetActiveAudioFx() {
        val stateSnapshot = _uiState.value
        val dest = stateSnapshot.effectiveAudioFxDestination
        val hasCustomDefault = audioFxRepository.hasCustomDefault(dest)
        val defaults = audioFxRepository.loadDefaultConfig(dest)
        commitConfigForDestination(dest, defaults, saveAsDefault = false)
        applyEffectiveConfigToController(stateSnapshot, dest, defaults)
        _uiState.update { state ->
            state.copy(
                destinationConfigs = state.destinationConfigs + (dest to defaults),
                statusMessage = if (hasCustomDefault) {
                    "AudioFX reset to default (${dest.shortLabel})"
                } else {
                    "AudioFX reset (${dest.shortLabel})"
                },
            )
        }
    }

    private fun applyEffectiveConfigToController(
        state: PlayFiUiState,
        effectiveDest: AudioFxDestination,
        updated: AudioFxConfig,
    ) {
        val isVideoOnSpeaker = state.activeAudioFxDestination == AudioFxDestination.VIDEO &&
            state.activeOutputRoute == AudioOutputRoute.INBUILT_SPEAKER &&
            effectiveDest == AudioFxDestination.SPEAKER
        if (isVideoOnSpeaker) {
            PlayFiPlaybackController.updateDestinationConfig(AudioFxDestination.SPEAKER, updated)
            val preservedVideoCfg = state.destinationConfigs[AudioFxDestination.VIDEO]
                ?: BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)
            PlayFiPlaybackController.applyAudioFxConfig(AudioFxDestination.VIDEO, preservedVideoCfg)
        } else {
            PlayFiPlaybackController.applyAudioFxConfig(effectiveDest, updated)
        }
    }

    private fun mutateActiveConfig(transform: (AudioFxConfig) -> AudioFxConfig) {
        val state = _uiState.value
        val dest = state.effectiveAudioFxDestination
        val previous = state.displayedAudioFxConfig
        val updated = transform(previous)
        if (updated == previous) return
        // Apply live DSP change immediately with zero disk I/O blocking the drag frame
        applyEffectiveConfigToController(state, dest, updated)
        scheduleAudioFxSave(dest, updated)
        _uiState.update { cur ->
            cur.copy(destinationConfigs = cur.destinationConfigs + (dest to updated))
        }
    }

    private fun commitConfigForDestination(
        dest: AudioFxDestination,
        config: AudioFxConfig,
        saveAsDefault: Boolean,
    ) {
        synchronized(audioFxSaveLock) {
            val nextRev = (audioFxSaveRevisions[dest] ?: 0L) + 1L
            audioFxSaveRevisions[dest] = nextRev
            pendingAudioFxSaves.remove(dest)
        }
        synchronized(audioFxWriteLock) {
            audioFxRepository.saveConfig(dest, config, commit = true)
            if (saveAsDefault) {
                audioFxRepository.saveDefaultConfig(dest, config)
            }
        }
    }

    private fun scheduleAudioFxSave(dest: AudioFxDestination, config: AudioFxConfig) {
        synchronized(audioFxSaveLock) {
            val nextRev = (audioFxSaveRevisions[dest] ?: 0L) + 1L
            audioFxSaveRevisions[dest] = nextRev
            pendingAudioFxSaves[dest] = nextRev to config
        }
        saveAudioFxJob?.cancel()
        saveAudioFxJob = viewModelScope.launch(Dispatchers.IO) {
            delay(AUDIO_FX_SAVE_DEBOUNCE_MS)
            val snapshot = synchronized(audioFxSaveLock) {
                if (pendingAudioFxSaves.isEmpty()) {
                    emptyList()
                } else {
                    val entries = pendingAudioFxSaves.entries.map { (d, pair) -> Triple(d, pair.first, pair.second) }
                    pendingAudioFxSaves.clear()
                    entries
                }
            }
            if (snapshot.isEmpty()) return@launch
            synchronized(audioFxWriteLock) {
                snapshot.forEach { (d, rev, cfg) ->
                    val isStillCurrent = synchronized(audioFxSaveLock) {
                        audioFxSaveRevisions[d] == rev
                    }
                    if (isStillCurrent) {
                        audioFxRepository.saveConfig(d, cfg, commit = false)
                    }
                }
            }
        }
    }

    internal fun flushPendingAudioFxSave() {
        saveAudioFxJob?.cancel()
        saveAudioFxJob = null
        val snapshot = synchronized(audioFxSaveLock) {
            if (pendingAudioFxSaves.isEmpty()) {
                emptyList()
            } else {
                val entries = pendingAudioFxSaves.entries.map { (d, pair) -> Triple(d, pair.first, pair.second) }
                pendingAudioFxSaves.clear()
                entries
            }
        }
        if (snapshot.isEmpty()) return
        synchronized(audioFxWriteLock) {
            snapshot.forEach { (d, rev, cfg) ->
                val isStillCurrent = synchronized(audioFxSaveLock) {
                    audioFxSaveRevisions[d] == rev
                }
                if (isStillCurrent) {
                    audioFxRepository.saveConfig(d, cfg, commit = true)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Cast / Dialogs
    // -------------------------------------------------------------------------

    fun setCastSheetVisible(visible: Boolean) {
        _uiState.update { it.copy(isCastSheetVisible = visible) }
    }

    fun connectCastDevice(device: CastDevice) {
        _uiState.update {
            it.copy(
                connectedCastDevice = device,
                isCastSheetVisible = false,
                statusMessage = "Connected to ${device.name}",
            )
        }
    }

    fun disconnectCastDevice() {
        _uiState.update {
            it.copy(
                connectedCastDevice = null,
                isCastSheetVisible = false,
                statusMessage = "Disconnected from cast device",
            )
        }
    }

    fun setSleepTimerDialogVisible(visible: Boolean) {
        _uiState.update { it.copy(isSleepTimerDialogVisible = visible) }
    }

    fun setSleepTimer(minutes: Int?) {
        _uiState.update {
            it.copy(
                sleepTimerMinutes = minutes,
                isSleepTimerDialogVisible = false,
                statusMessage = if (minutes == null) "Sleep timer off" else "Sleep timer set for $minutes min",
            )
        }
    }

    fun setSortDialogVisible(visible: Boolean) {
        _uiState.update { it.copy(isSortDialogVisible = visible) }
    }

    fun selectSortOption(option: SortOption) {
        _uiState.update {
            it.copy(
                sortOption = option,
                isSortDialogVisible = false,
                statusMessage = "Sorted by ${option.label}",
            )
        }
    }

    fun setAboutDialogVisible(visible: Boolean) {
        _uiState.update { it.copy(isAboutDialogVisible = visible) }
    }

    fun setAboutScreenVisible(visible: Boolean) {
        _uiState.update {
            it.copy(
                isAboutScreenVisible = visible,
                isAboutDialogVisible = false,
            )
        }
    }

    fun setPrivacyPolicyScreenVisible(visible: Boolean) {
        _uiState.update { it.copy(isPrivacyPolicyScreenVisible = visible) }
    }

    // -------------------------------------------------------------------------
    // Dedicated Video Library State & Storage Access Framework Handlers
    // -------------------------------------------------------------------------

    fun setVideoLibraryVisible(visible: Boolean) {
        _uiState.update { state ->
            state.copy(
                isVideoLibraryVisible = visible,
                videoLibrary = if (visible) {
                    state.videoLibrary.copy(
                        selectedTab = VideoLibraryTab.RECENT,
                        hasRemovableExternalVolume = videoLibraryRepository.hasRemovableExternalVolume(),
                    )
                } else {
                    state.videoLibrary
                },
            )
        }
    }

    fun selectVideoLibraryTab(tab: VideoLibraryTab) {
        _uiState.update { it.copy(videoLibrary = it.videoLibrary.copy(selectedTab = tab)) }
    }

    fun setVideoLibrarySort(tab: VideoLibraryTab, sortOption: SortOption) {
        _uiState.update { state ->
            state.copy(
                videoLibrary = state.videoLibrary.copy(
                    sortByTab = state.videoLibrary.sortByTab + (tab to sortOption),
                ),
            )
        }
    }

    fun createVideoPlaylist(rawName: String) {
        val name = rawName.trim()
        if (name.isEmpty()) return
        val newPlaylist = VideoPlaylist(
            id = "vpl_${UUID.randomUUID().toString().take(8)}",
            name = name,
            videoIds = emptyList(),
        )
        _uiState.update { state ->
            val updated = state.videoLibrary.playlists + newPlaylist
            videoLibraryRepository.savePlaylists(updated)
            state.copy(
                videoLibrary = state.videoLibrary.copy(playlists = updated),
                statusMessage = "Created playlist \"$name\"",
            )
        }
    }

    fun renameVideoPlaylist(playlistId: String, rawName: String) {
        val name = rawName.trim()
        if (name.isEmpty()) return
        _uiState.update { state ->
            val updated = state.videoLibrary.playlists.map { pl ->
                if (pl.id == playlistId) pl.copy(name = name) else pl
            }
            videoLibraryRepository.savePlaylists(updated)
            state.copy(
                videoLibrary = state.videoLibrary.copy(playlists = updated),
                statusMessage = "Renamed playlist to \"$name\"",
            )
        }
    }

    fun deleteVideoPlaylist(playlistId: String) {
        _uiState.update { state ->
            val updated = state.videoLibrary.playlists.filterNot { it.id == playlistId }
            videoLibraryRepository.savePlaylists(updated)
            state.copy(
                videoLibrary = state.videoLibrary.copy(
                    playlists = updated,
                    selectedPlaylistId = if (state.videoLibrary.selectedPlaylistId == playlistId) null else state.videoLibrary.selectedPlaylistId,
                ),
                statusMessage = "Playlist deleted",
            )
        }
    }

    fun selectVideoPlaylist(playlistId: String?) {
        _uiState.update { it.copy(videoLibrary = it.videoLibrary.copy(selectedPlaylistId = playlistId)) }
    }

    fun toggleVideoInVideoPlaylist(playlistId: String, videoId: String) {
        _uiState.update { state ->
            val updated = state.videoLibrary.playlists.map { pl ->
                if (pl.id == playlistId) {
                    val nextIds = if (videoId in pl.videoIds) {
                        pl.videoIds.filterNot { it == videoId }
                    } else {
                        pl.videoIds + videoId
                    }
                    pl.copy(videoIds = nextIds)
                } else {
                    pl
                }
            }
            videoLibraryRepository.savePlaylists(updated)
            state.copy(videoLibrary = state.videoLibrary.copy(playlists = updated))
        }
    }

    fun moveVideoInVideoPlaylist(playlistId: String, fromIndex: Int, toIndex: Int) {
        _uiState.update { state ->
            val updated = state.videoLibrary.playlists.map { pl ->
                if (pl.id == playlistId && fromIndex in pl.videoIds.indices && toIndex in pl.videoIds.indices) {
                    val mutable = pl.videoIds.toMutableList()
                    val moved = mutable.removeAt(fromIndex)
                    mutable.add(toIndex, moved)
                    pl.copy(videoIds = mutable)
                } else {
                    pl
                }
            }
            videoLibraryRepository.savePlaylists(updated)
            state.copy(videoLibrary = state.videoLibrary.copy(playlists = updated))
        }
    }

    fun selectVideoLibraryFolder(folderName: String?) {
        _uiState.update { it.copy(videoLibrary = it.videoLibrary.copy(selectedFolderName = folderName)) }
    }

    fun selectInternalFolder(folderName: String?) {
        _uiState.update { it.copy(videoLibrary = it.videoLibrary.copy(selectedInternalFolder = folderName)) }
    }

    fun selectExternalFolder(folderName: String?) {
        _uiState.update { it.copy(videoLibrary = it.videoLibrary.copy(selectedExternalFolder = folderName)) }
    }

    fun selectExternalVolume(volumeName: String?) {
        _uiState.update {
            it.copy(
                videoLibrary = it.videoLibrary.copy(
                    selectedExternalVolumeName = volumeName,
                    selectedExternalFolder = null,
                ),
            )
        }
    }

    fun onExternalTreeGranted(treeUri: Uri, label: String) {
        if (DeviceMediaScanner.isInternalPrimaryTreeUri(treeUri)) {
            _uiState.update {
                it.copy(
                    statusMessage = "Selected folder is on Internal storage. Choose an SD card or USB drive for External.",
                )
            }
            return
        }
        videoLibraryRepository.saveExternalTreeUri(treeUri.toString(), label)
        _uiState.update { state ->
            state.copy(
                videoLibrary = state.videoLibrary.copy(
                    externalTreeUri = treeUri.toString(),
                    externalTreeLabel = label,
                    selectedExternalFolder = null,
                ),
                statusMessage = "Scanning $label…",
            )
        }
        scanExternalTreeAsync(treeUri, label)
    }

    private fun scanExternalTreeAsync(treeUri: Uri, label: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val found = videoLibraryRepository.scanExternalSafFolder(treeUri, label)
            val savedFavs = videoLibraryRepository.loadFavoriteIds().orEmpty()
            val deletedIds = videoLibraryRepository.loadDeletedIds()
            val withFavs = found
                .filterNot { it.id in deletedIds }
                .map { it.copy(isFavorite = it.id in savedFavs) }
            _uiState.update { state ->
                state.copy(
                    videoLibrary = state.videoLibrary.copy(externalVideos = withFavs),
                )
            }
            val latest = _uiState.value
            PlayFiPlaybackController.updateCatalog(latest.allPlayableAudios + latest.allPlayableVideos)
        }
    }

    fun onInternalVideoPicked(uri: Uri) {
        val ctx = getApplication<Application>().applicationContext
        val isExternal = DeviceMediaScanner.isExternalDocumentUri(uri)
        val volumeId = DeviceMediaScanner.extractDocumentVolumeId(uri)?.lowercase()
        viewModelScope.launch(Dispatchers.IO) {
            val extracted = MediaMetadataHelper.extractMediaItem(
                context = ctx,
                uri = uri,
                id = if (isExternal) "ext_vid_${uri.hashCode().toUInt()}" else "int_${uri.hashCode().toUInt()}",
                fallbackType = MediaType.VIDEO,
                folderName = if (isExternal) "External Imports" else "Device Imports",
                isExternalStorage = isExternal,
            ).copy(
                storageVolumeName = volumeId ?: if (isExternal) "external" else "external_primary",
                storageVolumeLabel = if (isExternal) "External Storage" else "Internal Storage",
            )
            val savedFavs = videoLibraryRepository.loadFavoriteIds().orEmpty()
            val newItem = extracted.copy(
                type = MediaType.VIDEO,
                isFavorite = extracted.id in savedFavs,
            )
            _uiState.update { state ->
                if (isExternal) {
                    val updatedExt = (state.videoLibrary.externalVideos.filterNot { it.id == newItem.id } + newItem)
                    state.copy(
                        videoLibrary = state.videoLibrary.copy(externalVideos = updatedExt),
                        statusMessage = "Added \"${newItem.title}\" to External",
                    )
                } else {
                    val updated = state.videoLibrary.internalImportedVideos.filterNot { it.id == newItem.id } + newItem
                    val recent = (listOf(newItem.id) + state.videoLibrary.recentAccessOrder.filterNot { it == newItem.id }).take(100)
                    videoLibraryRepository.saveRecentOrder(recent)
                    state.copy(
                        videoLibrary = state.videoLibrary.copy(
                            internalImportedVideos = updated,
                            recentAccessOrder = recent,
                        ),
                        statusMessage = "Added \"${newItem.title}\" to Internal",
                    )
                }
            }
            val latest = _uiState.value
            PlayFiPlaybackController.updateCatalog(latest.allPlayableAudios + latest.allPlayableVideos)
        }
    }

    // -------------------------------------------------------------------------
    // Dedicated Audio Library State & Storage Access Framework Handlers
    // -------------------------------------------------------------------------

    fun selectAudioLibraryTab(tab: AudioLibraryTab) {
        _uiState.update { it.copy(audioLibrary = it.audioLibrary.copy(selectedTab = tab)) }
    }

    fun setAudioLibrarySort(tab: AudioLibraryTab, sortOption: SortOption) {
        _uiState.update { state ->
            state.copy(
                audioLibrary = state.audioLibrary.copy(
                    sortByTab = state.audioLibrary.sortByTab + (tab to sortOption),
                ),
            )
        }
    }

    fun createAudioPlaylist(rawName: String) {
        val name = rawName.trim()
        if (name.isEmpty()) return
        val newPlaylist = AudioPlaylist(
            id = "apl_${UUID.randomUUID().toString().take(8)}",
            name = name,
            audioIds = emptyList(),
        )
        _uiState.update { state ->
            val updated = state.audioLibrary.playlists + newPlaylist
            audioLibraryRepository.savePlaylists(updated)
            state.copy(
                audioLibrary = state.audioLibrary.copy(playlists = updated),
                statusMessage = "Created playlist \"$name\"",
            )
        }
    }

    fun renameAudioPlaylist(playlistId: String, rawName: String) {
        val name = rawName.trim()
        if (name.isEmpty()) return
        _uiState.update { state ->
            val updated = state.audioLibrary.playlists.map { pl ->
                if (pl.id == playlistId) pl.copy(name = name) else pl
            }
            audioLibraryRepository.savePlaylists(updated)
            state.copy(
                audioLibrary = state.audioLibrary.copy(playlists = updated),
                statusMessage = "Renamed playlist to \"$name\"",
            )
        }
    }

    fun deleteAudioPlaylist(playlistId: String) {
        _uiState.update { state ->
            val updated = state.audioLibrary.playlists.filterNot { it.id == playlistId }
            audioLibraryRepository.savePlaylists(updated)
            state.copy(
                audioLibrary = state.audioLibrary.copy(
                    playlists = updated,
                    selectedPlaylistId = if (state.audioLibrary.selectedPlaylistId == playlistId) null else state.audioLibrary.selectedPlaylistId,
                ),
                statusMessage = "Playlist deleted",
            )
        }
    }

    fun selectAudioPlaylist(playlistId: String?) {
        _uiState.update { it.copy(audioLibrary = it.audioLibrary.copy(selectedPlaylistId = playlistId)) }
    }

    fun moveAudioPlaylist(displayedOrderIds: List<String>, fromIndex: Int, toIndex: Int) {
        _uiState.update { state ->
            val mapById = state.audioLibrary.playlists.associateBy { it.id }
            val reorderedIds = displayedOrderIds.filter { it in mapById }.toMutableList()
            if (fromIndex !in reorderedIds.indices || toIndex !in reorderedIds.indices) {
                return@update state
            }
            val movedId = reorderedIds.removeAt(fromIndex)
            reorderedIds.add(toIndex, movedId)
            val updated = reorderedIds.mapNotNull { mapById[it] } +
                state.audioLibrary.playlists.filterNot { it.id in reorderedIds }
            audioLibraryRepository.savePlaylists(updated)
            state.copy(
                audioLibrary = state.audioLibrary.copy(
                    playlists = updated,
                    sortByTab = state.audioLibrary.sortByTab + (AudioLibraryTab.PLAYLIST to SortOption.RECENT),
                ),
            )
        }
    }

    fun toggleTrackInAudioPlaylist(playlistId: String, audioId: String) {
        _uiState.update { state ->
            val updated = state.audioLibrary.playlists.map { pl ->
                if (pl.id == playlistId) {
                    val nextIds = if (audioId in pl.audioIds) {
                        pl.audioIds.filterNot { it == audioId }
                    } else {
                        pl.audioIds + audioId
                    }
                    pl.copy(audioIds = nextIds)
                } else {
                    pl
                }
            }
            audioLibraryRepository.savePlaylists(updated)
            state.copy(audioLibrary = state.audioLibrary.copy(playlists = updated))
        }
    }

    fun moveTrackInAudioPlaylist(playlistId: String, fromIndex: Int, toIndex: Int) {
        _uiState.update { state ->
            val updated = state.audioLibrary.playlists.map { pl ->
                if (pl.id == playlistId && fromIndex in pl.audioIds.indices && toIndex in pl.audioIds.indices) {
                    val mutable = pl.audioIds.toMutableList()
                    val moved = mutable.removeAt(fromIndex)
                    mutable.add(toIndex, moved)
                    pl.copy(audioIds = mutable)
                } else {
                    pl
                }
            }
            audioLibraryRepository.savePlaylists(updated)
            state.copy(audioLibrary = state.audioLibrary.copy(playlists = updated))
        }
    }

    fun selectAudioArtist(artistName: String?) {
        _uiState.update { it.copy(audioLibrary = it.audioLibrary.copy(selectedArtist = artistName)) }
    }

    fun selectAudioGenre(genreName: String?) {
        _uiState.update { it.copy(audioLibrary = it.audioLibrary.copy(selectedGenre = genreName)) }
    }

    fun selectAudioFolder(folderName: String?) {
        _uiState.update { it.copy(audioLibrary = it.audioLibrary.copy(selectedFolder = folderName)) }
    }

    fun selectAudioInternalFolder(folderName: String?) {
        _uiState.update { it.copy(audioLibrary = it.audioLibrary.copy(selectedInternalFolder = folderName)) }
    }

    fun selectAudioExternalFolder(folderName: String?) {
        _uiState.update { it.copy(audioLibrary = it.audioLibrary.copy(selectedExternalFolder = folderName)) }
    }

    fun selectAudioExternalVolume(volumeName: String?) {
        _uiState.update {
            it.copy(
                audioLibrary = it.audioLibrary.copy(
                    selectedExternalVolumeName = volumeName,
                    selectedExternalFolder = null,
                ),
            )
        }
    }

    fun onExternalAudioTreeGranted(treeUri: Uri, label: String) {
        if (DeviceMediaScanner.isInternalPrimaryTreeUri(treeUri)) {
            _uiState.update {
                it.copy(
                    statusMessage = "Selected folder is on Internal storage. Choose an SD card or USB drive for External.",
                )
            }
            return
        }
        audioLibraryRepository.saveExternalTreeUri(treeUri.toString(), label)
        _uiState.update { state ->
            state.copy(
                audioLibrary = state.audioLibrary.copy(
                    externalTreeUri = treeUri.toString(),
                    externalTreeLabel = label,
                    selectedExternalFolder = null,
                ),
                statusMessage = "Scanning $label…",
            )
        }
        scanExternalAudioTreeAsync(treeUri, label)
    }

    private fun scanExternalAudioTreeAsync(treeUri: Uri, label: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val found = audioLibraryRepository.scanExternalAudioSafFolder(treeUri, label)
            val savedFavs = videoLibraryRepository.loadFavoriteIds().orEmpty()
            val deletedIds = videoLibraryRepository.loadDeletedIds()
            val withFavs = found
                .filterNot { it.id in deletedIds }
                .map { it.copy(isFavorite = it.id in savedFavs) }
            _uiState.update { state ->
                state.copy(
                    audioLibrary = state.audioLibrary.copy(externalAudios = withFavs),
                )
            }
            val latest = _uiState.value
            PlayFiPlaybackController.updateCatalog(latest.allPlayableAudios + latest.allPlayableVideos)
        }
    }

    fun onInternalAudioPicked(uri: Uri) {
        val ctx = getApplication<Application>().applicationContext
        val isExternal = DeviceMediaScanner.isExternalDocumentUri(uri)
        val volumeId = DeviceMediaScanner.extractDocumentVolumeId(uri)?.lowercase()
        viewModelScope.launch(Dispatchers.IO) {
            val extracted = MediaMetadataHelper.extractMediaItem(
                context = ctx,
                uri = uri,
                id = if (isExternal) "ext_aud_${uri.hashCode().toUInt()}" else "int_aud_${uri.hashCode().toUInt()}",
                fallbackType = MediaType.AUDIO,
                folderName = if (isExternal) "External Audio" else "Device Audio",
                isExternalStorage = isExternal,
            ).copy(
                storageVolumeName = volumeId ?: if (isExternal) "external" else "external_primary",
                storageVolumeLabel = if (isExternal) "External Storage" else "Internal Storage",
            )
            val savedFavs = videoLibraryRepository.loadFavoriteIds().orEmpty()
            val newItem = extracted.copy(
                type = MediaType.AUDIO,
                isFavorite = extracted.id in savedFavs,
            )
            _uiState.update { state ->
                if (isExternal) {
                    val updatedExt = (state.audioLibrary.externalAudios.filterNot { it.id == newItem.id } + newItem)
                    state.copy(
                        audioLibrary = state.audioLibrary.copy(externalAudios = updatedExt),
                        statusMessage = "Added \"${newItem.title}\" to External",
                    )
                } else {
                    val updated = state.audioLibrary.internalImportedAudios.filterNot { it.id == newItem.id } + newItem
                    val recent = (listOf(newItem.id) + state.audioLibrary.recentAccessOrder.filterNot { it == newItem.id }).take(100)
                    audioLibraryRepository.saveRecentOrder(recent)
                    state.copy(
                        audioLibrary = state.audioLibrary.copy(
                            internalImportedAudios = updated,
                            recentAccessOrder = recent,
                        ),
                        statusMessage = "Added \"${newItem.title}\" to Internal",
                    )
                }
            }
            val latest = _uiState.value
            PlayFiPlaybackController.updateCatalog(latest.allPlayableAudios + latest.allPlayableVideos)
        }
    }

    // -------------------------------------------------------------------------
    // Universal Overflow Menu Actions (Playlist Picker & Safe File Deletion)
    // -------------------------------------------------------------------------

    fun openPlaylistPicker(item: MediaItem) {
        _uiState.update { it.copy(playlistPickerItemId = item.id) }
    }

    fun dismissPlaylistPicker() {
        _uiState.update { it.copy(playlistPickerItemId = null) }
    }

    fun createAudioPlaylistAndAdd(rawName: String, audioId: String) {
        val name = rawName.trim()
        if (name.isEmpty()) return
        val newPlaylist = AudioPlaylist(
            id = "apl_${UUID.randomUUID().toString().take(8)}",
            name = name,
            audioIds = listOf(audioId),
        )
        _uiState.update { state ->
            val updated = state.audioLibrary.playlists + newPlaylist
            audioLibraryRepository.savePlaylists(updated)
            state.copy(
                audioLibrary = state.audioLibrary.copy(playlists = updated),
                statusMessage = "Added to new playlist \"$name\"",
            )
        }
    }

    fun createVideoPlaylistAndAdd(rawName: String, videoId: String) {
        val name = rawName.trim()
        if (name.isEmpty()) return
        val newPlaylist = VideoPlaylist(
            id = "vpl_${UUID.randomUUID().toString().take(8)}",
            name = name,
            videoIds = listOf(videoId),
        )
        _uiState.update { state ->
            val updated = state.videoLibrary.playlists + newPlaylist
            videoLibraryRepository.savePlaylists(updated)
            state.copy(
                videoLibrary = state.videoLibrary.copy(playlists = updated),
                statusMessage = "Added to new playlist \"$name\"",
            )
        }
    }

    fun requestDeleteMedia(item: MediaItem) {
        _uiState.update { it.copy(pendingDeleteItemId = item.id) }
    }

    fun dismissDeleteDialog() {
        _uiState.update { it.copy(pendingDeleteItemId = null) }
    }

    fun confirmDeleteMedia() {
        val stateSnapshot = _uiState.value
        val item = stateSnapshot.pendingDeleteItem ?: return
        _uiState.update { it.copy(pendingDeleteItemId = null) }

        if (item.storageUri != null) {
            val ctx = getApplication<Application>().applicationContext
            viewModelScope.launch(Dispatchers.IO) {
                when (val result = MediaMetadataHelper.deleteMediaFile(ctx, item)) {
                    DeleteFileResult.Deleted -> removeMediaItemFromState(item, "Deleted \"${item.title}\"")
                    DeleteFileResult.RemovedFromLibraryOnly -> removeMediaItemFromState(item, "Removed \"${item.title}\" from library")
                    is DeleteFileResult.PermissionRequired -> _uiState.update { it.copy(statusMessage = result.message) }
                    is DeleteFileResult.Failed -> _uiState.update { it.copy(statusMessage = result.message) }
                }
            }
        } else {
            removeMediaItemFromState(item, "Deleted \"${item.title}\"")
        }
    }

    private fun removeMediaItemFromState(item: MediaItem, message: String) {
        val id = item.id
        var stoppedVideo = false
        _uiState.update { state ->
            val updatedMedia = state.mediaItems.filterNot { it.id == id }
            val updatedIntVid = state.videoLibrary.internalImportedVideos.filterNot { it.id == id }
            val updatedExtVid = state.videoLibrary.externalVideos.filterNot { it.id == id }
            val updatedIntAud = state.audioLibrary.internalImportedAudios.filterNot { it.id == id }
            val updatedExtAud = state.audioLibrary.externalAudios.filterNot { it.id == id }

            val updatedVidRecent = state.videoLibrary.recentAccessOrder.filterNot { it == id }
            val updatedAudRecent = state.audioLibrary.recentAccessOrder.filterNot { it == id }
            val updatedVidPlaylists = state.videoLibrary.playlists.map { pl ->
                pl.copy(videoIds = pl.videoIds.filterNot { it == id })
            }
            val updatedAudPlaylists = state.audioLibrary.playlists.map { pl ->
                pl.copy(audioIds = pl.audioIds.filterNot { it == id })
            }
            val updatedQueue = state.queueIds.filterNot { it == id }
            val updatedLegacyTracks = state.playlistTracks.mapValues { (_, set) -> set - id }

            videoLibraryRepository.saveRecentOrder(updatedVidRecent)
            audioLibraryRepository.saveRecentOrder(updatedAudRecent)
            videoLibraryRepository.savePlaylists(updatedVidPlaylists)
            audioLibraryRepository.savePlaylists(updatedAudPlaylists)

            val remainingFavs = (updatedMedia + updatedIntVid + updatedExtVid + updatedIntAud + updatedExtAud)
                .filter { it.isFavorite }
                .map { it.id }
                .toSet()
            videoLibraryRepository.saveFavoriteIds(remainingFavs)

            if (item.storageUri == null) {
                val nextDeleted = videoLibraryRepository.loadDeletedIds() + id
                videoLibraryRepository.saveDeletedIds(nextDeleted)
            }

            val nextVideoOverlay = if (state.activeVideoOverlayId == id) {
                stoppedVideo = true
                null
            } else {
                state.activeVideoOverlayId
            }
            val nextAudioId = if (state.currentAudioId == id) {
                updatedQueue.firstOrNull()
                    ?: updatedMedia.firstOrNull { it.type == MediaType.AUDIO }?.id
                    ?: updatedIntAud.firstOrNull()?.id
                    ?: updatedExtAud.firstOrNull()?.id
                    ?: state.currentAudioId
            } else {
                state.currentAudioId
            }

            state.copy(
                mediaItems = updatedMedia,
                currentAudioId = nextAudioId,
                activeVideoOverlayId = nextVideoOverlay,
                isPlaying = if (stoppedVideo) false else state.isPlaying,
                queueIds = updatedQueue,
                playlistTracks = updatedLegacyTracks,
                videoLibrary = state.videoLibrary.copy(
                    internalImportedVideos = updatedIntVid,
                    externalVideos = updatedExtVid,
                    recentAccessOrder = updatedVidRecent,
                    playlists = updatedVidPlaylists,
                ),
                audioLibrary = state.audioLibrary.copy(
                    internalImportedAudios = updatedIntAud,
                    externalAudios = updatedExtAud,
                    recentAccessOrder = updatedAudRecent,
                    playlists = updatedAudPlaylists,
                ),
                statusMessage = message,
            )
        }
        val latestState = _uiState.value
        PlayFiPlaybackController.handleItemDeleted(id, latestState.allPlayableAudios + latestState.allPlayableVideos)
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    override fun onCleared() {
        unregisterMediaStoreObservers()
        mediaStoreRefreshJob?.cancel()
        flushPendingAudioFxSave()
        // Persist playback position/queue synchronously, and DO NOT stop background audio or the Foreground Service.
        PlayFiPlaybackController.persistSession(synchronous = true)
        super.onCleared()
    }

    companion object {
        private const val AUDIO_FX_SAVE_DEBOUNCE_MS = 250L
    }

    /**
     * Injects media items strictly for isolated JVM unit tests.
     * Production builds always discover real device media from MediaStore.
     */
    internal fun setMediaItemsForTesting(items: List<MediaItem>) {
        val savedFavs = videoLibraryRepository.loadFavoriteIds().orEmpty()
        val withFavs = items.map { item ->
            if (item.id in savedFavs) item.copy(isFavorite = true) else item
        }
        val audioIds = withFavs.filter { it.type == MediaType.AUDIO }.map { it.id }
        _uiState.update { state ->
            state.copy(
                mediaItems = withFavs,
                queueIds = audioIds,
                currentAudioId = audioIds.firstOrNull().orEmpty(),
            )
        }
        PlayFiPlaybackController.updateCatalog(withFavs)
    }
}
