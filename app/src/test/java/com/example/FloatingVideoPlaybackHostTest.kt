package com.example

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.model.MediaType
import com.example.model.SampleMediaCatalog
import com.example.model.VideoColorAdjustState
import com.example.model.VideoSizeMode
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import android.graphics.SurfaceTexture
import com.example.ui.components.FloatingVideoWindowState
import com.example.ui.components.MiniFloatingVideoPlayer
import com.example.ui.components.PipVideoSurface
import com.example.ui.components.PlayFiVideoGlTextureView
import com.example.ui.components.VideoStageUiState
import com.example.ui.components.computeSafePipAspectRatio
import com.example.ui.screens.VideoPlayerScreen
import com.example.ui.theme.PlayFiTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FloatingVideoPlaybackHostTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app)
    }

    @Test
    fun computeSafePipAspectRatioClampsExtremeAndInvalidDimensions() {
        val fallback = computeSafePipAspectRatio(0, 0)
        assertEquals(16, fallback.numerator)
        assertEquals(9, fallback.denominator)

        val landscape = computeSafePipAspectRatio(1920, 1080)
        assertEquals(1.778, landscape.toDouble(), 0.01)

        val portrait = computeSafePipAspectRatio(1080, 1920)
        assertEquals(0.562, portrait.toDouble(), 0.01)

        val ultraWide = computeSafePipAspectRatio(5000, 1000)
        assertTrue("Ultra-wide aspect must clamp <= 2.35", ultraWide.toDouble() <= 2.351)

        val ultraTall = computeSafePipAspectRatio(1000, 5000)
        assertTrue("Ultra-tall aspect must clamp >= 1/2.35", ultraTall.toDouble() >= (1.0 / 2.35) - 0.01)
    }

    @Test
    fun floatingVideoWindowStateClampsMovesAndResizesWithinBounds() {
        val state = FloatingVideoWindowState()
        state.clamp(
            containerWidthPx = 1080f,
            containerHeightPx = 2200f,
            minWidthPx = 440f,
            maxWidthPx = 900f,
            defaultWidthPx = 600f,
            edgeMarginPx = 30f,
            topSafeMarginPx = 160f,
            bottomSafeMarginPx = 230f,
        )
        assertEquals(600f, state.widthPx, 0.5f)
        assertEquals(1080f - 600f - 30f, state.offsetXPx, 0.5f)

        // Move far beyond top-left should clamp to safe margins
        state.moveBy(
            dx = -5000f,
            dy = -5000f,
            containerWidthPx = 1080f,
            containerHeightPx = 2200f,
            edgeMarginPx = 30f,
            topSafeMarginPx = 160f,
            bottomSafeMarginPx = 230f,
        )
        assertEquals(30f, state.offsetXPx, 0.5f)
        assertEquals(160f, state.offsetYPx, 0.5f)

        // Resize past max clamps to maxWidthPx
        state.resizeBy(
            dx = 800f,
            containerWidthPx = 1080f,
            containerHeightPx = 2200f,
            minWidthPx = 440f,
            maxWidthPx = 900f,
            edgeMarginPx = 30f,
            topSafeMarginPx = 160f,
            bottomSafeMarginPx = 230f,
        )
        assertEquals(900f, state.widthPx, 0.5f)

        // Resize below min clamps to minWidthPx
        state.resizeBy(
            dx = -1200f,
            containerWidthPx = 1080f,
            containerHeightPx = 2200f,
            minWidthPx = 440f,
            maxWidthPx = 900f,
            edgeMarginPx = 30f,
            topSafeMarginPx = 160f,
            bottomSafeMarginPx = 230f,
        )
        assertEquals(440f, state.widthPx, 0.5f)

        // Shrinking container (orientation change) re-clamps position safely inside
        state.moveBy(
            dx = 2000f,
            dy = 2000f,
            containerWidthPx = 1080f,
            containerHeightPx = 2200f,
            edgeMarginPx = 30f,
            topSafeMarginPx = 160f,
            bottomSafeMarginPx = 230f,
        )
        state.clamp(
            containerWidthPx = 700f,
            containerHeightPx = 900f,
            minWidthPx = 440f,
            maxWidthPx = 640f,
            defaultWidthPx = 560f,
            edgeMarginPx = 30f,
            topSafeMarginPx = 160f,
            bottomSafeMarginPx = 230f,
        )
        assertTrue(state.offsetXPx <= 700f - state.widthPx - 30f + 0.5f)
        assertTrue(state.offsetYPx <= 900f - state.widthPx * (9f / 16f) - 230f + 0.5f)
    }

    @Test
    fun repeatedMinimizeExpandPauseSeekAndCloseAcrossMultipleVideosPreserveState() {
        val vm = PlayFiViewModel(app)
        val videos = SampleMediaCatalog.items.filter { it.type == MediaType.VIDEO }.take(2)
        assertTrue("Expected at least 2 sample videos", videos.size >= 2)

        videos.forEachIndexed { idx, video ->
            vm.openMedia(video)
            val targetSec = 30 + idx * 45
            vm.seekTo(targetSec)
            assertEquals(video.id, vm.uiState.value.activeVideoOverlayId)
            assertEquals(targetSec, vm.uiState.value.positionSeconds)
            assertTrue(vm.uiState.value.isPlaying)

            repeat(3) { cycle ->
                vm.minimizeVideoToFloatingPlayer()
                assertTrue(vm.uiState.value.isVideoMinimizedInApp)
                assertEquals(video.id, vm.uiState.value.activeVideoOverlayId)
                assertEquals(targetSec + cycle * 5, vm.uiState.value.positionSeconds)

                vm.togglePlayPause()
                assertFalse(vm.uiState.value.isPlaying)
                vm.togglePlayPause()
                assertTrue(vm.uiState.value.isPlaying)

                vm.seekTo(targetSec + (cycle + 1) * 5)
                assertEquals(targetSec + (cycle + 1) * 5, vm.uiState.value.positionSeconds)

                vm.expandVideoFromFloatingPlayer()
                assertFalse(vm.uiState.value.isVideoMinimizedInApp)
                assertEquals(video.id, vm.uiState.value.activeVideoOverlayId)
                assertEquals(targetSec + (cycle + 1) * 5, vm.uiState.value.positionSeconds)
            }

            vm.closeVideoOverlay()
            assertNull(vm.uiState.value.activeVideoOverlayId)
            assertFalse(vm.uiState.value.isVideoMinimizedInApp)
            assertFalse(vm.uiState.value.isPlaying)
        }
    }

    @Test
    fun miniFloatingVideoPlayerRendersLiveVideoContentAndInteractiveControls() {
        val video = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        var toggleCount = 0
        var expandCount = 0
        var closeCount = 0

        composeTestRule.setContent {
            PlayFiTheme(darkTheme = true) {
                MiniFloatingVideoPlayer(
                    video = video,
                    isPlaying = true,
                    positionSeconds = 42,
                    durationSeconds = 180,
                    videoSizeMode = VideoSizeMode.FIT,
                    colorAdjust = VideoColorAdjustState(),
                    onTogglePlayPause = { toggleCount++ },
                    onExpand = { expandCount++ },
                    onClose = { closeCount++ },
                    videoContent = {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("live_floating_video_slot"),
                        )
                    },
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("live_floating_video_slot").assertIsDisplayed()
        composeTestRule.onNodeWithTag("mini_video_seek_slider").assertIsDisplayed()
        composeTestRule.onNodeWithTag("mini_video_resize_handle", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("mini_video_play_pause_button").performClick()
        composeTestRule.onNodeWithTag("mini_video_expand_button").performClick()
        composeTestRule.onNodeWithTag("mini_video_close_button").performClick()
        composeTestRule.waitForIdle()

        assertEquals(1, toggleCount)
        assertEquals(1, expandCount)
        assertEquals(1, closeCount)
    }

    @Test
    fun pipVideoSurfaceRendersLiveVideoContentSlot() {
        val video = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        composeTestRule.setContent {
            PlayFiTheme(darkTheme = true) {
                PipVideoSurface(
                    video = video,
                    videoSizeMode = VideoSizeMode.FIT,
                    colorAdjust = VideoColorAdjustState(),
                    videoContent = {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("live_pip_video_slot"),
                        )
                    },
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("pip_video_surface").assertIsDisplayed()
        composeTestRule.onNodeWithTag("live_pip_video_slot").assertIsDisplayed()
    }

    @Test
    fun videoPlayerScreenWithExternalStageStatePreservesLiveMetricsAcrossReentry() {
        val video = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        val sharedState = VideoStageUiState(initialPositionSeconds = 88, initialVolume = 0.7f).apply {
            realDurationMs = 240_000L
            displayedSeconds = 88
            hasFirstVideoFrame = true
            videoWidthPx = 1920
            videoHeightPx = 1080
        }
        var showControls by mutableStateOf(true)

        composeTestRule.setContent {
            PlayFiTheme(darkTheme = true) {
                if (showControls) {
                    VideoPlayerScreen(
                        video = video,
                        playlistVideos = listOf(video),
                        isPlaying = true,
                        positionSeconds = 0,
                        videoSizeMode = VideoSizeMode.FIT,
                        playbackSpeed = 1.0f,
                        closedCaptionsEnabled = false,
                        colorAdjust = VideoColorAdjustState(),
                        audioFxEnabled = true,
                        isAudioFxOpen = false,
                        onClose = {},
                        onTogglePlayPause = {},
                        onPreviousVideo = {},
                        onNextVideo = {},
                        onSeekTo = {},
                        onSkipBy = {},
                        onSelectVideoSize = {},
                        onSelectPlaybackSpeed = {},
                        onToggleClosedCaptions = {},
                        onUpdateColorAdjust = { it(VideoColorAdjustState()) },
                        onResetColorAdjust = {},
                        onSelectVideo = {},
                        onOpenAudioFx = {},
                        onOpenCast = {},
                        onOpenSleepTimer = {},
                        onShowDetails = {},
                        onShare = {},
                        externalStageState = sharedState,
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        // Simulate minimize -> expand re-entry of VideoPlayerScreen over the live shared engine
        showControls = false
        composeTestRule.waitForIdle()
        showControls = true
        composeTestRule.waitForIdle()

        assertEquals(240_000L, sharedState.realDurationMs)
        assertEquals(88, sharedState.displayedSeconds)
        assertTrue(sharedState.hasFirstVideoFrame)
        assertEquals(1920, sharedState.videoWidthPx)
        assertEquals(1080, sharedState.videoHeightPx)
    }

    @Test
    fun videoGlTextureViewUsesValidJavaThreadPriorityAndHandlesLifecycle() {
        assertTrue(
            "GlTextureThread priority must stay within Thread.MIN_PRIORITY..MAX_PRIORITY",
            PlayFiVideoGlTextureView.GL_THREAD_JAVA_PRIORITY in Thread.MIN_PRIORITY..Thread.MAX_PRIORITY,
        )
        val textureView = PlayFiVideoGlTextureView(
            context = app,
            onSurfaceReady = {},
            onSurfaceDestroyed = {},
            onFirstFrameRendered = {},
        )
        textureView.updateRenderParams(
            colorAdjust = VideoColorAdjustState(),
            videoSizeMode = VideoSizeMode.FIT,
            videoWidthPx = 1920,
            videoHeightPx = 1080,
        )
        textureView.onPause()
        textureView.onResume()
        val surfaceTexture = SurfaceTexture(0)
        try {
            assertTrue(textureView.onSurfaceTextureDestroyed(surfaceTexture))
        } finally {
            surfaceTexture.release()
        }
    }
}
