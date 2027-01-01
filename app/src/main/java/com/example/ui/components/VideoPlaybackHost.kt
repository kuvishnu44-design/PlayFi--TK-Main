package com.example.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.view.Surface
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.audio.AudioFxConfig
import com.example.audio.AudioOutputHealthStatus
import com.example.audio.AudioOutputRoute
import com.example.audio.PlayFiPcmAudioPlayer
import com.example.audio.PlayFiSeekCoordinator
import com.example.audio.PlayFiSessionAudioFx
import com.example.audio.PlayFiVideoAudioSync
import com.example.audio.SeekBarrierDecision
import com.example.model.MediaItem
import com.example.model.SubtitleParser
import com.example.model.SubtitleTrack
import com.example.model.VideoColorAdjustState
import com.example.model.VideoPlaybackError
import com.example.model.VideoPlaybackErrorClassifier
import com.example.model.VideoPlaybackErrorProbe
import com.example.model.VideoSizeMode
import com.example.service.PauseReason
import com.example.service.PlayFiPlaybackController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

enum class VideoStageDisplayMode {
    FULLSCREEN,
    FLOATING,
    PIP,
    HIDDEN_AUDIO_ONLY,
}

private val SharedPlayerReleaseExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "PlayFi-PlayerRelease").apply { isDaemon = true }
}

/**
 * Shared Compose state holder connecting the single live [SharedVideoPlaybackEngine]
 * with [VideoPlayerScreen] controls, [MiniFloatingVideoPlayer], and [PipVideoSurface].
 */
@Stable
class VideoStageUiState(
    initialPositionSeconds: Int,
    initialVolume: Float,
) {
    var isLocked by mutableStateOf(false)
    var controlsVisible by mutableStateOf(true)
    var isLandscapeRequested by mutableStateOf(true)
    var showColorAdjustPanel by mutableStateOf(false)
    var showPlaylistPanel by mutableStateOf(false)
    var sizeMenuExpanded by mutableStateOf(false)
    var speedMenuExpanded by mutableStateOf(false)
    var ccMenuExpanded by mutableStateOf(false)
    var overflowMenuExpanded by mutableStateOf(false)

    var brightness by mutableFloatStateOf(0.72f)
    var volume by mutableFloatStateOf(initialVolume)

    internal var gestureHudOrdinal by mutableIntStateOf(0)
    var seekPreviewSeconds by mutableIntStateOf(initialPositionSeconds.coerceAtLeast(0))
    var seekPreviewMs by mutableLongStateOf(initialPositionSeconds.coerceAtLeast(0) * 1000L)
    var seekDeltaSeconds by mutableIntStateOf(0)

    var subtitleTrack by mutableStateOf<SubtitleTrack?>(null)
    var embeddedCaptionText by mutableStateOf<String?>(null)
    var subtitlePositionMs by mutableLongStateOf(initialPositionSeconds.coerceAtLeast(0) * 1000L)

    var realDurationMs by mutableLongStateOf(0L)
    var displayedSeconds by mutableIntStateOf(initialPositionSeconds.coerceAtLeast(0))
    var isUserSeeking by mutableStateOf(false)
    var sliderSeekSeconds by mutableIntStateOf(initialPositionSeconds.coerceAtLeast(0))

    var playbackError by mutableStateOf<VideoPlaybackError?>(null)
    var retryAttempt by mutableIntStateOf(0)
    var playbackErrorToken by mutableLongStateOf(0L)

    var isPrepared by mutableStateOf(false)
    var hasFirstVideoFrame by mutableStateOf(false)
    var videoWidthPx by mutableIntStateOf(0)
    var videoHeightPx by mutableIntStateOf(0)

    val livePositionMsRef = AtomicLong(initialPositionSeconds.coerceAtLeast(0) * 1000L)
    var isVerticalGestureActive: Boolean = false
    var isHorizontalGestureActive: Boolean = false

    fun clearPlaybackError() {
        playbackError = null
        playbackErrorToken += 1L
    }

    fun showPlaybackError(error: VideoPlaybackError): Long {
        val nextToken = playbackErrorToken + 1L
        playbackErrorToken = nextToken
        playbackError = error
        isLocked = false
        controlsVisible = true
        return nextToken
    }

    fun resetForVideo(initialPositionSeconds: Int) {
        val safeSec = initialPositionSeconds.coerceAtLeast(0)
        val safeMs = safeSec.toLong() * 1000L
        subtitleTrack = null
        embeddedCaptionText = null
        subtitlePositionMs = safeMs
        realDurationMs = 0L
        displayedSeconds = safeSec
        isUserSeeking = false
        sliderSeekSeconds = safeSec
        seekPreviewSeconds = safeSec
        seekPreviewMs = safeMs
        seekDeltaSeconds = 0
        playbackError = null
        retryAttempt = 0
        playbackErrorToken += 1L
        isPrepared = false
        hasFirstVideoFrame = false
        videoWidthPx = 0
        videoHeightPx = 0
        livePositionMsRef.set(safeMs)
    }

    fun dismissMenus(): Boolean {
        val anyOpen = sizeMenuExpanded || speedMenuExpanded || ccMenuExpanded || overflowMenuExpanded
        if (anyOpen) {
            sizeMenuExpanded = false
            speedMenuExpanded = false
            ccMenuExpanded = false
            overflowMenuExpanded = false
        }
        return anyOpen
    }
}

@Stable
private class SharedVideoPlaybackRuntime(
    initialSeekSeq: Long,
) {
    @Volatile
    var mediaPlayer: MediaPlayer? = null

    @Volatile
    var mediaPlayerVideoId: String? = null

    @Volatile
    var videoAudioPlayer: PlayFiPcmAudioPlayer? = null

    @Volatile
    var externalAudioSink: PlayFiPlaybackController.ExternalVideoAudioSink? = null

    @Volatile
    var usingFallbackSessionFx: Boolean = false

    @Volatile
    var isPlayerPrepared: Boolean = false

    @Volatile
    var isSeekingForSync: Boolean = false

    @Volatile
    var seekStartedAtElapsedMs: Long = 0L

    @Volatile
    var playbackStableSinceWallMs: Long = 0L

    @Volatile
    var lastAudioResyncWallMs: Long = 0L

    @Volatile
    var lastAudioSeekTargetMs: Long = 0L

    @Volatile
    var consecutiveDriftCount: Int = 0

    @Volatile
    var consecutiveRateDriftCount: Int = 0

    @Volatile
    var autoResyncAttempts: Int = 0

    @Volatile
    var currentDriftRatio: Float = 1.0f

    @Volatile
    var inFlightVideoSeekGen: Long = 0L

    @Volatile
    var handledSeekSeq: Long = initialSeekSeq

    @Volatile
    var seekBaselineControllerSeq: Long = initialSeekSeq

    @Volatile
    var lastPolledSec: Int = -1

    @Volatile
    var lastHandledRouteSeq: Long = 0L

    @Volatile
    var lastDirectSinkRoute: AudioOutputRoute = AudioOutputRoute.UNKNOWN

    @Volatile
    var lastDirectSinkRouteWallMs: Long = 0L

    @Volatile
    var audioUnhealthySinceWallMs: Long = 0L

    @Volatile
    var lastSubtitleTrackCached: SubtitleTrack? = null

    @Volatile
    var lastSubtitleTextCached: String? = null

    var lastScrubPreviewSeekWallMs: Long = 0L

    @Volatile
    var pendingPreviewSeekMs: Long = -1L

    @Volatile
    var lastPreviewSeekAtMs: Long = 0L

    val seekCoordinator = PlayFiSeekCoordinator()
    val videoSessionFx = PlayFiSessionAudioFx()

    var observedMediaPlayer by mutableStateOf<MediaPlayer?>(null)
    var observedAudioPlayer by mutableStateOf<PlayFiPcmAudioPlayer?>(null)
    var observedUsingFallbackFx by mutableStateOf(false)
    var observedPrepared by mutableStateOf(false)
    var activeVideoSurface by mutableStateOf<Surface?>(null)
    var textureViewRef by mutableStateOf<PlayFiVideoGlTextureView?>(null)
    var surfaceGeneration by mutableIntStateOf(0)
    var videoWidthPx by mutableIntStateOf(0)
    var videoHeightPx by mutableIntStateOf(0)
}

internal fun shouldIgnoreStalePreviewSeekComplete(
    previewMs: Long,
    previewAgeMs: Long,
    targetMs: Long,
    actualMs: Long,
): Boolean =
    previewMs >= 0L &&
        previewAgeMs in 0L..1_000L &&
        abs(previewMs - targetMs) > 2_000L &&
        abs(actualMs - previewMs) * 2L < abs(actualMs - targetMs)

/**
 * Computes a valid Android Picture-in-Picture aspect ratio clamped to [1:2.39, 2.39:1].
 */
fun computeSafePipAspectRatio(videoWidthPx: Int, videoHeightPx: Int): Rational {
    if (videoWidthPx <= 0 || videoHeightPx <= 0) {
        return Rational(16, 9)
    }
    val ratio = videoWidthPx.toDouble() / videoHeightPx.toDouble()
    return when {
        ratio > 2.35 -> Rational(235, 100)
        ratio < (1.0 / 2.35) -> Rational(100, 235)
        else -> {
            val scaledW = (ratio * 1000.0).toInt().coerceIn(426, 2350)
            Rational(scaledW, 1000)
        }
    }
}

internal fun applyMediaPlayerPlaybackSpeed(
    mp: MediaPlayer,
    speed: Float,
    shouldBePlaying: Boolean,
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        val clamped = speed.coerceIn(0.25f, 3.0f)
        runCatching {
            val currentParams = runCatching { mp.playbackParams }.getOrNull()
            val curSpeed = currentParams?.speed ?: 1.0f
            val curPitch = currentParams?.pitch ?: 1.0f
            // Avoid forcing MediaPlayer's software time-stretcher/resampler when speed is already 1.0x (or unchanged)
            if (abs(curSpeed - clamped) < 0.005f && abs(curPitch - 1.0f) < 0.005f) {
                return
            }
            // When starting at normal 1.0x speed without an existing non-1.0 override, don't touch playbackParams
            if (!shouldBePlaying && abs(clamped - 1.0f) < 0.005f && abs(curSpeed - 1.0f) < 0.005f) {
                return
            }
            val params = currentParams ?: PlaybackParams()
            params.speed = clamped
            params.pitch = 1.0f
            mp.playbackParams = params
            // On some Android builds, setting PlaybackParams while paused can resume playback automatically
            if (!shouldBePlaying && mp.isPlaying) {
                mp.pause()
            }
        }
    }
}

/**
 * Single persistent hardware video playback engine shared across full-screen,
 * in-app floating player, and Android system Picture-in-Picture windows.
 *
 * Uses [PlayFiVideoGlTextureView] so the live GPU video surface stays mounted inside
 * the exact same Compose slot across layout transitions—preventing duplicate engines,
 * black flashes, frozen frames, and audio interruptions.
 */
@Composable
fun SharedVideoPlaybackEngine(
    video: MediaItem,
    isPlaying: Boolean,
    positionSeconds: Int,
    videoSizeMode: VideoSizeMode,
    playbackSpeed: Float,
    closedCaptionsEnabled: Boolean,
    colorAdjust: VideoColorAdjustState,
    isAudioFxOpen: Boolean,
    isInPictureInPicture: Boolean,
    displayMode: VideoStageDisplayMode,
    stageState: VideoStageUiState,
    onVideoCompleted: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val realVideoUri = video.storageUri?.takeIf { it.isNotBlank() }

    // Keep displayed clock synchronized for bundled sample videos without a real URI
    LaunchedEffect(realVideoUri, positionSeconds) {
        if (realVideoUri == null && !stageState.isUserSeeking) {
            val sec = positionSeconds.coerceAtLeast(0)
            val ms = sec.toLong() * 1000L
            stageState.displayedSeconds = sec
            stageState.subtitlePositionMs = ms
            stageState.livePositionMsRef.set(ms)
        }
    }

    // Keep screen awake whenever video is actively playing outside AudioFX
    val view = LocalView.current
    DisposableEffect(view, isPlaying, isAudioFxOpen) {
        val prev = view.keepScreenOn
        view.keepScreenOn = isPlaying && !isAudioFxOpen
        onDispose {
            view.keepScreenOn = prev
        }
    }

    Box(
        modifier = modifier.clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        if (realVideoUri != null) {
            key(realVideoUri) {
                SharedRealVideoEngine(
                    video = video,
                    realVideoUri = realVideoUri,
                    isPlaying = isPlaying,
                    positionSeconds = positionSeconds,
                    videoSizeMode = videoSizeMode,
                    playbackSpeed = playbackSpeed,
                    closedCaptionsEnabled = closedCaptionsEnabled,
                    colorAdjust = colorAdjust,
                    isAudioFxOpen = isAudioFxOpen,
                    isInPictureInPicture = isInPictureInPicture,
                    displayMode = displayMode,
                    stageState = stageState,
                    onVideoCompleted = onVideoCompleted,
                )
            }
            // Show crisp thumbnail placeholder strictly until the first decoded frame renders
            if (!stageState.hasFirstVideoFrame) {
                SharedThumbnailVideoFallback(
                    video = video,
                    videoSizeMode = videoSizeMode,
                    colorAdjust = colorAdjust,
                )
            }
        } else {
            SharedThumbnailVideoFallback(
                video = video,
                videoSizeMode = videoSizeMode,
                colorAdjust = colorAdjust,
            )
        }
    }
}

@Composable
private fun SharedThumbnailVideoFallback(
    video: MediaItem,
    videoSizeMode: VideoSizeMode,
    colorAdjust: VideoColorAdjustState,
) {
    val videoContentScale = when (videoSizeMode) {
        VideoSizeMode.ORIGINAL -> ContentScale.None
        VideoSizeMode.FIT -> ContentScale.Fit
        VideoSizeMode.FILL -> ContentScale.Crop
        VideoSizeMode.STRETCH -> ContentScale.FillBounds
        VideoSizeMode.SIXTEEN_NINE -> ContentScale.Crop
    }
    val colorFilter = remember(colorAdjust) { buildVideoColorFilter(colorAdjust) }
    val smoothRadius = if (colorAdjust.smoothEnabled && colorAdjust.smooth > 0f) {
        (colorAdjust.smooth / 100f * 3.0f).dp
    } else {
        0.dp
    }
    val mod = when (videoSizeMode) {
        VideoSizeMode.SIXTEEN_NINE -> Modifier
            .fillMaxHeight()
            .aspectRatio(16f / 9f)
        else -> Modifier.fillMaxSize()
    }.then(if (smoothRadius > 0.dp) Modifier.blur(smoothRadius) else Modifier)

    MediaThumbnailImage(
        item = video,
        contentDescription = video.title,
        contentScale = videoContentScale,
        colorFilter = colorFilter,
        modifier = mod,
    )
}

@Composable
private fun SharedRealVideoEngine(
    video: MediaItem,
    realVideoUri: String,
    isPlaying: Boolean,
    positionSeconds: Int,
    videoSizeMode: VideoSizeMode,
    playbackSpeed: Float,
    closedCaptionsEnabled: Boolean,
    colorAdjust: VideoColorAdjustState,
    isAudioFxOpen: Boolean,
    isInPictureInPicture: Boolean,
    displayMode: VideoStageDisplayMode,
    stageState: VideoStageUiState,
    onVideoCompleted: () -> Unit,
) {
    val context = LocalContext.current
    val hostActivity = remember(context) {
        var ctx: Context? = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) break
            ctx = ctx.baseContext
        }
        ctx as? Activity
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val errorProbeScope = rememberCoroutineScope()

    val runtime = remember(realVideoUri) {
        SharedVideoPlaybackRuntime(
            initialSeekSeq = PlayFiPlaybackController.state.value.seekRequestSeq,
        )
    }

    val liveAudioFxConfig by PlayFiPlaybackController.audioFxConfig.collectAsStateWithLifecycle()
    val liveHeadphonesConnected by PlayFiPlaybackController.headphonesConnected.collectAsStateWithLifecycle()
    val liveOutputRoute by PlayFiPlaybackController.activeOutputRoute.collectAsStateWithLifecycle()
    val outputRouteChangeSeq by PlayFiPlaybackController.outputRouteChangeSeq.collectAsStateWithLifecycle()
    val initialRouteSeq = remember(realVideoUri) {
        PlayFiPlaybackController.outputRouteChangeSeq.value.also {
            runtime.lastHandledRouteSeq = it
        }
    }
    val initialIsDucked = remember(realVideoUri) {
        PlayFiPlaybackController.state.value.isDucked
    }
    val isAudioDucked by remember {
        PlayFiPlaybackController.state
            .map { it.isDucked }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = initialIsDucked)
    val seekRequestSeq by remember {
        PlayFiPlaybackController.state
            .map { it.seekRequestSeq }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = runtime.handledSeekSeq)

    val latestVideoId by rememberUpdatedState(video.id)
    val latestIsPlaying by rememberUpdatedState(isPlaying)
    val latestPlaybackSpeed by rememberUpdatedState(playbackSpeed)
    val latestOnVideoCompleted by rememberUpdatedState(onVideoCompleted)
    val latestIsAudioFxOpen by rememberUpdatedState(isAudioFxOpen)
    val latestIsInPip by rememberUpdatedState(isInPictureInPicture)
    val latestPositionSeconds by rememberUpdatedState(positionSeconds)
    val latestClosedCaptionsEnabled by rememberUpdatedState(closedCaptionsEnabled)
    val hasKnownDuration by rememberUpdatedState(
        stageState.realDurationMs >= 1000L || video.durationSeconds > 0,
    )
    val latestDurationMs by rememberUpdatedState(
        if (stageState.realDurationMs >= 1000L) {
            stageState.realDurationMs
        } else {
            video.durationSeconds.coerceAtLeast(1).toLong() * 1000L
        },
    )

    fun handleSeekBarrierDecision(
        player: MediaPlayer,
        gen: Long,
        decision: SeekBarrierDecision,
    ) {
        if (runtime.mediaPlayer !== player) return
        when (decision) {
            SeekBarrierDecision.IGNORE_OBSOLETE,
            SeekBarrierDecision.WAIT_FOR_PEER -> Unit

            SeekBarrierDecision.REALIGN_AUDIO_TO_VIDEO -> {
                val audioPlayer = runtime.videoAudioPlayer
                val alignedMs = runtime.seekCoordinator.videoLandedMs.coerceAtLeast(0L)
                // Avoid a pointless second flush/decode when starting from 0 and the container's
                // initial audio priming/edit-list PTS starts within 500 ms of 0.
                val benignInitialZeroOffset =
                    runtime.seekCoordinator.targetPositionMs == 0L &&
                        alignedMs == 0L &&
                        runtime.seekCoordinator.audioPreparedPtsMs <= 500L
                if (!runtime.usingFallbackSessionFx && audioPlayer != null && !benignInitialZeroOffset) {
                    runtime.seekCoordinator.markAudioRealigned(gen)
                    runtime.lastAudioSeekTargetMs = alignedMs
                    runtime.lastAudioResyncWallMs = SystemClock.elapsedRealtime()
                    audioPlayer.seekToSynced(
                        positionMs = alignedMs.toInt(),
                        seekGen = gen,
                        awaitSyncedStart = true,
                    ) { cbGen, actualAudioPtsMs ->
                        mainHandler.post {
                            if (runtime.mediaPlayer === player) {
                                val nextDecision = runtime.seekCoordinator.onAudioSeekPrepared(
                                    gen = cbGen,
                                    actualAudioPtsMs = actualAudioPtsMs,
                                    audioRequired = !runtime.usingFallbackSessionFx && runtime.videoAudioPlayer != null,
                                )
                                handleSeekBarrierDecision(player, cbGen, nextDecision)
                            }
                        }
                    }
                } else {
                    val nextDecision = runtime.seekCoordinator.onAudioSeekPrepared(
                        gen = gen,
                        actualAudioPtsMs = alignedMs,
                        audioRequired = false,
                    )
                    handleSeekBarrierDecision(player, gen, nextDecision)
                }
            }

            SeekBarrierDecision.RELEASE_SYNCED -> {
                runtime.isSeekingForSync = false
                runtime.seekStartedAtElapsedMs = 0L
                runtime.consecutiveDriftCount = 0
                runtime.consecutiveRateDriftCount = 0
                runtime.autoResyncAttempts = 0
                runtime.currentDriftRatio = 1.0f
                val nowMs = SystemClock.elapsedRealtime()
                runtime.playbackStableSinceWallMs = nowMs
                runtime.lastAudioResyncWallMs = nowMs
                val landedMs = runtime.seekCoordinator.videoLandedMs.coerceAtLeast(0L)
                if (!stageState.isUserSeeking) {
                    stageState.livePositionMsRef.set(landedMs)
                    val landedSec = (landedMs / 1000L).toInt()
                    stageState.displayedSeconds = landedSec
                    if (latestClosedCaptionsEnabled && stageState.subtitleTrack != null) {
                        stageState.subtitlePositionMs = landedMs
                    }
                    runtime.lastPolledSec = landedSec
                    PlayFiPlaybackController.updateVideoPositionMsFromPlayer(
                        positionMs = landedMs,
                        persist = false,
                        expectedSeekSeq = runtime.seekBaselineControllerSeq,
                    )
                }
                val audioPlayer = runtime.videoAudioPlayer
                val shouldStart = latestIsPlaying && runtime.isPlayerPrepared && !stageState.isUserSeeking
                if (shouldStart) {
                    applyMediaPlayerPlaybackSpeed(player, latestPlaybackSpeed, shouldBePlaying = true)
                    if (!runtime.usingFallbackSessionFx && audioPlayer != null) {
                        audioPlayer.setDriftCompensationRatio(1.0f)
                        audioPlayer.setPlaybackSpeed(latestPlaybackSpeed)
                        audioPlayer.resumeSynced(gen)
                    }
                    runCatching {
                        if (!player.isPlaying) player.start()
                    }
                } else {
                    if (!runtime.usingFallbackSessionFx) {
                        audioPlayer?.pause()
                    }
                    runCatching {
                        if (player.isPlaying) player.pause()
                    }
                }
            }
        }
    }

    fun launchCoordinatedSeek(
        player: MediaPlayer,
        targetMs: Long,
        gen: Long,
    ) {
        if (runtime.mediaPlayer !== player || !runtime.isPlayerPrepared) return
        val nowMs = SystemClock.elapsedRealtime()
        runtime.isSeekingForSync = true
        runtime.seekStartedAtElapsedMs = nowMs
        runtime.playbackStableSinceWallMs = nowMs
        runtime.consecutiveDriftCount = 0
        runtime.consecutiveRateDriftCount = 0
        runtime.autoResyncAttempts = 0
        runtime.currentDriftRatio = 1.0f
        runtime.inFlightVideoSeekGen = gen
        runtime.lastAudioSeekTargetMs = targetMs
        runtime.lastAudioResyncWallMs = nowMs

        val audioPlayer = runtime.videoAudioPlayer
        if (!runtime.usingFallbackSessionFx && audioPlayer != null) {
            audioPlayer.setDriftCompensationRatio(1.0f)
            audioPlayer.pauseForSeek()
        }
        runCatching {
            if (player.isPlaying) player.pause()
        }

        if (!runtime.usingFallbackSessionFx && audioPlayer != null) {
            audioPlayer.seekToSynced(
                positionMs = targetMs.toInt(),
                seekGen = gen,
                awaitSyncedStart = true,
            ) { cbGen, actualAudioPtsMs ->
                mainHandler.post {
                    if (runtime.mediaPlayer === player) {
                        val decision = runtime.seekCoordinator.onAudioSeekPrepared(
                            gen = cbGen,
                            actualAudioPtsMs = actualAudioPtsMs,
                            audioRequired = !runtime.usingFallbackSessionFx && runtime.videoAudioPlayer != null,
                        )
                        handleSeekBarrierDecision(player, cbGen, decision)
                    }
                }
            }
        }

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                player.seekTo(targetMs, MediaPlayer.SEEK_CLOSEST_SYNC)
            } else {
                player.seekTo(targetMs.toInt())
            }
        }.onFailure {
            val decision = runtime.seekCoordinator.onVideoSeekComplete(
                gen = gen,
                actualVideoMs = targetMs,
                audioRequired = !runtime.usingFallbackSessionFx && runtime.videoAudioPlayer != null,
            )
            handleSeekBarrierDecision(player, gen, decision)
        }
    }

    fun switchToFallbackSessionFx(
        player: MediaPlayer,
        failingAudioPlayer: PlayFiPcmAudioPlayer?,
        reason: String,
    ) {
        if (runtime.mediaPlayer !== player || runtime.usingFallbackSessionFx) return
        if (failingAudioPlayer != null && runtime.videoAudioPlayer !== failingAudioPlayer) return
        Log.w(
            VIDEO_LOG_TAG,
            "switchToFallbackSessionFx reason=$reason prepared=${runtime.isPlayerPrepared} " +
                "route=${PlayFiPlaybackController.activeOutputRoute.value} " +
                "diag=${failingAudioPlayer?.diagnosticStatus()}",
        )
        runtime.videoAudioPlayer = null
        runtime.observedAudioPlayer = null
        runtime.usingFallbackSessionFx = true
        runtime.observedUsingFallbackFx = true
        runtime.audioUnhealthySinceWallMs = 0L
        // Immediately zero gain and mark released BEFORE unmuting MediaPlayer to eliminate duplicate audio overlap.
        failingAudioPlayer?.silenceAndReleaseForFallback()
        if (runtime.isPlayerPrepared) {
            val activeRoute = PlayFiPlaybackController.activeOutputRoute.value
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && activeRoute != AudioOutputRoute.UNKNOWN) {
                val preferred = PlayFiPlaybackController.preferredOutputDeviceFor(activeRoute)
                runCatching {
                    if (!player.setPreferredDevice(preferred) && preferred != null) {
                        player.setPreferredDevice(null)
                    }
                }.onFailure {
                    if (preferred != null) runCatching { player.setPreferredDevice(null) }
                }
            }
            // Unmute immediately before attaching platform FX so an OEM DynamicsProcessing
            // failure or delay can never leave fallback video audio stuck at (0f, 0f).
            runCatching { player.setVolume(1f, 1f) }
            val activeCfg = PlayFiPlaybackController.audioFxConfig.value
            runtime.videoSessionFx.attach(
                mediaPlayer = player,
                initialConfig = activeCfg,
                ducked = PlayFiPlaybackController.state.value.isDucked,
            )
            runtime.videoSessionFx.applyConfig(activeCfg)
        }
        if (runtime.seekCoordinator.isSeeking) {
            val gen = runtime.inFlightVideoSeekGen
            if (runtime.seekCoordinator.videoCompletedGen == gen) {
                val decision = runtime.seekCoordinator.onVideoSeekComplete(
                    gen = gen,
                    actualVideoMs = runtime.seekCoordinator.videoLandedMs,
                    audioRequired = false,
                )
                handleSeekBarrierDecision(player, gen, decision)
            } else if (runtime.seekCoordinator.forceCompleteOnTimeout(gen)) {
                runtime.isSeekingForSync = false
                runtime.seekStartedAtElapsedMs = 0L
                if (latestIsPlaying && runtime.isPlayerPrepared && !stageState.isUserSeeking) {
                    runCatching { if (!player.isPlaying) player.start() }
                }
            }
        } else if (latestIsPlaying && runtime.isPlayerPrepared && !stageState.isUserSeeking) {
            runCatching { if (!player.isPlaying) player.start() }
        }
    }

    fun captureLiveVideoPosition(mp: MediaPlayer?, targetVideoId: String?, persist: Boolean) {
        if (mp == null || !runtime.isPlayerPrepared || targetVideoId.isNullOrBlank()) return
        val activeId = PlayFiPlaybackController.state.value.activeVideoOverlayId
        if (activeId != null && activeId != targetVideoId) return
        val rawLiveMs = runCatching { mp.currentPosition.toLong() }.getOrDefault(-1L)
        val liveMs = if (runtime.seekCoordinator.isSeeking) {
            runtime.seekCoordinator.targetPositionMs
        } else {
            rawLiveMs
        }
        if (liveMs >= 0L) {
            stageState.livePositionMsRef.set(liveMs)
            val liveSec = (liveMs / 1000L).toInt()
            stageState.displayedSeconds = liveSec
            if (latestClosedCaptionsEnabled && stageState.subtitleTrack != null) {
                stageState.subtitlePositionMs = liveMs
            }
            runtime.lastPolledSec = liveSec
            if (activeId == targetVideoId) {
                PlayFiPlaybackController.updateVideoPositionMsFromPlayer(
                    positionMs = liveMs,
                    persist = persist,
                    expectedSeekSeq = runtime.seekBaselineControllerSeq,
                )
            } else if (persist) {
                val knownDurMs = maxOf(
                    stageState.realDurationMs,
                    video.durationSeconds.coerceAtLeast(0).toLong() * 1000L,
                )
                PlayFiPlaybackController.saveVideoResumePositionMs(
                    videoId = targetVideoId,
                    positionMs = liveMs,
                    durationMs = knownDurMs,
                    synchronous = true,
                )
            }
        }
    }

    fun releaseCurrentPlayer() {
        val old = runtime.mediaPlayer
        val oldAudio = runtime.videoAudioPlayer
        val oldVideoId = runtime.mediaPlayerVideoId
        captureLiveVideoPosition(old, oldVideoId, persist = true)
        runtime.seekCoordinator.reset()
        runtime.inFlightVideoSeekGen = 0L
        runtime.pendingPreviewSeekMs = -1L
        runtime.lastPreviewSeekAtMs = 0L
        runtime.isPlayerPrepared = false
        runtime.observedPrepared = false
        stageState.isPrepared = false
        runtime.isSeekingForSync = false
        runtime.consecutiveDriftCount = 0
        runtime.autoResyncAttempts = 0
        runtime.currentDriftRatio = 1.0f
        runtime.usingFallbackSessionFx = false
        runtime.observedUsingFallbackFx = false
        runtime.audioUnhealthySinceWallMs = 0L
        runtime.lastSubtitleTrackCached = null
        runtime.lastSubtitleTextCached = null
        runtime.externalAudioSink?.let { PlayFiPlaybackController.unregisterExternalVideoAudioSink(it) }
        runtime.externalAudioSink = null
        runtime.videoAudioPlayer = null
        runtime.observedAudioPlayer = null
        runtime.videoSessionFx.release()
        runtime.mediaPlayer = null
        runtime.observedMediaPlayer = null
        runtime.mediaPlayerVideoId = null
        oldAudio?.pause()
        if (old != null) {
            runCatching { old.setOnTimedTextListener(null) }
            runCatching { old.setOnPreparedListener(null) }
            runCatching { old.setOnSeekCompleteListener(null) }
            runCatching { old.setOnVideoSizeChangedListener(null) }
            runCatching { old.setOnCompletionListener(null) }
            runCatching { old.setOnErrorListener(null) }
            runCatching { old.setVolume(0f, 0f) }
            runCatching { old.setSurface(null) }
        }
        if (oldAudio != null || old != null) {
            SharedPlayerReleaseExecutor.execute {
                runCatching { oldAudio?.release() }
                if (old != null) {
                    runCatching { old.stop() }
                    runCatching { old.release() }
                }
            }
        }
    }

    // Lifecycle handling: keep GL rendering and playback alive during Android PiP ON_PAUSE
    DisposableEffect(lifecycleOwner, realVideoUri, runtime.textureViewRef) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    runtime.textureViewRef?.onResume()
                    runtime.textureViewRef?.requestRender()
                    val mp = runtime.mediaPlayer
                    val ctrlSnap = PlayFiPlaybackController.state.value
                    if (mp != null &&
                        runtime.isPlayerPrepared &&
                        latestIsPlaying &&
                        !stageState.isUserSeeking &&
                        !runtime.seekCoordinator.isSeeking &&
                        ctrlSnap.seekRequestSeq == runtime.handledSeekSeq
                    ) {
                        if (!runtime.usingFallbackSessionFx) {
                            runtime.videoAudioPlayer?.resume()
                        }
                        runCatching {
                            if (!mp.isPlaying) {
                                applyMediaPlayerPlaybackSpeed(mp, latestPlaybackSpeed, shouldBePlaying = true)
                                if (!mp.isPlaying) mp.start()
                            }
                        }
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    val inSystemPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                        hostActivity?.isInPictureInPictureMode == true
                    val keepAliveForPip = latestIsInPip || inSystemPip
                    if (!latestIsAudioFxOpen && !keepAliveForPip) {
                        captureLiveVideoPosition(runtime.mediaPlayer, runtime.mediaPlayerVideoId, persist = true)
                    }
                    if (!keepAliveForPip && !latestIsAudioFxOpen) {
                        runtime.textureViewRef?.onPause()
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    val inSystemPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                        hostActivity?.isInPictureInPictureMode == true
                    val changingConfigs = hostActivity?.isChangingConfigurations == true
                    val keepAliveForPip = latestIsInPip || inSystemPip || changingConfigs
                    if (!latestIsAudioFxOpen && !keepAliveForPip) {
                        captureLiveVideoPosition(runtime.mediaPlayer, runtime.mediaPlayerVideoId, persist = true)
                        runtime.videoAudioPlayer?.pause()
                        val mp = runtime.mediaPlayer
                        if (mp != null && runtime.isPlayerPrepared) {
                            runCatching {
                                if (mp.isPlaying) mp.pause()
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Suppress GL shader/swap work while hidden behind AudioFxScreen (draining SurfaceTexture so MediaCodec never stalls)
    LaunchedEffect(displayMode, runtime.textureViewRef) {
        val tv = runtime.textureViewRef ?: return@LaunchedEffect
        val isHidden = displayMode == VideoStageDisplayMode.HIDDEN_AUDIO_ONLY
        tv.setRenderSuppressed(isHidden)
        if (!isHidden) {
            tv.onResume()
            tv.requestRender()
        }
    }

    // Prepare or re-prepare MediaPlayer ONLY when the active GL Surface, surface generation, URI, or retry changes
    DisposableEffect(realVideoUri, runtime.activeVideoSurface, runtime.surfaceGeneration, stageState.retryAttempt) {
        val surface = runtime.activeVideoSurface
        if (surface == null || !surface.isValid) {
            onDispose { }
        } else {
            releaseCurrentPlayer()
            stageState.clearPlaybackError()
            stageState.hasFirstVideoFrame = false
            val mp = MediaPlayer()
            val boundVideoId = latestVideoId
            val initialSnap = PlayFiPlaybackController.state.value
            val initialRawMs = if (initialSnap.activeVideoOverlayId == boundVideoId && initialSnap.positionMs > 0L) {
                initialSnap.positionMs
            } else {
                latestPositionSeconds.coerceAtLeast(0).toLong() * 1000L
            }
            val knownDurMs = video.durationSeconds.coerceAtLeast(0).toLong() * 1000L
            val initialStartMs = if (knownDurMs > 0L && initialRawMs >= (knownDurMs - 2_000L).coerceAtLeast(1_000L)) {
                0L
            } else {
                initialRawMs.coerceAtLeast(0L)
            }
            runtime.lastAudioSeekTargetMs = initialStartMs
            runtime.lastAudioResyncWallMs = SystemClock.elapsedRealtime()

            lateinit var pcmVideoAudio: PlayFiPcmAudioPlayer
            pcmVideoAudio = PlayFiPcmAudioPlayer(
                context = context.applicationContext,
                uriString = realVideoUri,
                initialConfig = PlayFiPlaybackController.audioFxConfig.value,
                startPositionMs = initialStartMs.toInt(),
                initialSpeed = latestPlaybackSpeed,
                initialDucked = initialSnap.isDucked,
                startPaused = true,
                videoSyncMode = true,
                onNoAudioTrack = {
                    if (runtime.mediaPlayer === mp && runtime.videoAudioPlayer === pcmVideoAudio) {
                        // Switch to fallback session FX so MediaPlayer is unmuted if it decodes
                        // an audio stream that MediaExtractor failed to detect (harmless if silent).
                        switchToFallbackSessionFx(mp, pcmVideoAudio, "onNoAudioTrack")
                    }
                },
                onError = { err ->
                    switchToFallbackSessionFx(mp, pcmVideoAudio, "onError:${err.javaClass.simpleName}:${err.message}")
                },
            )
            runtime.videoAudioPlayer = pcmVideoAudio
            runtime.observedAudioPlayer = pcmVideoAudio
            val sink = object : PlayFiPlaybackController.ExternalVideoAudioSink {
                override fun applyConfig(config: AudioFxConfig) {
                    if (!runtime.usingFallbackSessionFx) {
                        runtime.videoAudioPlayer?.applyConfig(config)
                    } else {
                        runtime.videoSessionFx.applyConfig(config)
                    }
                }

                override fun onOutputRouteChanged(
                    route: AudioOutputRoute,
                    preferredDevice: android.media.AudioDeviceInfo?,
                    forceRecovery: Boolean,
                ) {
                    if (!runtime.usingFallbackSessionFx) {
                        runtime.lastDirectSinkRoute = route
                        runtime.lastDirectSinkRouteWallMs = SystemClock.elapsedRealtime()
                        runtime.videoAudioPlayer?.onOutputRouteChanged(
                            route = route,
                            preferredDevice = preferredDevice,
                            forceRecovery = forceRecovery,
                        )
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && runtime.isPlayerPrepared) {
                        runtime.lastDirectSinkRoute = route
                        runtime.lastDirectSinkRouteWallMs = SystemClock.elapsedRealtime()
                        val activeMp = runtime.mediaPlayer
                        if (activeMp != null) {
                            runCatching {
                                if (!activeMp.setPreferredDevice(preferredDevice) && preferredDevice != null) {
                                    activeMp.setPreferredDevice(null)
                                }
                            }.onFailure { err ->
                                Log.w(VIDEO_LOG_TAG, "fallback mp.setPreferredDevice failed: ${err.message}")
                                if (preferredDevice != null) runCatching { activeMp.setPreferredDevice(null) }
                            }
                        }
                    }
                }

                override fun setDucking(ducked: Boolean) {
                    if (!runtime.usingFallbackSessionFx) {
                        runtime.videoAudioPlayer?.setDucking(ducked)
                    } else {
                        runtime.videoSessionFx.setDucking(ducked)
                    }
                }
            }
            runtime.externalAudioSink?.let { PlayFiPlaybackController.unregisterExternalVideoAudioSink(it) }
            runtime.externalAudioSink = sink
            val activeRoute = PlayFiPlaybackController.activeOutputRoute.value
            val initialHeadphones = if (activeRoute != AudioOutputRoute.UNKNOWN) {
                activeRoute == AudioOutputRoute.WIRED_OR_USB
            } else {
                PlayFiPlaybackController.headphonesConnected.value
            }
            pcmVideoAudio.setHeadphonesConnected(initialHeadphones)
            PlayFiPlaybackController.registerExternalVideoAudioSink(sink)
            pcmVideoAudio.start()

            runtime.mediaPlayer = mp
            runtime.observedMediaPlayer = mp
            runtime.mediaPlayerVideoId = boundVideoId
            runCatching {
                val parsedUri = Uri.parse(realVideoUri)
                if (parsedUri.scheme.equals("file", ignoreCase = true) && !parsedUri.path.isNullOrBlank()) {
                    runCatching { mp.setDataSource(parsedUri.path) }
                        .onFailure { mp.setDataSource(context, parsedUri) }
                } else {
                    mp.setDataSource(context, parsedUri)
                }
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                mp.setVolume(0f, 0f)
                mp.setSurface(surface)
                runCatching {
                    mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                }
                mp.setOnVideoSizeChangedListener { _, width, height ->
                    if (width > 0 && height > 0) {
                        runtime.videoWidthPx = width
                        runtime.videoHeightPx = height
                        stageState.videoWidthPx = width
                        stageState.videoHeightPx = height
                    }
                }
                mp.setOnTimedTextListener { _, timedText ->
                    if (stageState.subtitleTrack == null) {
                        stageState.embeddedCaptionText = timedText?.text?.trim()?.takeIf { it.isNotEmpty() }
                    }
                }
                mp.setOnSeekCompleteListener { player ->
                    if (runtime.mediaPlayer !== player) return@setOnSeekCompleteListener
                    if (stageState.isUserSeeking) {
                        runtime.pendingPreviewSeekMs = -1L
                        return@setOnSeekCompleteListener
                    }
                    val actualMs = runCatching { player.currentPosition.toLong() }
                        .getOrDefault(runtime.seekCoordinator.targetPositionMs)
                        .coerceAtLeast(0L)
                    if (runtime.seekCoordinator.isSeeking) {
                        val previewMs = runtime.pendingPreviewSeekMs
                        runtime.pendingPreviewSeekMs = -1L
                        if (shouldIgnoreStalePreviewSeekComplete(
                                previewMs = previewMs,
                                previewAgeMs = SystemClock.elapsedRealtime() - runtime.lastPreviewSeekAtMs,
                                targetMs = runtime.seekCoordinator.targetPositionMs,
                                actualMs = actualMs,
                            )
                        ) {
                            return@setOnSeekCompleteListener
                        }
                    }
                    val decision = runtime.seekCoordinator.onVideoSeekComplete(
                        gen = runtime.inFlightVideoSeekGen,
                        actualVideoMs = actualMs,
                        audioRequired = !runtime.usingFallbackSessionFx && runtime.videoAudioPlayer != null,
                    )
                    handleSeekBarrierDecision(player, runtime.inFlightVideoSeekGen, decision)
                }
                mp.setOnPreparedListener { player ->
                    if (runtime.mediaPlayer !== player) return@setOnPreparedListener
                    stageState.clearPlaybackError()
                    runtime.isPlayerPrepared = true
                    runtime.observedPrepared = true
                    stageState.isPrepared = true
                    val w = runCatching { player.videoWidth }.getOrDefault(0)
                    val h = runCatching { player.videoHeight }.getOrDefault(0)
                    if (w > 0 && h > 0) {
                        runtime.videoWidthPx = w
                        runtime.videoHeightPx = h
                        stageState.videoWidthPx = w
                        stageState.videoHeightPx = h
                    }
                    runCatching {
                        player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                    }
                    val durMs = runCatching { player.duration.toLong() }.getOrDefault(0L)
                    Log.i(
                        VIDEO_LOG_TAG,
                        "onPrepared video=${w}x${h} durMs=$durMs fallback=${runtime.usingFallbackSessionFx} " +
                            "route=${PlayFiPlaybackController.activeOutputRoute.value}",
                    )
                    if (durMs > 0L) {
                        stageState.realDurationMs = durMs
                        PlayFiPlaybackController.updateVideoDurationFromPlayer((durMs / 1000L).toInt())
                    }
                    if (runtime.usingFallbackSessionFx) {
                        runCatching { player.setVolume(1f, 1f) }
                        runtime.videoSessionFx.attach(
                            mediaPlayer = player,
                            initialConfig = PlayFiPlaybackController.audioFxConfig.value,
                            ducked = PlayFiPlaybackController.state.value.isDucked,
                        )
                    } else {
                        runtime.videoSessionFx.release()
                        runCatching { player.setVolume(0f, 0f) }
                    }
                    errorProbeScope.launch(Dispatchers.IO) {
                        val timedIdx = runCatching {
                            player.trackInfo.indexOfFirst {
                                it.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT
                            }
                        }.getOrDefault(-1)
                        if (timedIdx >= 0) {
                            mainHandler.post {
                                if (runtime.mediaPlayer === player && runtime.isPlayerPrepared) {
                                    runCatching { player.selectTrack(timedIdx) }
                                }
                            }
                        }
                    }
                    val controllerSnap = PlayFiPlaybackController.state.value
                    runtime.seekBaselineControllerSeq = controllerSnap.seekRequestSeq
                    runtime.handledSeekSeq = controllerSnap.seekRequestSeq
                    val rawStartMs = if (controllerSnap.activeVideoOverlayId == boundVideoId && controllerSnap.positionMs > 0L) {
                        controllerSnap.positionMs
                    } else {
                        latestPositionSeconds.coerceAtLeast(0).toLong() * 1000L
                    }
                    val clampedStartMs = if (durMs > 0L && rawStartMs >= (durMs - 2_000L).coerceAtLeast(1_000L)) {
                        0L
                    } else {
                        rawStartMs.coerceAtLeast(0L)
                    }
                    val nowMs = SystemClock.elapsedRealtime()
                    runtime.playbackStableSinceWallMs = nowMs
                    runtime.consecutiveDriftCount = 0
                    runtime.consecutiveRateDriftCount = 0
                    runtime.autoResyncAttempts = 0
                    runtime.currentDriftRatio = 1.0f
                    stageState.livePositionMsRef.set(clampedStartMs)
                    val startSec = (clampedStartMs / 1000L).toInt()
                    stageState.displayedSeconds = startSec
                    stageState.subtitlePositionMs = clampedStartMs
                    runtime.lastPolledSec = startSec
                    val audioPlayer = runtime.videoAudioPlayer
                    val audioReq = !runtime.usingFallbackSessionFx && audioPlayer != null
                    if (audioReq) {
                        audioPlayer.applyConfig(PlayFiPlaybackController.audioFxConfig.value)
                        audioPlayer.setDucking(controllerSnap.isDucked)
                        audioPlayer.setPlaybackSpeed(latestPlaybackSpeed)
                    }
                    val startupGen = runtime.seekCoordinator.beginSeek(clampedStartMs)
                    runtime.inFlightVideoSeekGen = startupGen
                    runtime.isSeekingForSync = true
                    runtime.seekStartedAtElapsedMs = nowMs
                    runtime.lastAudioSeekTargetMs = clampedStartMs
                    runtime.lastAudioResyncWallMs = nowMs

                    applyMediaPlayerPlaybackSpeed(
                        mp = player,
                        speed = latestPlaybackSpeed,
                        shouldBePlaying = false,
                    )

                    if (audioReq) {
                        audioPlayer.seekToSynced(
                            positionMs = clampedStartMs.toInt(),
                            seekGen = startupGen,
                            awaitSyncedStart = true,
                        ) { cbGen, actualAudioPtsMs ->
                            mainHandler.post {
                                if (runtime.mediaPlayer === player) {
                                    val decision = runtime.seekCoordinator.onAudioSeekPrepared(
                                        gen = cbGen,
                                        actualAudioPtsMs = actualAudioPtsMs,
                                        audioRequired = !runtime.usingFallbackSessionFx && runtime.videoAudioPlayer != null,
                                    )
                                    handleSeekBarrierDecision(player, cbGen, decision)
                                }
                            }
                        }
                    }

                    if (clampedStartMs > 0L) {
                        runCatching {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                player.seekTo(clampedStartMs, MediaPlayer.SEEK_CLOSEST_SYNC)
                            } else {
                                player.seekTo(clampedStartMs.toInt())
                            }
                        }.onFailure {
                            val decision = runtime.seekCoordinator.onVideoSeekComplete(
                                gen = startupGen,
                                actualVideoMs = clampedStartMs,
                                audioRequired = audioReq,
                            )
                            handleSeekBarrierDecision(player, startupGen, decision)
                        }
                    } else {
                        val decision = runtime.seekCoordinator.onVideoSeekComplete(
                            gen = startupGen,
                            actualVideoMs = 0L,
                            audioRequired = audioReq,
                        )
                        handleSeekBarrierDecision(player, startupGen, decision)
                    }
                }
                mp.setOnCompletionListener { player ->
                    if (runtime.mediaPlayer === player) {
                        val oldAudio = runtime.videoAudioPlayer
                        runtime.videoAudioPlayer = null
                        runtime.observedAudioPlayer = null
                        if (oldAudio != null) {
                            oldAudio.pause()
                            SharedPlayerReleaseExecutor.execute { runCatching { oldAudio.release() } }
                        }
                        PlayFiPlaybackController.clearVideoResumePosition(boundVideoId)
                        latestOnVideoCompleted()
                    }
                }
                mp.setOnErrorListener { player, what, extra ->
                    if (runtime.mediaPlayer === player) {
                        Log.e(VIDEO_LOG_TAG, "MediaPlayer onError what=$what extra=$extra uri=$realVideoUri")
                        captureLiveVideoPosition(player, boundVideoId, persist = true)
                        val oldAudio = runtime.videoAudioPlayer
                        runtime.videoAudioPlayer = null
                        runtime.observedAudioPlayer = null
                        if (oldAudio != null) {
                            oldAudio.pause()
                            SharedPlayerReleaseExecutor.execute { runCatching { oldAudio.release() } }
                        }
                        runtime.videoSessionFx.release()
                        runtime.isPlayerPrepared = false
                        runtime.observedPrepared = false
                        stageState.isPrepared = false
                        runtime.isSeekingForSync = false
                        runtime.consecutiveDriftCount = 0
                        runtime.seekStartedAtElapsedMs = 0L
                        val curSnap = PlayFiPlaybackController.state.value
                        val preserveExternalPause = !curSnap.isPlaying && (
                            curSnap.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT ||
                                curSnap.pauseReason == PauseReason.AUDIO_FOCUS_PERMANENT ||
                                curSnap.pauseReason == PauseReason.LIFECYCLE_BACKGROUND ||
                                curSnap.pauseReason == PauseReason.BECOMING_NOISY
                            )
                        if (!preserveExternalPause) {
                            PlayFiPlaybackController.pausePlayback(
                                fromUserStop = false,
                                reason = PauseReason.USER_PAUSE,
                            )
                            val initialError = VideoPlaybackErrorClassifier.fromMediaPlayerError(
                                what = what,
                                extra = extra,
                                uriString = realVideoUri,
                            )
                            val token = stageState.showPlaybackError(initialError)
                            if (VideoPlaybackErrorClassifier.shouldProbeSource(what, extra)) {
                                val appContext = context.applicationContext
                                val failedUri = realVideoUri
                                errorProbeScope.launch {
                                    val probe = withContext(Dispatchers.IO) {
                                        VideoPlaybackErrorProbe.inspect(appContext, failedUri)
                                    }
                                    if (stageState.playbackErrorToken == token && stageState.playbackError != null) {
                                        stageState.playbackError = VideoPlaybackErrorClassifier.fromMediaPlayerError(
                                            what = what,
                                            extra = extra,
                                            uriString = failedUri,
                                            probe = probe,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    true
                }
                mp.prepareAsync()
            }.onFailure { err ->
                releaseCurrentPlayer()
                PlayFiPlaybackController.pausePlayback(
                    fromUserStop = false,
                    reason = PauseReason.USER_PAUSE,
                )
                val initialError = VideoPlaybackErrorClassifier.fromThrowable(
                    throwable = err,
                    uriString = realVideoUri,
                )
                val token = stageState.showPlaybackError(initialError)
                if (VideoPlaybackErrorClassifier.shouldProbeThrowable(err)) {
                    val appContext = context.applicationContext
                    val failedUri = realVideoUri
                    errorProbeScope.launch {
                        val probe = withContext(Dispatchers.IO) {
                            VideoPlaybackErrorProbe.inspect(appContext, failedUri)
                        }
                        if (stageState.playbackErrorToken == token && stageState.playbackError != null) {
                            stageState.playbackError = VideoPlaybackErrorClassifier.fromThrowable(
                                throwable = err,
                                uriString = failedUri,
                                probe = probe,
                            )
                        }
                    }
                }
            }

            onDispose {
                releaseCurrentPlayer()
            }
        }
    }

    // Live AudioFX config updates
    LaunchedEffect(liveAudioFxConfig, runtime.observedAudioPlayer, runtime.observedUsingFallbackFx) {
        val audioPlayer = runtime.observedAudioPlayer
        if (!runtime.observedUsingFallbackFx && audioPlayer != null) {
            audioPlayer.applyConfig(liveAudioFxConfig)
        } else if (runtime.observedUsingFallbackFx) {
            runtime.videoSessionFx.applyConfig(liveAudioFxConfig)
        }
    }
    LaunchedEffect(
        liveHeadphonesConnected,
        liveOutputRoute,
        outputRouteChangeSeq,
        runtime.observedAudioPlayer,
        runtime.observedMediaPlayer,
        runtime.observedUsingFallbackFx,
    ) {
        val audioPlayer = runtime.observedAudioPlayer
        val mp = runtime.observedMediaPlayer
        val preferredDevice = PlayFiPlaybackController.preferredOutputDeviceFor(liveOutputRoute)
        val isNewRouteSeq = outputRouteChangeSeq > runtime.lastHandledRouteSeq
        if (isNewRouteSeq) {
            runtime.lastHandledRouteSeq = outputRouteChangeSeq
        }
        val alreadyDispatchedDirectly = isNewRouteSeq &&
            runtime.lastDirectSinkRoute == liveOutputRoute &&
            (SystemClock.elapsedRealtime() - runtime.lastDirectSinkRouteWallMs) < 350L
        if (!alreadyDispatchedDirectly) {
            if (!runtime.observedUsingFallbackFx && audioPlayer != null) {
                if (liveOutputRoute != AudioOutputRoute.UNKNOWN) {
                    audioPlayer.onOutputRouteChanged(
                        route = liveOutputRoute,
                        preferredDevice = preferredDevice,
                        forceRecovery = isNewRouteSeq,
                    )
                } else {
                    audioPlayer.setHeadphonesConnected(liveHeadphonesConnected)
                }
            } else if (runtime.observedUsingFallbackFx && mp != null) {
                if ((isNewRouteSeq || preferredDevice != null) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching {
                        val ok = mp.setPreferredDevice(preferredDevice)
                        if (!ok && preferredDevice != null) {
                            mp.setPreferredDevice(null)
                        }
                    }.onFailure { err ->
                        Log.w(VIDEO_LOG_TAG, "LaunchedEffect fallback setPreferredDevice failed: ${err.message}")
                        if (preferredDevice != null) {
                            runCatching { mp.setPreferredDevice(null) }
                        }
                    }
                }
                if (isNewRouteSeq) {
                    runtime.videoSessionFx.setTransportScale(1.0f)
                }
            }
        }
        if (isNewRouteSeq &&
            mp != null &&
            runtime.observedPrepared &&
            latestIsPlaying &&
            !stageState.isUserSeeking &&
            !runtime.seekCoordinator.isSeeking
        ) {
            runCatching {
                if (!mp.isPlaying) {
                    Log.w(VIDEO_LOG_TAG, "Restarting paused MediaPlayer after route change seq=$outputRouteChangeSeq")
                    mp.start()
                }
            }
        }
    }
    LaunchedEffect(isAudioDucked, runtime.observedAudioPlayer, runtime.observedUsingFallbackFx) {
        val audioPlayer = runtime.observedAudioPlayer
        if (!runtime.observedUsingFallbackFx && audioPlayer != null) {
            audioPlayer.setDucking(isAudioDucked)
        } else if (runtime.observedUsingFallbackFx) {
            runtime.videoSessionFx.setDucking(isAudioDucked)
        }
    }

    // Live play/pause toggle
    LaunchedEffect(runtime.observedMediaPlayer, runtime.observedPrepared, isPlaying, stageState.isUserSeeking) {
        val mp = runtime.observedMediaPlayer ?: return@LaunchedEffect
        if (!runtime.observedPrepared) return@LaunchedEffect
        val audioPlayer = runtime.videoAudioPlayer
        runCatching {
            if (isPlaying && !stageState.isUserSeeking) {
                if (PlayFiPlaybackController.state.value.seekRequestSeq != runtime.handledSeekSeq) {
                    return@LaunchedEffect
                }
                if (runtime.seekCoordinator.isSeeking && (SystemClock.elapsedRealtime() - runtime.seekStartedAtElapsedMs) < 1_200L) {
                    return@LaunchedEffect
                }
                val nowMs = SystemClock.elapsedRealtime()
                runtime.consecutiveDriftCount = 0
                runtime.autoResyncAttempts = 0
                runtime.currentDriftRatio = 1.0f
                runtime.playbackStableSinceWallMs = nowMs
                if (!runtime.usingFallbackSessionFx && audioPlayer != null) {
                    audioPlayer.setDriftCompensationRatio(1.0f)
                    audioPlayer.setPlaybackSpeed(latestPlaybackSpeed)
                    val videoMs = runCatching { mp.currentPosition.toLong() }.getOrDefault(-1L)
                    if (videoMs >= 0L &&
                        audioPlayer.hasStartedAudioOutput &&
                        audioPlayer.isOutputHealthyForSync() &&
                        abs(videoMs - audioPlayer.currentAudiblePositionMs) >
                        PlayFiVideoAudioSync.TIGHT_DRIFT_HARD_RESYNC_MS
                    ) {
                        val alignGen = runtime.seekCoordinator.beginSeek(videoMs)
                        launchCoordinatedSeek(mp, videoMs, alignGen)
                        return@LaunchedEffect
                    }
                    runtime.lastAudioResyncWallMs = nowMs
                    audioPlayer.resume()
                } else if (runtime.usingFallbackSessionFx) {
                    runtime.videoSessionFx.setTransportScale(1.0f)
                }
                if (!mp.isPlaying) {
                    applyMediaPlayerPlaybackSpeed(mp, latestPlaybackSpeed, shouldBePlaying = true)
                    if (!mp.isPlaying) mp.start()
                }
            } else {
                runtime.consecutiveDriftCount = 0
                if (!runtime.usingFallbackSessionFx) {
                    if (stageState.isUserSeeking) {
                        audioPlayer?.pauseForSeek()
                    } else {
                        audioPlayer?.pause()
                    }
                }
                if (mp.isPlaying) {
                    mp.pause()
                }
            }
        }
    }

    // Live video-only preview frame seeking while dragging timeline slider
    LaunchedEffect(runtime.observedMediaPlayer, runtime.observedPrepared, stageState.isUserSeeking) {
        val mp = runtime.observedMediaPlayer ?: return@LaunchedEffect
        if (!runtime.observedPrepared || !stageState.isUserSeeking) return@LaunchedEffect
        snapshotFlow { stageState.sliderSeekSeconds }
            .distinctUntilChanged()
            .collect { sec ->
                if (!stageState.isUserSeeking || runtime.mediaPlayer !== mp) return@collect
                val nowMs = SystemClock.elapsedRealtime()
                val elapsed = nowMs - runtime.lastScrubPreviewSeekWallMs
                if (elapsed < 130L) {
                    delay(130L - elapsed)
                }
                if (!stageState.isUserSeeking || runtime.mediaPlayer !== mp) return@collect
                val previewMs = (sec.coerceAtLeast(0).toLong() * 1000L).coerceIn(0L, latestDurationMs)
                val previewWallMs = SystemClock.elapsedRealtime()
                runtime.lastScrubPreviewSeekWallMs = previewWallMs
                runtime.pendingPreviewSeekMs = previewMs
                runtime.lastPreviewSeekAtMs = previewWallMs
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        mp.seekTo(previewMs, MediaPlayer.SEEK_PREVIOUS_SYNC)
                    } else {
                        mp.seekTo(previewMs.toInt())
                    }
                }
            }
    }

    // Live playback speed adjustment
    LaunchedEffect(runtime.observedMediaPlayer, runtime.observedPrepared, playbackSpeed) {
        val mp = runtime.observedMediaPlayer ?: return@LaunchedEffect
        if (!runtime.observedPrepared) return@LaunchedEffect
        if (!runtime.usingFallbackSessionFx) {
            runtime.videoAudioPlayer?.setPlaybackSpeed(playbackSpeed)
        }
        applyMediaPlayerPlaybackSpeed(
            mp = mp,
            speed = playbackSpeed,
            shouldBePlaying = latestIsPlaying && !runtime.seekCoordinator.isSeeking && !stageState.isUserSeeking,
        )
    }

    // Sync cached UI clock immediately when controls become visible
    LaunchedEffect(stageState, runtime.observedPrepared) {
        if (!runtime.observedPrepared) return@LaunchedEffect
        snapshotFlow { stageState.controlsVisible || (latestClosedCaptionsEnabled && stageState.subtitleTrack != null) }
            .distinctUntilChanged()
            .collect { needsRefresh ->
                if (needsRefresh && !stageState.isUserSeeking && !runtime.seekCoordinator.isSeeking) {
                    val cachedMs = stageState.livePositionMsRef.get()
                    stageState.displayedSeconds = (cachedMs / 1000L).toInt().coerceAtLeast(0)
                    if (latestClosedCaptionsEnabled && stageState.subtitleTrack != null) {
                        stageState.subtitlePositionMs = cachedMs
                    }
                }
            }
    }

    // Coordinated seek handler for floating seekbar, full scrubber, +10s/-10s, and swipe-to-skip
    LaunchedEffect(runtime.observedMediaPlayer, runtime.observedPrepared, seekRequestSeq) {
        val mp = runtime.observedMediaPlayer ?: return@LaunchedEffect
        if (!runtime.observedPrepared || seekRequestSeq == runtime.handledSeekSeq) return@LaunchedEffect
        runtime.handledSeekSeq = seekRequestSeq
        runtime.seekBaselineControllerSeq = seekRequestSeq
        val snap = PlayFiPlaybackController.state.value
        val targetMs = if (hasKnownDuration) {
            snap.positionMs.coerceIn(0L, latestDurationMs.coerceAtLeast(0L))
        } else {
            snap.positionMs.coerceAtLeast(0L)
        }
        val myGen = runtime.seekCoordinator.beginSeek(targetMs)
        stageState.livePositionMsRef.set(targetMs)
        val targetSec = (targetMs / 1000L).toInt()
        stageState.displayedSeconds = targetSec
        if (latestClosedCaptionsEnabled && stageState.subtitleTrack != null) {
            stageState.subtitlePositionMs = targetMs
        }
        runtime.lastPolledSec = targetSec

        if (runtime.seekCoordinator.activeSeekGen != myGen || runtime.mediaPlayer !== mp || !runtime.isPlayerPrepared) {
            return@LaunchedEffect
        }
        launchCoordinatedSeek(mp, targetMs, myGen)
    }

    // Main-thread 200 ms A/V clock polling, PCM health watchdog & drift compensation loop.
    // Confining all MediaPlayer calls to the Main thread eliminates cross-thread NuPlayer/Stagefright
    // mutex races during pause/seek/surface/release transitions that can freeze video frames.
    LaunchedEffect(runtime.observedMediaPlayer, runtime.observedPrepared, isPlaying, realVideoUri) {
        if (!isPlaying || !runtime.observedPrepared) return@LaunchedEffect
        while (runtime.isPlayerPrepared && latestIsPlaying) {
            val mp = runtime.mediaPlayer ?: break
            val nowMs = SystemClock.elapsedRealtime()
            if (runtime.isSeekingForSync && (nowMs - runtime.seekStartedAtElapsedMs) >= 1_500L) {
                if (runtime.seekCoordinator.forceCompleteOnTimeout(runtime.inFlightVideoSeekGen)) {
                    Log.w(
                        VIDEO_LOG_TAG,
                        "Seek barrier timeout gen=${runtime.inFlightVideoSeekGen} " +
                            "elapsed=${nowMs - runtime.seekStartedAtElapsedMs}ms " +
                            "diag=${runtime.videoAudioPlayer?.diagnosticStatus()}",
                    )
                    runtime.isSeekingForSync = false
                    runtime.seekStartedAtElapsedMs = 0L
                    runtime.consecutiveDriftCount = 0
                    runtime.consecutiveRateDriftCount = 0
                    runtime.playbackStableSinceWallMs = nowMs
                    if (latestIsPlaying && !stageState.isUserSeeking) {
                        if (!runtime.usingFallbackSessionFx) {
                            runtime.videoAudioPlayer?.resume()
                        }
                        if (runtime.mediaPlayer === mp) {
                            runCatching { if (!mp.isPlaying) mp.start() }
                        }
                    }
                }
            }
            if (!runtime.isSeekingForSync && !runtime.seekCoordinator.isSeeking && !stageState.isUserSeeking) {
                val mpPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
                val curMs = runCatching { mp.currentPosition.toLong() }.getOrDefault(-1L)
                if (curMs >= 0L) {
                    stageState.livePositionMsRef.set(curMs)
                    val track = if (latestClosedCaptionsEnabled) stageState.subtitleTrack else null
                    if (track != null) {
                        val activeText = SubtitleParser.findActiveText(track.cues, curMs)
                        if (track !== runtime.lastSubtitleTrackCached || activeText != runtime.lastSubtitleTextCached) {
                            runtime.lastSubtitleTrackCached = track
                            runtime.lastSubtitleTextCached = activeText
                            stageState.subtitlePositionMs = curMs
                        }
                    } else {
                        runtime.lastSubtitleTrackCached = null
                        runtime.lastSubtitleTextCached = null
                    }
                    val audioPlayer = runtime.videoAudioPlayer
                    // Verify real PCM output health (written frames, advancing HAL playbackHeadPosition,
                    // write errors, DSP silence collapse) rather than trusting PLAYSTATE_PLAYING alone.
                    if (mpPlaying && !runtime.usingFallbackSessionFx && audioPlayer != null) {
                        if (audioPlayer.isAwaitingSyncedStartForTest()) {
                            audioPlayer.resume()
                        }
                        val health = audioPlayer.evaluateOutputHealth(isVideoPlaying = true)
                        val isUnhealthy = health != AudioOutputHealthStatus.HEALTHY &&
                            health != AudioOutputHealthStatus.STARTING
                        if (isUnhealthy) {
                            if (health == AudioOutputHealthStatus.ERRORED ||
                                health == AudioOutputHealthStatus.DSP_COLLAPSED_TO_SILENCE
                            ) {
                                switchToFallbackSessionFx(mp, audioPlayer, "health_$health")
                            } else {
                                if (runtime.audioUnhealthySinceWallMs == 0L) {
                                    runtime.audioUnhealthySinceWallMs = nowMs
                                }
                                if ((nowMs - runtime.audioUnhealthySinceWallMs) >= 600L) {
                                    switchToFallbackSessionFx(mp, audioPlayer, "health_$health")
                                }
                            }
                        } else {
                            runtime.audioUnhealthySinceWallMs = 0L
                            if (!audioPlayer.hasStartedAudioOutput &&
                                (nowMs - runtime.playbackStableSinceWallMs) >= 5_000L
                            ) {
                                switchToFallbackSessionFx(
                                    mp,
                                    audioPlayer,
                                    "startup_output_timeout_${nowMs - runtime.playbackStableSinceWallMs}ms",
                                )
                            } else if (audioPlayer.hasStartedAudioOutput &&
                                (nowMs - runtime.playbackStableSinceWallMs) >= PlayFiVideoAudioSync.POST_SEEK_SETTLE_MS
                            ) {
                                val audioMs = audioPlayer.currentAudiblePositionMs
                                val absDrift = abs(curMs - audioMs)
                                val effectiveCooldown = if (runtime.autoResyncAttempts >= 2) {
                                    12_000L
                                } else {
                                    PlayFiVideoAudioSync.TIGHT_DRIFT_COOLDOWN_MS
                                }
                                if (absDrift > PlayFiVideoAudioSync.TIGHT_DRIFT_HARD_RESYNC_MS &&
                                    (nowMs - runtime.lastAudioResyncWallMs) >= effectiveCooldown &&
                                    audioPlayer.isOutputHealthyForSync()
                                ) {
                                    runtime.consecutiveRateDriftCount = 0
                                    runtime.consecutiveDriftCount++
                                    if (runtime.consecutiveDriftCount >= 8) {
                                        runtime.consecutiveDriftCount = 0
                                        runtime.autoResyncAttempts = (runtime.autoResyncAttempts + 1).coerceAtMost(10)
                                        Log.w(
                                            VIDEO_LOG_TAG,
                                            "Hard A/V resync videoMs=$curMs audioMs=$audioMs drift=$absDrift " +
                                                "attempt=${runtime.autoResyncAttempts}",
                                        )
                                        runtime.lastAudioSeekTargetMs = curMs
                                        runtime.lastAudioResyncWallMs = nowMs
                                        runtime.playbackStableSinceWallMs = nowMs
                                        runtime.currentDriftRatio = 1.0f
                                        audioPlayer.setDriftCompensationRatio(1.0f)
                                        audioPlayer.seekTo(curMs.toInt())
                                    }
                                } else {
                                    runtime.consecutiveDriftCount = 0
                                    // Do not continuously mutate AudioTrack.playbackParams at 1.0x speed
                                    // during video playback — OEM AudioFlinger HALs stall/freeze on live
                                    // time-stretcher updates. Reset once if a previous ratio was non-unity.
                                    if (runtime.currentDriftRatio != 1.0f) {
                                        runtime.currentDriftRatio = 1.0f
                                        audioPlayer.setDriftCompensationRatio(1.0f)
                                    }
                                    runtime.consecutiveRateDriftCount = 0
                                    if (runtime.autoResyncAttempts > 0 && (nowMs - runtime.lastAudioResyncWallMs) >= 12_000L) {
                                        runtime.autoResyncAttempts = 0
                                    }
                                }
                            }
                        }
                    } else if (!mpPlaying) {
                        runtime.audioUnhealthySinceWallMs = 0L
                        runtime.consecutiveDriftCount = 0
                        runtime.consecutiveRateDriftCount = 0
                    }
                    val curSec = (curMs / 1000L).toInt()
                    if (curSec != runtime.lastPolledSec) {
                        runtime.lastPolledSec = curSec
                        stageState.displayedSeconds = curSec
                        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(
                            positionMs = curMs,
                            persist = false,
                            expectedSeekSeq = runtime.seekBaselineControllerSeq,
                        )
                    }
                }
            }
            delay(200L)
        }
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val containerAspect = if (maxHeight > 0.dp) maxWidth / maxHeight else (16f / 9f)
        val stageModifier = remember(videoSizeMode, containerAspect) {
            when (videoSizeMode) {
                VideoSizeMode.SIXTEEN_NINE -> {
                    if (containerAspect > (16f / 9f)) {
                        Modifier
                            .fillMaxHeight()
                            .aspectRatio(16f / 9f)
                    } else {
                        Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                    }
                }
                else -> Modifier.fillMaxSize()
            }
        }

        AndroidView(
            modifier = stageModifier,
            factory = { ctx ->
                PlayFiVideoGlTextureView(
                    context = ctx,
                    onSurfaceReady = { surface ->
                        if (runtime.activeVideoSurface !== surface) {
                            runtime.activeVideoSurface = surface
                            runtime.surfaceGeneration++
                        }
                    },
                    onSurfaceDestroyed = { surface ->
                        if (runtime.activeVideoSurface === surface) {
                            releaseCurrentPlayer()
                            runtime.activeVideoSurface = null
                        }
                    },
                    onFirstFrameRendered = {
                        stageState.hasFirstVideoFrame = true
                    },
                ).also { tv ->
                    runtime.textureViewRef = tv
                    tv.isOpaque = displayMode != VideoStageDisplayMode.FLOATING
                    tv.setRenderSuppressed(displayMode == VideoStageDisplayMode.HIDDEN_AUDIO_ONLY)
                    tv.updateRenderParams(
                        colorAdjust = colorAdjust,
                        videoSizeMode = videoSizeMode,
                        videoWidthPx = runtime.videoWidthPx,
                        videoHeightPx = runtime.videoHeightPx,
                    )
                }
            },
            update = { tv ->
                val wantOpaque = displayMode != VideoStageDisplayMode.FLOATING
                if (tv.isOpaque != wantOpaque) {
                    tv.isOpaque = wantOpaque
                }
                tv.setRenderSuppressed(displayMode == VideoStageDisplayMode.HIDDEN_AUDIO_ONLY)
                tv.updateRenderParams(
                    colorAdjust = colorAdjust,
                    videoSizeMode = videoSizeMode,
                    videoWidthPx = runtime.videoWidthPx,
                    videoHeightPx = runtime.videoHeightPx,
                )
            },
        )
    }
}

private const val VIDEO_LOG_TAG = "PlayFiVideo"
