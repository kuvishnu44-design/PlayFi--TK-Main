package com.example

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import com.example.audio.PlayFiVideoAudioSync
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.RepeatMode
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.service.PlayFiPlaybackService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationProgressSyncRegressionTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    private fun testSongs(): List<MediaItem> {
        val template = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        return listOf(
            template.copy(
                id = "sync_song_a",
                title = "Song A",
                artistOrChannel = "Artist A",
                duration = "03:00",
                durationSeconds = 180,
                storageUri = null,
            ),
            template.copy(
                id = "sync_song_b",
                title = "Song B",
                artistOrChannel = "Artist B",
                duration = "04:10",
                durationSeconds = 250,
                storageUri = null,
            ),
            template.copy(
                id = "sync_song_c",
                title = "Song C",
                artistOrChannel = "Artist C",
                duration = "02:15",
                durationSeconds = 135,
                storageUri = null,
            ),
        )
    }

    @Test
    fun songChangeResetsProgressDurationAndPlayPauseWithZeroCarryover() {
        val songs = testSongs()
        val songA = songs[0]
        val songB = songs[1]
        PlayFiPlaybackController.ensureInitialized(app, songs)
        PlayFiPlaybackController.setQueue(songs.map { it.id })
        PlayFiPlaybackController.playMedia(songA, startPositionSeconds = 0, requestService = false)

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val mainLooper = shadowOf(Looper.getMainLooper())
        mainLooper.idle()

        // Advance Song A to 01:12
        PlayFiPlaybackController.seekToMs(72_000L)
        mainLooper.idle()
        assertEquals(72_000L, service.getMediaSessionPlaybackStateForTesting()!!.position)
        assertEquals(72, shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(180, shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getInt(Notification.EXTRA_PROGRESS_MAX))

        // Pause Song A, then skip to Song B -> progress resets to 00:00, duration updates to 04:10,
        // and play/pause matches Song B's actual playing state.
        service.mediaSessionCallbackForTesting!!.onPause()
        mainLooper.idle()
        assertEquals(PlaybackState.STATE_PAUSED, service.getMediaSessionPlaybackStateForTesting()!!.state)
        assertEquals("Play", shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).actions[1].title.toString())

        service.mediaSessionCallbackForTesting!!.onSkipToNext()
        mainLooper.idle()

        val metaB = service.getMediaSessionMetadataForTesting()!!
        val stateB = service.getMediaSessionPlaybackStateForTesting()!!
        val notifB = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
        assertEquals(songB.id, metaB.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))
        assertEquals(songB.title, metaB.getString(MediaMetadata.METADATA_KEY_TITLE))
        assertEquals(songB.durationSeconds * 1000L, metaB.getLong(MediaMetadata.METADATA_KEY_DURATION))
        assertEquals(PlaybackState.STATE_PLAYING, stateB.state)
        assertEquals(0L, stateB.position)
        assertEquals(1.0f, stateB.playbackSpeed, 0.001f)
        assertEquals(0, notifB.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(songB.durationSeconds, notifB.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals("Pause", notifB.actions[1].title.toString())

        controller.destroy()
    }

    @Test
    fun manualNotificationSeekTo0130SyncsEngineSessionAndNotificationBothPlayingAndPaused() {
        val songs = testSongs()
        val songA = songs[0]
        PlayFiPlaybackController.ensureInitialized(app, songs)
        PlayFiPlaybackController.setQueue(songs.map { it.id })
        PlayFiPlaybackController.playMedia(songA, startPositionSeconds = 0, requestService = false)

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val mainLooper = shadowOf(Looper.getMainLooper())
        mainLooper.idle()

        // Manual seek to 01:30 (90_000 ms) while playing
        service.mediaSessionCallbackForTesting!!.onSeekTo(90_000L)
        mainLooper.idle()
        assertEquals(90_000L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(90, PlayFiPlaybackController.state.value.positionSeconds)
        assertEquals(90_000L, service.getMediaSessionPlaybackStateForTesting()!!.position)
        assertEquals(90, shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getInt(Notification.EXTRA_PROGRESS))

        // Pause and seek backward to 00:45 (45_000 ms) -> stays paused at 00:45
        service.mediaSessionCallbackForTesting!!.onPause()
        mainLooper.idle()
        service.mediaSessionCallbackForTesting!!.onSeekTo(45_000L)
        mainLooper.idle()
        val pausedState = service.getMediaSessionPlaybackStateForTesting()!!
        assertEquals(PlaybackState.STATE_PAUSED, pausedState.state)
        assertEquals(0f, pausedState.playbackSpeed, 0.001f)
        assertEquals(45_000L, pausedState.position)
        assertEquals(45_000L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(45, shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getInt(Notification.EXTRA_PROGRESS))

        // Resume continues accurately from 00:45
        service.mediaSessionCallbackForTesting!!.onPlay()
        mainLooper.idle()
        val resumedState = service.getMediaSessionPlaybackStateForTesting()!!
        assertEquals(PlaybackState.STATE_PLAYING, resumedState.state)
        assertEquals(45_000L, resumedState.position)
        assertEquals(1.0f, resumedState.playbackSpeed, 0.001f)

        // Seeking beyond duration clamps cleanly to track duration
        service.mediaSessionCallbackForTesting!!.onSeekTo(999_000L)
        mainLooper.idle()
        assertEquals(songA.durationSeconds * 1000L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(songA.durationSeconds * 1000L, service.getMediaSessionPlaybackStateForTesting()!!.position)
        assertEquals(songA.durationSeconds, shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getInt(Notification.EXTRA_PROGRESS))

        controller.destroy()
    }

    @Test
    fun playbackStateReanchorsOnRealStartAndDriftWithoutSteadyStateBinderSpam() {
        val template = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val track = template.copy(
            id = "drift_track",
            title = "Drift Test",
            duration = "03:00",
            durationSeconds = 180,
            storageUri = null,
        )
        PlayFiPlaybackController.ensureInitialized(app, listOf(track))
        PlayFiPlaybackController.setQueue(listOf(track.id))
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 0, requestService = false)

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        try {
            val service = controller.get()
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val mainLooper = shadowOf(Looper.getMainLooper())
            mainLooper.idle()

            val initialState = service.getMediaSessionPlaybackStateForTesting()!!
            assertEquals(0L, initialState.position)

            // Simulate real decoder prefill delay (200 ms) followed by onPlaybackStarted(0L):
            // PlaybackState MUST re-anchor back to 0L instead of staying ahead.
            ShadowSystemClock.advanceBy(Duration.ofMillis(200))
            PlayFiPlaybackController.handleRealPlayerPlaybackStarted(track.id, null, 0L)
            mainLooper.idle()
            val anchoredState = service.getMediaSessionPlaybackStateForTesting()!!
            assertNotSame(initialState, anchoredState)
            assertEquals(0L, anchoredState.position)

            // Steady in-sync state (within 1000 ms drift tolerance) must NOT unnecessarily
            // republish PlaybackState via Binder IPC.
            ShadowSystemClock.advanceBy(Duration.ofMillis(150))
            service.onStartCommand(
                Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
                0,
                2,
            )
            assertSame(anchoredState, service.getMediaSessionPlaybackStateForTesting()!!)

            // Simulate large drift (2.5 s stalled behind extrapolated MediaSession clock) while
            // actual engine position is still 0 ms.
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
            service.onStartCommand(
                Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
                0,
                3,
            )
            val resynced = service.getMediaSessionPlaybackStateForTesting()!!
            assertNotSame("Drift >= 1000 ms must re-anchor MediaSession PlaybackState", anchoredState, resynced)
            assertEquals(0L, resynced.position)
            assertEquals(0, shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getInt(Notification.EXTRA_PROGRESS))
        } finally {
            controller.destroy()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun autoAdvanceRepeatOnePreviousNextAndScreenOffTrackChangeStaySynchronized() {
        val songs = testSongs()
        PlayFiPlaybackController.ensureInitialized(app, songs)
        PlayFiPlaybackController.setQueue(songs.map { it.id })
        PlayFiPlaybackController.playMedia(songs[0], startPositionSeconds = 0, requestService = false)

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        try {
            val service = controller.get()
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val mainLooper = shadowOf(Looper.getMainLooper())
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            shadowOf(pm).setIsInteractive(false)
            mainLooper.idle()

            // Move Song A forward, then auto-advance to Song B with screen OFF -> must still reset to 00:00
            PlayFiPlaybackController.seekToMs(95_000L)
            mainLooper.idle()
            PlayFiPlaybackController.handleAudioTrackCompleted()
            mainLooper.idle()
            assertEquals(songs[1].id, service.getMediaSessionMetadataForTesting()!!.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))
            assertEquals(songs[1].durationSeconds * 1000L, service.getMediaSessionMetadataForTesting()!!.getLong(MediaMetadata.METADATA_KEY_DURATION))
            assertEquals(0L, service.getMediaSessionPlaybackStateForTesting()!!.position)
            assertEquals(0, shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getInt(Notification.EXTRA_PROGRESS))
            assertEquals(songs[1].durationSeconds, shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getInt(Notification.EXTRA_PROGRESS_MAX))

            // Repeat ONE restarts Song B cleanly at 00:00
            PlayFiPlaybackController.cycleRepeatMode()
            assertEquals(RepeatMode.ONE, PlayFiPlaybackController.state.value.repeatMode)
            PlayFiPlaybackController.seekToMs(120_000L)
            mainLooper.idle()
            PlayFiPlaybackController.handleAudioTrackCompleted()
            mainLooper.idle()
            assertEquals(songs[1].id, service.getMediaSessionMetadataForTesting()!!.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))
            assertEquals(0L, service.getMediaSessionPlaybackStateForTesting()!!.position)
            assertEquals(0, shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getInt(Notification.EXTRA_PROGRESS))

            // Previous returns to Song A at 00:00
            service.mediaSessionCallbackForTesting!!.onSkipToPrevious()
            mainLooper.idle()
            assertEquals(songs[0].id, service.getMediaSessionMetadataForTesting()!!.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))
            assertEquals(0L, service.getMediaSessionPlaybackStateForTesting()!!.position)
            assertEquals(songs[0].durationSeconds, shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getInt(Notification.EXTRA_PROGRESS_MAX))

            // Turn repeat OFF, jump to songs[2], complete full cycle (2 -> 0 -> 1) -> stops cleanly on songs[1]
            PlayFiPlaybackController.cycleRepeatMode()
            assertEquals(RepeatMode.OFF, PlayFiPlaybackController.state.value.repeatMode)
            PlayFiPlaybackController.playMedia(songs[2], startPositionSeconds = 0, requestService = false)
            mainLooper.idle()
            PlayFiPlaybackController.handleAudioTrackCompleted()
            mainLooper.idle()
            assertEquals(songs[0].id, PlayFiPlaybackController.state.value.currentAudioId)
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)
            PlayFiPlaybackController.handleAudioTrackCompleted()
            mainLooper.idle()
            assertEquals(songs[1].id, PlayFiPlaybackController.state.value.currentAudioId)
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)
            PlayFiPlaybackController.handleAudioTrackCompleted()
            mainLooper.idle()
            assertEquals(songs[1].id, PlayFiPlaybackController.state.value.currentAudioId)
            assertFalse(PlayFiPlaybackController.state.value.isPlaying)
            assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
            assertEquals(PlaybackState.STATE_STOPPED, service.getMediaSessionPlaybackStateForTesting()!!.state)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun musicSeekTrimSkipsFramesFromPreviousSyncPointToExactTarget() {
        // Simulates seeking to 01:30 (90_000_000 us) when MediaExtractor.SEEK_TO_PREVIOUS_SYNC
        // lands at 01:26.5 (86_500_000 us). Trimming skips exact frames so audio lands at 01:30.
        val sr = 48_000
        val skip = PlayFiVideoAudioSync.computeTrimSkipFrames(
            bufferPtsUs = 86_500_000L,
            frameCount = 200_000,
            sampleRate = sr,
            trimBeforeUs = 90_000_000L,
        )
        assertEquals((3.5 * sr).toInt(), skip)
    }
}
