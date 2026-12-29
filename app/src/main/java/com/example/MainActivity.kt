package com.example

import android.Manifest
import android.app.AppOpsManager
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import android.media.AudioManager
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.DeviceMediaScanner
import com.example.audio.AudioFxDestination
import com.example.model.MediaItem
import com.example.model.PlayFiTab
import com.example.service.PlayFiPlaybackController
import com.example.service.PlayFiPlaybackService
import com.example.ui.PlayFiViewModel
import com.example.ui.components.AddToPlaylistDialog
import com.example.ui.components.CastBottomSheet
import com.example.ui.components.FloatingVideoControlsOverlay
import com.example.ui.components.FloatingVideoWindowState
import com.example.ui.components.MediaDetailsDialog
import com.example.ui.components.MediaThumbnailCache
import com.example.ui.components.PlayFiBottomBar
import com.example.ui.components.PlayFiTopBar
import com.example.ui.components.SearchOverlay
import com.example.ui.components.SharedVideoPlaybackEngine
import com.example.ui.components.SleepTimerDialog
import com.example.ui.components.SortOptionDialog
import com.example.ui.components.UniversalAddToPlaylistDialog
import com.example.ui.components.UniversalDeleteMediaDialog
import com.example.ui.components.VideoStageDisplayMode
import com.example.ui.components.VideoStageUiState
import com.example.ui.components.computeSafePipAspectRatio
import com.example.ui.components.AboutPlayFiDialog
import com.example.ui.screens.AboutScreen
import com.example.ui.screens.AudioFxSaveDialog
import com.example.ui.screens.AudioFxScreen
import com.example.ui.screens.AudioLibraryScreen
import com.example.ui.screens.AudioPlayerScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.PlayFiSplashScreen
import com.example.ui.screens.PrivacyPolicyScreen
import com.example.ui.screens.VideoLibraryScreen
import com.example.ui.screens.VideoPlayerScreen
import com.example.ui.screens.VideosScreen
import com.example.ui.screens.playFiCobaltBackdrop
import com.example.ui.theme.DeepCobaltBlack
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.PlayFiTheme
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val viewModel: PlayFiViewModel by viewModels()
    private var launchedFromNotification by mutableStateOf(false)
    private var activeVideoWidthPx: Int = 0
    private var activeVideoHeightPx: Int = 0
    private var activeVideoSourceRect: Rect? = null
    private var hasActiveVideo: Boolean = false
    private var isActiveVideoPlaying: Boolean = false
    private var isAudioFxVisible: Boolean = false
    private var pipReceiverRegistered: Boolean = false
    private var pipUpdateScheduled: Boolean = false
    private val pipParamsUpdateRunnable = Runnable {
        pipUpdateScheduled = false
        applyPipParamsNow()
    }

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_PIP_CONTROL) return
            when (intent.getIntExtra(EXTRA_PIP_CONTROL_TYPE, -1)) {
                PIP_CONTROL_PREVIOUS -> viewModel.previousVideo(forcePrevious = true)
                PIP_CONTROL_PLAY_PAUSE -> viewModel.togglePlayPause()
                PIP_CONTROL_NEXT -> viewModel.nextVideo()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(
            ColorDrawable(ContextCompat.getColor(this, R.color.playfi_notif_bg_black)),
        )
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        hideSystemStatusBar()
        handleIncomingIntent(intent)
        registerPipActionReceiver()

        setContent {
            PlayFiTheme(darkTheme = true) {
                PlayFiRoot(
                    viewModel = viewModel,
                    skipSplash = launchedFromNotification,
                    onVideoDimensionsChanged = { w, h ->
                        if (activeVideoWidthPx != w || activeVideoHeightPx != h) {
                            activeVideoWidthPx = w
                            activeVideoHeightPx = h
                            updatePipParamsSafe()
                        }
                    },
                    onPipStateChanged = { videoActive, playing, audioFxOpen ->
                        if (hasActiveVideo != videoActive ||
                            isActiveVideoPlaying != playing ||
                            isAudioFxVisible != audioFxOpen
                        ) {
                            hasActiveVideo = videoActive
                            isActiveVideoPlaying = playing
                            isAudioFxVisible = audioFxOpen
                            updatePipParamsSafe()
                        }
                    },
                    onVideoSourceRectChanged = { rect ->
                        if (activeVideoSourceRect != rect) {
                            activeVideoSourceRect = rect
                            updatePipParamsSafe()
                        }
                    },
                    onEnterPip = { enterPipSafe(fromUserLeaveHint = false) },
                    onExit = { finish() },
                )
            }
        }
    }

    override fun onDestroy() {
        pipUpdateScheduled = false
        runCatching { window?.decorView?.removeCallbacks(pipParamsUpdateRunnable) }
        if (pipReceiverRegistered) {
            runCatching { unregisterReceiver(pipActionReceiver) }
            pipReceiverRegistered = false
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(PlayFiPlaybackService.EXTRA_OPEN_AUDIO_PLAYER, false) == true) {
            launchedFromNotification = true
            viewModel.openAudioPlayerFromNotification()
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onAppForegrounded()
    }

    override fun onResume() {
        super.onResume()
        hideSystemStatusBar()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemStatusBar()
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemStatusBar() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
    }

    override fun onPause() {
        viewModel.onAppPaused()
        super.onPause()
    }

    override fun onStop() {
        val inPip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) isInPictureInPictureMode else false
        viewModel.onAppBackgrounded(isInPip = inPip, isConfigChange = isChangingConfigurations)
        super.onStop()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            shouldAutoEnterPip() &&
            !isInPictureInPictureMode
        ) {
            enterPipSafe(fromUserLeaveHint = true)
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        viewModel.setInPictureInPicture(isInPictureInPictureMode)
        if (!isInPictureInPictureMode) {
            updatePipParamsSafe()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Reclaim UI bitmap memory under pressure without interrupting active audio playback or DSP.
        MediaThumbnailCache.trimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        MediaThumbnailCache.trimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    private fun shouldAutoEnterPip(): Boolean =
        hasActiveVideo && isActiveVideoPlaying && !isAudioFxVisible

    private fun registerPipActionReceiver() {
        if (pipReceiverRegistered || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            ContextCompat.registerReceiver(
                this,
                pipActionReceiver,
                IntentFilter(ACTION_PIP_CONTROL),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            pipReceiverRegistered = true
        }
    }

    private fun isPipAllowedBySettings(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return true
        val mode = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_PICTURE_IN_PICTURE,
                    Process.myUid(),
                    packageName,
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_PICTURE_IN_PICTURE,
                    Process.myUid(),
                    packageName,
                )
            }
        }.getOrDefault(AppOpsManager.MODE_ALLOWED)
        return mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildPipRemoteActions(isPlaying: Boolean): List<RemoteAction> {
        fun actionIntent(requestCode: Int, controlType: Int): PendingIntent {
            val intent = Intent(ACTION_PIP_CONTROL)
                .setPackage(packageName)
                .putExtra(EXTRA_PIP_CONTROL_TYPE, controlType)
            return PendingIntent.getBroadcast(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val prevLabel = getString(R.string.action_previous)
        val playPauseLabel = getString(if (isPlaying) R.string.action_pause else R.string.action_play)
        val nextLabel = getString(R.string.action_next)

        return listOf(
            RemoteAction(
                Icon.createWithResource(this, R.drawable.ic_notif_previous),
                prevLabel,
                prevLabel,
                actionIntent(REQUEST_PIP_PREVIOUS, PIP_CONTROL_PREVIOUS),
            ),
            RemoteAction(
                Icon.createWithResource(
                    this,
                    if (isPlaying) R.drawable.ic_notif_pause else R.drawable.ic_notif_play,
                ),
                playPauseLabel,
                playPauseLabel,
                actionIntent(REQUEST_PIP_PLAY_PAUSE, PIP_CONTROL_PLAY_PAUSE),
            ),
            RemoteAction(
                Icon.createWithResource(this, R.drawable.ic_notif_next),
                nextLabel,
                nextLabel,
                actionIntent(REQUEST_PIP_NEXT, PIP_CONTROL_NEXT),
            ),
        )
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildPipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(computeSafePipAspectRatio(activeVideoWidthPx, activeVideoHeightPx))
        runCatching {
            val actions = buildPipRemoteActions(isActiveVideoPlaying)
            if (actions.isNotEmpty()) {
                builder.setActions(actions)
            }
        }
        activeVideoSourceRect
            ?.takeIf { !it.isEmpty && it.left >= 0 && it.top >= 0 && it.width() > 0 && it.height() > 0 }
            ?.let { rect ->
                runCatching { builder.setSourceRectHint(rect) }
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                builder.setAutoEnterEnabled(shouldAutoEnterPip())
                builder.setSeamlessResizeEnabled(true)
            }
        }
        return builder.build()
    }

    private fun updatePipParamsSafe() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        if (isDestroyed || isFinishing || pipUpdateScheduled) return
        val decor = runCatching { window?.decorView }.getOrNull() ?: return
        pipUpdateScheduled = true
        decor.post(pipParamsUpdateRunnable)
    }

    private fun applyPipParamsNow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        if (isDestroyed || isFinishing) return
        val decor = runCatching { window?.decorView }.getOrNull() ?: return
        if (decor.windowToken == null) return
        runCatching {
            setPictureInPictureParams(buildPipParams())
        }
    }

    private fun enterPipSafe(fromUserLeaveHint: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            if (!fromUserLeaveHint) {
                Toast.makeText(this, getString(R.string.pip_not_supported), Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (!hasActiveVideo) return
        if (!isPipAllowedBySettings()) {
            if (!fromUserLeaveHint) {
                Toast.makeText(this, getString(R.string.pip_disabled_in_settings), Toast.LENGTH_SHORT).show()
            }
            return
        }
        val launch = {
            if (!isDestroyed && !isFinishing && hasActiveVideo && !isInPictureInPictureMode) {
                val entered = runCatching {
                    enterPictureInPictureMode(buildPipParams())
                }.getOrDefault(false)
                if (entered) {
                    // Mark PiP immediately so ON_PAUSE never freezes the GL video surface before recomposition.
                    viewModel.setInPictureInPicture(true)
                } else if (!fromUserLeaveHint) {
                    Toast.makeText(this, getString(R.string.pip_disabled_in_settings), Toast.LENGTH_SHORT).show()
                }
            }
        }
        if (fromUserLeaveHint) {
            launch()
        } else {
            // Defer one UI frame so the overflow DropdownMenu popup dismisses cleanly before PiP transition.
            window.decorView.post { launch() }
        }
    }

    companion object {
        internal const val ACTION_PIP_CONTROL = "com.tekinfine.playfi.action.PIP_CONTROL"
        private const val EXTRA_PIP_CONTROL_TYPE = "extra_pip_control_type"
        private const val PIP_CONTROL_PREVIOUS = 1
        private const val PIP_CONTROL_PLAY_PAUSE = 2
        private const val PIP_CONTROL_NEXT = 3
        private const val REQUEST_PIP_PREVIOUS = 301
        private const val REQUEST_PIP_PLAY_PAUSE = 302
        private const val REQUEST_PIP_NEXT = 303
    }
}

@Composable
private fun PlayFiRoot(
    viewModel: PlayFiViewModel,
    skipSplash: Boolean,
    onVideoDimensionsChanged: (Int, Int) -> Unit,
    onPipStateChanged: (videoActive: Boolean, isPlaying: Boolean, isAudioFxOpen: Boolean) -> Unit,
    onVideoSourceRectChanged: (Rect?) -> Unit,
    onEnterPip: () -> Unit,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var showSplash by rememberSaveable { mutableStateOf(!skipSplash) }
    var lastBackPressMs by remember { mutableStateOf(0L) }
    val snackbarHostState = remember { SnackbarHostState() }
    val floatingWindowState = remember { FloatingVideoWindowState() }
    val videoStageState = remember {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val maxVol = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
        val initialVol = am?.let {
            it.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVol.toFloat()
        } ?: 0.65f
        VideoStageUiState(
            initialPositionSeconds = 0,
            initialVolume = initialVol,
        )
    }

    LaunchedEffect(skipSplash) {
        if (skipSplash) showSplash = false
    }

    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        viewModel.onMediaPermissionChanged()
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            val snap = PlayFiPlaybackController.state.value
            if (!snap.isSessionStopped && snap.activeMediaItem != null && snap.isAudioBackgroundPlayback) {
                if (snap.isPlaying) {
                    PlayFiPlaybackController.ensureServiceStarted(PlayFiPlaybackService.ACTION_SYNC)
                } else {
                    PlayFiPlaybackService.postOrSyncPausedNotification(context)
                }
            }
        }
    }

    LaunchedEffect(showSplash) {
        if (!showSplash && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearStatusMessage()
    }

    if (showSplash) {
        PlayFiSplashScreen(onFinished = { showSplash = false })
        return
    }

    val activeVideo = state.activeVideo
    // Reset shared video stage state strictly when switching to a different video ID—never on Fullscreen <-> Floating <-> PiP transitions
    remember(activeVideo?.id) {
        if (activeVideo != null) {
            videoStageState.resetForVideo(state.positionSeconds)
        }
        activeVideo?.id
    }
    LaunchedEffect(videoStageState.videoWidthPx, videoStageState.videoHeightPx) {
        onVideoDimensionsChanged(videoStageState.videoWidthPx, videoStageState.videoHeightPx)
    }
    LaunchedEffect(activeVideo?.id, state.isPlaying, state.isAudioFxScreenVisible) {
        onPipStateChanged(
            activeVideo != null,
            state.isPlaying,
            state.isAudioFxScreenVisible,
        )
    }
    LaunchedEffect(activeVideo?.id) {
        if (activeVideo == null) {
            onVideoSourceRectChanged(null)
        }
    }

    val isAudioTab = state.currentTab == PlayFiTab.AUDIO_PLAYER
    val showFullVideoOverlay = activeVideo != null && !state.isVideoMinimizedInApp && !state.isInPictureInPicture
    val isCoveredByFullOverlay = state.isAudioFxScreenVisible ||
        state.isSearchVisible ||
        state.isAboutScreenVisible ||
        state.isPrivacyPolicyScreenVisible

    BackHandler(
        enabled = !state.isInPictureInPicture &&
            !showFullVideoOverlay &&
            !state.isAudioFxScreenVisible &&
            !state.isSearchVisible &&
            !state.isVideoLibraryVisible &&
            !state.isAboutScreenVisible &&
            !state.isPrivacyPolicyScreenVisible,
    ) {
        if (state.currentTab != PlayFiTab.HOME) {
            viewModel.selectTab(PlayFiTab.HOME)
        } else {
            val now = SystemClock.elapsedRealtime()
            if (now - lastBackPressMs <= 2_000L) {
                onExit()
            } else {
                lastBackPressMs = now
                Toast.makeText(
                    context,
                    context.getString(R.string.msg_press_back_again_exit),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    val onSearchClick = remember(viewModel) { { viewModel.setSearchVisible(true) } }
    val onCastClick = remember(viewModel) { { viewModel.setCastSheetVisible(true) } }
    val onAudioFxClick = remember(viewModel) { { viewModel.setAudioFxScreenVisible(true) } }
    val onSleepTimerClick = remember(viewModel) { { viewModel.setSleepTimerDialogVisible(true) } }
    val onSortClick = remember(viewModel) { { viewModel.setSortDialogVisible(true) } }
    val onAboutClick = remember(viewModel) { { viewModel.setAboutScreenVisible(true) } }
    val onPrivacyPolicyClick = remember(viewModel) { { viewModel.setPrivacyPolicyScreenVisible(true) } }
    val onTabSelected = remember(viewModel) { { tab: PlayFiTab -> viewModel.selectTab(tab) } }
    val onTogglePlayPause = remember(viewModel) { { viewModel.togglePlayPause() } }
    val onSeekTo = remember(viewModel) { { sec: Int -> viewModel.seekTo(sec) } }
    val onSeekToMs = remember(viewModel) { { ms: Long -> viewModel.seekToMs(ms) } }
    val onPrevious = remember(viewModel) { { viewModel.previousTrack() } }
    val onNext = remember(viewModel) { { viewModel.nextTrack() } }
    val onToggleShuffle = remember(viewModel) { { viewModel.toggleShuffle() } }
    val onCycleRepeat = remember(viewModel) { { viewModel.cycleRepeatMode() } }
    val onToggleFavorite = remember(viewModel) { { id: String -> viewModel.toggleFavorite(id) } }
    val onAddCurrentAudioToPlaylist = remember(viewModel) {
        {
            viewModel.uiState.value.currentAudio?.let { viewModel.openPlaylistPicker(it) }
                ?: viewModel.setAddToPlaylistDialogVisible(true)
        }
    }
    val onAddToQueue = remember(viewModel) { { item: MediaItem -> viewModel.addToQueue(item) } }
    val onShowDetails = remember(viewModel) { { id: String -> viewModel.openDetails(id) } }
    val onShareItem = remember(context) { { item: MediaItem -> shareMediaItem(context, item) } }
    val onOpenMedia = remember(viewModel) { { item: MediaItem -> viewModel.openMedia(item) } }
    val onAddToPlaylist = remember(viewModel) { { item: MediaItem -> viewModel.openPlaylistPicker(item) } }
    val onRequestDelete = remember(viewModel) { { item: MediaItem -> viewModel.requestDeleteMedia(item) } }
    val onPlayAudioInQueue = remember(viewModel) {
        { item: MediaItem, queue: List<String> -> viewModel.openMediaWithQueue(item, queue) }
    }
    val onRefreshDeviceMedia = remember(viewModel) { { viewModel.refreshDeviceMedia() } }
    val onOpenHomeFolder = remember(viewModel) {
        { folderName: String, hasVideos: Boolean ->
            if (hasVideos) {
                viewModel.selectVideoLibraryFolder(folderName)
                viewModel.setVideoLibraryVisible(true)
            } else {
                viewModel.selectAudioFolder(folderName)
                viewModel.selectTab(PlayFiTab.LIBRARY)
            }
        }
    }
    val onRequestMediaPermission = remember(mediaPermissionLauncher) {
        { mediaPermissionLauncher.launch(DeviceMediaScanner.requiredMediaPermissions()) }
    }
    val onSeeAllVideos = remember(viewModel) { { viewModel.openSeeAllVideos() } }
    val onSeeAllAudios = remember(viewModel) { { viewModel.openSeeAllAudios() } }
    val onSeeAllFavorites = remember(viewModel) { { viewModel.openSeeAllFavorites() } }
    val onSelectVideoFormat = remember(viewModel) { { fmt: String -> viewModel.setVideoFormatFilter(fmt) } }
    val onOpenVideoLibrary = remember(viewModel) { { viewModel.setVideoLibraryVisible(true) } }
    val onBackToHome = remember(viewModel) { { viewModel.selectTab(PlayFiTab.HOME) } }
    val onSelectAudioLibraryTab = remember(viewModel) { { t: com.example.model.AudioLibraryTab -> viewModel.selectAudioLibraryTab(t) } }
    val onSetAudioLibrarySort = remember(viewModel) { { t: com.example.model.AudioLibraryTab, s: com.example.model.SortOption -> viewModel.setAudioLibrarySort(t, s) } }
    val onCreateAudioPlaylist = remember(viewModel) { { name: String -> viewModel.createAudioPlaylist(name) } }
    val onRenameAudioPlaylist = remember(viewModel) { { id: String, name: String -> viewModel.renameAudioPlaylist(id, name) } }
    val onDeleteAudioPlaylist = remember(viewModel) { { id: String -> viewModel.deleteAudioPlaylist(id) } }
    val onSelectAudioPlaylist = remember(viewModel) { { id: String? -> viewModel.selectAudioPlaylist(id) } }
    val onMoveAudioPlaylist = remember(viewModel) { { order: List<String>, from: Int, to: Int -> viewModel.moveAudioPlaylist(order, from, to) } }
    val onToggleTrackInAudioPlaylist = remember(viewModel) { { pid: String, aid: String -> viewModel.toggleTrackInAudioPlaylist(pid, aid) } }
    val onMoveTrackInAudioPlaylist = remember(viewModel) { { pid: String, from: Int, to: Int -> viewModel.moveTrackInAudioPlaylist(pid, from, to) } }
    val onSelectAudioArtist = remember(viewModel) { { artist: String? -> viewModel.selectAudioArtist(artist) } }
    val onSelectAudioGenre = remember(viewModel) { { genre: String? -> viewModel.selectAudioGenre(genre) } }
    val onSelectAudioFolder = remember(viewModel) { { folder: String? -> viewModel.selectAudioFolder(folder) } }
    val onSelectAudioInternalFolder = remember(viewModel) { { folder: String? -> viewModel.selectAudioInternalFolder(folder) } }
    val onSelectAudioExternalFolder = remember(viewModel) { { folder: String? -> viewModel.selectAudioExternalFolder(folder) } }
    val onExternalAudioTreeGranted = remember(viewModel) { { uri: Uri, label: String -> viewModel.onExternalAudioTreeGranted(uri, label) } }
    val onInternalAudioPicked = remember(viewModel) { { uri: Uri -> viewModel.onInternalAudioPicked(uri) } }
    val onVideoCompleted = remember(viewModel) { { viewModel.onVideoCompleted() } }
    val onCloseVideoOverlay = remember(viewModel) { { viewModel.closeVideoOverlay() } }
    val onExpandVideoFromFloating = remember(viewModel) { { viewModel.expandVideoFromFloatingPlayer() } }
    val onPreviousVideo = remember(viewModel) { { viewModel.previousVideo(forcePrevious = true) } }
    val onNextVideo = remember(viewModel) { { viewModel.nextVideo() } }
    val onSkipBy = remember(viewModel) { { delta: Int -> viewModel.skipBy(delta) } }
    val onSelectVideoSize = remember(viewModel) { { mode: com.example.model.VideoSizeMode -> viewModel.setVideoSizeMode(mode) } }
    val onSelectPlaybackSpeed = remember(viewModel) { { speed: Float -> viewModel.setPlaybackSpeed(speed) } }
    val onToggleClosedCaptions = remember(viewModel) { { viewModel.toggleClosedCaptions() } }
    val onUpdateColorAdjust = remember(viewModel) { { transform: (com.example.model.VideoColorAdjustState) -> com.example.model.VideoColorAdjustState -> viewModel.updateVideoColorAdjust(transform) } }
    val onResetColorAdjust = remember(viewModel) { { viewModel.resetVideoColorAdjust() } }
    val onMinimizeToFloating = remember(viewModel) { { viewModel.minimizeVideoToFloatingPlayer() } }
    val lastReportedVideoSourceRect = remember { Rect() }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .playFiCobaltBackdrop(),
    ) {
        val containerWPx = with(density) { maxWidth.toPx() }
        val containerHPx = with(density) { maxHeight.toPx() }
        val edgePx = with(density) { 12.dp.toPx() }
        val topPx = with(density) { 64.dp.toPx() }
        val bottomPx = with(density) { 92.dp.toPx() }
        val minWPx = with(density) { 176.dp.toPx() }
        val defaultWPx = with(density) { 240.dp.toPx() }
        val maxWPx = minOf(
            with(density) { 360.dp.toPx() },
            (containerWPx - edgePx * 2f).coerceAtLeast(minWPx),
        )

        LaunchedEffect(containerWPx, containerHPx, minWPx, maxWPx) {
            floatingWindowState.clamp(
                containerWidthPx = containerWPx,
                containerHeightPx = containerHPx,
                minWidthPx = minWPx,
                maxWidthPx = maxWPx,
                defaultWidthPx = defaultWPx,
                edgeMarginPx = edgePx,
                topSafeMarginPx = topPx,
                bottomSafeMarginPx = bottomPx,
            )
        }

        // Layer 1: App chrome & library screens (hidden during system PiP)
        if (!state.isInPictureInPicture) {
            Scaffold(
                containerColor = androidx.compose.ui.graphics.Color.Transparent,
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                topBar = {
                    if (!showFullVideoOverlay && !state.isAudioFxScreenVisible && !state.isSearchVisible && !state.isVideoLibraryVisible) {
                        PlayFiTopBar(
                            isCastConnected = state.connectedCastDevice != null,
                            audioFxEnabled = state.displayedAudioFxConfig.masterEnabled,
                            onSearchClick = onSearchClick,
                            onCastClick = onCastClick,
                            onAudioFxClick = onAudioFxClick,
                            onSleepTimerClick = onSleepTimerClick,
                            onSortClick = onSortClick,
                            onAboutClick = onAboutClick,
                            onPrivacyPolicyClick = onPrivacyPolicyClick,
                            transparentBackground = true,
                        )
                    }
                },
                bottomBar = {
                    if (!showFullVideoOverlay && !state.isAudioFxScreenVisible && !state.isSearchVisible && !state.isVideoLibraryVisible) {
                        PlayFiBottomBar(
                            currentTab = state.currentTab,
                            onTabSelected = onTabSelected,
                            floatingDock = isAudioTab,
                        )
                    }
                },
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                ) {
                    Crossfade(
                        targetState = state.currentTab,
                        label = "playfi_main_tab",
                        modifier = Modifier.fillMaxSize(),
                    ) { tab ->
                        when (tab) {
                            PlayFiTab.HOME -> HomeScreen(
                                videos = state.videos,
                                audios = state.audios,
                                favorites = state.favorites,
                                hasMediaPermission = state.hasMediaPermission,
                                isScanningDeviceMedia = state.isScanningDeviceMedia,
                                onRequestMediaPermission = onRequestMediaPermission,
                                onRefreshDeviceMedia = onRefreshDeviceMedia,
                                onOpenFolder = onOpenHomeFolder,
                                onMediaClick = onOpenMedia,
                                onToggleFavorite = onToggleFavorite,
                                onAddToQueue = onAddToQueue,
                                onShowDetails = onShowDetails,
                                onShare = onShareItem,
                                onAddToPlaylist = onAddToPlaylist,
                                onRequestDelete = onRequestDelete,
                                onSeeAllVideos = onSeeAllVideos,
                                onSeeAllAudios = onSeeAllAudios,
                                onSeeAllFavorites = onSeeAllFavorites,
                                onPlayAudioInQueue = onPlayAudioInQueue,
                            )

                            PlayFiTab.AUDIO_PLAYER -> AudioPlayerScreen(
                                currentAudio = state.currentAudio,
                                isPlaying = state.isPlaying,
                                positionSeconds = if (isAudioTab && !showFullVideoOverlay) state.positionSeconds else 0,
                                shuffleEnabled = state.shuffleEnabled,
                                repeatMode = state.repeatMode,
                                onTogglePlayPause = onTogglePlayPause,
                                onSeekTo = onSeekTo,
                                onPrevious = onPrevious,
                                onNext = onNext,
                                onToggleShuffle = onToggleShuffle,
                                onCycleRepeat = onCycleRepeat,
                                onToggleFavorite = onToggleFavorite,
                                onAddToPlaylist = onAddCurrentAudioToPlaylist,
                                onAddToQueue = onAddToQueue,
                                onShowDetails = onShowDetails,
                                onSleepTimerClick = onSleepTimerClick,
                                onShare = onShareItem,
                            )

                            PlayFiTab.VIDEOS -> VideosScreen(
                                videos = state.allPlayableVideos,
                                selectedFormat = state.videoFilterFormat,
                                sortOption = state.sortOption,
                                onSelectFormat = onSelectVideoFormat,
                                onOpenSort = onSortClick,
                                onOpenVideoLibrary = onOpenVideoLibrary,
                                onVideoClick = onOpenMedia,
                                onToggleFavorite = onToggleFavorite,
                                onAddToQueue = onAddToQueue,
                                onShowDetails = onShowDetails,
                                onShare = onShareItem,
                                onAddToPlaylist = onAddToPlaylist,
                                onRequestDelete = onRequestDelete,
                            )

                            PlayFiTab.LIBRARY -> AudioLibraryScreen(
                                internalCatalogAudios = state.audios,
                                libraryState = state.audioLibrary,
                                onSelectTab = onSelectAudioLibraryTab,
                                onSelectSortForTab = onSetAudioLibrarySort,
                                onPlayAudio = onOpenMedia,
                                onToggleFavorite = onToggleFavorite,
                                onShowDetails = onShowDetails,
                                onShare = onShareItem,
                                onCreatePlaylist = onCreateAudioPlaylist,
                                onRenamePlaylist = onRenameAudioPlaylist,
                                onDeletePlaylist = onDeleteAudioPlaylist,
                                onSelectPlaylist = onSelectAudioPlaylist,
                                onMovePlaylist = onMoveAudioPlaylist,
                                onToggleTrackInPlaylist = onToggleTrackInAudioPlaylist,
                                onMoveTrackInPlaylist = onMoveTrackInAudioPlaylist,
                                onSelectArtist = onSelectAudioArtist,
                                onSelectGenre = onSelectAudioGenre,
                                onSelectFolder = onSelectAudioFolder,
                                onSelectInternalFolder = onSelectAudioInternalFolder,
                                onSelectExternalFolder = onSelectAudioExternalFolder,
                                onExternalTreeGranted = onExternalAudioTreeGranted,
                                onInternalAudioPicked = onInternalAudioPicked,
                                onBackToHome = onBackToHome,
                                onOpenPlaylistPicker = onAddToPlaylist,
                                onRequestDelete = onRequestDelete,
                                onPlayAudioInQueue = onPlayAudioInQueue,
                            )
                        }
                    }
                }
            }

            if (state.isVideoLibraryVisible && !showFullVideoOverlay && !state.isAudioFxScreenVisible) {
                VideoLibraryScreen(
                    internalCatalogVideos = state.videos,
                    libraryState = state.videoLibrary,
                    onClose = { viewModel.setVideoLibraryVisible(false) },
                    onSelectTab = { viewModel.selectVideoLibraryTab(it) },
                    onSelectSortForTab = { t, s -> viewModel.setVideoLibrarySort(t, s) },
                    onPlayVideo = { viewModel.openMedia(it) },
                    onToggleFavorite = { viewModel.toggleFavorite(it) },
                    onShowDetails = { viewModel.openDetails(it) },
                    onShare = { shareMediaItem(context, it) },
                    onCreatePlaylist = { viewModel.createVideoPlaylist(it) },
                    onRenamePlaylist = { id, name -> viewModel.renameVideoPlaylist(id, name) },
                    onDeletePlaylist = { viewModel.deleteVideoPlaylist(it) },
                    onSelectPlaylist = { viewModel.selectVideoPlaylist(it) },
                    onToggleVideoInPlaylist = { pid, vid -> viewModel.toggleVideoInVideoPlaylist(pid, vid) },
                    onMoveVideoInPlaylist = { pid, from, to -> viewModel.moveVideoInVideoPlaylist(pid, from, to) },
                    onSelectFolder = { viewModel.selectVideoLibraryFolder(it) },
                    onSelectInternalFolder = { viewModel.selectInternalFolder(it) },
                    onSelectExternalFolder = { viewModel.selectExternalFolder(it) },
                    onExternalTreeGranted = { uri, label -> viewModel.onExternalTreeGranted(uri, label) },
                    onInternalVideoPicked = { uri -> viewModel.onInternalVideoPicked(uri) },
                    onOpenPlaylistPicker = { viewModel.openPlaylistPicker(it) },
                    onRequestDelete = { viewModel.requestDeleteMedia(it) },
                    showBackButton = true,
                    applySystemInsets = true,
                )
            }
        }

        // Layer 2: Single persistent live video host shared across Fullscreen, Floating Player, and PiP
        if (activeVideo != null) {
            val videoDisplayMode = when {
                state.isInPictureInPicture -> VideoStageDisplayMode.PIP
                showFullVideoOverlay -> VideoStageDisplayMode.FULLSCREEN
                state.isVideoMinimizedInApp && !isCoveredByFullOverlay -> VideoStageDisplayMode.FLOATING
                else -> VideoStageDisplayMode.HIDDEN_AUDIO_ONLY
            }

            val floatingWidthDp = with(density) {
                (if (floatingWindowState.widthPx > 0f) floatingWindowState.widthPx else defaultWPx).toDp()
            }
            val floatingHeightDp = floatingWidthDp * (9f / 16f)

            val hostModifier = when (videoDisplayMode) {
                VideoStageDisplayMode.FLOATING -> {
                    val shape = RoundedCornerShape(14.dp)
                    Modifier
                        .offset {
                            IntOffset(
                                floatingWindowState.offsetXPx.roundToInt(),
                                floatingWindowState.offsetYPx.roundToInt(),
                            )
                        }
                        .size(width = floatingWidthDp, height = floatingHeightDp)
                        .shadow(10.dp, shape)
                        .clip(shape)
                        .background(DeepCobaltBlack)
                        .border(1.dp, PlayFiBlue.copy(alpha = 0.7f), shape)
                }

                VideoStageDisplayMode.PIP -> Modifier
                    .fillMaxSize()
                    .background(DeepCobaltBlack)
                    .testTag("pip_video_surface")

                VideoStageDisplayMode.FULLSCREEN -> Modifier
                    .fillMaxSize()
                    .background(DeepCobaltBlack)

                VideoStageDisplayMode.HIDDEN_AUDIO_ONLY -> Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = 0f }
            }

            val hasRealVideoUri = !activeVideo.storageUri.isNullOrBlank()
            val stableVideoPropSeconds = if (hasRealVideoUri) 0 else state.positionSeconds

            Box(
                modifier = hostModifier.onGloballyPositioned { coords ->
                    if (coords.isAttached &&
                        !state.isInPictureInPicture &&
                        videoDisplayMode != VideoStageDisplayMode.HIDDEN_AUDIO_ONLY
                    ) {
                        val bounds = runCatching { coords.boundsInWindow() }.getOrNull() ?: return@onGloballyPositioned
                        if (bounds.left.isFinite() &&
                            bounds.top.isFinite() &&
                            bounds.right.isFinite() &&
                            bounds.bottom.isFinite()
                        ) {
                            val left = bounds.left.roundToInt().coerceAtLeast(0)
                            val top = bounds.top.roundToInt().coerceAtLeast(0)
                            val right = bounds.right.roundToInt()
                            val bottom = bounds.bottom.roundToInt()
                            if (right > left && bottom > top &&
                                (lastReportedVideoSourceRect.left != left ||
                                    lastReportedVideoSourceRect.top != top ||
                                    lastReportedVideoSourceRect.right != right ||
                                    lastReportedVideoSourceRect.bottom != bottom)
                            ) {
                                lastReportedVideoSourceRect.set(left, top, right, bottom)
                                onVideoSourceRectChanged(Rect(left, top, right, bottom))
                            }
                        }
                    }
                },
            ) {
                SharedVideoPlaybackEngine(
                    video = activeVideo,
                    isPlaying = state.isPlaying,
                    positionSeconds = stableVideoPropSeconds,
                    videoSizeMode = state.videoSizeMode,
                    playbackSpeed = state.playbackSpeed,
                    closedCaptionsEnabled = state.closedCaptionsEnabled,
                    colorAdjust = state.videoColorAdjust,
                    isAudioFxOpen = state.isAudioFxScreenVisible,
                    isInPictureInPicture = state.isInPictureInPicture,
                    displayMode = videoDisplayMode,
                    stageState = videoStageState,
                    onVideoCompleted = onVideoCompleted,
                    modifier = Modifier.fillMaxSize(),
                )

                if (videoDisplayMode == VideoStageDisplayMode.FLOATING) {
                    val liveDurationSec = if (videoStageState.realDurationMs >= 1000L) {
                        (videoStageState.realDurationMs / 1000L).toInt()
                    } else {
                        activeVideo.durationSeconds
                    }
                    val livePositionSec = if (activeVideo.storageUri.isNullOrBlank()) {
                        state.positionSeconds
                    } else {
                        videoStageState.displayedSeconds
                    }
                    FloatingVideoControlsOverlay(
                        video = activeVideo,
                        isPlaying = state.isPlaying,
                        positionSeconds = livePositionSec,
                        durationSeconds = liveDurationSec,
                        playbackError = videoStageState.playbackError,
                        onTogglePlayPause = onTogglePlayPause,
                        onSeekToMs = { targetMs ->
                            val clampedMs = targetMs.coerceAtLeast(0L)
                            videoStageState.livePositionMsRef.set(clampedMs)
                            videoStageState.displayedSeconds = (clampedMs / 1000L).toInt()
                            onSeekToMs(clampedMs)
                        },
                        onUserSeekingChanged = { seeking, sec ->
                            videoStageState.isUserSeeking = seeking
                            videoStageState.sliderSeekSeconds = sec
                        },
                        onExpand = onExpandVideoFromFloating,
                        onClose = onCloseVideoOverlay,
                        onDragBy = { dx, dy ->
                            floatingWindowState.moveBy(
                                dx = dx,
                                dy = dy,
                                containerWidthPx = containerWPx,
                                containerHeightPx = containerHPx,
                                edgeMarginPx = edgePx,
                                topSafeMarginPx = topPx,
                                bottomSafeMarginPx = bottomPx,
                            )
                        },
                        onResizeBy = { dx ->
                            floatingWindowState.resizeBy(
                                dx = dx,
                                containerWidthPx = containerWPx,
                                containerHeightPx = containerHPx,
                                minWidthPx = minWPx,
                                maxWidthPx = maxWPx,
                                edgeMarginPx = edgePx,
                                topSafeMarginPx = topPx,
                                bottomSafeMarginPx = bottomPx,
                            )
                        },
                    )
                }
            }
        }

        // Layer 3: Full-screen video player controls layered transparently above the live texture
        if (showFullVideoOverlay) {
            val fullVideoPropSeconds = if (activeVideo.storageUri.isNullOrBlank()) state.positionSeconds else 0
            VideoPlayerScreen(
                video = activeVideo,
                playlistVideos = state.allPlayableVideos,
                isPlaying = state.isPlaying,
                positionSeconds = fullVideoPropSeconds,
                videoSizeMode = state.videoSizeMode,
                playbackSpeed = state.playbackSpeed,
                closedCaptionsEnabled = state.closedCaptionsEnabled,
                colorAdjust = state.videoColorAdjust,
                audioFxEnabled = state.displayedAudioFxConfig.masterEnabled,
                isAudioFxOpen = state.isAudioFxScreenVisible,
                onClose = onCloseVideoOverlay,
                onTogglePlayPause = onTogglePlayPause,
                onPreviousVideo = onPreviousVideo,
                onNextVideo = onNextVideo,
                onSeekTo = onSeekTo,
                onSeekToMs = onSeekToMs,
                onSkipBy = onSkipBy,
                onSelectVideoSize = onSelectVideoSize,
                onSelectPlaybackSpeed = onSelectPlaybackSpeed,
                onToggleClosedCaptions = onToggleClosedCaptions,
                onUpdateColorAdjust = onUpdateColorAdjust,
                onResetColorAdjust = onResetColorAdjust,
                onSelectVideo = onOpenMedia,
                onOpenAudioFx = onAudioFxClick,
                onOpenCast = onCastClick,
                onOpenSleepTimer = onSleepTimerClick,
                onShowDetails = onShowDetails,
                onShare = onShareItem,
                onToggleFavorite = onToggleFavorite,
                onAddToPlaylist = onAddToPlaylist,
                onRequestDelete = onRequestDelete,
                onMinimizeToFloating = onMinimizeToFloating,
                onEnterPip = onEnterPip,
                onVideoCompleted = onVideoCompleted,
                externalStageState = videoStageState,
            )
        }

        // Layer 4: Full-screen overlays rendered above video host
        if (!state.isInPictureInPicture) {
            if (state.isAudioFxScreenVisible) {
                AudioFxScreen(
                    config = state.displayedAudioFxConfig,
                    presets = state.visiblePresets,
                    activeElement = state.activeAudioFxElement,
                    activeDestination = state.activeAudioFxDestination,
                    activeOutputRoute = state.activeOutputRoute,
                    onBack = { viewModel.setAudioFxScreenVisible(false) },
                    onToggleMaster = { viewModel.toggleMasterAudioFx() },
                    onSelectPreset = { viewModel.selectPreset(it) },
                    onUpdateCustomPreset = { viewModel.updateCustomPreset(it) },
                    onRenameCustomPreset = { id, name -> viewModel.renameCustomPreset(id, name) },
                    onUpdateEqGain = { viewModel.updateEqGain(it) },
                    onUpdateEqBand = { idx, db -> viewModel.updateEqBand(idx, db) },
                    onSelectElement = { viewModel.selectAudioFxElement(it) },
                    onToggleReverb = { viewModel.toggleReverbEnabled() },
                    onSelectReverbAlgorithm = { viewModel.selectReverbAlgorithm(it) },
                    onUpdateReverbVolume = { viewModel.updateReverbVolume(it) },
                    onUpdateReverbDistance = { viewModel.updateReverbDistance(it) },
                    onUpdateReverbSpread = { viewModel.updateReverbSpread(it) },
                    onToggleSub = { viewModel.toggleSubEnabled() },
                    onToggleMonoSub = { viewModel.toggleMonoSubEnabled() },
                    onUpdateSubVolume = { viewModel.updateSubVolume(it) },
                    onUpdateSub32Hz = { viewModel.updateSub32Hz(it) },
                    onUpdateSub42Hz = { viewModel.updateSub42Hz(it) },
                    onUpdateSub52Hz = { viewModel.updateSub52Hz(it) },
                    onToggleTreble = { viewModel.toggleTrebleEnabled() },
                    onUpdateTrebleGain = { viewModel.updateTrebleGain(it) },
                    onToggleChannel = { viewModel.toggleChannelEnabled() },
                    onSelectChannelMode = { viewModel.selectChannelMode(it) },
                    onToggleAdjust = { viewModel.toggleAdjustEnabled() },
                    onSelectAdjustPosition = { viewModel.selectAdjustPosition(it) },
                    onOpenSaveDialog = { viewModel.setAudioFxSaveDialogVisible(true) },
                    onResetAudioFx = { viewModel.resetActiveAudioFx() },
                    onOpenAbout = { viewModel.setAboutScreenVisible(true) },
                    onOpenPrivacyPolicy = { viewModel.setPrivacyPolicyScreenVisible(true) },
                )
            }

            if (state.isSearchVisible) {
                SearchOverlay(
                    query = state.searchQuery,
                    results = state.searchResults,
                    onQueryChange = { viewModel.updateSearchQuery(it) },
                    onClose = { viewModel.setSearchVisible(false) },
                    onMediaClick = {
                        viewModel.setSearchVisible(false)
                        viewModel.openMedia(it)
                    },
                    onToggleFavorite = { viewModel.toggleFavorite(it) },
                    onAddToQueue = { viewModel.addToQueue(it) },
                    onShowDetails = { viewModel.openDetails(it) },
                    onShare = { shareMediaItem(context, it) },
                    onAddToPlaylist = { viewModel.openPlaylistPicker(it) },
                    onRequestDelete = { viewModel.requestDeleteMedia(it) },
                )
            }

            if (state.isAboutScreenVisible) {
                AboutScreen(
                    onBack = { viewModel.setAboutScreenVisible(false) },
                    onOpenPrivacyPolicy = { viewModel.setPrivacyPolicyScreenVisible(true) },
                )
            }

            if (state.isPrivacyPolicyScreenVisible) {
                PrivacyPolicyScreen(
                    onBack = { viewModel.setPrivacyPolicyScreenVisible(false) },
                )
            }
        }
    }

    if (state.isInPictureInPicture) return

    if (state.isAudioFxSaveDialogVisible) {
        AudioFxSaveDialog(
            activeDestination = state.effectiveAudioFxDestination,
            customPresets = state.customPresets,
            allPresets = state.allPresets,
            selectedPresetId = state.displayedAudioFxConfig.selectedPresetId,
            customDefaultDestinations = state.customDefaultDestinations,
            onSaveAudioFx = { name, destinations, saveAsDefault ->
                val targets = destinations.ifEmpty { setOf(state.effectiveAudioFxDestination) }
                viewModel.saveAudioFxPreset(name, targets, saveAsDefault)
            },
            onSelectPreset = { viewModel.selectPreset(it) },
            onUpdateCustomPreset = { viewModel.updateCustomPreset(it) },
            onRenameCustomPreset = { id, name -> viewModel.renameCustomPreset(id, name) },
            onDismiss = { viewModel.setAudioFxSaveDialogVisible(false) },
        )
    }

    if (state.isCastSheetVisible) {
        CastBottomSheet(
            devices = state.castDevices,
            connectedDevice = state.connectedCastDevice,
            onConnect = { viewModel.connectCastDevice(it) },
            onDisconnect = { viewModel.disconnectCastDevice() },
            onDismiss = { viewModel.setCastSheetVisible(false) },
        )
    }

    state.detailsItem?.let { item ->
        MediaDetailsDialog(item = item, onDismiss = { viewModel.closeDetails() })
    }

    if (state.isSleepTimerDialogVisible) {
        SleepTimerDialog(
            currentMinutes = state.sleepTimerMinutes,
            onSelect = { viewModel.setSleepTimer(it) },
            onDismiss = { viewModel.setSleepTimerDialogVisible(false) },
        )
    }

    if (state.isSortDialogVisible) {
        SortOptionDialog(
            current = state.sortOption,
            onSelect = { viewModel.selectSortOption(it) },
            onDismiss = { viewModel.setSortDialogVisible(false) },
        )
    }

    if (state.isAddToPlaylistDialogVisible) {
        state.currentAudio?.let { audio ->
            AddToPlaylistDialog(
                item = audio,
                playlists = state.playlists,
                playlistTracks = state.playlistTracks,
                onTogglePlaylist = { viewModel.toggleTrackInPlaylist(it, audio) },
                onCreatePlaylist = { viewModel.createPlaylistAndAdd(it, audio) },
                onDismiss = { viewModel.setAddToPlaylistDialogVisible(false) },
            )
        }
    }

    state.playlistPickerItem?.let { item ->
        UniversalAddToPlaylistDialog(
            item = item,
            audioPlaylists = state.audioLibrary.playlists,
            videoPlaylists = state.videoLibrary.playlists,
            onToggleAudioPlaylist = { pid, aid -> viewModel.toggleTrackInAudioPlaylist(pid, aid) },
            onCreateAudioPlaylistAndAdd = { name, aid -> viewModel.createAudioPlaylistAndAdd(name, aid) },
            onToggleVideoPlaylist = { pid, vid -> viewModel.toggleVideoInVideoPlaylist(pid, vid) },
            onCreateVideoPlaylistAndAdd = { name, vid -> viewModel.createVideoPlaylistAndAdd(name, vid) },
            onDismiss = { viewModel.dismissPlaylistPicker() },
        )
    }

    state.pendingDeleteItem?.let { item ->
        UniversalDeleteMediaDialog(
            item = item,
            onConfirmDelete = { viewModel.confirmDeleteMedia() },
            onDismiss = { viewModel.dismissDeleteDialog() },
        )
    }

    if (state.isAboutDialogVisible) {
        AboutPlayFiDialog(onDismiss = { viewModel.setAboutDialogVisible(false) })
    }
}

private fun shareMediaItem(context: Context, item: MediaItem) {
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        val uriString = item.storageUri
        if (!uriString.isNullOrBlank()) {
            type = if (item.type == com.example.model.MediaType.VIDEO) "video/*" else "audio/*"
            putExtra(Intent.EXTRA_STREAM, Uri.parse(uriString))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, item.title)
        }
        putExtra(Intent.EXTRA_SUBJECT, item.title)
    }
    runCatching {
        context.startActivity(Intent.createChooser(shareIntent, context.getString(R.string.action_share)))
    }
}
