package com.example

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.session.MediaSession
import android.os.Looper
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.SampleMediaCatalog
import com.example.service.PauseReason
import com.example.service.PlayFiMediaActionReceiver
import com.example.service.PlayFiMediaSessionHost
import com.example.service.PlayFiPlaybackController
import com.example.service.PlayFiPlaybackService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class NotificationIdleRecoveryTest {

    private lateinit var app: Application
    private lateinit var nm: NotificationManager

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @Test
    fun manifestRegistersNonExportedMediaActionReceiverAndAllActionsUseBroadcastPendingIntents() {
        val pkgInfo = app.packageManager.getPackageInfo(
            app.packageName,
            PackageManager.GET_RECEIVERS,
        )
        val receiver = pkgInfo.receivers?.firstOrNull {
            it.name == PlayFiMediaActionReceiver::class.java.name
        }
        assertNotNull("PlayFiMediaActionReceiver must be declared in AndroidManifest.xml", receiver)
        assertFalse("PlayFiMediaActionReceiver should not be exported", receiver!!.exported)

        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 5, requestService = false)

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val notif = shadowOf(service).lastForegroundNotification
        assertNotNull(notif)
        assertEquals(4, notif.actions.size)
        for (action in notif.actions) {
            val shadowPi = shadowOf(action.actionIntent)
            assertTrue(
                "Notification action '${action.title}' must use Broadcast PendingIntent (never getService)",
                shadowPi.isBroadcastIntent,
            )
            assertEquals(PlayFiMediaActionReceiver::class.java.name, shadowPi.savedIntent.component?.className)
        }
        val deleteShadowPi = shadowOf(notif.deleteIntent)
        assertTrue("Notification deleteIntent must use Broadcast PendingIntent", deleteShadowPi.isBroadcastIntent)
        assertEquals(PlayFiPlaybackService.ACTION_STOP, deleteShadowPi.savedIntent.action)

        controller.destroy()
    }

    @Test
    fun idleServiceDestructionKeepsMediaSessionAliveAndControlsRecoverPlayback() {
        val audios = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }.take(3)
        PlayFiPlaybackController.ensureInitialized(app, audios)
        PlayFiPlaybackController.setQueue(audios.map { it.id })
        PlayFiPlaybackController.playMedia(
            item = audios[0],
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 33_400L,
        )

        val s1Controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val s1 = s1Controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val tokenBeforeIdle = s1.getMediaSessionTokenForTesting()
        assertNotNull(tokenBeforeIdle)
        assertTrue(s1.isMediaSessionValidAndActiveForTesting())

        // User pauses, then Android destroys the idle paused service (process remains alive)
        val receiver = PlayFiMediaActionReceiver()
        receiver.onReceive(app, Intent(app, PlayFiMediaActionReceiver::class.java).setAction(PlayFiPlaybackService.ACTION_PAUSE))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertFalse(PlayFiPlaybackController.state.value.isSessionStopped)

        s1Controller.destroy()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(PlayFiPlaybackController.isServiceRunning)

        // MediaSession token MUST remain valid & active while session is not explicitly stopped
        assertTrue("MediaSession must stay active after idle service destruction", PlayFiMediaSessionHost.isActive)
        assertEquals(tokenBeforeIdle, PlayFiMediaSessionHost.sessionToken)

        // SystemUI Media Carousel taps Play via MediaSession callback after long idle
        // (Robolectric SDK 36 does not back MediaController.transportControls with a live Binder service,
        // so invoke the host's registered MediaSession.Callback directly, matching other Robolectric tests.)
        val hostCallback = PlayFiMediaSessionHost.sessionCallbackForTesting
        assertNotNull("PlayFiMediaSessionHost must retain an active MediaSession.Callback", hostCallback)
        hostCallback!!.onPlay()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(33_400L, PlayFiPlaybackController.state.value.positionMs)

        // Next & Previous via MediaSession work seamlessly even without a bound Service
        hostCallback.onSkipToNext()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(audios[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        hostCallback.onSkipToPrevious()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(audios[0].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Recreated Service S2 reuses the exact same MediaSession token
        val s2Controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val s2 = s2Controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(tokenBeforeIdle, s2.getMediaSessionTokenForTesting())

        // Explicit Stop releases MediaSession & clears notification
        receiver.onReceive(app, Intent(app, PlayFiMediaActionReceiver::class.java).setAction(PlayFiPlaybackService.ACTION_STOP))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertFalse(PlayFiMediaSessionHost.isActive)
        assertNull(shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID))

        s2Controller.destroy()
    }

    @Test
    fun processDeathRecoveryViaReceiverHandlesPlayNextPreviousPauseAndClose() {
        val audios = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }.take(3)
        PlayFiPlaybackController.ensureInitialized(app, audios)
        PlayFiPlaybackController.setQueue(audios.map { it.id })
        PlayFiPlaybackController.playMedia(
            item = audios[1],
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 52_000L,
        )
        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
        PlayFiPlaybackController.persistSession(synchronous = true, flushToDisk = true)

        // Simulate complete process death while keeping persisted SharedPreferences
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = false)
        assertFalse(PlayFiPlaybackController.isInitialized)
        assertFalse(PlayFiPlaybackController.isServiceRunning)

        val receiver = PlayFiMediaActionReceiver()
        shadowOf(app).clearStartedServices()

        // Tapping Play on stale notification after process death restores track & requests service start
        receiver.onReceive(app, Intent(app, PlayFiMediaActionReceiver::class.java).setAction(PlayFiPlaybackService.ACTION_PLAY))
        val startedForPlay = shadowOf(app).nextStartedService
        assertNotNull("ACTION_PLAY must start PlayFiPlaybackService", startedForPlay)
        assertEquals(PlayFiPlaybackService.ACTION_PLAY, startedForPlay.action)

        val s1Controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            startedForPlay,
        ).create().startCommand(0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(audios[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(52_000L, PlayFiPlaybackController.state.value.positionMs)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Next via receiver
        receiver.onReceive(app, Intent(app, PlayFiMediaActionReceiver::class.java).setAction(PlayFiPlaybackService.ACTION_NEXT))
        val startedForNext = shadowOf(app).nextStartedService
        assertEquals(PlayFiPlaybackService.ACTION_NEXT, startedForNext.action)
        s1Controller.get().onStartCommand(startedForNext, 0, 2)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(audios[2].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Previous via receiver
        receiver.onReceive(app, Intent(app, PlayFiMediaActionReceiver::class.java).setAction(PlayFiPlaybackService.ACTION_PREVIOUS))
        val startedForPrev = shadowOf(app).nextStartedService
        assertEquals(PlayFiPlaybackService.ACTION_PREVIOUS, startedForPrev.action)
        s1Controller.get().onStartCommand(startedForPrev, 0, 3)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(audios[1].id, PlayFiPlaybackController.state.value.currentAudioId)

        // Pause via receiver updates state and notification directly
        receiver.onReceive(app, Intent(app, PlayFiMediaActionReceiver::class.java).setAction(PlayFiPlaybackService.ACTION_PAUSE))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertFalse(PlayFiPlaybackController.state.value.isSessionStopped)
        val pausedNotif = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
        assertNotNull(pausedNotif)
        assertEquals("Play", pausedNotif.actions[1].title.toString())

        // Close via receiver works even after service was already destroyed (orphaned notification)
        s1Controller.destroy()
        assertFalse(PlayFiPlaybackController.isServiceRunning)
        receiver.onReceive(app, Intent(app, PlayFiMediaActionReceiver::class.java).setAction(PlayFiPlaybackService.ACTION_STOP))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertNull("Orphaned notification must be dismissed on Close", shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID))
    }

    @Test
    fun stopAndCloseSessionDismissesOrphanedNotificationWhenServiceIsNotRunning() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, listOf(track))
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 10, requestService = false)
        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID))

        controller.destroy()
        assertFalse(PlayFiPlaybackController.isServiceRunning)

        PlayFiPlaybackController.stopAndCloseSession()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertFalse(PlayFiMediaSessionHost.isActive)
        assertNull(shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID))
    }

    @Test
    fun overlappingServiceDestructionDoesNotClearNewServiceRunningFlag() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, listOf(track))
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 0, requestService = false)

        val s1Controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val s2Controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 2)

        assertTrue(PlayFiPlaybackController.isServiceRunning)
        // Old S1 finishes destroying AFTER S2 already took over
        s1Controller.destroy()
        assertTrue("Destroying stale S1 must not clear S2's isServiceRunning flag", PlayFiPlaybackController.isServiceRunning)

        // Closing S2 clears it normally
        PlayFiPlaybackController.stopAndCloseSession()
        s2Controller.destroy()
        assertFalse(PlayFiPlaybackController.isServiceRunning)
    }

    @Test
    fun largePlaylistPersistenceCentersWindowAroundCurrentTrackForNextAndPrevious() {
        val template = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val songs = (0 until 220).map { i ->
            MediaItem(
                id = "large_song_$i",
                title = "Large Song $i",
                date = template.date,
                fileSize = template.fileSize,
                sizeBytesMb = template.sizeBytesMb,
                format = template.format,
                duration = "03:00",
                durationSeconds = 180,
                type = MediaType.AUDIO,
                thumbnailRes = template.thumbnailRes,
            )
        }
        PlayFiPlaybackController.ensureInitialized(app, songs)
        PlayFiPlaybackController.setQueue(songs.map { it.id })
        PlayFiPlaybackController.playMedia(songs[180], startPositionSeconds = 19, requestService = false)
        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
        PlayFiPlaybackController.persistSession(synchronous = true, flushToDisk = true)

        // Simulate complete process death (zero catalog passed to ensureInitialized)
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = false)
        PlayFiPlaybackController.ensureInitialized(app)

        assertEquals("large_song_180", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(19_000L, PlayFiPlaybackController.state.value.positionMs)

        PlayFiPlaybackController.nextTrack(notifyService = false)
        assertEquals("large_song_181", PlayFiPlaybackController.state.value.currentAudioId)

        PlayFiPlaybackController.previousTrack(notifyService = false)
        assertEquals("large_song_180", PlayFiPlaybackController.state.value.currentAudioId)

        PlayFiPlaybackController.previousTrack(notifyService = false)
        assertEquals("large_song_179", PlayFiPlaybackController.state.value.currentAudioId)
    }

    @Test
    fun mediaButtonBroadcastEventsWorkThroughReceiver() {
        val audios = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }.take(2)
        PlayFiPlaybackController.ensureInitialized(app, audios)
        PlayFiPlaybackController.setQueue(audios.map { it.id })
        PlayFiPlaybackController.playMedia(audios[0], startPositionSeconds = 0, requestService = false)

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        shadowOf(Looper.getMainLooper()).idle()

        val receiver = PlayFiMediaActionReceiver()
        fun sendKey(keyCode: Int) {
            val intent = Intent(app, PlayFiMediaActionReceiver::class.java).apply {
                action = Intent.ACTION_MEDIA_BUTTON
                putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            }
            receiver.onReceive(app, intent)
            val started = shadowOf(app).nextStartedService
            if (started != null) {
                service.onStartCommand(started, 0, 10)
            }
            shadowOf(Looper.getMainLooper()).idle()
        }

        sendKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)

        sendKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        sendKey(KeyEvent.KEYCODE_MEDIA_NEXT)
        assertEquals(audios[1].id, PlayFiPlaybackController.state.value.currentAudioId)

        sendKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        assertEquals(audios[0].id, PlayFiPlaybackController.state.value.currentAudioId)

        sendKey(KeyEvent.KEYCODE_MEDIA_STOP)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertNull(shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID))

        controller.destroy()
    }
}
