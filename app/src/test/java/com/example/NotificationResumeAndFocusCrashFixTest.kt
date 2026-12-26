package com.example

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.session.MediaSession
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxRepository
import com.example.audio.BuiltInPresets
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationResumeAndFocusCrashFixTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @Test
    fun scenario1_playFiAudioToOtherAudioAppThenStopThenNotificationPlayResumesCleanly() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(
            item = track,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 45_600L,
        )

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        val shadowService = shadowOf(service)
        shadowOf(Looper.getMainLooper()).idle()

        val initialToken = service.getMediaSessionTokenForTesting()
        assertNotNull(initialToken)
        assertTrue(service.isMediaSessionValidAndActiveForTesting())

        // External audio app takes permanent audio focus
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertFalse(PlayFiPlaybackController.state.value.isSessionStopped)
        assertEquals(PauseReason.AUDIO_FOCUS_PERMANENT, PlayFiPlaybackController.state.value.pauseReason)
        assertEquals(45_600L, PlayFiPlaybackController.state.value.positionMs)
        // MediaSession MUST remain valid and active on focus loss
        assertTrue(service.isMediaSessionValidAndActiveForTesting())
        assertEquals(initialToken, service.getMediaSessionTokenForTesting())

        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val pausedNotif = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
        assertNotNull(pausedNotif)
        assertEquals("Play", pausedNotif.actions[1].title.toString())
        assertEquals(
            initialToken,
            pausedNotif.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java),
        )

        // Other audio app stops and focus becomes available; PlayFi does NOT auto-resume on permanent loss
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)

        // User returns to PlayFi notification and presses Play
        service.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PLAY),
            0,
            2,
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.NONE, PlayFiPlaybackController.state.value.pauseReason)
        assertEquals(45_600L, PlayFiPlaybackController.state.value.positionMs)
        assertTrue(service.isMediaSessionValidAndActiveForTesting())
        assertEquals("Pause", shadowService.lastForegroundNotification.actions[1].title.toString())

        controller.destroy()
    }

    @Test
    fun scenario2_playFiVideoAndAudioToExternalVideoAppThenNotificationPlayResumesWithoutCrash() {
        val audio = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val video = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)

        // Start playback service via audio, then open PlayFi video
        PlayFiPlaybackController.playMedia(audio, startPositionSeconds = 10, requestService = false)
        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        vm.openMedia(video)
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(38_900L, persist = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(video.id, PlayFiPlaybackController.state.value.activeVideoOverlayId)

        // User leaves PlayFi to watch another video app -> backgrounded + permanent focus loss
        vm.onAppBackgrounded(isInPip = false, isConfigChange = false)
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.AUDIO_FOCUS_PERMANENT, PlayFiPlaybackController.state.value.pauseReason)
        assertEquals(38_900L, PlayFiPlaybackController.state.value.positionMs)
        assertTrue(service.isMediaSessionValidAndActiveForTesting())

        // Close other video app and press Play on PlayFi notification
        service.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PLAY),
            0,
            2,
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.NONE, PlayFiPlaybackController.state.value.pauseReason)
        assertEquals(video.id, PlayFiPlaybackController.state.value.activeVideoOverlayId)
        assertEquals(38_900L, PlayFiPlaybackController.state.value.positionMs)

        controller.destroy()
    }

    @Test
    fun scenario3_switchingBetweenMultipleMediaAppsAndFocusFailureStatesRemainStable() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(
            item = track,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 61_400L,
        )

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService::class.java.name)
                .setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        // App A ducks navigation prompt -> gain restores
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isDucked)
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertFalse(PlayFiPlaybackController.state.value.isDucked)

        // App B takes transient focus -> gain auto-resumes
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.AUDIO_FOCUS_TRANSIENT, PlayFiPlaybackController.state.value.pauseReason)
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // App C takes permanent focus -> notification Play denied cleanly during call (FAILED), then granted later
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.AUDIO_FOCUS_PERMANENT, PlayFiPlaybackController.state.value.pauseReason)

        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        shadowOf(am).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        service.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PLAY),
            0,
            2,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.AUDIO_FOCUS_PERMANENT, PlayFiPlaybackController.state.value.pauseReason)

        // Once focus can be granted again, notification Play resumes at exact preserved ms
        shadowOf(am).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        service.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PLAY),
            0,
            3,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(61_400L, PlayFiPlaybackController.state.value.positionMs)

        controller.destroy()
    }

    @Test
    fun scenario4_screenOffLockScreenNotificationAndMediaSessionCallbackPlayResumeCleanly() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(
            item = track,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 27_300L,
        )

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        // Simulate user pause / headset unplug while screen is off, then lock-screen MediaSession Play
        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.BECOMING_NOISY)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(service.isMediaSessionValidAndActiveForTesting())

        // Later AUDIOFOCUS_GAIN does NOT auto-resume after BECOMING_NOISY
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)

        // Lock-screen MediaSession.Callback.onPlay() resumes playback immediately
        val callback = service.mediaSessionCallbackForTesting
        assertNotNull(callback)
        callback!!.onPlay()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.NONE, PlayFiPlaybackController.state.value.pauseReason)
        assertEquals(27_300L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals("Pause", shadowOf(service).lastForegroundNotification.actions[1].title.toString())

        controller.destroy()
    }

    @Test
    fun scenario5_backgroundServiceRecreationAndProcessDeathRestoresTrackAndResumesOnNotificationPlay() {
        val audios = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }
        val customQueue = listOf(audios[0], audios[1], audios[2])
        val customFx = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).let {
            it.copy(equalizer = it.equalizer.copy(gainDb = 3.5f))
        }
        val fxRepo = AudioFxRepository(app)
        fxRepo.saveActiveDestination(AudioFxDestination.AUDIO)
        fxRepo.saveConfig(AudioFxDestination.AUDIO, customFx)

        PlayFiPlaybackController.ensureInitialized(app, customQueue)
        PlayFiPlaybackController.setQueue(customQueue.map { it.id })
        PlayFiPlaybackController.playMedia(
            item = audios[1],
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 78_500L,
        )
        // Other app took focus before Android reaped PlayFi's background process
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        PlayFiPlaybackController.persistSession(synchronous = true)

        // Simulate complete OS process death (keeping SharedPreferences intact, zero Activity/catalog)
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = false)
        assertFalse(PlayFiPlaybackController.isInitialized)
        assertEquals("", PlayFiPlaybackController.state.value.currentAudioId)

        // User taps Notification Play -> OS recreates PlayFiPlaybackService with ACTION_PLAY
        val recreatedController = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PLAY),
        ).create().startCommand(0, 1)
        val recreatedService = recreatedController.get()
        shadowOf(Looper.getMainLooper()).idle()

        val snapAfterPlay = PlayFiPlaybackController.state.value
        assertEquals(audios[1].id, snapAfterPlay.currentAudioId)
        assertEquals(audios[1].title, snapAfterPlay.activeMediaItem?.title)
        assertEquals(78_500L, snapAfterPlay.positionMs)
        assertFalse(snapAfterPlay.isSessionStopped)
        assertTrue(snapAfterPlay.isPlaying)
        assertEquals(customFx, PlayFiPlaybackController.audioFxConfig.value)
        assertTrue(recreatedService.isMediaSessionValidAndActiveForTesting())
        assertNotNull(shadowOf(recreatedService).lastForegroundNotification)
        assertEquals("Pause", shadowOf(recreatedService).lastForegroundNotification.actions[1].title.toString())

        // Notification Next and Previous ALSO work in recreated background service without Activity
        recreatedService.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_NEXT),
            0,
            2,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(audios[2].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        recreatedService.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PREVIOUS),
            0,
            3,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(audios[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        recreatedController.destroy()
    }

    @Test
    fun scenario6_rapidPlayPauseNextPreviousAndEmptySessionActionPlayNeverCrash() {
        val audios = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }

        // Edge case: ACTION_PLAY arrives when no media session exists at all -> promotes & stops safely, no crash
        val emptyController = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PLAY),
        ).create().startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowOf(emptyController.get()).isStoppedBySelf)
        emptyController.destroy()

        // Rapid Play/Pause/Toggle/Next/Previous + MediaSession.Callback stress test
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
        PlayFiPlaybackController.ensureInitialized(app, audios)
        PlayFiPlaybackController.setQueue(audios.map { it.id })
        PlayFiPlaybackController.playMedia(audios[0], startPositionSeconds = 15, requestService = false)

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        val callback = service.mediaSessionCallbackForTesting!!
        shadowOf(Looper.getMainLooper()).idle()

        for (i in 0 until 20) {
            service.onStartCommand(
                Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PAUSE),
                0,
                i * 4 + 2,
            )
            service.onStartCommand(
                Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PLAY),
                0,
                i * 4 + 3,
            )
            service.onStartCommand(
                Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_TOGGLE_PLAY_PAUSE),
                0,
                i * 4 + 4,
            )
            callback.onPlay()
            callback.onSkipToNext()
            callback.onPause()
            callback.onSkipToPrevious()
            callback.onPlay()
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertFalse(PlayFiPlaybackController.state.value.isSessionStopped)
        assertTrue(service.isMediaSessionValidAndActiveForTesting())
        assertFalse(shadowOf(service).isStoppedBySelf)

        // Calling callbacks after service destroy must be safely ignored without crashing
        controller.destroy()
        callback.onPlay()
        callback.onPause()
        callback.onStop()
    }
}
