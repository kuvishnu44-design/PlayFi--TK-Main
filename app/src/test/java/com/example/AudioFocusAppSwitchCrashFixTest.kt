package com.example

import android.app.Application
import android.app.NotificationManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.audio.PlayFiVolumeRampScheduler
import com.example.model.MediaType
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioFocusAppSwitchCrashFixTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @Test
    fun rapidSwitchingBetweenPlayFiYouTubeAndFacebookNeverCrashesOrClosesService() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(
            item = track,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 52_400L,
        )

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        val shadowService = shadowOf(service)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val looper = shadowOf(Looper.getMainLooper())
        looper.idle()

        for (cycle in 0 until 15) {
            // 1. Duck briefly (navigation / Facebook feed sound)
            PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)
            assertTrue(PlayFiPlaybackController.state.value.isDucked)

            // 2. Transient interruption (YouTube Shorts / call / notification) -> pauses & remembers resume
            PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            looper.idle()
            assertFalse(PlayFiPlaybackController.state.value.isPlaying)
            assertFalse(PlayFiPlaybackController.state.value.isSessionStopped)
            assertEquals(PauseReason.AUDIO_FOCUS_TRANSIENT, PlayFiPlaybackController.state.value.pauseReason)
            assertFalse(shadowService.isStoppedBySelf)

            // 3. Focus regained -> auto-resumes cleanly and clears ducking
            PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            looper.idle()
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)
            assertFalse(PlayFiPlaybackController.state.value.isDucked)
            assertEquals(PauseReason.NONE, PlayFiPlaybackController.state.value.pauseReason)

            // 4. Duck again, then YouTube/Facebook steals permanent focus while PlayFi goes background
            PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            assertTrue(PlayFiPlaybackController.state.value.isDucked)
            vm.onAppBackgrounded(isInPip = false, isConfigChange = false)
            PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
            looper.idle()

            assertFalse(PlayFiPlaybackController.state.value.isPlaying)
            assertFalse(PlayFiPlaybackController.state.value.isDucked)
            assertFalse(PlayFiPlaybackController.state.value.isSessionStopped)
            assertEquals(PauseReason.AUDIO_FOCUS_PERMANENT, PlayFiPlaybackController.state.value.pauseReason)
            assertEquals(52_400L, PlayFiPlaybackController.state.value.positionMs)
            assertFalse(shadowService.isStoppedBySelf)
            assertTrue(service.isMediaSessionValidAndActiveForTesting())

            // Simulate low-RAM pressure while YouTube/Facebook plays (1GB RAM device)
            service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            service.onLowMemory()
            looper.idle()

            // Notification remains synchronized with Play button
            val pausedNotif = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
            assertNotNull(pausedNotif)
            assertEquals("Play", pausedNotif.actions[1].title.toString())

            // 5. External app stops and focus becomes free -> MUST NOT auto-resume after permanent loss
            PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            looper.idle()
            assertFalse(PlayFiPlaybackController.state.value.isPlaying)

            // 6. User returns to PlayFi or taps Notification Play -> resumes cleanly from saved position
            vm.onAppForegrounded()
            service.onStartCommand(
                Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PLAY),
                0,
                cycle + 2,
            )
            looper.idle()
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)
            assertFalse(PlayFiPlaybackController.state.value.isDucked)
            assertEquals(PauseReason.NONE, PlayFiPlaybackController.state.value.pauseReason)
            assertEquals(52_400L, PlayFiPlaybackController.state.value.positionMs)
            assertEquals("Pause", shadowService.lastForegroundNotification.actions[1].title.toString())
        }

        // OS sticky null-intent restart while active never crashes
        service.onStartCommand(null, 0, 999)
        looper.idle()
        assertFalse(shadowService.isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun rapidVideoSwitchingWithExternalYouTubeAndFacebookFocusChangesPreservesPosition() {
        val video = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)

        vm.openMedia(video)
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(37_800L, persist = true)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        for (i in 0 until 10) {
            // Duck then transient loss while in foreground
            PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)
            assertTrue(PlayFiPlaybackController.state.value.isDucked)

            PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            assertFalse(PlayFiPlaybackController.state.value.isPlaying)
            assertEquals(PauseReason.AUDIO_FOCUS_TRANSIENT, PlayFiPlaybackController.state.value.pauseReason)

            PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)
            assertFalse(PlayFiPlaybackController.state.value.isDucked)

            // Switch to YouTube (background + permanent focus loss)
            vm.onAppBackgrounded(isInPip = false, isConfigChange = false)
            assertEquals(PauseReason.LIFECYCLE_BACKGROUND, PlayFiPlaybackController.state.value.pauseReason)
            PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
            assertEquals(PauseReason.AUDIO_FOCUS_PERMANENT, PlayFiPlaybackController.state.value.pauseReason)

            // Return to PlayFi -> stays paused at exact timestamp until user resumes
            vm.onAppForegrounded()
            assertFalse(PlayFiPlaybackController.state.value.isPlaying)
            assertEquals(37_800L, PlayFiPlaybackController.state.value.positionMs)

            // User resumes video manually
            PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)
            assertEquals(37_800L, PlayFiPlaybackController.state.value.positionMs)
        }
    }

    @Test
    fun delayedAudioFocusRequestWaitsForGainAndCancelledByPermanentLoss() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)

        // App A holds focus -> PlayFi gets DELAYED and waits silently
        shadowOf(am).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_DELAYED)
        PlayFiPlaybackController.playMedia(
            item = track,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 19_250L,
        )
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.AUDIO_FOCUS_TRANSIENT, PlayFiPlaybackController.state.value.pauseReason)
        assertTrue(PlayFiPlaybackController.isResumeOnFocusGainForTesting)

        // Gain arrives -> auto-resumes from exact position
        shadowOf(am).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(19_250L, PlayFiPlaybackController.state.value.positionMs)

        // External app takes focus, then user taps Play while focus is held -> gets DELAYED, then cancelled by LOSS
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        shadowOf(am).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_DELAYED)
        PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.isResumeOnFocusGainForTesting)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(PauseReason.AUDIO_FOCUS_PERMANENT, PlayFiPlaybackController.state.value.pauseReason)
        assertFalse(PlayFiPlaybackController.isResumeOnFocusGainForTesting)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
    }

    @Test
    fun manualResumeAfterDuckAndUserPauseClearsStaleDuckingState() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 12, requestService = false)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(PlayFiPlaybackController.state.value.isDucked)

        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
        assertTrue(PlayFiPlaybackController.state.value.isDucked)

        PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertFalse(PlayFiPlaybackController.state.value.isDucked)
    }

    @Test
    fun volumeRampSchedulerSurvivesCallbackExceptionsAndRunsSubsequentRamps() {
        val throwingLatch = CountDownLatch(1)
        PlayFiVolumeRampScheduler.scheduleRamp(
            startGain = 1f,
            targetGain = 0f,
            durationMs = 6,
            isStillValid = { true },
            onStep = {
                throwingLatch.countDown()
                throw IllegalStateException("Simulated dead AudioTrack during focus switch")
            },
            onComplete = { throw IllegalStateException("Simulated dead AudioTrack complete") },
        )
        assertTrue(throwingLatch.await(2, TimeUnit.SECONDS))

        val completed = AtomicBoolean(false)
        val okLatch = CountDownLatch(1)
        PlayFiVolumeRampScheduler.scheduleRamp(
            startGain = 0f,
            targetGain = 1f,
            durationMs = 6,
            isStillValid = { true },
            onStep = { },
            onComplete = {
                completed.set(true)
                okLatch.countDown()
            },
        )
        assertTrue(okLatch.await(2, TimeUnit.SECONDS))
        assertTrue(completed.get())
    }
}
