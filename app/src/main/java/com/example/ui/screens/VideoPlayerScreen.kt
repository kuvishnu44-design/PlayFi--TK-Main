package com.example.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.Surface
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.automirrored.rounded.VolumeMute
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.CropLandscape
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.example.audio.PlayFiPcmAudioPlayer
import com.example.audio.PlayFiVideoAudioSync
import com.example.ui.components.SharedVideoPlaybackEngine
import com.example.ui.components.VideoStageDisplayMode
import com.example.ui.components.VideoStageUiState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.model.MediaItem
import com.example.model.SubtitleParser
import com.example.model.SubtitleTrack
import com.example.model.VideoColorAdjustState
import com.example.model.VideoPlaybackError
import com.example.model.VideoPlaybackErrorClassifier
import com.example.model.VideoPlaybackErrorProbe
import com.example.model.VideoSizeMode
import com.example.model.formatVideoDurationHms
import com.example.ui.components.MediaThumbnailImage
import com.example.ui.components.SubtleHairlineDivider
import com.example.ui.components.VideoColorAdjustPanel
import com.example.ui.components.VideoPlaylistPanel
import com.example.ui.components.buildVideoColorFilter
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.DeepCobaltBlack
import com.example.ui.theme.FavoriteHeartRed
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.PlusJakartaSans
import com.example.ui.theme.SubtleDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private enum class ActiveGestureHud {
    NONE,
    BRIGHTNESS,
    VOLUME,
    SEEK,
}

private val PlaybackSpeedOptions = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

private val TopScrimBrush = Brush.verticalGradient(
    listOf(DeepCobaltBlack.copy(alpha = 0.72f), Color.Transparent),
)

private val BottomScrimBrush = Brush.verticalGradient(
    listOf(Color.Transparent, DeepCobaltBlack.copy(alpha = 0.86f)),
)

private val SystemVolumeExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "PlayFi-VolumeIpc").apply { isDaemon = true }
}

private var VideoStageUiState.gestureHud: ActiveGestureHud
    get() = ActiveGestureHud.entries.getOrElse(gestureHudOrdinal) { ActiveGestureHud.NONE }
    set(value) {
        gestureHudOrdinal = value.ordinal
    }

/**
 * Full-screen 16:9 landscape PlayFi Video Player matching the supplied reference layout:
 *  - Top bar: Back + PlayFi wordmark (left), CC + single AudioFX shortcut + Overflow menu (right)
 *  - Edge vertical Brightness (left) and Volume (right) swipe indicators
 *  - Center pure-white transport controls: Previous, -10s, Play/Pause, +10s, Next
 *  - Progress scrubber with current time and duration
 *  - Bottom controls: Lock | Video Size | Speed | Colour Adjustment (Palette icon) | Rotation | Playlist
 *  - No duplicate icons, no extra bottom bars, no cards or heavy shadows
 */
@Composable
fun VideoPlayerScreen(
    video: MediaItem,
    playlistVideos: List<MediaItem>,
    isPlaying: Boolean,
    positionSeconds: Int,
    videoSizeMode: VideoSizeMode,
    playbackSpeed: Float,
    closedCaptionsEnabled: Boolean,
    colorAdjust: VideoColorAdjustState,
    audioFxEnabled: Boolean,
    isAudioFxOpen: Boolean,
    onClose: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onPreviousVideo: () -> Unit,
    onNextVideo: () -> Unit,
    onSeekTo: (Int) -> Unit,
    onSeekToMs: (Long) -> Unit = { ms -> onSeekTo((ms / 1000L).toInt()) },
    onSkipBy: (Int) -> Unit,
    onSelectVideoSize: (VideoSizeMode) -> Unit,
    onSelectPlaybackSpeed: (Float) -> Unit,
    onToggleClosedCaptions: () -> Unit,
    onUpdateColorAdjust: ((VideoColorAdjustState) -> VideoColorAdjustState) -> Unit,
    onResetColorAdjust: () -> Unit,
    onSelectVideo: (MediaItem) -> Unit,
    onOpenAudioFx: () -> Unit,
    onOpenCast: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit = {},
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
    onMinimizeToFloating: () -> Unit = {},
    onEnterPip: () -> Unit = {},
    onVideoCompleted: () -> Unit = onNextVideo,
    externalStageState: VideoStageUiState? = null,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val activity = remember(context) { context.findActivity() }
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    val maxStreamVolume = remember(audioManager) {
        audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
    }

    val isExternallyHosted = externalStageState != null
    val fallbackUiState = remember {
        val initialVol = audioManager?.let { am ->
            am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxStreamVolume.toFloat()
        } ?: 0.65f
        VideoStageUiState(
            initialPositionSeconds = positionSeconds,
            initialVolume = initialVol,
        )
    }
    val uiState = externalStageState ?: fallbackUiState
    if (!isExternallyHosted) {
        remember(video.id) {
            uiState.resetForVideo(positionSeconds)
            video.id
        }
    }

    val latestClosedCaptionsEnabled by rememberUpdatedState(closedCaptionsEnabled)
    val latestToggleClosedCaptions by rememberUpdatedState(onToggleClosedCaptions)

    // Zero-permission SAF document picker for SRT and WebVTT subtitle files
    val subtitlePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        coroutineScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val displayName = queryDisplayName(context, uri) ?: "subtitles.srt"
                    val maxBytes = 5 * 1024 * 1024
                    val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val read = stream.read(buf)
                            if (read == -1) break
                            total += read
                            if (total > maxBytes) {
                                error("Subtitle file is too large (max 5 MB).")
                            }
                            out.write(buf, 0, read)
                        }
                        out.toByteArray()
                    } ?: error("Unable to open subtitle file.")
                    val text = bytes.toString(Charsets.UTF_8)
                    val cues = SubtitleParser.parse(text, displayName)
                    SubtitleTrack(fileName = displayName, cues = cues)
                }
            }
            result.onSuccess { track ->
                if (track.cues.isNotEmpty()) {
                    uiState.subtitleTrack = track
                    uiState.embeddedCaptionText = null
                    if (!latestClosedCaptionsEnabled) {
                        latestToggleClosedCaptions()
                    }
                    Toast.makeText(
                        context,
                        "Loaded ${track.cues.size} subtitles from ${track.fileName}",
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    Toast.makeText(
                        context,
                        "No valid SRT or VTT subtitles found in ${track.fileName}",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }.onFailure { err ->
                Toast.makeText(
                    context,
                    err.message ?: "Could not load subtitle file",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    VideoSystemSideEffects(
        activity = activity,
        view = view,
        lifecycleOwner = lifecycleOwner,
        isPlaying = isPlaying,
        isAudioFxOpen = isAudioFxOpen,
        isExternallyHosted = isExternallyHosted,
        uiState = uiState,
        onClose = onClose,
    )

    val realVideoUri = video.storageUri?.takeIf { it.isNotBlank() }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isExternallyHosted) Color.Transparent else DeepCobaltBlack)
            .clipToBounds()
            .testTag("video_player_screen"),
    ) {
        // 1. Standalone Video Stage (skipped when hosted by MainActivity's persistent SharedVideoPlaybackEngine)
        if (!isExternallyHosted) {
            SharedVideoPlaybackEngine(
                video = video,
                isPlaying = isPlaying,
                positionSeconds = positionSeconds,
                videoSizeMode = videoSizeMode,
                playbackSpeed = playbackSpeed,
                closedCaptionsEnabled = closedCaptionsEnabled,
                colorAdjust = colorAdjust,
                isAudioFxOpen = isAudioFxOpen,
                isInPictureInPicture = false,
                displayMode = VideoStageDisplayMode.FULLSCREEN,
                stageState = uiState,
                onVideoCompleted = onVideoCompleted,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // 2. GPU Draw-Phase Brightness Overlay (zero recomposition during brightness drags)
        BrightnessDimOverlay(brightnessProvider = { uiState.brightness })

        // 3. Dedicated Gesture Layer (debounced & decoupled from controls & GL surface)
        VideoGestureOverlay(
            video = video,
            uiState = uiState,
            audioManager = audioManager,
            maxStreamVolume = maxStreamVolume,
            onSkipBy = onSkipBy,
            onSeekToMs = onSeekToMs,
        )

        // 4. Feather-soft edge scrims
        VideoScrimsOverlay(uiState = uiState)

        // 5. Interactive Controls, Subtitles, HUD & Panels (each reads only its own scoped state)
        VideoControlsHost(
            video = video,
            playlistVideos = playlistVideos,
            isPlaying = isPlaying,
            positionSeconds = positionSeconds,
            realVideoUri = realVideoUri,
            videoSizeMode = videoSizeMode,
            playbackSpeed = playbackSpeed,
            closedCaptionsEnabled = closedCaptionsEnabled,
            colorAdjust = colorAdjust,
            audioFxEnabled = audioFxEnabled,
            uiState = uiState,
            onClose = onClose,
            onTogglePlayPause = onTogglePlayPause,
            onPreviousVideo = onPreviousVideo,
            onNextVideo = onNextVideo,
            onSeekToMs = onSeekToMs,
            onSkipBy = onSkipBy,
            onSelectVideoSize = onSelectVideoSize,
            onSelectPlaybackSpeed = onSelectPlaybackSpeed,
            onToggleClosedCaptions = onToggleClosedCaptions,
            onUploadSubtitle = { subtitlePickerLauncher.launch(arrayOf("*/*")) },
            onUpdateColorAdjust = onUpdateColorAdjust,
            onResetColorAdjust = onResetColorAdjust,
            onSelectVideo = onSelectVideo,
            onOpenAudioFx = onOpenAudioFx,
            onOpenCast = onOpenCast,
            onOpenSleepTimer = onOpenSleepTimer,
            onShowDetails = onShowDetails,
            onShare = onShare,
            onToggleFavorite = onToggleFavorite,
            onAddToPlaylist = onAddToPlaylist,
            onRequestDelete = onRequestDelete,
            onMinimizeToFloating = onMinimizeToFloating,
            onEnterPip = onEnterPip,
        )
    }
}

@Composable
private fun VideoSystemSideEffects(
    activity: Activity?,
    view: View,
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    isPlaying: Boolean,
    isAudioFxOpen: Boolean,
    isExternallyHosted: Boolean,
    uiState: VideoStageUiState,
    onClose: () -> Unit,
) {
    val originalCutoutMode = remember(activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            activity?.window?.attributes?.layoutInDisplayCutoutMode
                ?: WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
        } else {
            0
        }
    }
    val originalWasFullscreen = remember(activity) {
        val flags = activity?.window?.attributes?.flags ?: 0
        (flags and WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0
    }
    val latestIsAudioFxOpen by rememberUpdatedState(isAudioFxOpen)

    val landscapeRequested = uiState.isLandscapeRequested
    LaunchedEffect(landscapeRequested, isAudioFxOpen) {
        val inSystemPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            activity?.isInPictureInPictureMode == true
        if (inSystemPip) return@LaunchedEffect
        activity?.requestedOrientation = when {
            isAudioFxOpen -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            landscapeRequested -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        applyImmersiveFullscreen(
            activity = activity,
            view = view,
            hideSystemBars = !isAudioFxOpen,
            originalCutoutMode = originalCutoutMode,
            originalWasFullscreen = originalWasFullscreen,
        )
    }

    // Re-hide system bars only if they surfaced after dropdown menus close
    LaunchedEffect(activity, view) {
        snapshotFlow {
            !uiState.sizeMenuExpanded &&
                !uiState.speedMenuExpanded &&
                !uiState.ccMenuExpanded &&
                !uiState.overflowMenuExpanded &&
                !latestIsAudioFxOpen
        }
            .distinctUntilChanged()
            .collect { allClosed ->
                if (allClosed) {
                    delay(80L)
                    applyImmersiveFullscreen(
                        activity = activity,
                        view = view,
                        hideSystemBars = true,
                        originalCutoutMode = originalCutoutMode,
                        originalWasFullscreen = originalWasFullscreen,
                    )
                }
            }
    }

    if (!isExternallyHosted) {
        DisposableEffect(view, isPlaying, isAudioFxOpen) {
            val prev = view.keepScreenOn
            view.keepScreenOn = isPlaying && !isAudioFxOpen
            onDispose {
                view.keepScreenOn = prev
            }
        }
    }

    // Throttled WindowManager brightness IPC so per-pixel brightness drags never stall Main/SurfaceFlinger
    LaunchedEffect(activity) {
        val window = activity?.window ?: return@LaunchedEffect
        var lastAppliedBrightness = -1f
        snapshotFlow { uiState.brightness.coerceIn(0.05f, 1.0f) }
            .conflate()
            .collect { next ->
                if (lastAppliedBrightness < 0f || abs(next - lastAppliedBrightness) >= 0.015f) {
                    val lp = window.attributes
                    if (abs(lp.screenBrightness - next) > 0.005f) {
                        lp.screenBrightness = next
                        window.attributes = lp
                    }
                    lastAppliedBrightness = next
                    delay(32L)
                }
            }
    }

    DisposableEffect(activity, view, lifecycleOwner) {
        val originalOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val originalBrightness = activity?.window?.attributes?.screenBrightness ?: -1f

        applyImmersiveFullscreen(
            activity = activity,
            view = view,
            hideSystemBars = !latestIsAudioFxOpen,
            originalCutoutMode = originalCutoutMode,
            originalWasFullscreen = originalWasFullscreen,
        )

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            val inSystemPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                activity?.isInPictureInPictureMode == true
            if (event == Lifecycle.Event.ON_RESUME && !latestIsAudioFxOpen && !inSystemPip) {
                applyImmersiveFullscreen(
                    activity = activity,
                    view = view,
                    hideSystemBars = true,
                    originalCutoutMode = originalCutoutMode,
                    originalWasFullscreen = originalWasFullscreen,
                )
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            val inSystemPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                activity?.isInPictureInPictureMode == true
            if (hasFocus && !latestIsAudioFxOpen && !inSystemPip) {
                applyImmersiveFullscreen(
                    activity = activity,
                    view = view,
                    hideSystemBars = true,
                    originalCutoutMode = originalCutoutMode,
                    originalWasFullscreen = originalWasFullscreen,
                )
            }
        }
        view.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            if (view.viewTreeObserver.isAlive) {
                view.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
            }
            val inSystemPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                activity?.isInPictureInPictureMode == true
            if (!inSystemPip) {
                applyImmersiveFullscreen(
                    activity = activity,
                    view = view,
                    hideSystemBars = false,
                    originalCutoutMode = originalCutoutMode,
                    originalWasFullscreen = originalWasFullscreen,
                )
                activity?.window?.let { window ->
                    val lp = window.attributes
                    lp.screenBrightness = originalBrightness
                    window.attributes = lp
                }
                activity?.requestedOrientation = originalOrientation
            }
        }
    }

    // Clear temporary gesture HUD readout shortly after drag ends
    LaunchedEffect(uiState) {
        snapshotFlow { uiState.gestureHud }
            .distinctUntilChanged()
            .collect { hud ->
                if (hud != ActiveGestureHud.NONE) {
                    delay(900L)
                    if (uiState.gestureHud == hud) {
                        uiState.gestureHud = ActiveGestureHud.NONE
                    }
                }
            }
    }

    BackHandler {
        when {
            uiState.dismissMenus() -> Unit
            uiState.showColorAdjustPanel -> uiState.showColorAdjustPanel = false
            uiState.showPlaylistPanel -> uiState.showPlaylistPanel = false
            uiState.isLocked -> {
                uiState.isLocked = false
                uiState.controlsVisible = true
            }
            else -> onClose()
        }
    }
}


@Composable
private fun BrightnessDimOverlay(
    brightnessProvider: () -> Float,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val b = brightnessProvider()
                if (b < 0.72f) {
                    val dimAlpha = ((0.72f - b) / 0.67f * 0.52f).coerceIn(0f, 0.55f)
                    if (dimAlpha > 0f) {
                        drawRect(DeepCobaltBlack.copy(alpha = dimAlpha))
                    }
                }
            },
    )
}

@Composable
private fun VideoGestureOverlay(
    video: MediaItem,
    uiState: VideoStageUiState,
    audioManager: AudioManager?,
    maxStreamVolume: Int,
    onSkipBy: (Int) -> Unit,
    onSeekToMs: (Long) -> Unit,
) {
    val latestOnSkipBy by rememberUpdatedState(onSkipBy)
    val latestOnSeekToMs by rememberUpdatedState(onSeekToMs)
    val latestDurationMs by rememberUpdatedState(
        if (uiState.realDurationMs >= 1000L) {
            uiState.realDurationMs
        } else {
            video.durationSeconds.coerceAtLeast(1).toLong() * 1000L
        },
    )
    val isLocked = uiState.isLocked

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(isLocked) {
                detectTapGestures(
                    onTap = {
                        when {
                            uiState.dismissMenus() -> Unit
                            uiState.showColorAdjustPanel -> uiState.showColorAdjustPanel = false
                            uiState.showPlaylistPanel -> uiState.showPlaylistPanel = false
                            else -> uiState.controlsVisible = !uiState.controlsVisible
                        }
                    },
                    onDoubleTap = { offset ->
                        if (!uiState.isLocked) {
                            uiState.dismissMenus()
                            if (offset.x < size.width / 2f) {
                                latestOnSkipBy(-10)
                            } else {
                                latestOnSkipBy(10)
                            }
                            uiState.controlsVisible = true
                        }
                    },
                )
            }
            .pointerInput(isLocked) {
                if (isLocked) return@pointerInput
                var lastAppliedVolumeStep = -1
                var activeVerticalMode = ActiveGestureHud.NONE
                detectVerticalDragGestures(
                    onDragStart = { startOffset ->
                        if (uiState.isUserSeeking || uiState.isHorizontalGestureActive) {
                            activeVerticalMode = ActiveGestureHud.NONE
                            return@detectVerticalDragGestures
                        }
                        uiState.isVerticalGestureActive = true
                        uiState.dismissMenus()
                        uiState.controlsVisible = true
                        activeVerticalMode = if (startOffset.x < size.width / 2f) {
                            ActiveGestureHud.BRIGHTNESS
                        } else {
                            ActiveGestureHud.VOLUME
                        }
                        uiState.gestureHud = activeVerticalMode
                    },
                    onVerticalDrag = { change, dragAmount ->
                        if (activeVerticalMode == ActiveGestureHud.NONE || uiState.isUserSeeking) {
                            return@detectVerticalDragGestures
                        }
                        change.consume()
                        val delta = -dragAmount / (size.height.coerceAtLeast(1) * 0.75f)
                        if (activeVerticalMode == ActiveGestureHud.BRIGHTNESS) {
                            uiState.brightness = (uiState.brightness + delta).coerceIn(0.05f, 1f)
                            uiState.gestureHud = ActiveGestureHud.BRIGHTNESS
                        } else {
                            val nextVol = (uiState.volume + delta).coerceIn(0f, 1f)
                            uiState.volume = nextVol
                            uiState.gestureHud = ActiveGestureHud.VOLUME
                            if (audioManager != null) {
                                val nextStep = (nextVol * maxStreamVolume).roundToInt().coerceIn(0, maxStreamVolume)
                                if (nextStep != lastAppliedVolumeStep) {
                                    lastAppliedVolumeStep = nextStep
                                    SystemVolumeExecutor.execute {
                                        runCatching {
                                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextStep, 0)
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onDragEnd = {
                        activeVerticalMode = ActiveGestureHud.NONE
                        uiState.isVerticalGestureActive = false
                    },
                    onDragCancel = {
                        activeVerticalMode = ActiveGestureHud.NONE
                        uiState.isVerticalGestureActive = false
                    },
                )
            }
            .pointerInput(isLocked) {
                if (isLocked) return@pointerInput
                var accumulatedPx = 0f
                var startMs = 0L
                var dragActive = false
                detectHorizontalDragGestures(
                    onDragStart = {
                        if (uiState.isUserSeeking || uiState.isVerticalGestureActive) {
                            dragActive = false
                            return@detectHorizontalDragGestures
                        }
                        uiState.isHorizontalGestureActive = true
                        uiState.dismissMenus()
                        dragActive = true
                        accumulatedPx = 0f
                        startMs = uiState.livePositionMsRef.get().coerceIn(0L, latestDurationMs)
                        uiState.seekPreviewMs = startMs
                        uiState.seekPreviewSeconds = (startMs / 1000L).toInt()
                        uiState.seekDeltaSeconds = 0
                        uiState.gestureHud = ActiveGestureHud.SEEK
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        if (!dragActive) return@detectHorizontalDragGestures
                        change.consume()
                        accumulatedPx += dragAmount
                        val totalShiftMs = ((accumulatedPx / size.width.coerceAtLeast(1)) * 120_000f).roundToLong()
                        val targetMs = (startMs + totalShiftMs).coerceIn(0L, latestDurationMs)
                        uiState.seekPreviewMs = targetMs
                        uiState.seekPreviewSeconds = (targetMs / 1000L).toInt()
                        uiState.seekDeltaSeconds = ((targetMs - startMs) / 1000f).roundToInt()
                        uiState.gestureHud = ActiveGestureHud.SEEK
                    },
                    onDragEnd = {
                        uiState.isHorizontalGestureActive = false
                        if (!dragActive) return@detectHorizontalDragGestures
                        dragActive = false
                        val targetMs = uiState.seekPreviewMs.coerceIn(0L, latestDurationMs)
                        uiState.livePositionMsRef.set(targetMs)
                        uiState.displayedSeconds = (targetMs / 1000L).toInt()
                        uiState.subtitlePositionMs = targetMs
                        latestOnSeekToMs(targetMs)
                        uiState.gestureHud = ActiveGestureHud.NONE
                    },
                    onDragCancel = {
                        uiState.isHorizontalGestureActive = false
                        dragActive = false
                        uiState.gestureHud = ActiveGestureHud.NONE
                    },
                )
            },
    )
}

@Composable
private fun VideoScrimsOverlay(uiState: VideoStageUiState) {
    AnimatedVisibility(
        visible = uiState.controlsVisible && !uiState.isLocked,
        enter = fadeIn(animationSpec = tween(durationMillis = 150)),
        exit = fadeOut(animationSpec = tween(durationMillis = 150)),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(92.dp)
                    .align(Alignment.TopCenter)
                    .background(TopScrimBrush),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(126.dp)
                    .align(Alignment.BottomCenter)
                    .background(BottomScrimBrush),
            )
        }
    }
}

@Composable
private fun VideoControlsHost(
    video: MediaItem,
    playlistVideos: List<MediaItem>,
    isPlaying: Boolean,
    positionSeconds: Int,
    realVideoUri: String?,
    videoSizeMode: VideoSizeMode,
    playbackSpeed: Float,
    closedCaptionsEnabled: Boolean,
    colorAdjust: VideoColorAdjustState,
    audioFxEnabled: Boolean,
    uiState: VideoStageUiState,
    onClose: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onPreviousVideo: () -> Unit,
    onNextVideo: () -> Unit,
    onSeekToMs: (Long) -> Unit,
    onSkipBy: (Int) -> Unit,
    onSelectVideoSize: (VideoSizeMode) -> Unit,
    onSelectPlaybackSpeed: (Float) -> Unit,
    onToggleClosedCaptions: () -> Unit,
    onUploadSubtitle: () -> Unit,
    onUpdateColorAdjust: ((VideoColorAdjustState) -> VideoColorAdjustState) -> Unit,
    onResetColorAdjust: () -> Unit,
    onSelectVideo: (MediaItem) -> Unit,
    onOpenAudioFx: () -> Unit,
    onOpenCast: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit,
    onRequestDelete: (MediaItem) -> Unit,
    onMinimizeToFloating: () -> Unit,
    onEnterPip: () -> Unit,
) {
    val lastNavActionWallMs = remember { mutableLongStateOf(0L) }
    val runDebouncedNav: (() -> Unit) -> Unit = remember {
        { action ->
            val now = SystemClock.elapsedRealtime()
            if (now - lastNavActionWallMs.longValue >= 220L) {
                lastNavActionWallMs.longValue = now
                action()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.displayCutout),
    ) {
        if (uiState.isLocked) {
            AnimatedVisibility(
                visible = uiState.controlsVisible,
                enter = fadeIn(animationSpec = tween(150)),
                exit = fadeOut(animationSpec = tween(150)),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 24.dp, bottom = 20.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = DeepCobaltBlack.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, PlayFiBlue),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clickable {
                            uiState.isLocked = false
                            uiState.controlsVisible = true
                        }
                        .testTag("video_unlock_button"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = "Unlock screen",
                            tint = PlayFiBlue,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Locked",
                            color = TextPrimary,
                            fontFamily = PlusJakartaSans,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.5.sp,
                        )
                    }
                }
            }
        } else {
            AnimatedVisibility(
                visible = uiState.controlsVisible,
                enter = fadeIn(animationSpec = tween(150)),
                exit = fadeOut(animationSpec = tween(150)),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    VideoTopBar(
                        video = video,
                        closedCaptionsEnabled = closedCaptionsEnabled,
                        audioFxEnabled = audioFxEnabled,
                        uiState = uiState,
                        onClose = { runDebouncedNav(onClose) },
                        onToggleClosedCaptions = onToggleClosedCaptions,
                        onUploadSubtitle = onUploadSubtitle,
                        onOpenAudioFx = onOpenAudioFx,
                        onMinimizeToFloating = { runDebouncedNav(onMinimizeToFloating) },
                        onEnterPip = onEnterPip,
                        onOpenCast = onOpenCast,
                        onOpenSleepTimer = onOpenSleepTimer,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )

                    VideoBrightnessEdgeBar(
                        uiState = uiState,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 24.dp),
                    )

                    VideoVolumeEdgeBar(
                        uiState = uiState,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 24.dp),
                    )

                    if (uiState.playbackError == null) {
                        VideoTransportControls(
                            isPlaying = isPlaying,
                            onPreviousVideo = { runDebouncedNav(onPreviousVideo) },
                            onRewind10 = { onSkipBy(-10) },
                            onTogglePlayPause = onTogglePlayPause,
                            onForward10 = { onSkipBy(10) },
                            onNextVideo = { runDebouncedNav(onNextVideo) },
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                    ) {
                        VideoProgressBarRow(
                            video = video,
                            realVideoUri = realVideoUri,
                            positionSeconds = positionSeconds,
                            uiState = uiState,
                            onSeekToMs = onSeekToMs,
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        VideoBottomControlsRow(
                            videoSizeMode = videoSizeMode,
                            playbackSpeed = playbackSpeed,
                            hasActiveColorAdjustment = colorAdjust.hasActiveAdjustment,
                            uiState = uiState,
                            onSelectVideoSize = onSelectVideoSize,
                            onSelectPlaybackSpeed = onSelectPlaybackSpeed,
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = uiState.playbackError != null,
            enter = fadeIn(animationSpec = tween(180)) + scaleIn(initialScale = 0.94f, animationSpec = tween(180)),
            exit = fadeOut(animationSpec = tween(140)) + scaleOut(targetScale = 0.96f, animationSpec = tween(140)),
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 24.dp),
        ) {
            uiState.playbackError?.let { playbackError ->
                VideoPlaybackErrorBox(
                    error = playbackError,
                    canPlayNext = playlistVideos.size > 1,
                    onRetry = {
                        uiState.clearPlaybackError()
                        uiState.retryAttempt += 1
                        com.example.service.PlayFiPlaybackController.resumePlayback(
                            notifyService = true,
                            userInitiated = true,
                        )
                    },
                    onNextVideo = { runDebouncedNav(onNextVideo) },
                )
            }
        }

        VideoSubtitleOverlay(
            closedCaptionsEnabled = closedCaptionsEnabled && uiState.playbackError == null,
            uiState = uiState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        VideoGestureHudOverlay(
            uiState = uiState,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 64.dp),
        )

        AnimatedVisibility(
            visible = uiState.showColorAdjustPanel && !uiState.isLocked,
            enter = fadeIn(animationSpec = tween(150)) + slideInHorizontally(animationSpec = tween(180)) { it / 3 },
            exit = fadeOut(animationSpec = tween(130)) + slideOutHorizontally(animationSpec = tween(150)) { it / 3 },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 18.dp, bottom = 68.dp),
        ) {
            VideoColorAdjustPanel(
                state = colorAdjust,
                onUpdate = onUpdateColorAdjust,
                onReset = onResetColorAdjust,
                onClose = { uiState.showColorAdjustPanel = false },
            )
        }

        AnimatedVisibility(
            visible = uiState.showPlaylistPanel && !uiState.isLocked,
            enter = fadeIn(animationSpec = tween(150)) + slideInHorizontally(animationSpec = tween(180)) { it / 2 },
            exit = fadeOut(animationSpec = tween(130)) + slideOutHorizontally(animationSpec = tween(150)) { it / 2 },
            modifier = Modifier.align(Alignment.CenterEnd),
        ) {
            VideoPlaylistPanel(
                videos = playlistVideos,
                currentVideoId = video.id,
                onSelectVideo = { selected ->
                    onSelectVideo(selected)
                    uiState.showPlaylistPanel = false
                },
                onToggleFavorite = onToggleFavorite,
                onAddToPlaylist = onAddToPlaylist,
                onRequestDelete = onRequestDelete,
                onClose = { uiState.showPlaylistPanel = false },
            )
        }
    }
}

@Composable
private fun VideoTopBar(
    video: MediaItem,
    closedCaptionsEnabled: Boolean,
    audioFxEnabled: Boolean,
    uiState: VideoStageUiState,
    onClose: () -> Unit,
    onToggleClosedCaptions: () -> Unit,
    onUploadSubtitle: () -> Unit,
    onOpenAudioFx: () -> Unit,
    onMinimizeToFloating: () -> Unit,
    onEnterPip: () -> Unit,
    onOpenCast: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onClose,
            modifier = Modifier.testTag("video_back_button"),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.action_back),
                tint = TextPrimary,
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(modifier = Modifier.width(2.dp))
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(color = TextPrimary, fontWeight = FontWeight.Bold)) {
                    append(stringResource(R.string.brand_play))
                }
                withStyle(SpanStyle(color = PlayFiBlue, fontWeight = FontWeight.Bold)) {
                    append(stringResource(R.string.brand_fi))
                }
            },
            fontFamily = PlusJakartaSans,
            fontSize = 23.sp,
            letterSpacing = (-0.4).sp,
            modifier = Modifier.weight(1f),
        )

        // CC / Subtitles button with real SRT/VTT upload menu
        Box {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(bounded = false, radius = 24.dp),
                        onClick = { uiState.ccMenuExpanded = true },
                    )
                    .padding(horizontal = 6.dp)
                    .testTag("video_cc_button"),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .border(
                            width = 1.5.dp,
                            color = if (closedCaptionsEnabled) PlayFiBlue else TextPrimary,
                            shape = RoundedCornerShape(4.dp),
                        )
                        .background(
                            if (closedCaptionsEnabled) PlayFiBlue.copy(alpha = 0.22f) else Color.Transparent,
                            shape = RoundedCornerShape(4.dp),
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "CC",
                        color = if (closedCaptionsEnabled) PlayFiBlue else TextPrimary,
                        fontFamily = PlusJakartaSans,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.5.sp,
                        lineHeight = 13.sp,
                    )
                }
            }
            DropdownMenu(
                expanded = uiState.ccMenuExpanded,
                onDismissRequest = { uiState.ccMenuExpanded = false },
                containerColor = DeepCobaltBlack.copy(alpha = 0.94f),
            ) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = if (closedCaptionsEnabled) "Captions On" else "Captions Off",
                            color = if (closedCaptionsEnabled) PlayFiBlue else TextPrimary,
                            fontWeight = if (closedCaptionsEnabled) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Subtitles,
                            contentDescription = null,
                            tint = if (closedCaptionsEnabled) PlayFiBlue else TextSecondary,
                        )
                    },
                    trailingIcon = if (closedCaptionsEnabled) {
                        { Icon(Icons.Rounded.Check, contentDescription = null, tint = PlayFiBlue, modifier = Modifier.size(16.dp)) }
                    } else {
                        null
                    },
                    onClick = {
                        uiState.ccMenuExpanded = false
                        onToggleClosedCaptions()
                    },
                    modifier = Modifier.testTag("video_cc_toggle_item"),
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "Upload Subtitle (.srt / .vtt)",
                            color = TextPrimary,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.UploadFile,
                            contentDescription = null,
                            tint = PlayFiBlue,
                        )
                    },
                    onClick = {
                        uiState.ccMenuExpanded = false
                        onUploadSubtitle()
                    },
                    modifier = Modifier.testTag("video_cc_upload_item"),
                )
                val loadedTrack = uiState.subtitleTrack
                if (loadedTrack != null) {
                    HorizontalDivider(color = SubtleDivider)
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    text = loadedTrack.fileName,
                                    color = TextPrimary,
                                    fontSize = 12.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${loadedTrack.cues.size} cues • Tap to remove",
                                    color = TextSecondary,
                                    fontSize = 11.sp,
                                )
                            }
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = null,
                                tint = TextSecondary,
                            )
                        },
                        onClick = {
                            uiState.subtitleTrack = null
                            uiState.ccMenuExpanded = false
                        },
                        modifier = Modifier.testTag("video_cc_remove_item"),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(4.dp))

        // Single AudioFX shortcut
        Row(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = ripple(bounded = false, radius = 34.dp),
                    onClick = onOpenAudioFx,
                )
                .padding(horizontal = 8.dp)
                .testTag("video_audiofx_button"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.GraphicEq,
                contentDescription = "AudioFX",
                tint = if (audioFxEnabled) TextPrimary else TextSecondary,
                modifier = Modifier.size(21.dp),
            )
            Text(
                text = stringResource(R.string.action_audio_fx),
                color = if (audioFxEnabled) TextPrimary else TextSecondary,
                fontFamily = PlusJakartaSans,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                maxLines = 1,
            )
        }

        // Overflow menu
        Box {
            IconButton(
                onClick = { uiState.overflowMenuExpanded = true },
                modifier = Modifier.testTag("video_menu_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = stringResource(R.string.action_menu),
                    tint = TextPrimary,
                    modifier = Modifier.size(24.dp),
                )
            }
            DropdownMenu(
                expanded = uiState.overflowMenuExpanded,
                onDismissRequest = { uiState.overflowMenuExpanded = false },
                containerColor = DeepCobaltBlack.copy(alpha = 0.94f),
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_floating_player), color = TextPrimary) },
                    leadingIcon = { Icon(Icons.Rounded.PictureInPictureAlt, contentDescription = null, tint = PlayFiBlue) },
                    onClick = {
                        uiState.overflowMenuExpanded = false
                        onMinimizeToFloating()
                    },
                    modifier = Modifier.testTag("video_menu_floating_player"),
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_picture_in_picture), color = TextPrimary) },
                    leadingIcon = { Icon(Icons.Outlined.CropLandscape, contentDescription = null, tint = TextSecondary) },
                    onClick = {
                        uiState.overflowMenuExpanded = false
                        onEnterPip()
                    },
                    modifier = Modifier.testTag("video_menu_pip"),
                )
                DropdownMenuItem(
                    text = { Text("Cast to Device", color = TextPrimary) },
                    leadingIcon = { Icon(Icons.Outlined.Cast, contentDescription = null, tint = TextSecondary) },
                    onClick = {
                        uiState.overflowMenuExpanded = false
                        onOpenCast()
                    },
                )
                DropdownMenuItem(
                    text = { Text("Sleep Timer", color = TextPrimary) },
                    leadingIcon = { Icon(Icons.Outlined.Timer, contentDescription = null, tint = TextSecondary) },
                    onClick = {
                        uiState.overflowMenuExpanded = false
                        onOpenSleepTimer()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_details), color = TextPrimary) },
                    leadingIcon = { Icon(Icons.Outlined.Info, contentDescription = null, tint = TextSecondary) },
                    onClick = {
                        uiState.overflowMenuExpanded = false
                        onShowDetails(video.id)
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.action_share), color = TextPrimary) },
                    leadingIcon = { Icon(Icons.Outlined.Share, contentDescription = null, tint = TextSecondary) },
                    onClick = {
                        uiState.overflowMenuExpanded = false
                        onShare(video)
                    },
                )
            }
        }
    }
}

@Composable
private fun VideoBrightnessEdgeBar(
    uiState: VideoStageUiState,
    modifier: Modifier = Modifier,
) {
    val brightness = uiState.brightness
    VerticalEdgeBar(
        icon = Icons.Outlined.WbSunny,
        level = brightness,
        contentDescription = "Brightness ${(brightness * 100).roundToInt()}%",
        modifier = modifier,
    )
}

@Composable
private fun VideoVolumeEdgeBar(
    uiState: VideoStageUiState,
    modifier: Modifier = Modifier,
) {
    val volume = uiState.volume
    VerticalEdgeBar(
        icon = if (volume <= 0.01f) Icons.AutoMirrored.Rounded.VolumeMute else Icons.AutoMirrored.Rounded.VolumeUp,
        level = volume,
        contentDescription = "Volume ${(volume * 100).roundToInt()}%",
        modifier = modifier,
    )
}

@Composable
private fun VideoTransportControls(
    isPlaying: Boolean,
    onPreviousVideo: () -> Unit,
    onRewind10: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onForward10: () -> Unit,
    onNextVideo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(26.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onPreviousVideo,
            modifier = Modifier.testTag("video_prev_button"),
        ) {
            Icon(
                imageVector = Icons.Rounded.SkipPrevious,
                contentDescription = stringResource(R.string.action_previous),
                tint = TextPrimary,
                modifier = Modifier.size(34.dp),
            )
        }

        IconButton(
            onClick = onRewind10,
            modifier = Modifier.testTag("video_rewind_10_button"),
        ) {
            Icon(
                imageVector = Icons.Rounded.Replay10,
                contentDescription = "Rewind 10 seconds",
                tint = TextPrimary,
                modifier = Modifier.size(38.dp),
            )
        }

        IconButton(
            onClick = onTogglePlayPause,
            modifier = Modifier
                .size(64.dp)
                .testTag("video_play_pause_button"),
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                contentDescription = if (isPlaying) stringResource(R.string.action_pause) else stringResource(R.string.action_play),
                tint = TextPrimary,
                modifier = Modifier.size(54.dp),
            )
        }

        IconButton(
            onClick = onForward10,
            modifier = Modifier.testTag("video_forward_10_button"),
        ) {
            Icon(
                imageVector = Icons.Rounded.Forward10,
                contentDescription = "Forward 10 seconds",
                tint = TextPrimary,
                modifier = Modifier.size(38.dp),
            )
        }

        IconButton(
            onClick = onNextVideo,
            modifier = Modifier.testTag("video_next_button"),
        ) {
            Icon(
                imageVector = Icons.Rounded.SkipNext,
                contentDescription = stringResource(R.string.action_next),
                tint = TextPrimary,
                modifier = Modifier.size(34.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VideoProgressBarRow(
    video: MediaItem,
    realVideoUri: String?,
    positionSeconds: Int,
    uiState: VideoStageUiState,
    onSeekToMs: (Long) -> Unit,
) {
    val realDurMs = uiState.realDurationMs
    val duration = if (realDurMs >= 1000L) {
        (realDurMs / 1000L).toInt().coerceAtLeast(1)
    } else {
        video.durationSeconds.coerceAtLeast(1)
    }
    val latestDurationMs = if (realDurMs >= 1000L) realDurMs else duration.toLong() * 1000L
    val displayedPosition = when {
        uiState.gestureHud == ActiveGestureHud.SEEK -> uiState.seekPreviewSeconds.coerceIn(0, duration)
        uiState.isUserSeeking -> uiState.sliderSeekSeconds.coerceIn(0, duration)
        realVideoUri != null -> uiState.displayedSeconds.coerceIn(0, duration)
        else -> positionSeconds.coerceIn(0, duration)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = formatVideoDurationHms(displayedPosition),
            color = TextPrimary,
            fontFamily = PlusJakartaSans,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .widthIn(min = 66.dp)
                .testTag("video_elapsed_time"),
        )
        Slider(
            value = displayedPosition.toFloat(),
            onValueChange = { raw ->
                uiState.isUserSeeking = true
                uiState.sliderSeekSeconds = raw.roundToInt().coerceIn(0, duration)
            },
            onValueChangeFinished = {
                val targetSec = uiState.sliderSeekSeconds.coerceIn(0, duration)
                val targetMs = (targetSec.toLong() * 1000L).coerceIn(0L, latestDurationMs)
                uiState.isUserSeeking = false
                uiState.livePositionMsRef.set(targetMs)
                uiState.displayedSeconds = targetSec
                uiState.subtitlePositionMs = targetMs
                onSeekToMs(targetMs)
            },
            valueRange = 0f..duration.toFloat(),
            thumb = {
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .background(TextPrimary, RoundedCornerShape(50))
                        .border(2.dp, PlayFiBlue, RoundedCornerShape(50)),
                )
            },
            track = { sliderState ->
                val frac = ((sliderState.value - sliderState.valueRange.start) /
                    (sliderState.valueRange.endInclusive - sliderState.valueRange.start)
                        .coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp),
                ) {
                    val r = CornerRadius(size.height / 2f, size.height / 2f)
                    drawRoundRect(
                        color = TextPrimary.copy(alpha = 0.90f),
                        size = size,
                        cornerRadius = r,
                    )
                    drawRoundRect(
                        color = PlayFiBlue,
                        size = Size(size.width * frac, size.height),
                        cornerRadius = r,
                    )
                }
            },
            modifier = Modifier
                .weight(1f)
                .height(28.dp)
                .testTag("video_progress_slider"),
        )
        Text(
            text = formatVideoDurationHms(duration),
            color = TextPrimary,
            fontFamily = PlusJakartaSans,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .widthIn(min = 66.dp)
                .testTag("video_total_duration"),
        )
    }
}

@Composable
private fun VideoBottomControlsRow(
    videoSizeMode: VideoSizeMode,
    playbackSpeed: Float,
    hasActiveColorAdjustment: Boolean,
    uiState: VideoStageUiState,
    onSelectVideoSize: (VideoSizeMode) -> Unit,
    onSelectPlaybackSpeed: (Float) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .testTag("video_bottom_controls"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        // 1. Screen Lock
        BottomBarActionItem(
            onClick = {
                uiState.dismissMenus()
                uiState.isLocked = true
                uiState.showColorAdjustPanel = false
                uiState.showPlaylistPanel = false
            },
            testTag = "video_lock_button",
            modifier = Modifier.weight(0.75f),
        ) {
            Icon(
                imageVector = Icons.Outlined.LockOpen,
                contentDescription = "Lock screen",
                tint = TextPrimary,
                modifier = Modifier.size(22.dp),
            )
        }

        BottomControlDivider()

        // 2. Video Size (Original, Fit, Fill, Stretch, 16:9)
        Box(
            modifier = Modifier.weight(1.25f),
            contentAlignment = Alignment.Center,
        ) {
            BottomBarActionItem(
                onClick = { uiState.sizeMenuExpanded = true },
                testTag = "video_size_button",
            ) {
                Icon(
                    imageVector = Icons.Outlined.CropLandscape,
                    contentDescription = "Video size",
                    tint = TextPrimary,
                    modifier = Modifier.size(21.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = videoSizeMode.label,
                    color = TextPrimary,
                    fontFamily = PlusJakartaSans,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    maxLines = 1,
                )
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = TextPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }
            DropdownMenu(
                expanded = uiState.sizeMenuExpanded,
                onDismissRequest = { uiState.sizeMenuExpanded = false },
                containerColor = DeepCobaltBlack.copy(alpha = 0.94f),
            ) {
                VideoSizeMode.entries.forEach { mode ->
                    val selected = mode == videoSizeMode
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = mode.label,
                                color = if (selected) PlayFiBlue else TextPrimary,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        },
                        trailingIcon = if (selected) {
                            { Icon(Icons.Rounded.Check, contentDescription = null, tint = PlayFiBlue, modifier = Modifier.size(16.dp)) }
                        } else {
                            null
                        },
                        onClick = {
                            uiState.sizeMenuExpanded = false
                            onSelectVideoSize(mode)
                        },
                        modifier = Modifier.testTag("video_size_${mode.name.lowercase()}"),
                    )
                }
            }
        }

        BottomControlDivider()

        // 3. Playback Speed
        Box(
            modifier = Modifier.weight(0.95f),
            contentAlignment = Alignment.Center,
        ) {
            BottomBarActionItem(
                onClick = { uiState.speedMenuExpanded = true },
                testTag = "video_speed_button",
            ) {
                Box(
                    modifier = Modifier
                        .border(
                            width = 1.4.dp,
                            color = if (playbackSpeed != 1.0f) PlayFiBlue else TextPrimary,
                            shape = RoundedCornerShape(5.dp),
                        )
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = formatSpeedLabel(playbackSpeed),
                        color = if (playbackSpeed != 1.0f) PlayFiBlue else TextPrimary,
                        fontFamily = PlusJakartaSans,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.5.sp,
                        maxLines = 1,
                    )
                }
            }
            DropdownMenu(
                expanded = uiState.speedMenuExpanded,
                onDismissRequest = { uiState.speedMenuExpanded = false },
                containerColor = DeepCobaltBlack.copy(alpha = 0.94f),
            ) {
                PlaybackSpeedOptions.forEach { speed ->
                    val selected = speed == playbackSpeed
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = formatSpeedLabel(speed),
                                color = if (selected) PlayFiBlue else TextPrimary,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        },
                        trailingIcon = if (selected) {
                            { Icon(Icons.Rounded.Check, contentDescription = null, tint = PlayFiBlue, modifier = Modifier.size(16.dp)) }
                        } else {
                            null
                        },
                        onClick = {
                            uiState.speedMenuExpanded = false
                            onSelectPlaybackSpeed(speed)
                        },
                    )
                }
            }
        }

        BottomControlDivider()

        // 4. Colour Adjustment
        BottomBarActionItem(
            onClick = {
                uiState.dismissMenus()
                uiState.showPlaylistPanel = false
                uiState.showColorAdjustPanel = !uiState.showColorAdjustPanel
            },
            testTag = "video_color_adjust_button",
            modifier = Modifier.weight(0.85f),
        ) {
            Icon(
                imageVector = Icons.Rounded.Palette,
                contentDescription = "Colour Adjustment",
                tint = if (uiState.showColorAdjustPanel || hasActiveColorAdjustment) PlayFiBlue else TextPrimary,
                modifier = Modifier.size(23.dp),
            )
        }

        BottomControlDivider()

        // 5. Orientation / Screen Rotation
        BottomBarActionItem(
            onClick = { uiState.isLandscapeRequested = !uiState.isLandscapeRequested },
            testTag = "video_orientation_button",
            modifier = Modifier.weight(0.85f),
        ) {
            Icon(
                imageVector = Icons.Rounded.ScreenRotation,
                contentDescription = if (uiState.isLandscapeRequested) "Rotate to portrait" else "Rotate to landscape",
                tint = if (uiState.isLandscapeRequested) TextPrimary else PlayFiBlue,
                modifier = Modifier.size(22.dp),
            )
        }

        BottomControlDivider()

        // 6. Playlist
        BottomBarActionItem(
            onClick = {
                uiState.dismissMenus()
                uiState.showColorAdjustPanel = false
                uiState.showPlaylistPanel = !uiState.showPlaylistPanel
            },
            testTag = "video_playlist_button",
            modifier = Modifier.weight(1.35f),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.PlaylistPlay,
                contentDescription = "Playlist",
                tint = if (uiState.showPlaylistPanel) PlayFiBlue else TextPrimary,
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = "Playlist",
                color = if (uiState.showPlaylistPanel) PlayFiBlue else TextPrimary,
                fontFamily = PlusJakartaSans,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun VideoSubtitleOverlay(
    closedCaptionsEnabled: Boolean,
    uiState: VideoStageUiState,
    modifier: Modifier = Modifier,
) {
    if (!closedCaptionsEnabled || uiState.showColorAdjustPanel) return
    val activeSubtitleText = uiState.subtitleTrack?.let {
        SubtitleParser.findActiveText(it.cues, uiState.subtitlePositionMs)
    } ?: uiState.embeddedCaptionText?.takeIf { it.isNotBlank() }

    if (!activeSubtitleText.isNullOrBlank()) {
        Text(
            text = activeSubtitleText,
            style = TextStyle(
                color = TextPrimary,
                fontFamily = PlusJakartaSans,
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                shadow = Shadow(
                    color = DeepCobaltBlack,
                    offset = Offset(0f, 1.5f),
                    blurRadius = 6f,
                ),
            ),
            textAlign = TextAlign.Center,
            modifier = modifier
                .padding(
                    bottom = if (uiState.controlsVisible && !uiState.isLocked) 96.dp else 28.dp,
                    start = 48.dp,
                    end = 48.dp,
                )
                .background(DeepCobaltBlack.copy(alpha = 0.62f), RoundedCornerShape(4.dp))
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .testTag("video_caption_text"),
        )
    }
}

@Composable
private fun VideoGestureHudOverlay(
    uiState: VideoStageUiState,
    modifier: Modifier = Modifier,
) {
    val hud = uiState.gestureHud
    AnimatedVisibility(
        visible = hud != ActiveGestureHud.NONE,
        enter = fadeIn(animationSpec = tween(110)),
        exit = fadeOut(animationSpec = tween(150)),
        modifier = modifier,
    ) {
        val hudText = when (hud) {
            ActiveGestureHud.BRIGHTNESS -> "Brightness ${(uiState.brightness * 100).roundToInt()}%"
            ActiveGestureHud.VOLUME -> "Volume ${(uiState.volume * 100).roundToInt()}%"
            ActiveGestureHud.SEEK -> {
                val delta = uiState.seekDeltaSeconds
                val sign = if (delta >= 0) "+" else ""
                "${formatVideoDurationHms(uiState.seekPreviewSeconds)}  (${sign}${delta}s)"
            }
            ActiveGestureHud.NONE -> ""
        }
        Surface(
            shape = RoundedCornerShape(50),
            color = DeepCobaltBlack.copy(alpha = 0.72f),
            border = BorderStroke(1.dp, SubtleDivider),
        ) {
            Text(
                text = hudText,
                color = TextPrimary,
                fontFamily = PlusJakartaSans,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun VerticalEdgeBar(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    level: Float,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.semantics { this.contentDescription = contentDescription },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = TextPrimary,
            modifier = Modifier.size(22.dp),
        )
        Canvas(
            modifier = Modifier
                .width(12.dp)
                .height(104.dp),
        ) {
            val trackWidth = 3.5.dp.toPx()
            val cx = size.width / 2f
            val clamped = level.coerceIn(0f, 1f)
            val fillHeight = size.height * clamped
            // White inactive track
            drawRoundRect(
                color = TextPrimary.copy(alpha = 0.90f),
                topLeft = Offset(cx - trackWidth / 2f, 0f),
                size = Size(trackWidth, size.height),
                cornerRadius = CornerRadius(trackWidth, trackWidth),
            )
            // Cobalt active fill from bottom
            if (fillHeight > 0f) {
                drawRoundRect(
                    color = PlayFiBlue,
                    topLeft = Offset(cx - trackWidth / 2f, size.height - fillHeight),
                    size = Size(trackWidth, fillHeight),
                    cornerRadius = CornerRadius(trackWidth, trackWidth),
                )
            }
            // Small crisp white thumb indicator
            val thumbY = (size.height - fillHeight).coerceIn(4.dp.toPx(), size.height - 4.dp.toPx())
            drawCircle(
                color = TextPrimary,
                radius = 4.2.dp.toPx(),
                center = Offset(cx, thumbY),
            )
        }
    }
}

@Composable
private fun BottomBarActionItem(
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Row(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = false, radius = 28.dp),
                onClick = onClick,
            )
            .padding(horizontal = 4.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        content()
    }
}

@Composable
private fun BottomControlDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(20.dp)
            .background(TextPrimary.copy(alpha = 0.42f)),
    )
}

private fun formatSpeedLabel(speed: Float): String = when (speed) {
    0.5f -> "0.5x"
    0.75f -> "0.75x"
    1.0f -> "1.0x"
    1.25f -> "1.25x"
    1.5f -> "1.5x"
    2.0f -> "2.0x"
    else -> "${"%.2f".format(speed)}x"
}


@Suppress("DEPRECATION")
private fun applyImmersiveFullscreen(
    activity: Activity?,
    view: View,
    hideSystemBars: Boolean,
    originalCutoutMode: Int,
    originalWasFullscreen: Boolean,
) {
    val window = activity?.window ?: return
    val controller = WindowCompat.getInsetsController(window, view)
    if (controller.systemBarsBehavior != WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE) {
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
    if (hideSystemBars) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = lp
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val flags = window.attributes?.flags ?: 0
            if ((flags and WindowManager.LayoutParams.FLAG_FULLSCREEN) == 0) {
                window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            }
        }
        val rootInsets = ViewCompat.getRootWindowInsets(view)
        val barsCurrentlyVisible = rootInsets == null ||
            rootInsets.isVisible(WindowInsetsCompat.Type.statusBars()) ||
            rootInsets.isVisible(WindowInsetsCompat.Type.navigationBars())
        if (barsCurrentlyVisible) {
            controller.hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
        }
    } else {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            if (lp.layoutInDisplayCutoutMode != originalCutoutMode) {
                lp.layoutInDisplayCutoutMode = originalCutoutMode
                window.attributes = lp
            }
        }
        controller.show(WindowInsetsCompat.Type.navigationBars())
        controller.hide(WindowInsetsCompat.Type.statusBars())
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx) else null
            } else {
                null
            }
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun VideoPlaybackErrorBox(
    error: VideoPlaybackError,
    canPlayNext: Boolean,
    onRetry: () -> Unit,
    onNextVideo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = CharcoalSurface.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, SubtleDivider.copy(alpha = 0.35f)),
        tonalElevation = 6.dp,
        shadowElevation = 12.dp,
        modifier = modifier
            .widthIn(min = 250.dp, max = 380.dp)
            .testTag("video_playback_error_box"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(FavoriteHeartRed.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = stringResource(R.string.cd_video_error_icon),
                        tint = FavoriteHeartRed,
                        modifier = Modifier.size(18.dp),
                    )
                }

                Text(
                    text = stringResource(R.string.video_error_title),
                    color = TextPrimary,
                    fontFamily = PlusJakartaSans,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                Surface(
                    shape = RoundedCornerShape(50),
                    color = FavoriteHeartRed.copy(alpha = 0.14f),
                    border = BorderStroke(0.75.dp, FavoriteHeartRed.copy(alpha = 0.32f)),
                ) {
                    Text(
                        text = error.categoryLabel,
                        color = FavoriteHeartRed.copy(alpha = 0.96f),
                        fontFamily = PlusJakartaSans,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                            .testTag("video_error_category_label"),
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = error.message,
                    color = TextPrimary.copy(alpha = 0.92f),
                    fontFamily = PlusJakartaSans,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("video_error_message"),
                )

                Text(
                    text = error.suggestedAction,
                    color = TextSecondary,
                    fontFamily = PlusJakartaSans,
                    fontWeight = FontWeight.Normal,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("video_error_suggestion"),
                )
            }

            if (error.canRetry || canPlayNext) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (canPlayNext) {
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(50))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(bounded = true),
                                    onClick = onNextVideo,
                                )
                                .testTag("video_error_next_button"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = CharcoalSurfaceVariant,
                                border = BorderStroke(0.75.dp, SubtleDivider.copy(alpha = 0.5f)),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.SkipNext,
                                        contentDescription = null,
                                        tint = TextPrimary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.video_error_action_next),
                                        color = TextPrimary,
                                        fontFamily = PlusJakartaSans,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }

                    if (error.canRetry) {
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(50))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(bounded = true),
                                    onClick = onRetry,
                                )
                                .testTag("video_error_retry_button"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = PlayFiBlue,
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = null,
                                        tint = TextPrimary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.video_error_action_retry),
                                        color = TextPrimary,
                                        fontFamily = PlusJakartaSans,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
