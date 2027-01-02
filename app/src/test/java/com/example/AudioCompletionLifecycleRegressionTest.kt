package com.example

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.session.PlaybackState
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.EqualizerState
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.RepeatMode
import com.example.model.SampleMediaCatalog
import com.example.service.PauseReason
import com.example.service.PlayFiPlaybackController
import com.example.service.PlayFiPlaybackService
import com.example.ui.PlayFiViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioCompletionLifecycleRegressionTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    private fun makeAudioTracks(count: Int): List<MediaItem> {
        val template = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        return (1..count).map { idx ->
            MediaItem(
                id = "comp_track_$idx",
                title = "Completion Track $idx",
                artistOrChannel = "Artist $idx",
                date = template.date,
                fileSize = template.fileSize,
                sizeBytesMb = template.sizeBytesMb,
                format = template.format,
                duration = "02:30",
                durationSeconds = 150,
                type = MediaType.AUDIO,
                thumbnailRes = template.thumbnailRes,
            )
        }
    }

    @Test
    fun singleAudioFileCompletionKeepsAppServiceSessionAndTrackAliveAndReplayable() {
        val track = makeAudioTracks(1).first()
        val vm = PlayFiViewModel(app)
        PlayFiPlaybackController.updateCatalog(listOf(track))
        PlayFiPlaybackController.setQueue(listOf(track.id))
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 0, requestService = false)

        val svcCtrl = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = svcCtrl.get()
        shadowOf(Looper.getMainLooper()).idle()

        // Complete the single audio track
        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(Looper.getMainLooper()).idle()

        val snap = PlayFiPlaybackController.state.value
        assertFalse("Track must stop playing at completion", snap.isPlaying)
        assertTrue("Boundary flag must stay true so session stays live", snap.stoppedAtBoundary)
        assertTrue("Session must remain live so service is not killed", snap.hasLiveSession)
        assertEquals(PauseReason.STOPPED, snap.pauseReason)
        assertEquals(track.id, snap.currentAudioId)
        assertEquals(track.title, snap.activeMediaItem?.title)
        assertEquals(150, snap.positionSeconds)
        assertFalse("Service must NOT stopSelf on audio completion", shadowOf(service).isStoppedBySelf)
        assertTrue("MediaSession must remain active for replay", service.isMediaSessionValidAndActiveForTesting())
        assertEquals(track.id, vm.uiState.value.currentAudioId)
        assertFalse(vm.uiState.value.isPlaying)

        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNotNull(shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID))

        // Duplicate completion callback must be safely ignored
        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.stoppedAtBoundary)

        // Replay must restart cleanly from 00:00
        PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
        shadowOf(Looper.getMainLooper()).idle()
        val replayed = PlayFiPlaybackController.state.value
        assertTrue("Replay after completion must start playing", replayed.isPlaying)
        assertFalse(replayed.stoppedAtBoundary)
        assertFalse(replayed.isSessionStopped)
        assertEquals(0, replayed.positionSeconds)
        assertEquals(track.id, replayed.currentAudioId)

        svcCtrl.destroy()
    }

    @Test
    fun multiTrackAndLastTrackCompletionWithRepeatOffAndRepeatOne() {
        val tracks = makeAudioTracks(3)
        PlayFiPlaybackController.updateCatalog(tracks)
        PlayFiPlaybackController.setQueue(tracks.map { it.id })
        PlayFiPlaybackController.playMedia(tracks[0], startPositionSeconds = 0, requestService = false)

        val svcCtrl = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = svcCtrl.get()
        shadowOf(Looper.getMainLooper()).idle()

        // Track 1 -> Track 2 -> Track 3
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals("comp_track_2", PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals("comp_track_3", PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Enable Repeat ONE (autoplay same track) and complete Track 3 twice
        PlayFiPlaybackController.cycleRepeatMode()
        assertEquals(RepeatMode.ONE, PlayFiPlaybackController.state.value.repeatMode)
        repeat(2) {
            PlayFiPlaybackController.handleAudioTrackCompleted()
            assertEquals("comp_track_3", PlayFiPlaybackController.state.value.currentAudioId)
            assertTrue("Repeat ONE must keep playing", PlayFiPlaybackController.state.value.isPlaying)
            assertEquals(0, PlayFiPlaybackController.state.value.positionSeconds)
        }

        // Disable Repeat ONE -> complete Track 3 (last track) -> stays idle without exiting
        PlayFiPlaybackController.cycleRepeatMode()
        assertEquals(RepeatMode.OFF, PlayFiPlaybackController.state.value.repeatMode)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(Looper.getMainLooper()).idle()

        val finalSnap = PlayFiPlaybackController.state.value
        assertEquals("comp_track_3", finalSnap.currentAudioId)
        assertFalse(finalSnap.isPlaying)
        assertTrue(finalSnap.stoppedAtBoundary)
        assertTrue(finalSnap.hasLiveSession)
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertEquals(PlaybackState.STATE_STOPPED, service.getMediaSessionPlaybackStateForTesting()?.state)

        // Even with Repeat ONE turned on AFTER boundary stop, duplicate completion stays stopped
        PlayFiPlaybackController.cycleRepeatMode()
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.stoppedAtBoundary)

        svcCtrl.destroy()
    }

    @Test
    fun audioFxSettingsPreservedAndConcurrentReverbReleaseNeverCrashes() {
        val tracks = makeAudioTracks(2)
        val customFx = AudioFxConfig(
            masterEnabled = true,
            equalizer = EqualizerState(
                enabled = true,
                gainDb = 4f,
                bandsDb = listOf(8f, 6f, 3f, 0f, -1f, 0f, 2f, 4f, 6f, 5f),
            ),
            sub = SubState(
                enabled = true,
                volumeDb = 18f,
                gain32HzDb = 12f,
                gain42HzDb = 18f,
                gain52HzDb = 9f,
            ),
            treble = TrebleState(enabled = true, gainDb = 8f),
            reverb = ReverbState(
                enabled = true,
                volumePercent = 45f,
                distancePercent = 55f,
                spreadPercent = 70f,
                algorithmId = 1,
            ),
            selectedPresetId = "custom_completion_preset",
        )
        PlayFiPlaybackController.applyAudioFxConfig(customFx)
        PlayFiPlaybackController.updateCatalog(tracks)
        PlayFiPlaybackController.setQueue(tracks.map { it.id })
        PlayFiPlaybackController.playMedia(tracks[0], startPositionSeconds = 0, requestService = false)

        // Complete Track 1 -> Track 2 -> boundary stop -> replay
        PlayFiPlaybackController.handleAudioTrackCompleted()
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals(customFx, PlayFiPlaybackController.audioFxConfig.value)

        PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
        assertEquals(customFx, PlayFiPlaybackController.audioFxConfig.value)

        // Concurrent stress test on PlayFiSmoothReverbProcessor.release() vs applyState/reset/processBlock
        val pool = Executors.newFixedThreadPool(3)
        val errors = AtomicInteger(0)
        try {
            repeat(60) {
                val proc = PlayFiSmoothReverbProcessor(48_000f)
                val buf = FloatArray(256 * 2) { 0.1f }
                val f1 = pool.submit {
                    try {
                        repeat(20) { i ->
                            proc.applyState(customFx.reverb.copy(volumePercent = (i * 4f).coerceAtMost(100f)))
                            proc.reset()
                        }
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    }
                }
                val f2 = pool.submit {
                    try {
                        repeat(20) {
                            proc.processBlock(buf, 256)
                        }
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    }
                }
                val f3 = pool.submit {
                    try {
                        Thread.yield()
                        proc.release()
                        proc.release() // idempotent
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    }
                }
                f1.get(5, TimeUnit.SECONDS)
                f2.get(5, TimeUnit.SECONDS)
                f3.get(5, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(2, TimeUnit.SECONDS)
        }
        assertEquals("Concurrent reverb release must never throw", 0, errors.get())
    }

    @Test
    fun backgroundTaskRemovedAndRepeatedCompletionsKeepServiceAlive() {
        val track = makeAudioTracks(1).first()
        PlayFiPlaybackController.updateCatalog(listOf(track))
        PlayFiPlaybackController.setQueue(listOf(track.id))
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 0, requestService = false)

        val svcCtrl = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = svcCtrl.get()
        shadowOf(Looper.getMainLooper()).idle()

        // Simulate app backgrounded / swiped from Recents (screen locked scenario)
        service.onTaskRemoved(Intent(app, PlayFiPlaybackService::class.java))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(shadowOf(service).isStoppedBySelf)

        // Repeatedly complete and replay 5 times without restarting app or service
        repeat(5) { cycle ->
            PlayFiPlaybackController.handleAudioTrackCompleted()
            shadowOf(Looper.getMainLooper()).idle()
            val stopped = PlayFiPlaybackController.state.value
            assertFalse("Cycle $cycle must stop playing on completion", stopped.isPlaying)
            assertTrue("Cycle $cycle must preserve boundary live session", stopped.hasLiveSession)
            assertFalse("Cycle $cycle must NOT stopSelf service", shadowOf(service).isStoppedBySelf)
            assertTrue("Cycle $cycle must keep MediaSession active", service.isMediaSessionValidAndActiveForTesting())

            PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
            shadowOf(Looper.getMainLooper()).idle()
            val resumed = PlayFiPlaybackController.state.value
            assertTrue("Cycle $cycle replay must resume playing", resumed.isPlaying)
            assertEquals("Cycle $cycle replay must start at 0s", 0, resumed.positionSeconds)
        }

        // Verify built-in presets remain intact
        assertEquals(BuiltInPresets.FLAT_ID, BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).selectedPresetId)
        svcCtrl.destroy()
    }
}
