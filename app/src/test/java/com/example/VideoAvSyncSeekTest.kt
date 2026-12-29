package com.example

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.example.audio.PlayFiSeekCoordinator
import com.example.audio.PlayFiVideoAudioSync
import com.example.audio.SeekBarrierDecision
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.VideoColorAdjustState
import com.example.model.VideoSizeMode
import com.example.service.PlayFiPlaybackController
import com.example.ui.screens.PlayFiSplashScreen
import com.example.ui.screens.VideoPlayerScreen
import com.example.ui.theme.PlayFiTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoAvSyncSeekTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app)
    }

    @Test
    fun seekCoordinatorRejectsObsoleteCompletionsAndReleasesOnlyAtMatchedBarrier() {
        val coordinator = PlayFiSeekCoordinator()

        val gen1 = coordinator.beginSeek(15_000L)
        assertTrue(coordinator.isSeeking)
        assertEquals(15_000L, coordinator.targetPositionMs)

        // Rapid second seek before gen1 finishes
        val gen2 = coordinator.beginSeek(30_000L)
        assertEquals(30_000L, coordinator.targetPositionMs)

        // Obsolete gen1 callbacks from both decoders must be ignored completely
        assertEquals(
            SeekBarrierDecision.IGNORE_OBSOLETE,
            coordinator.onVideoSeekComplete(gen1, actualVideoMs = 15_100L, audioRequired = true),
        )
        assertEquals(
            SeekBarrierDecision.IGNORE_OBSOLETE,
            coordinator.onAudioSeekPrepared(gen1, actualAudioPtsMs = 15_000L, audioRequired = true),
        )
        assertTrue(coordinator.isSeeking)
        assertEquals(30_000L, coordinator.targetPositionMs)

        // Gen2 video completes first -> waits for audio peer at the barrier
        assertEquals(
            SeekBarrierDecision.WAIT_FOR_PEER,
            coordinator.onVideoSeekComplete(gen2, actualVideoMs = 30_020L, audioRequired = true),
        )
        assertTrue(coordinator.isSeeking)

        // Gen2 audio finishes prefill at matched timestamp -> releases both in lockstep
        assertEquals(
            SeekBarrierDecision.RELEASE_SYNCED,
            coordinator.onAudioSeekPrepared(gen2, actualAudioPtsMs = 30_000L, audioRequired = true),
        )
        assertFalse(coordinator.isSeeking)
    }

    @Test
    fun seekCoordinatorRealignsAudioWhenVideoLandsOnOffsetKeyframe() {
        val coordinator = PlayFiSeekCoordinator()
        val gen = coordinator.beginSeek(40_000L)

        // Audio prepares quickly at exact 40_000 ms
        assertEquals(
            SeekBarrierDecision.WAIT_FOR_PEER,
            coordinator.onAudioSeekPrepared(gen, actualAudioPtsMs = 40_000L, audioRequired = true),
        )

        // Video lands on a keyframe 220 ms earlier (> SEEK_ALIGN_TOLERANCE_MS) -> must realign audio to 39_780 ms
        assertEquals(
            SeekBarrierDecision.REALIGN_AUDIO_TO_VIDEO,
            coordinator.onVideoSeekComplete(gen, actualVideoMs = 39_780L, audioRequired = true),
        )
        assertTrue(coordinator.isSeeking)

        // Realign audio to video landed timestamp and complete barrier
        coordinator.markAudioRealigned(gen)
        assertEquals(
            SeekBarrierDecision.RELEASE_SYNCED,
            coordinator.onAudioSeekPrepared(gen, actualAudioPtsMs = 39_785L, audioRequired = true),
        )
        assertFalse(coordinator.isSeeking)
        assertEquals(39_780L, coordinator.videoLandedMs)
    }

    @Test
    fun seekCoordinatorAccumulatesRapidDeltasAndHandlesTimeoutSafely() {
        val coordinator = PlayFiSeekCoordinator()
        // First delta while idle builds on current live clock
        assertEquals(22_000L, coordinator.accumulateDelta(10_000L, currentLiveMs = 12_000L, durationMs = 120_000L))
        val gen = coordinator.beginSeek(22_000L)
        // Subsequent deltas while seeking build on pending target instead of reverting to stale live clock
        assertEquals(32_000L, coordinator.accumulateDelta(10_000L, currentLiveMs = 12_000L, durationMs = 120_000L))
        assertEquals(22_000L, coordinator.accumulateDelta(-10_000L, currentLiveMs = 12_000L, durationMs = 120_000L))
        assertEquals(22_000L, coordinator.authoritativePositionMs(liveClockMs = 12_000L))

        assertFalse(coordinator.forceCompleteOnTimeout(gen - 1L))
        assertTrue(coordinator.isSeeking)
        assertTrue(coordinator.forceCompleteOnTimeout(gen))
        assertFalse(coordinator.isSeeking)
    }

    @Test
    fun playbackControllerAccumulatesRapidSkipsAndRejectsStalePlayerClockUpdates() {
        val video = MediaItem(
            id = "test_video_sync",
            title = "Sync Validation Clip",
            date = "2026-12-25",
            fileSize = "24.0 MB",
            sizeBytesMb = 24.0f,
            format = "MP4",
            duration = "03:00",
            durationSeconds = 180,
            type = MediaType.VIDEO,
            thumbnailRes = R.drawable.ic_playfi_mark,
            resolution = "1080p",
        )
        PlayFiPlaybackController.ensureInitialized(app, listOf(video))
        PlayFiPlaybackController.playMedia(video, startPositionSeconds = 20, requestService = false)
        val initialSeq = PlayFiPlaybackController.state.value.seekRequestSeq

        // 4 rapid forward skips (+40s) followed by 1 backward skip (-10s) -> 20 + 30 = 50s
        PlayFiPlaybackController.skipBy(10)
        PlayFiPlaybackController.skipBy(10)
        PlayFiPlaybackController.skipBy(10)
        PlayFiPlaybackController.skipBy(10)
        PlayFiPlaybackController.skipBy(-10)

        val afterSkipState = PlayFiPlaybackController.state.value
        assertEquals(50_000L, afterSkipState.positionMs)
        assertEquals(50, afterSkipState.positionSeconds)
        assertEquals(initialSeq + 5L, afterSkipState.seekRequestSeq)

        // Stale polling callback carrying old seek generation must be ignored completely
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(
            positionMs = 20_500L,
            persist = false,
            expectedSeekSeq = initialSeq,
        )
        assertEquals(50_000L, PlayFiPlaybackController.state.value.positionMs)

        // Current-generation clock update crossing second boundary is accepted
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(
            positionMs = 51_450L,
            persist = false,
            expectedSeekSeq = afterSkipState.seekRequestSeq,
        )
        assertEquals(51_450L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(51, PlayFiPlaybackController.state.value.positionSeconds)

        // Millisecond swipe/slider seek preserves exact ms precision
        PlayFiPlaybackController.seekToMs(73_420L)
        assertEquals(73_420L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(73, PlayFiPlaybackController.state.value.positionSeconds)
    }

    @Test
    fun tightDriftCompensationConvergesCleanlyAndRespectsDeadband() {
        // Below 35 ms -> exact 1.0x
        assertEquals(
            1.0f,
            PlayFiVideoAudioSync.computeTightVideoDriftRateCompensation(
                videoPosMs = 10_030L,
                audioPosMs = 10_000L,
                currentRatio = 1.01f,
            ),
            0.0001f,
        )
        // Below 90 ms when idle -> stays 1.0x
        assertEquals(
            1.0f,
            PlayFiVideoAudioSync.computeTightVideoDriftRateCompensation(
                videoPosMs = 10_080L,
                audioPosMs = 10_000L,
                currentRatio = 1.0f,
            ),
            0.0001f,
        )
        // Audio lagging video by 150 ms -> speeds up smoothly within [1.0, 1.03]
        val speedUp = PlayFiVideoAudioSync.computeTightVideoDriftRateCompensation(
            videoPosMs = 10_150L,
            audioPosMs = 10_000L,
            currentRatio = 1.0f,
        )
        assertTrue(speedUp > 1.01f && speedUp <= 1.03f)
        // Audio ahead of video by 150 ms -> slows down smoothly within [0.97, 1.0]
        val slowDown = PlayFiVideoAudioSync.computeTightVideoDriftRateCompensation(
            videoPosMs = 10_000L,
            audioPosMs = 10_150L,
            currentRatio = 1.0f,
        )
        assertTrue(slowDown >= 0.97f && slowDown < 0.99f)
        // Large 500 ms drift stays capped at gentle +/-2.5% to prevent AudioTrack time-stretcher crackling
        val clampedHigh = PlayFiVideoAudioSync.computeTightVideoDriftRateCompensation(
            videoPosMs = 10_500L,
            audioPosMs = 10_000L,
            currentRatio = 1.0f,
        )
        assertEquals(1.025f, clampedHigh, 0.0001f)
    }

    @Test
    fun tightVideoHardResyncHysteresisAvoidsLatencySeekThrashing() {
        // Normal speaker/Bluetooth AudioTrack pipeline latency (360-750 ms) must never trigger hard seek resets
        for (latencyMs in listOf(360L, 450L, 600L, 750L, 900L)) {
            assertFalse(
                "Latency $latencyMs ms must not hard-resync video audio",
                PlayFiVideoAudioSync.shouldResyncAudio(
                    videoPosMs = 20_000L,
                    audioPosMs = 20_000L - latencyMs,
                    lastResyncElapsedMs = 0L,
                    nowElapsedMs = 10_000L,
                    driftThresholdMs = PlayFiVideoAudioSync.TIGHT_DRIFT_HARD_RESYNC_MS,
                    cooldownMs = PlayFiVideoAudioSync.TIGHT_DRIFT_COOLDOWN_MS,
                ),
            )
        }
        // Only severe drift (> 1800 ms) outside the 5 s cooldown triggers hard resync
        assertFalse(
            PlayFiVideoAudioSync.shouldResyncAudio(
                videoPosMs = 20_000L,
                audioPosMs = 18_800L,
                lastResyncElapsedMs = 0L,
                nowElapsedMs = 10_000L,
                driftThresholdMs = PlayFiVideoAudioSync.TIGHT_DRIFT_HARD_RESYNC_MS,
                cooldownMs = PlayFiVideoAudioSync.TIGHT_DRIFT_COOLDOWN_MS,
            ),
        )
        assertFalse(
            PlayFiVideoAudioSync.shouldResyncAudio(
                videoPosMs = 20_000L,
                audioPosMs = 18_000L,
                lastResyncElapsedMs = 6_000L,
                nowElapsedMs = 10_000L,
                driftThresholdMs = PlayFiVideoAudioSync.TIGHT_DRIFT_HARD_RESYNC_MS,
                cooldownMs = PlayFiVideoAudioSync.TIGHT_DRIFT_COOLDOWN_MS,
            ),
        )
        assertTrue(
            PlayFiVideoAudioSync.shouldResyncAudio(
                videoPosMs = 20_000L,
                audioPosMs = 18_000L,
                lastResyncElapsedMs = 4_500L,
                nowElapsedMs = 10_000L,
                driftThresholdMs = PlayFiVideoAudioSync.TIGHT_DRIFT_HARD_RESYNC_MS,
                cooldownMs = PlayFiVideoAudioSync.TIGHT_DRIFT_COOLDOWN_MS,
            ),
        )
        assertTrue(PlayFiVideoAudioSync.POST_SEEK_SETTLE_MS >= 1_200L)
        assertTrue(PlayFiVideoAudioSync.TIGHT_DRIFT_COOLDOWN_MS >= 5_000L)
    }

    @Test
    fun videoPlayerRapidSkipsSwipeAndTimelineSliderCommitAccurately() {
        val sampleVideo = MediaItem(
            id = "ui_sync_video",
            title = "UI Sync Video",
            date = "2026-12-25",
            fileSize = "42.0 MB",
            sizeBytesMb = 42.0f,
            format = "MKV",
            duration = "04:00",
            durationSeconds = 240,
            type = MediaType.VIDEO,
            thumbnailRes = R.drawable.ic_playfi_mark,
            resolution = "1080p",
            storageUri = null,
        )

        var posSeconds by mutableIntStateOf(30)
        var lastSeekMs = -1L

        composeRule.setContent {
            PlayFiTheme {
                VideoPlayerScreen(
                    video = sampleVideo,
                    playlistVideos = listOf(sampleVideo),
                    isPlaying = true,
                    positionSeconds = posSeconds,
                    videoSizeMode = VideoSizeMode.FIT,
                    playbackSpeed = 1.0f,
                    closedCaptionsEnabled = false,
                    colorAdjust = VideoColorAdjustState(),
                    audioFxEnabled = false,
                    isAudioFxOpen = false,
                    onClose = {},
                    onTogglePlayPause = {},
                    onPreviousVideo = {},
                    onNextVideo = {},
                    onSeekTo = { sec ->
                        posSeconds = sec
                        lastSeekMs = sec * 1000L
                    },
                    onSeekToMs = { ms ->
                        lastSeekMs = ms
                        posSeconds = (ms / 1000L).toInt()
                    },
                    onSkipBy = { delta ->
                        posSeconds = (posSeconds + delta).coerceIn(0, sampleVideo.durationSeconds)
                        lastSeekMs = posSeconds * 1000L
                    },
                    onSelectVideoSize = {},
                    onSelectPlaybackSpeed = {},
                    onToggleClosedCaptions = {},
                    onUpdateColorAdjust = {},
                    onResetColorAdjust = {},
                    onSelectVideo = {},
                    onOpenAudioFx = {},
                    onOpenCast = {},
                    onOpenSleepTimer = {},
                    onShowDetails = {},
                    onShare = {},
                )
            }
        }

        // Rapid +10s x3 and -10s x1 -> 30 + 30 - 10 = 50s
        composeRule.onNodeWithTag("video_forward_10_button").performClick()
        composeRule.onNodeWithTag("video_forward_10_button").performClick()
        composeRule.onNodeWithTag("video_forward_10_button").performClick()
        composeRule.onNodeWithTag("video_rewind_10_button").performClick()
        composeRule.waitForIdle()
        assertEquals(50, posSeconds)
        assertEquals(50_000L, lastSeekMs)

        // Timeline slider seek to 120s
        composeRule.onNodeWithTag("video_progress_slider").performSemanticsAction(SemanticsActions.SetProgress) {
            it(120f)
        }
        composeRule.waitForIdle()

        // Horizontal swipe forward across video stage commits non-zero seek target
        composeRule.onNodeWithTag("video_player_screen").performTouchInput {
            down(center)
            moveBy(Offset(width * 0.25f, 0f))
            up()
        }
        composeRule.waitForIdle()
        assertTrue("Expected swipe seek target > 50s, was $lastSeekMs", lastSeekMs > 50_000L)
    }

    @Config(sdk = [36], qualifiers = "w411dp-h915dp")
    @Test
    fun splashScreenDisplaysUpdatedPremiumReverbAndSubwooferTagline() {
        composeRule.setContent {
            PlayFiTheme {
                PlayFiSplashScreen(onFinished = {})
            }
        }
        repeat(45) {
            composeRule.mainClock.advanceTimeBy(50L)
            composeRule.waitForIdle()
        }

        composeRule.onNodeWithTag("splash_tagline_title", useUnmergedTree = true)
            .assertExists()
            .assertTextEquals("Audio & Video Player")
            .assertIsDisplayed()
        composeRule.onNodeWithTag("splash_tagline_subtitle", useUnmergedTree = true)
            .assertExists()
            .assertTextEquals("with Premium Reverb & Realistic Subwoofer Bass")
            .assertIsDisplayed()
    }
}
