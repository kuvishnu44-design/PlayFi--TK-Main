package com.example

import android.app.Application
import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.example.audio.PlayFiAudioEngine
import com.example.audio.PlayFiUnderrunMonitor
import com.example.model.MediaType
import com.example.model.RepeatMode
import com.example.model.SampleMediaCatalog
import com.example.service.PauseReason
import com.example.service.PlayFiPlaybackController
import com.example.ui.screens.AudioPlayerScreen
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
class AudioPlayerStuckFixTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app)
    }

    @Test
    fun underrunMonitorRefusesPauseRebufferWhenBufferStillOverHalfFull() {
        val monitor = PlayFiUnderrunMonitor(stepMs = 40L, maxExtraPrefillMs = 180L)
        val capacityFrames = 72_000L // ~1500 ms @ 48 kHz
        val minSafeFrames = 7_680L   // ~160 ms

        // Burst underrun (delta >= 2) while 50,000 frames (~1040 ms) remain queued:
        // Must NOT pause AudioTrack without flushing (prevents full-buffer prefill deadlock).
        assertFalse(
            monitor.shouldPauseAndRebuffer(
                nowMs = 1_000L,
                delta = 3,
                queuedFrames = 50_000L,
                minSafeFrames = minSafeFrames,
                bufferCapacityFrames = capacityFrames,
                isPlayingState = true,
            ),
        )

        // Two rapid underruns within 3 s while 45,000 frames remain queued -> still must NOT pause.
        assertFalse(
            monitor.shouldPauseAndRebuffer(
                nowMs = 1_800L,
                delta = 1,
                queuedFrames = 45_000L,
                minSafeFrames = minSafeFrames,
                bufferCapacityFrames = capacityFrames,
                isPlayingState = true,
            ),
        )

        // When queuedFrames genuinely drops below half capacity (e.g., 4,000 frames), rebuffer is allowed.
        assertTrue(
            monitor.shouldPauseAndRebuffer(
                nowMs = 2_500L,
                delta = 1,
                queuedFrames = 4_000L,
                minSafeFrames = minSafeFrames,
                bufferCapacityFrames = capacityFrames,
                isPlayingState = true,
            ),
        )
    }

    @Test
    fun audioEngineRapidStopAndRestartDoesNotDeadlockOrStallMainThread() {
        val engine = PlayFiAudioEngine()
        val startNs = System.nanoTime()
        repeat(15) { i ->
            engine.setPlaying(true)
            if (i % 2 == 0) {
                engine.setPlaying(false)
            } else {
                engine.stopAndReset()
            }
        }
        engine.stopAndReset()
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("Rapid PlayFiAudioEngine toggles stalled (${elapsedMs}ms)", elapsedMs < 1_000L)
    }

    @Test
    fun audioPlayerSeekSliderCommitsSeekCleanlyAndPauseUpdatesPrefsImmediately() {
        val audio = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val seekedPositions = mutableListOf<Int>()

        composeRule.setContent {
            PlayFiTheme {
                AudioPlayerScreen(
                    currentAudio = audio.copy(durationSeconds = 200),
                    isPlaying = true,
                    positionSeconds = 12,
                    shuffleEnabled = false,
                    repeatMode = RepeatMode.OFF,
                    onTogglePlayPause = {},
                    onSeekTo = { seekedPositions.add(it) },
                    onPrevious = {},
                    onNext = {},
                    onToggleShuffle = {},
                    onCycleRepeat = {},
                    onToggleFavorite = {},
                    onAddToPlaylist = {},
                    onAddToQueue = {},
                    onShowDetails = {},
                    onSleepTimerClick = {},
                    onShare = {},
                )
            }
        }

        composeRule.onNodeWithTag("audio_seek_slider")
            .performSemanticsAction(SemanticsActions.SetProgress) { setProgress ->
                setProgress(95f)
            }
        composeRule.waitForIdle()
        assertEquals(listOf(95), seekedPositions)

        PlayFiPlaybackController.playMedia(
            item = audio,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 64_250L,
        )
        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
        val prefs = app.getSharedPreferences("playfi_playback_session", Context.MODE_PRIVATE)
        assertEquals(64_250L, prefs.getLong("position_ms", -1L))
    }
}
