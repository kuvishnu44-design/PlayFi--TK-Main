package com.example.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.view.Surface
import androidx.annotation.OptIn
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
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import com.example.audio.AudioFxConfig
import com.example.audio.AudioOutputRoute
import com.example.audio.PlayFiExoAudioProcessor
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

enum class VideoStageDisplayMode {
    FULLSCREEN,
    FLOATING,
    PIP,
    HIDDEN_AUDIO_ONLY,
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
    var exoPlayer: ExoPlayer? = null

    @Volatile
    var audioProcessor: PlayFiExoAudioProcessor? = null

    @Volatile
    var videoId: String? = null

    @Volatile
    var externalAudioSink: PlayFiPlaybackController.ExternalVideoAudioSink? = null

    @Volatile
    var isPlayerPrepared: Boolean = false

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
    var lastSubtitleTrackCached: SubtitleTrack? = null

    @Volatile
    var lastSubtitleTextCached: String? = null

    var lastScrubPreviewSeekWallMs: Long = 0L

    @Volatile
    var lastAppliedSurface: Surface? = null

    var observedExoPlayer by mutableStateOf<ExoPlayer?>(null)
    var observedAudioProcessor by mutableStateOf<PlayFiExoAudioProcessor?>(null)
    var observedPrepared by mutableStateOf(false)
    var activeVideoSurface by mutableStateOf<Surface?>(null)
    var textureViewRef by mutableStateOf<PlayFiVideoGlTextureView?>(null)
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

/**
 * Builds a single synchronized Media3 [ExoPlayer] instance with PlayFi's custom
 * [PlayFiExoAudioProcessor] inside [DefaultAudioSink].
 *
 * Using one unified pipeline eliminates duplicate demuxing/decoding, muted MediaPlayer workarounds,
 * cross-thread seek barriers, and A/V drift resync stalls while preserving full built-in speaker,
 * headphone, speed-change (0.5x-2.0x), and AudioFX playback.
 */
@OptIn(UnstableApi::class)
internal fun buildPlayFiVideoExoPlayer(
    context: Context,
    audioProcessor: PlayFiExoAudioProcessor,
): ExoPlayer {
    val renderersFactory = object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink {
            return DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(false)
                .setEnableAudioTrackPlaybackParams(false)
                .setAudioProcessors(arrayOf(audioProcessor))
                .build()
        }
    }.setEnableDecoderFallback(true)

    val extractorsFactory = DefaultExtractorsFactory()
        .setConstantBitrateSeekingEnabled(true)

    val mediaSourceFactory = DefaultMediaSourceFactory(context, extractorsFactory)

    val exoAudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    return ExoPlayer.Builder(context, renderersFactory)
        .setMediaSourceFactory(mediaSourceFactory)
        .setAudioAttributes(exoAudioAttributes, /* handleAudioFocus = */ false)
        .setHandleAudioBecomingNoisy(false)
        .setUsePlatformDiagnostics(false)
        .setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT)
        .build()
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

@OptIn(UnstableApi::class)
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
    remember(realVideoUri) {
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

    fun captureLiveVideoPosition(player: ExoPlayer?, targetVideoId: String?, persist: Boolean) {
        if (player == null || !runtime.isPlayerPrepared || targetVideoId.isNullOrBlank()) return
        val activeId = PlayFiPlaybackController.state.value.activeVideoOverlayId
        if (activeId != null && activeId != targetVideoId) return
        val liveMs = runCatching { player.currentPosition.coerceAtLeast(0L) }.getOrDefault(-1L)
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
        val old = runtime.exoPlayer
        val oldVideoId = runtime.videoId
        captureLiveVideoPosition(old, oldVideoId, persist = true)
        runtime.isPlayerPrepared = false
        runtime.observedPrepared = false
        stageState.isPrepared = false
        runtime.lastSubtitleTrackCached = null
        runtime.lastSubtitleTextCached = null
        runtime.externalAudioSink?.let { PlayFiPlaybackController.unregisterExternalVideoAudioSink(it) }
        runtime.externalAudioSink = null
        runtime.exoPlayer = null
        runtime.observedExoPlayer = null
        runtime.audioProcessor = null
        runtime.observedAudioProcessor = null
        runtime.videoId = null
        runtime.lastAppliedSurface = null
        if (old != null) {
            runCatching { old.clearVideoSurface() }
            runCatching { old.release() }
        }
    }

    // Lifecycle handling: keep GL frame draining alive on ON_PAUSE so split-screen / PiP / dialogs
    // never starve MediaCodec's BufferQueue. Pause ExoPlayer + GL cleanly on ON_STOP when backgrounded.
    DisposableEffect(lifecycleOwner, realVideoUri, runtime.textureViewRef) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START,
                Lifecycle.Event.ON_RESUME,
                -> {
                    runtime.textureViewRef?.onResume()
                    runtime.textureViewRef?.requestRender()
                    val player = runtime.exoPlayer
                    val ctrlSnap = PlayFiPlaybackController.state.value
                    if (player != null &&
                        latestIsPlaying &&
                        !stageState.isUserSeeking &&
                        ctrlSnap.seekRequestSeq == runtime.handledSeekSeq
                    ) {
                        val clampedSpeed = latestPlaybackSpeed.coerceIn(0.25f, 3.0f)
                        if (abs(player.playbackParameters.speed - clampedSpeed) > 0.005f) {
                            player.playbackParameters = PlaybackParameters(clampedSpeed, 1.0f)
                        }
                        if (!player.playWhenReady) {
                            player.playWhenReady = true
                        }
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    val inSystemPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                        hostActivity?.isInPictureInPictureMode == true
                    val keepAliveForPip = latestIsInPip || inSystemPip
                    if (!latestIsAudioFxOpen && !keepAliveForPip) {
                        captureLiveVideoPosition(runtime.exoPlayer, runtime.videoId, persist = true)
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    val inSystemPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                        hostActivity?.isInPictureInPictureMode == true
                    val changingConfigs = hostActivity?.isChangingConfigurations == true
                    val keepAliveForPip = latestIsInPip || inSystemPip || changingConfigs
                    if (!latestIsAudioFxOpen && !keepAliveForPip) {
                        captureLiveVideoPosition(runtime.exoPlayer, runtime.videoId, persist = true)
                        runtime.exoPlayer?.playWhenReady = false
                        runtime.textureViewRef?.onPause()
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

    // Prepare single synchronized ExoPlayer pipeline per video URI / manual retry
    DisposableEffect(realVideoUri, stageState.retryAttempt) {
        releaseCurrentPlayer()
        stageState.clearPlaybackError()
        stageState.hasFirstVideoFrame = false

        val appCtx = context.applicationContext
        val boundVideoId = latestVideoId
        val initialSnap = PlayFiPlaybackController.state.value
        val activeRoute = PlayFiPlaybackController.activeOutputRoute.value
        val initialHeadphones = if (activeRoute != AudioOutputRoute.UNKNOWN) {
            activeRoute == AudioOutputRoute.WIRED_OR_USB
        } else {
            PlayFiPlaybackController.headphonesConnected.value
        }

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

        runtime.seekBaselineControllerSeq = initialSnap.seekRequestSeq
        runtime.handledSeekSeq = initialSnap.seekRequestSeq
        stageState.livePositionMsRef.set(initialStartMs)
        val initialStartSec = (initialStartMs / 1000L).toInt()
        stageState.displayedSeconds = initialStartSec
        stageState.subtitlePositionMs = initialStartMs
        runtime.lastPolledSec = initialStartSec

        val audioProc = PlayFiExoAudioProcessor(
            initialConfig = PlayFiPlaybackController.audioFxConfig.value,
            initialHeadphonesConnected = initialHeadphones,
            initialDucked = initialSnap.isDucked,
        )
        runtime.audioProcessor = audioProc
        runtime.observedAudioProcessor = audioProc

        val player = runCatching {
            buildPlayFiVideoExoPlayer(appCtx, audioProc)
        }.getOrElse { err ->
            PlayFiPlaybackController.pausePlayback(
                fromUserStop = false,
                reason = PauseReason.USER_PAUSE,
            )
            val mapped = VideoPlaybackErrorClassifier.fromThrowable(err, uriString = realVideoUri)
            stageState.showPlaybackError(mapped)
            return@DisposableEffect onDispose {
                releaseCurrentPlayer()
            }
        }

        runtime.exoPlayer = player
        runtime.observedExoPlayer = player
        runtime.videoId = boundVideoId

        val sink = object : PlayFiPlaybackController.ExternalVideoAudioSink {
            override fun applyConfig(config: AudioFxConfig) {
                audioProc.applyConfig(config)
            }

            override fun onOutputRouteChanged(
                route: AudioOutputRoute,
                preferredDevice: android.media.AudioDeviceInfo?,
                forceRecovery: Boolean,
            ) {
                audioProc.setHeadphonesConnected(route == AudioOutputRoute.WIRED_OR_USB)
                runtime.lastDirectSinkRoute = route
                runtime.lastDirectSinkRouteWallMs = SystemClock.elapsedRealtime()
                val applyRouteBlock = {
                    if (runtime.exoPlayer === player) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            runCatching { player.setPreferredAudioDevice(preferredDevice) }
                        }
                        if (forceRecovery && latestIsPlaying && !stageState.isUserSeeking) {
                            if (!player.playWhenReady) {
                                player.playWhenReady = true
                            }
                        }
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    applyRouteBlock()
                } else {
                    mainHandler.post(applyRouteBlock)
                }
            }

            override fun setDucking(ducked: Boolean) {
                audioProc.setDucking(ducked)
            }
        }
        runtime.externalAudioSink?.let { PlayFiPlaybackController.unregisterExternalVideoAudioSink(it) }
        runtime.externalAudioSink = sink
        PlayFiPlaybackController.registerExternalVideoAudioSink(sink)

        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (runtime.exoPlayer !== player) return
                when (playbackState) {
                    Player.STATE_READY -> {
                        stageState.clearPlaybackError()
                        runtime.isPlayerPrepared = true
                        runtime.observedPrepared = true
                        stageState.isPrepared = true

                        val durMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
                        if (durMs > 0L) {
                            stageState.realDurationMs = durMs
                            PlayFiPlaybackController.updateVideoDurationFromPlayer((durMs / 1000L).toInt())
                        }
                        val size = player.videoSize
                        if (size.width > 0 && size.height > 0) {
                            runtime.videoWidthPx = size.width
                            runtime.videoHeightPx = size.height
                            stageState.videoWidthPx = size.width
                            stageState.videoHeightPx = size.height
                        }
                        val curMs = player.currentPosition.coerceAtLeast(0L)
                        if (!stageState.isUserSeeking) {
                            stageState.livePositionMsRef.set(curMs)
                            val curSec = (curMs / 1000L).toInt()
                            stageState.displayedSeconds = curSec
                            runtime.lastPolledSec = curSec
                            if (latestClosedCaptionsEnabled && stageState.subtitleTrack != null) {
                                stageState.subtitlePositionMs = curMs
                            }
                        }
                        Log.i(
                            VIDEO_LOG_TAG,
                            "ExoPlayer READY video=${size.width}x${size.height} durMs=$durMs " +
                                "route=${PlayFiPlaybackController.activeOutputRoute.value} " +
                                "dspActive=${audioProc.isProcessingThroughDsp()}",
                        )
                    }
                    Player.STATE_ENDED -> {
                        stageState.embeddedCaptionText = null
                        PlayFiPlaybackController.clearVideoResumePosition(boundVideoId)
                        latestOnVideoCompleted()
                    }
                    else -> Unit
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (runtime.exoPlayer !== player) return
                if (videoSize.width > 0 && videoSize.height > 0) {
                    runtime.videoWidthPx = videoSize.width
                    runtime.videoHeightPx = videoSize.height
                    stageState.videoWidthPx = videoSize.width
                    stageState.videoHeightPx = videoSize.height
                }
            }

            override fun onRenderedFirstFrame() {
                if (runtime.exoPlayer === player) {
                    stageState.hasFirstVideoFrame = true
                }
            }

            override fun onCues(cueGroup: CueGroup) {
                if (runtime.exoPlayer !== player) return
                if (stageState.subtitleTrack == null && latestClosedCaptionsEnabled) {
                    val combined = cueGroup.cues
                        .mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotEmpty) }
                        .joinToString("\n")
                        .ifBlank { null }
                    stageState.embeddedCaptionText = combined
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (runtime.exoPlayer !== player) return
                Log.e(
                    VIDEO_LOG_TAG,
                    "ExoPlayer error code=${error.errorCodeName} msg=${error.message} uri=$realVideoUri",
                    error,
                )
                captureLiveVideoPosition(player, boundVideoId, persist = true)
                runtime.isPlayerPrepared = false
                runtime.observedPrepared = false
                stageState.isPrepared = false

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
                    val initialError = VideoPlaybackErrorClassifier.fromExoPlaybackException(
                        error = error,
                        uriString = realVideoUri,
                    )
                    val token = stageState.showPlaybackError(initialError)
                    if (VideoPlaybackErrorClassifier.shouldProbeExoException(error)) {
                        val failedUri = realVideoUri
                        errorProbeScope.launch {
                            val probe = withContext(Dispatchers.IO) {
                                VideoPlaybackErrorProbe.inspect(appCtx, failedUri)
                            }
                            if (stageState.playbackErrorToken == token && stageState.playbackError != null) {
                                stageState.playbackError = VideoPlaybackErrorClassifier.fromExoPlaybackException(
                                    error = error,
                                    uriString = failedUri,
                                    probe = probe,
                                )
                            }
                        }
                    }
                }
            }
        }

        player.addListener(listener)

        runCatching {
            val currentSurface = runtime.activeVideoSurface
            if (currentSurface != null && currentSurface.isValid) {
                player.setVideoSurface(currentSurface)
                runtime.lastAppliedSurface = currentSurface
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val preferred = PlayFiPlaybackController.preferredOutputDeviceFor(activeRoute)
                runCatching { player.setPreferredAudioDevice(preferred) }
            }
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !latestClosedCaptionsEnabled)
                .build()
            player.playbackParameters = PlaybackParameters(latestPlaybackSpeed.coerceIn(0.25f, 3.0f), 1.0f)
            player.setMediaItem(androidx.media3.common.MediaItem.fromUri(Uri.parse(realVideoUri)), initialStartMs)
            player.playWhenReady = latestIsPlaying && !stageState.isUserSeeking
            player.prepare()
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
                val failedUri = realVideoUri
                errorProbeScope.launch {
                    val probe = withContext(Dispatchers.IO) {
                        VideoPlaybackErrorProbe.inspect(appCtx, failedUri)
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
            player.removeListener(listener)
            releaseCurrentPlayer()
        }
    }

    // Bind/rebind live GL Surface onto the active ExoPlayer without recreating the pipeline
    LaunchedEffect(runtime.observedExoPlayer, runtime.activeVideoSurface) {
        val player = runtime.observedExoPlayer ?: return@LaunchedEffect
        val surface = runtime.activeVideoSurface
        if (surface != null && surface.isValid) {
            if (runtime.lastAppliedSurface !== surface) {
                runtime.lastAppliedSurface = surface
                player.setVideoSurface(surface)
            }
        } else if (runtime.lastAppliedSurface != null) {
            val stale = runtime.lastAppliedSurface
            runtime.lastAppliedSurface = null
            if (stale != null) {
                player.clearVideoSurface(stale)
            } else {
                player.clearVideoSurface()
            }
        }
    }

    // Live AudioFX config updates
    LaunchedEffect(liveAudioFxConfig, runtime.observedAudioProcessor) {
        runtime.observedAudioProcessor?.applyConfig(liveAudioFxConfig)
    }

    // Live output route updates (Built-in Speaker <-> Wired/USB Headphones <-> Bluetooth/HDMI)
    LaunchedEffect(
        liveHeadphonesConnected,
        liveOutputRoute,
        outputRouteChangeSeq,
        runtime.observedExoPlayer,
        runtime.observedAudioProcessor,
    ) {
        val player = runtime.observedExoPlayer
        val audioProc = runtime.observedAudioProcessor
        val isNewRouteSeq = outputRouteChangeSeq > runtime.lastHandledRouteSeq
        if (isNewRouteSeq) {
            runtime.lastHandledRouteSeq = outputRouteChangeSeq
        }
        val alreadyDispatchedDirectly = isNewRouteSeq &&
            runtime.lastDirectSinkRoute == liveOutputRoute &&
            (SystemClock.elapsedRealtime() - runtime.lastDirectSinkRouteWallMs) < 350L

        if (!alreadyDispatchedDirectly) {
            if (liveOutputRoute != AudioOutputRoute.UNKNOWN) {
                audioProc?.setHeadphonesConnected(liveOutputRoute == AudioOutputRoute.WIRED_OR_USB)
            } else {
                audioProc?.setHeadphonesConnected(liveHeadphonesConnected)
            }
            if (player != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val preferred = PlayFiPlaybackController.preferredOutputDeviceFor(liveOutputRoute)
                runCatching { player.setPreferredAudioDevice(preferred) }
            }
        }
        if (isNewRouteSeq &&
            player != null &&
            latestIsPlaying &&
            !stageState.isUserSeeking &&
            !player.playWhenReady
        ) {
            player.playWhenReady = true
        }
    }

    LaunchedEffect(isAudioDucked, runtime.observedAudioProcessor) {
        runtime.observedAudioProcessor?.setDucking(isAudioDucked)
    }

    // Live Play / Pause toggle
    LaunchedEffect(runtime.observedExoPlayer, isPlaying, stageState.isUserSeeking) {
        val player = runtime.observedExoPlayer ?: return@LaunchedEffect
        val wantPlay = isPlaying && !stageState.isUserSeeking
        if (player.playWhenReady != wantPlay) {
            player.playWhenReady = wantPlay
        }
    }

    // Live Playback Speed adjustment (synchronized inside ExoPlayer via SonicAudioProcessor)
    LaunchedEffect(runtime.observedExoPlayer, playbackSpeed) {
        val player = runtime.observedExoPlayer ?: return@LaunchedEffect
        val clamped = playbackSpeed.coerceIn(0.25f, 3.0f)
        if (abs(player.playbackParameters.speed - clamped) > 0.005f) {
            player.playbackParameters = PlaybackParameters(clamped, 1.0f)
        }
    }

    // Live Closed Captions track toggle
    LaunchedEffect(runtime.observedExoPlayer, closedCaptionsEnabled) {
        val player = runtime.observedExoPlayer ?: return@LaunchedEffect
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !closedCaptionsEnabled)
            .build()
        if (!closedCaptionsEnabled && stageState.subtitleTrack == null) {
            stageState.embeddedCaptionText = null
        }
    }

    // Live throttled preview frame seeking while dragging timeline slider
    LaunchedEffect(runtime.observedExoPlayer, stageState.isUserSeeking) {
        val player = runtime.observedExoPlayer ?: return@LaunchedEffect
        if (!stageState.isUserSeeking) {
            player.setSeekParameters(SeekParameters.DEFAULT)
            return@LaunchedEffect
        }
        player.setSeekParameters(SeekParameters.PREVIOUS_SYNC)
        snapshotFlow { stageState.sliderSeekSeconds }
            .distinctUntilChanged()
            .collect { sec ->
                if (!stageState.isUserSeeking || runtime.exoPlayer !== player) return@collect
                val nowMs = SystemClock.elapsedRealtime()
                val elapsed = nowMs - runtime.lastScrubPreviewSeekWallMs
                if (elapsed < 90L) {
                    delay(90L - elapsed)
                }
                if (!stageState.isUserSeeking || runtime.exoPlayer !== player) return@collect
                val previewMs = (sec.coerceAtLeast(0).toLong() * 1000L).coerceIn(0L, latestDurationMs)
                runtime.lastScrubPreviewSeekWallMs = SystemClock.elapsedRealtime()
                player.seekTo(previewMs)
            }
    }

    // Exact seek handler for floating seekbar commit, full scrubber commit, +10s/-10s, and swipe-to-skip
    LaunchedEffect(runtime.observedExoPlayer, seekRequestSeq) {
        val player = runtime.observedExoPlayer ?: return@LaunchedEffect
        if (seekRequestSeq == runtime.handledSeekSeq) return@LaunchedEffect
        runtime.handledSeekSeq = seekRequestSeq
        runtime.seekBaselineControllerSeq = seekRequestSeq
        val snap = PlayFiPlaybackController.state.value
        val targetMs = if (hasKnownDuration) {
            snap.positionMs.coerceIn(0L, latestDurationMs.coerceAtLeast(0L))
        } else {
            snap.positionMs.coerceAtLeast(0L)
        }
        stageState.livePositionMsRef.set(targetMs)
        val targetSec = (targetMs / 1000L).toInt()
        stageState.displayedSeconds = targetSec
        if (latestClosedCaptionsEnabled && stageState.subtitleTrack != null) {
            stageState.subtitlePositionMs = targetMs
        }
        runtime.lastPolledSec = targetSec
        player.setSeekParameters(SeekParameters.DEFAULT)
        player.seekTo(targetMs)
        player.playWhenReady = latestIsPlaying && !stageState.isUserSeeking
    }

    // Sync cached UI clock immediately when controls become visible
    LaunchedEffect(stageState, runtime.observedPrepared) {
        if (!runtime.observedPrepared) return@LaunchedEffect
        snapshotFlow { stageState.controlsVisible || (latestClosedCaptionsEnabled && stageState.subtitleTrack != null) }
            .distinctUntilChanged()
            .collect { needsRefresh ->
                if (needsRefresh && !stageState.isUserSeeking) {
                    val cachedMs = stageState.livePositionMsRef.get()
                    stageState.displayedSeconds = (cachedMs / 1000L).toInt().coerceAtLeast(0)
                    if (latestClosedCaptionsEnabled && stageState.subtitleTrack != null) {
                        stageState.subtitlePositionMs = cachedMs
                    }
                }
            }
    }

    // Lightweight read-only UI clock & external subtitle ticker while playing
    LaunchedEffect(runtime.observedExoPlayer, runtime.observedPrepared, isPlaying, realVideoUri) {
        val player = runtime.observedExoPlayer ?: return@LaunchedEffect
        if (!isPlaying || !runtime.observedPrepared) return@LaunchedEffect
        while (runtime.exoPlayer === player && runtime.isPlayerPrepared && latestIsPlaying) {
            if (!stageState.isUserSeeking) {
                val curMs = runCatching { player.currentPosition.coerceAtLeast(0L) }.getOrDefault(-1L)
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
                        runtime.activeVideoSurface = surface
                        val activePlayer = runtime.exoPlayer
                        if (activePlayer != null && surface.isValid && runtime.lastAppliedSurface !== surface) {
                            runtime.lastAppliedSurface = surface
                            activePlayer.setVideoSurface(surface)
                        }
                    },
                    onSurfaceDestroyed = { surface ->
                        if (runtime.lastAppliedSurface === surface) {
                            runtime.lastAppliedSurface = null
                            runtime.exoPlayer?.clearVideoSurface(surface)
                        }
                        if (runtime.activeVideoSurface === surface) {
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
