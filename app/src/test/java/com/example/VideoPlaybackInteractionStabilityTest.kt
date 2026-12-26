package com.example

import android.app.Application
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.core.app.ApplicationProvider
import com.example.audio.PlayFiSeekCoordinator
import com.example.audio.SeekBarrierDecision
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.SampleMediaCatalog
import com.example.model.VideoColorAdjustState
import com.example.model.VideoSizeMode
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import com.example.ui.components.PlayFiVideoGlRenderer
import com.example.ui.components.VideoColorShaderUniforms
import com.example.ui.screens.VideoPlayerScreen
import com.example.ui.theme.PlayFiTheme
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoPlaybackInteractionStabilityTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    private val highRes4kVideo = MediaItem(
        id = "vid_4k_ultra",
        title = "4K HDR Cinema Sample",
        date = "25 Dec 2026",
        fileSize = "2.4 GB",
        sizeBytesMb = 2457f,
        format = "MKV",
        duration = "45:00",
        durationSeconds = 2700,
        type = MediaType.VIDEO,
        thumbnailRes = R.drawable.img_video_alpine,
        resolution = "3840x2160",
    )

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app)
    }

    @Test
    fun glRendererSchedulesFramesOffMainThreadAndCachesUnchangedParams() {
        val renderer = PlayFiVideoGlRenderer(
            requestRenderCallback = {},
            onSurfaceReady = {},
            onSurfaceDestroyed = {},
        )
        val handler = renderer.ensureFrameHandlerForTesting()
        assertNotEquals(
            "SurfaceTexture frame callbacks must not run on Main looper",
            Looper.getMainLooper(),
            handler.looper,
        )

        val defaultUniforms = VideoColorShaderUniforms.fromState(VideoColorAdjustState())
        // First update with non-zero dimensions returns true (videoWidth/Height changed from 0)
        assertTrue(renderer.updateParams(defaultUniforms, VideoSizeMode.FIT, 3840, 2160))
        // Repeated identical update is skipped (returns false, no redundant render)
        assertFalse(renderer.updateParams(defaultUniforms, VideoSizeMode.FIT, 3840, 2160))

        // Changing size mode or color adjust updates snapshot lock-free and returns true
        val adjustedUniforms = VideoColorShaderUniforms.fromState(
            VideoColorAdjustState(brightnessEnabled = true, brightness = 25f),
        )
        assertTrue(renderer.updateParams(adjustedUniforms, VideoSizeMode.FILL, 3840, 2160))
        assertEquals(VideoSizeMode.FILL, renderer.getCurrentParamsForTesting().sizeMode)
        assertEquals(0.25f, renderer.getCurrentParamsForTesting().uniforms.brightness, 0.001f)

        // Identical follow-up update is skipped cleanly
        assertFalse(renderer.updateParams(adjustedUniforms, VideoSizeMode.FILL, 3840, 2160))
        renderer.releaseSurfaceAfterGlThreadStopped()
    }

    @Test
    fun seekCoordinatorRemainsThreadSafeAcrossConcurrentSeekAndTimeoutChecks() {
        val coordinator = PlayFiSeekCoordinator()
        val pool = Executors.newFixedThreadPool(4)
        val failures = AtomicInteger(0)
        val latch = CountDownLatch(4)

        repeat(4) { workerIdx ->
            pool.execute {
                try {
                    for (i in 1..100) {
                        val gen = coordinator.beginSeek((workerIdx * 1000L) + i * 25L)
                        coordinator.accumulateDelta(150L, 5000L, 120_000L)
                        coordinator.authoritativePositionMs(5000L)
                        val vDecision = coordinator.onVideoSeekComplete(gen, i * 25L, audioRequired = true)
                        if (vDecision == SeekBarrierDecision.WAIT_FOR_PEER) {
                            coordinator.onAudioSeekPrepared(gen, i * 25L, audioRequired = true)
                        }
                        if (i % 7 == 0) {
                            coordinator.forceCompleteOnTimeout(gen)
                        }
                    }
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }

        assertTrue(latch.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(0, failures.get())
    }

    @Test
    fun repeatedTapsControlsMenusAndEveryButtonPreserveContinuousPlayback() {
        var isPlaying = true
        var colorAdjust = VideoColorAdjustState()
        var videoSize = VideoSizeMode.FIT
        var speed = 1.0f
        var ccEnabled = false
        var posSeconds = 30
        var playPauseToggleCount = 0
        var skipDeltaTotal = 0
        var seekMsLatest = -1L
        var audioFxOpenCount = 0
        var minimizeCount = 0
        var pipCount = 0
        var nextCount = 0
        var prevCount = 0

        composeRule.setContent {
            PlayFiTheme {
                VideoPlayerScreen(
                    video = highRes4kVideo,
                    playlistVideos = listOf(highRes4kVideo) + SampleMediaCatalog.items.filter { it.type == MediaType.VIDEO },
                    isPlaying = isPlaying,
                    positionSeconds = posSeconds,
                    videoSizeMode = videoSize,
                    playbackSpeed = speed,
                    closedCaptionsEnabled = ccEnabled,
                    colorAdjust = colorAdjust,
                    audioFxEnabled = true,
                    isAudioFxOpen = false,
                    onClose = {},
                    onTogglePlayPause = {
                        playPauseToggleCount++
                        isPlaying = !isPlaying
                    },
                    onPreviousVideo = { prevCount++ },
                    onNextVideo = { nextCount++ },
                    onSeekTo = { posSeconds = it },
                    onSeekToMs = { seekMsLatest = it },
                    onSkipBy = { delta ->
                        skipDeltaTotal += delta
                        posSeconds = (posSeconds + delta).coerceAtLeast(0)
                    },
                    onSelectVideoSize = { videoSize = it },
                    onSelectPlaybackSpeed = { speed = it },
                    onToggleClosedCaptions = { ccEnabled = !ccEnabled },
                    onUpdateColorAdjust = { transform -> colorAdjust = transform(colorAdjust) },
                    onResetColorAdjust = { colorAdjust = VideoColorAdjustState() },
                    onSelectVideo = {},
                    onOpenAudioFx = { audioFxOpenCount++ },
                    onOpenCast = {},
                    onOpenSleepTimer = {},
                    onShowDetails = {},
                    onShare = {},
                    onToggleFavorite = {},
                    onAddToPlaylist = {},
                    onRequestDelete = {},
                    onMinimizeToFloating = { minimizeCount++ },
                    onEnterPip = { pipCount++ },
                    onVideoCompleted = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("video_play_pause_button").assertIsDisplayed()

        // 1. Repeated screen taps on video canvas toggle controls show/hide without pausing playback
        repeat(4) {
            composeRule.onNodeWithTag("video_player_screen").performTouchInput {
                click(Offset(width * 0.5f, height * 0.30f))
            }
            composeRule.waitForIdle()
        }
        // After even number of taps (4), controls are visible again and playback never paused
        composeRule.onNodeWithTag("video_play_pause_button").assertIsDisplayed()
        assertEquals(0, playPauseToggleCount)
        assertTrue(isPlaying)

        // 2. Press Lock & Unlock buttons
        composeRule.onNodeWithTag("video_lock_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("video_unlock_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("video_bottom_controls").assertIsDisplayed()

        // 3. CC menu open & toggle
        composeRule.onNodeWithTag("video_cc_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("video_cc_toggle_item").performClick()
        composeRule.waitForIdle()
        assertTrue(ccEnabled)

        // 4. AudioFX button
        composeRule.onNodeWithTag("video_audiofx_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, audioFxOpenCount)

        // 5. Video Size menu
        composeRule.onNodeWithTag("video_size_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("video_size_fill").performClick()
        composeRule.waitForIdle()
        assertEquals(VideoSizeMode.FILL, videoSize)

        // 6. Playback Speed menu
        composeRule.onNodeWithTag("video_speed_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1.5x").performClick()
        composeRule.waitForIdle()
        assertEquals(1.5f, speed, 0.001f)

        // 7. Colour Adjustment panel open, move all 5 sliders, reset & close
        composeRule.onNodeWithTag("video_color_adjust_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("video_color_adjust_panel").assertIsDisplayed()
        composeRule.onNodeWithTag("adjust_brightness_slider").performSemanticsAction(SemanticsActions.SetProgress) { it(30f) }
        composeRule.onNodeWithTag("adjust_contrast_slider").performSemanticsAction(SemanticsActions.SetProgress) { it(140f) }
        composeRule.onNodeWithTag("adjust_saturation_slider").performSemanticsAction(SemanticsActions.SetProgress) { it(125f) }
        composeRule.onNodeWithTag("adjust_vibrance_slider").performSemanticsAction(SemanticsActions.SetProgress) { it(45f) }
        composeRule.onNodeWithTag("adjust_smooth_slider").performSemanticsAction(SemanticsActions.SetProgress) { it(20f) }
        composeRule.waitForIdle()
        assertTrue(colorAdjust.hasActiveAdjustment)
        composeRule.onNodeWithTag("color_adjust_reset_button").performClick()
        composeRule.waitForIdle()
        assertFalse(colorAdjust.hasActiveAdjustment)
        composeRule.onNodeWithTag("color_adjust_close_button").performClick()
        composeRule.waitForIdle()

        // 8. Playlist panel open & close
        composeRule.onNodeWithTag("video_playlist_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("video_playlist_panel").assertIsDisplayed()
        composeRule.onNodeWithTag("video_playlist_close_button").performClick()
        composeRule.waitForIdle()

        // 9. Orientation toggle
        composeRule.onNodeWithTag("video_orientation_button").performClick()
        composeRule.waitForIdle()

        // 10. Rapid time skip buttons (+10s and -10s) stay immediate and never pause playback
        composeRule.onNodeWithTag("video_forward_10_button").performClick()
        composeRule.onNodeWithTag("video_forward_10_button").performClick()
        composeRule.onNodeWithTag("video_rewind_10_button").performClick()
        composeRule.waitForIdle()
        assertEquals(10, skipDeltaTotal)
        assertTrue(isPlaying)
        assertEquals(0, playPauseToggleCount)

        // 11. Brightness swipe (left edge), Volume swipe (right edge), and horizontal swipe-to-seek
        composeRule.onNodeWithTag("video_player_screen").performTouchInput {
            swipe(
                start = Offset(width * 0.1f, height * 0.7f),
                end = Offset(width * 0.1f, height * 0.25f),
                durationMillis = 120,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("video_player_screen").performTouchInput {
            swipe(
                start = Offset(width * 0.9f, height * 0.7f),
                end = Offset(width * 0.9f, height * 0.25f),
                durationMillis = 120,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("video_player_screen").performTouchInput {
            swipe(
                start = Offset(width * 0.25f, height * 0.30f),
                end = Offset(width * 0.75f, height * 0.30f),
                durationMillis = 160,
            )
        }
        composeRule.waitForIdle()
        assertTrue("Horizontal swipe gesture should adjust seek position", seekMsLatest >= 0L || skipDeltaTotal != 10)
        assertEquals("Swipes must not pause or restart playback", 0, playPauseToggleCount)
        assertTrue(isPlaying)

        // 12. Overflow menu (Floating player & PiP items)
        composeRule.mainClock.advanceTimeBy(300L)
        if (composeRule.onAllNodesWithTag("video_menu_button").fetchSemanticsNodes().isEmpty()) {
            composeRule.onNodeWithTag("video_player_screen").performTouchInput { click(center) }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag("video_menu_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("video_menu_floating_player").performClick()
        composeRule.waitForIdle()
        assertEquals(1, minimizeCount)

        // 13. Debounced Next/Prev & immediate Play/Pause button
        ShadowSystemClock.advanceBy(Duration.ofMillis(300))
        composeRule.onNodeWithTag("video_next_button").performClick()
        // Immediate rapid second click within debounce window is ignored
        composeRule.onNodeWithTag("video_next_button").performClick()
        ShadowSystemClock.advanceBy(Duration.ofMillis(300))
        composeRule.onNodeWithTag("video_prev_button").performClick()
        composeRule.onNodeWithTag("video_play_pause_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, nextCount)
        assertEquals(1, prevCount)
        assertEquals(1, playPauseToggleCount)
        assertFalse(isPlaying)
        assertEquals(0, pipCount)
    }

    @Test
    fun viewModelPreservesPtsPlaybackStateAndColorAcrossFullscreenFloatingAndPipSwitches() {
        val vm = PlayFiViewModel(app)
        PlayFiPlaybackController.updateCatalog(listOf(highRes4kVideo) + SampleMediaCatalog.items)

        vm.openMedia(highRes4kVideo)
        assertEquals(highRes4kVideo.id, vm.uiState.value.activeVideoOverlayId)
        assertTrue(vm.uiState.value.isPlaying)

        // Seek into high-res video & configure speed, captions, colour adjust
        vm.seekToMs(42_500L)
        vm.setPlaybackSpeed(1.5f)
        vm.toggleClosedCaptions()
        vm.updateVideoColorAdjust { it.copy(brightnessEnabled = true, brightness = 40f, contrastEnabled = true, contrast = 130f) }

        val expectedColor = vm.uiState.value.videoColorAdjust

        // Switch Fullscreen -> Floating Mini Player -> AudioFX -> Expand back to Fullscreen -> PiP -> Fullscreen
        vm.minimizeVideoToFloatingPlayer()
        assertTrue(vm.uiState.value.isVideoMinimizedInApp)
        assertTrue(vm.uiState.value.isPlaying)
        assertEquals(42, PlayFiPlaybackController.state.value.positionSeconds)

        vm.setAudioFxScreenVisible(true)
        vm.setAudioFxScreenVisible(false)
        assertTrue(vm.uiState.value.isPlaying)

        vm.expandVideoFromFloatingPlayer()
        assertFalse(vm.uiState.value.isVideoMinimizedInApp)
        assertTrue(vm.uiState.value.isPlaying)
        assertEquals(42_500L, PlayFiPlaybackController.state.value.positionMs)

        vm.setInPictureInPicture(true)
        assertTrue(vm.uiState.value.isInPictureInPicture)
        assertTrue(vm.uiState.value.isPlaying)
        vm.setInPictureInPicture(false)
        assertFalse(vm.uiState.value.isInPictureInPicture)

        // Async session persistence must preserve playback state without interrupting video
        PlayFiPlaybackController.persistSession(synchronous = false)
        assertEquals(highRes4kVideo.id, vm.uiState.value.activeVideoOverlayId)
        assertTrue(vm.uiState.value.isPlaying)
        assertEquals(42_500L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(1.5f, vm.uiState.value.playbackSpeed, 0.001f)
        assertTrue(vm.uiState.value.closedCaptionsEnabled)
        assertEquals(expectedColor, vm.uiState.value.videoColorAdjust)
    }
}
