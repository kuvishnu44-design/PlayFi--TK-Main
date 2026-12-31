package com.example

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.PlaybackDirection
import com.example.model.RepeatMode
import com.example.model.SampleMediaCatalog
import com.example.service.PauseReason
import com.example.service.PlayFiPlaybackController
import com.example.service.PlayFiPlaybackService
import com.example.ui.PlayFiViewModel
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
class BackgroundPlaybackServiceTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app)
    }

    @Test
    fun manifestDeclaresMediaPlaybackForegroundServiceAndPermissions() {
        val pm = app.packageManager
        val pkgInfo = pm.getPackageInfo(
            app.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES,
        )
        val perms = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(android.Manifest.permission.FOREGROUND_SERVICE in perms)
        assertTrue(android.Manifest.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK in perms)
        assertTrue(android.Manifest.permission.POST_NOTIFICATIONS in perms)
        assertTrue(android.Manifest.permission.WAKE_LOCK in perms)

        val service = pkgInfo.services?.firstOrNull {
            it.name == PlayFiPlaybackService::class.java.name
        }
        assertNotNull("PlayFiPlaybackService must be registered in manifest", service)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            service!!.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        assertEquals(
            "stopWithTask must be false so Recent Apps clearing does not kill active playback",
            0,
            service.flags and ServiceInfo.FLAG_STOP_WITH_TASK,
        )
    }

    @Test
    fun playbackStateSurvivesActivityRecreationAndViewModelReconnect() {
        val track = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val vm1 = PlayFiViewModel(app)
        vm1.openMedia(track)
        vm1.seekTo(74)
        vm1.setPlaybackSpeed(1.25f)

        // Simulate Activity recreation -> new ViewModel reconnects to live singleton playback state
        val vm2 = PlayFiViewModel(app)
        assertEquals(track.id, vm2.uiState.value.currentAudioId)
        assertEquals(74, vm2.uiState.value.positionSeconds)
        assertEquals(1.25f, vm2.uiState.value.playbackSpeed, 0.001f)
        assertTrue(vm2.uiState.value.isPlaying)
    }

    @Test
    fun serviceBuildsMediaStyleNotificationSurvivesTaskRemovalAndStopsCleanly() {
        val track = SampleMediaCatalog.items.first { it.id == "aud_golden_horizon" }
        val nextTrack = SampleMediaCatalog.items.first { it.id == "aud_forest_whispers" }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 12, requestService = false)

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        val shadowService = shadowOf(service)

        // Foreground notification posted with artwork, title, artist, theme color, no duplicate subtext, and 4 modern actions
        val fgNotif = shadowService.lastForegroundNotification
        assertNotNull("Service must post foreground MediaStyle notification while playing", fgNotif)
        assertEquals(track.title, fgNotif.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals(track.artistOrChannel, fgNotif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertNull(
            "SubText must be null to avoid duplicating the PlayFi app name in notification header",
            fgNotif.extras.getCharSequence(Notification.EXTRA_SUB_TEXT),
        )
        assertEquals(
            androidx.core.content.ContextCompat.getColor(app, R.color.playfi_notif_bg),
            fgNotif.color,
        )
        assertTrue(fgNotif.extras.getBoolean(Notification.EXTRA_COLORIZED, false))
        assertEquals(R.drawable.ic_notif_playfi, fgNotif.smallIcon.resId)
        assertEquals(4, fgNotif.actions.size)
        assertEquals("Previous", fgNotif.actions[0].title.toString())
        assertEquals(R.drawable.ic_notif_previous, fgNotif.actions[0].getIcon().resId)
        assertEquals("Pause", fgNotif.actions[1].title.toString())
        assertEquals(R.drawable.ic_notif_pause, fgNotif.actions[1].getIcon().resId)
        assertEquals("Next", fgNotif.actions[2].title.toString())
        assertEquals(R.drawable.ic_notif_next, fgNotif.actions[2].getIcon().resId)
        assertEquals("Close", fgNotif.actions[3].title.toString())
        assertEquals(R.drawable.ic_notif_close, fgNotif.actions[3].getIcon().resId)

        // Pause & Resume via notification actions toggle playback and update action icon
        service.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PAUSE),
            0,
            2,
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val pausedNotif = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
        assertNotNull(pausedNotif)
        assertEquals("Play", pausedNotif.actions[1].title.toString())
        assertEquals(R.drawable.ic_notif_play, pausedNotif.actions[1].getIcon().resId)

        service.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PLAY),
            0,
            3,
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals("Pause", shadowService.lastForegroundNotification.actions[1].title.toString())

        // Clearing Recent Apps must NOT stop active playback
        service.onTaskRemoved(Intent(Intent.ACTION_MAIN))
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertFalse(shadowService.isStoppedBySelf)

        // Switching track updates notification title automatically
        PlayFiPlaybackController.playMedia(nextTrack, startPositionSeconds = 0, requestService = false)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(
            nextTrack.title,
            shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
        )

        // Headphone/USB disconnection (ACTION_AUDIO_BECOMING_NOISY) keeps playback playing and routes to built-in speaker
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(
            com.example.audio.AudioOutputRoute.INBUILT_SPEAKER,
            PlayFiPlaybackController.activeOutputRoute.value,
        )

        // Explicit Stop removes notification & stops service
        service.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_STOP),
            0,
            4,
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertTrue(shadowService.isStoppedBySelf)
        assertNull(shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID))

        controller.destroy()
    }

    @Test
    fun previousNextFollowExactQueueOrderWhenShuffleOffAndRespectShuffledOrderWhenShuffleOn() {
        val audios = SampleMediaCatalog.items.filter { it.type == com.example.model.MediaType.AUDIO }
        val customQueue = listOf(audios[2], audios[0], audios[3]) // Deliberate non-catalog subset & order
        val customQueueIds = customQueue.map { it.id }

        val vm = PlayFiViewModel(app)
        PlayFiPlaybackController.updateCatalog(customQueue)
        PlayFiPlaybackController.setQueue(customQueueIds)
        PlayFiPlaybackController.playMedia(customQueue[1], startPositionSeconds = 42, requestService = false)
        assertFalse(PlayFiPlaybackController.state.value.shuffleEnabled)

        assertEquals(RepeatMode.OFF, PlayFiPlaybackController.state.value.repeatMode)

        // Shuffle OFF: Previous moves strictly index - 1 EVEN when positionSeconds > 4
        vm.previousTrack()
        assertEquals(customQueue[0].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(customQueueIds, PlayFiPlaybackController.state.value.queueIds)

        // First track wraps smoothly around to last track when Previous is pressed
        vm.seekTo(18)
        vm.previousTrack()
        assertEquals(customQueue[2].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(0, PlayFiPlaybackController.state.value.positionSeconds)
        assertEquals(customQueueIds, PlayFiPlaybackController.state.value.queueIds)

        // Next wraps smoothly around from last track back to first track
        vm.nextTrack()
        assertEquals(customQueue[0].id, PlayFiPlaybackController.state.value.currentAudioId)
        vm.nextTrack()
        assertEquals(customQueue[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        vm.nextTrack()
        assertEquals(customQueue[2].id, PlayFiPlaybackController.state.value.currentAudioId)
        vm.seekTo(25)
        vm.nextTrack() // Wraps cleanly from index 2 to index 0
        assertEquals(customQueue[0].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(0, PlayFiPlaybackController.state.value.positionSeconds)
        assertEquals(customQueueIds, PlayFiPlaybackController.state.value.queueIds)

        vm.previousTrack() // 0 -> 2
        assertEquals(customQueue[2].id, PlayFiPlaybackController.state.value.currentAudioId)
        vm.previousTrack() // 2 -> 1
        assertEquals(customQueue[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        vm.previousTrack() // 1 -> 0
        assertEquals(customQueue[0].id, PlayFiPlaybackController.state.value.currentAudioId)

        // Notification controls stay strictly synchronized with the same queue order when Shuffle OFF
        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        service.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_NEXT),
            0,
            2,
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(customQueue[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(
            customQueue[1].title,
            shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
        )

        service.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PREVIOUS),
            0,
            3,
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(customQueue[0].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(
            customQueue[0].title,
            shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
        )
        assertEquals(customQueueIds, PlayFiPlaybackController.state.value.queueIds)

        // Shuffle ON: builds a single shuffled order anchored at current track;
        // Next and Previous traverse that exact shuffled order deterministically without re-randomizing
        vm.toggleShuffle()
        val shuffledOrder = PlayFiPlaybackController.state.value.shuffledQueueIds
        assertTrue(PlayFiPlaybackController.state.value.shuffleEnabled)
        assertEquals(customQueueIds.toSet(), shuffledOrder.toSet())
        assertEquals(customQueueIds.size, shuffledOrder.size)
        assertEquals(customQueue[0].id, shuffledOrder[0])

        vm.nextTrack()
        assertEquals(shuffledOrder[1], PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(shuffledOrder, PlayFiPlaybackController.state.value.shuffledQueueIds)
        vm.nextTrack()
        assertEquals(shuffledOrder[2], PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(shuffledOrder, PlayFiPlaybackController.state.value.shuffledQueueIds)
        vm.previousTrack()
        assertEquals(shuffledOrder[1], PlayFiPlaybackController.state.value.currentAudioId)
        vm.previousTrack()
        assertEquals(shuffledOrder[0], PlayFiPlaybackController.state.value.currentAudioId)

        // Turning Shuffle OFF clears shuffled order and restores exact original playlist order
        vm.toggleShuffle()
        assertFalse(PlayFiPlaybackController.state.value.shuffleEnabled)
        assertTrue(PlayFiPlaybackController.state.value.shuffledQueueIds.isEmpty())
        assertEquals(customQueueIds, PlayFiPlaybackController.state.value.queueIds)
        vm.nextTrack()
        assertEquals(customQueue[1].id, PlayFiPlaybackController.state.value.currentAudioId)

        // Empty queue must NEVER replace itself with all catalog audio files
        PlayFiPlaybackController.setQueue(emptyList())
        vm.nextTrack()
        vm.previousTrack()
        assertTrue(PlayFiPlaybackController.state.value.queueIds.isEmpty())
        assertEquals(customQueue[1].id, PlayFiPlaybackController.state.value.currentAudioId)

        controller.destroy()
    }

    @Test
    fun continuousPlaybackAdvancesThroughPlaylistAndStopsOnlyAtEndWhenRepeatOff() {
        val audios = SampleMediaCatalog.items.filter { it.type == com.example.model.MediaType.AUDIO }
        val playlist = listOf(audios[0], audios[1], audios[2])
        val playlistIds = playlist.map { it.id }

        val vm = PlayFiViewModel(app)
        PlayFiPlaybackController.updateCatalog(playlist)
        PlayFiPlaybackController.setQueue(playlistIds)
        while (PlayFiPlaybackController.state.value.repeatMode != com.example.model.RepeatMode.OFF) {
            vm.cycleRepeatMode()
        }

        PlayFiPlaybackController.playMedia(playlist[0], startPositionSeconds = 0, requestService = false)
        assertEquals(playlist[0].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Track 0 ends -> automatically plays Track 1
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals(playlist[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(0, PlayFiPlaybackController.state.value.positionSeconds)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Track 1 ends -> automatically plays Track 2
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals(playlist[2].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(0, PlayFiPlaybackController.state.value.positionSeconds)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Track 2 (end of playlist) ends -> stops playback cleanly
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals(playlist[2].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(playlist[2].durationSeconds, PlayFiPlaybackController.state.value.positionSeconds)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertEquals(PauseReason.STOPPED, PlayFiPlaybackController.state.value.pauseReason)
    }

    @Test
    fun repeatOneRestartsCurrentTrackAndCycleRepeatNeverEntersRepeatAll() {
        val audios = SampleMediaCatalog.items.filter { it.type == com.example.model.MediaType.AUDIO }
        val playlist = listOf(audios[0], audios[1], audios[2])
        val playlistIds = playlist.map { it.id }

        val vm = PlayFiViewModel(app)
        PlayFiPlaybackController.updateCatalog(playlist)
        PlayFiPlaybackController.setQueue(playlistIds)

        assertEquals(RepeatMode.OFF, PlayFiPlaybackController.state.value.repeatMode)
        vm.cycleRepeatMode()
        assertEquals(RepeatMode.ONE, PlayFiPlaybackController.state.value.repeatMode)

        // RepeatMode.ONE restarts current track from 0 and stays playing
        PlayFiPlaybackController.playMedia(playlist[2], startPositionSeconds = 10, requestService = false)
        PlayFiPlaybackController.seekTo(35)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals(playlist[2].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(0, PlayFiPlaybackController.state.value.positionSeconds)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Cycling again disables repeat without ever enabling RepeatMode.ALL;
        // starting at playlist[2] completes the forward cycle (2 -> 0 -> 1) and stops cleanly on playlist[1].
        vm.cycleRepeatMode()
        assertEquals(RepeatMode.OFF, PlayFiPlaybackController.state.value.repeatMode)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals(playlist[0].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals(playlist[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals(playlist[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertEquals(PauseReason.STOPPED, PlayFiPlaybackController.state.value.pauseReason)
    }

    @Test
    fun openingAudioWithPlaylistQueueOverridesStaleOrder() {
        val audios = SampleMediaCatalog.items.filter { it.type == com.example.model.MediaType.AUDIO }
        val staleOrder = listOf(audios[3].id, audios[0].id, audios[2].id, audios[1].id)
        val playlistOrder = listOf(audios[1].id, audios[2].id, audios[0].id)

        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(audios)
        PlayFiPlaybackController.setQueue(staleOrder)

        // Open track from playlist -> queue adopts exact playlist order
        vm.openMediaWithQueue(audios[1], playlistOrder)
        assertEquals(playlistOrder, PlayFiPlaybackController.state.value.queueIds)
        assertEquals(audios[1].id, PlayFiPlaybackController.state.value.currentAudioId)

        // Next and Previous follow playlistOrder, NOT staleOrder
        vm.nextTrack()
        assertEquals(audios[2].id, PlayFiPlaybackController.state.value.currentAudioId)
        vm.nextTrack()
        assertEquals(audios[0].id, PlayFiPlaybackController.state.value.currentAudioId)
        vm.previousTrack()
        assertEquals(audios[2].id, PlayFiPlaybackController.state.value.currentAudioId)
    }

    @Test
    fun continuousPlaybackFollowsShuffledOrderWhenShuffleEnabled() {
        val audios = SampleMediaCatalog.items.filter { it.type == com.example.model.MediaType.AUDIO }
        val playlist = audios.take(5)
        val playlistIds = playlist.map { it.id }

        val vm = PlayFiViewModel(app)
        PlayFiPlaybackController.updateCatalog(playlist)
        PlayFiPlaybackController.setQueue(playlistIds)
        while (PlayFiPlaybackController.state.value.repeatMode != com.example.model.RepeatMode.OFF) {
            vm.cycleRepeatMode()
        }

        PlayFiPlaybackController.playMedia(playlist[0], startPositionSeconds = 0, requestService = false)
        vm.toggleShuffle()
        val shuffledOrder = PlayFiPlaybackController.state.value.shuffledQueueIds
        assertEquals(playlistIds.toSet(), shuffledOrder.toSet())
        assertEquals(playlist[0].id, shuffledOrder[0])

        // Advance naturally through the entire shuffled playlist
        for (i in 1 until shuffledOrder.size) {
            PlayFiPlaybackController.handleAudioTrackCompleted()
            assertEquals(shuffledOrder[i], PlayFiPlaybackController.state.value.currentAudioId)
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        }

        // After the last track in the shuffled order finishes, playback stops
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals(shuffledOrder.last(), PlayFiPlaybackController.state.value.currentAudioId)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
    }

    @Test
    fun singlePreviousClickActivatesContinuousReversePlaybackAndNextRestoresContinuousForwardPlayback() {
        val template = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val songs = (1..7).map { n ->
            MediaItem(
                id = "song_$n",
                title = "Song $n",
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
        val songIds = songs.map { it.id }

        val vm = PlayFiViewModel(app)
        PlayFiPlaybackController.updateCatalog(songs)
        PlayFiPlaybackController.setQueue(songIds)
        while (PlayFiPlaybackController.state.value.repeatMode != RepeatMode.OFF) {
            vm.cycleRepeatMode()
        }

        // Start on Song 5 in default forward mode
        PlayFiPlaybackController.playMedia(songs[4], startPositionSeconds = 0, requestService = false)
        assertEquals("song_5", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(PlaybackDirection.FORWARD, PlayFiPlaybackController.state.value.playbackDirection)

        // Click Previous ONCE -> plays Song 4 and activates continuous reverse playback
        vm.previousTrack()
        assertEquals("song_4", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(PlaybackDirection.REVERSE, PlayFiPlaybackController.state.value.playbackDirection)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Finishes naturally with NO additional clicks -> Song 3 -> Song 2 -> Song 1 -> stops at start
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals("song_3", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(PlaybackDirection.REVERSE, PlayFiPlaybackController.state.value.playbackDirection)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals("song_2", PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals("song_1", PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Song 1 finishes -> wraps around to Song 7 -> Song 6 -> stops after completing full cycle (5 -> 4 -> 3 -> 2 -> 1 -> 7 -> 6)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals("song_7", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(PlaybackDirection.REVERSE, PlayFiPlaybackController.state.value.playbackDirection)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals("song_6", PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals("song_6", PlayFiPlaybackController.state.value.currentAudioId)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertEquals(PauseReason.STOPPED, PlayFiPlaybackController.state.value.pauseReason)

        // Start on Song 5, click Next ONCE -> plays Song 6 and completes full forward cycle (5 -> 6 -> 7 -> 1 -> 2 -> 3 -> 4)
        PlayFiPlaybackController.playMedia(songs[4], startPositionSeconds = 0, requestService = false)
        vm.nextTrack()
        assertEquals("song_6", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(PlaybackDirection.FORWARD, PlayFiPlaybackController.state.value.playbackDirection)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals("song_7", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(PlaybackDirection.FORWARD, PlayFiPlaybackController.state.value.playbackDirection)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        for (wrapped in 1..4) {
            PlayFiPlaybackController.handleAudioTrackCompleted()
            assertEquals("song_$wrapped", PlayFiPlaybackController.state.value.currentAudioId)
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        }

        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertEquals("song_4", PlayFiPlaybackController.state.value.currentAudioId)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertEquals(PauseReason.STOPPED, PlayFiPlaybackController.state.value.pauseReason)
    }

    @Test
    fun videoContinuousReverseAndForwardPlaybackFollowsPreviousAndNextClicks() {
        val videos = SampleMediaCatalog.items.filter { it.type == MediaType.VIDEO }
        assertTrue(videos.size >= 3)
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)

        vm.openMedia(videos[2])
        assertEquals(videos[2].id, vm.uiState.value.activeVideoOverlayId)

        // Single Previous click activates reverse video playback
        vm.previousVideo()
        assertEquals(videos[1].id, vm.uiState.value.activeVideoOverlayId)
        vm.onVideoCompleted()
        assertEquals(videos[0].id, vm.uiState.value.activeVideoOverlayId)

        // Single Next click switches back to forward video playback
        vm.nextVideo()
        assertEquals(videos[1].id, vm.uiState.value.activeVideoOverlayId)
        vm.onVideoCompleted()
        assertEquals(videos[2].id, vm.uiState.value.activeVideoOverlayId)
    }

    @Test
    fun notificationAndMediaSessionSyncAcrossSongChangesSeekProgressAndAutoAdvance() {
        val audios = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }
        val songA = audios[0]
        val songB = audios[1]
        val songC = audios[2]
        val queue = listOf(songA.id, songB.id, songC.id)

        PlayFiPlaybackController.ensureInitialized(app, listOf(songA, songB, songC))
        PlayFiPlaybackController.setQueue(queue)
        PlayFiPlaybackController.playMedia(songA, startPositionSeconds = 0, requestService = false)

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val mainLooper = shadowOf(android.os.Looper.getMainLooper())
        mainLooper.idle()

        // 1. Initial track metadata, PlaybackState, progress & Pause action
        val metaA = service.getMediaSessionMetadataForTesting()
        val stateA = service.getMediaSessionPlaybackStateForTesting()
        val notifA = shadowOf(service).lastForegroundNotification
        assertNotNull(metaA)
        assertNotNull(stateA)
        assertEquals(songA.id, metaA!!.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID))
        assertEquals(songA.title, metaA.getString(android.media.MediaMetadata.METADATA_KEY_TITLE))
        assertEquals(songA.artistOrChannel, metaA.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST))
        assertEquals(songA.durationSeconds.toLong() * 1000L, metaA.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION))
        assertEquals(android.media.session.PlaybackState.STATE_PLAYING, stateA!!.state)
        assertEquals(0L, stateA.position)
        assertEquals(1.0f, stateA.playbackSpeed, 0.001f)
        assertEquals(0, notifA.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(songA.durationSeconds, notifA.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals("Pause", notifA.actions[1].title.toString())

        // 2. Seeking updates both MediaSession PlaybackState and notification progress bar
        PlayFiPlaybackController.seekTo(42)
        mainLooper.idle()
        val stateASeek = service.getMediaSessionPlaybackStateForTesting()!!
        val notifASeek = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
        assertEquals(42_000L, stateASeek.position)
        assertEquals(42, notifASeek.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(songA.durationSeconds, notifASeek.extras.getInt(Notification.EXTRA_PROGRESS_MAX))

        // 3. Consecutive song change starting at 0s immediately resets metadata, PlaybackState & progress
        PlayFiPlaybackController.playMedia(songB, startPositionSeconds = 0, requestService = false)
        mainLooper.idle()
        val metaB = service.getMediaSessionMetadataForTesting()!!
        val stateB = service.getMediaSessionPlaybackStateForTesting()!!
        val notifB = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
        assertEquals(songB.id, metaB.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID))
        assertEquals(songB.title, metaB.getString(android.media.MediaMetadata.METADATA_KEY_TITLE))
        assertEquals(songB.artistOrChannel, metaB.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST))
        assertEquals(songB.durationSeconds.toLong() * 1000L, metaB.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION))
        assertEquals(0L, stateB.position)
        assertEquals(0, notifB.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(songB.durationSeconds, notifB.extras.getInt(Notification.EXTRA_PROGRESS_MAX))

        // 4. Switching directly from Song B (at 0s) to Song C (at 0s) STILL republishes fresh PlaybackState
        val stateBRef = stateB
        service.mediaSessionCallbackForTesting!!.onSkipToNext()
        mainLooper.idle()
        val metaC = service.getMediaSessionMetadataForTesting()!!
        val stateC = service.getMediaSessionPlaybackStateForTesting()!!
        val notifC = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
        assertEquals(songC.id, metaC.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID))
        assertEquals(songC.title, metaC.getString(android.media.MediaMetadata.METADATA_KEY_TITLE))
        assertTrue("PlaybackState must be republished on song change even when both tracks start at 0s", stateC !== stateBRef)
        assertEquals(0L, stateC.position)
        assertEquals(0, notifC.extras.getInt(Notification.EXTRA_PROGRESS))

        // 5. MediaSession Pause / Play callbacks immediately sync speed & notification action icon
        service.mediaSessionCallbackForTesting!!.onSeekTo(15_000L)
        mainLooper.idle()
        service.mediaSessionCallbackForTesting!!.onPause()
        mainLooper.idle()
        val pausedState = service.getMediaSessionPlaybackStateForTesting()!!
        val pausedNotif = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
        assertEquals(android.media.session.PlaybackState.STATE_PAUSED, pausedState.state)
        assertEquals(0f, pausedState.playbackSpeed, 0.001f)
        assertEquals(15_000L, pausedState.position)
        assertEquals(15, pausedNotif.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals("Play", pausedNotif.actions[1].title.toString())
        assertEquals(R.drawable.ic_notif_play, pausedNotif.actions[1].getIcon().resId)

        service.mediaSessionCallbackForTesting!!.onPlay()
        mainLooper.idle()
        val resumedState = service.getMediaSessionPlaybackStateForTesting()!!
        val resumedNotif = shadowOf(service).lastForegroundNotification
        assertEquals(android.media.session.PlaybackState.STATE_PLAYING, resumedState.state)
        assertEquals(1.0f, resumedState.playbackSpeed, 0.001f)
        assertEquals("Pause", resumedNotif.actions[1].title.toString())
        assertEquals(R.drawable.ic_notif_pause, resumedNotif.actions[1].getIcon().resId)

        // 6. Auto-advance from Song B -> Song C resets progress cleanly to 0
        PlayFiPlaybackController.playMedia(songB, startPositionSeconds = 25, requestService = false)
        mainLooper.idle()
        assertEquals(25_000L, service.getMediaSessionPlaybackStateForTesting()!!.position)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        mainLooper.idle()
        assertEquals(songC.id, service.getMediaSessionMetadataForTesting()!!.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID))
        assertEquals(0L, service.getMediaSessionPlaybackStateForTesting()!!.position)
        assertEquals(0, shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID).extras.getInt(Notification.EXTRA_PROGRESS))

        controller.destroy()
    }

    @Test
    fun switchingSongsNeverLeaksPreviousSongArtworkIntoNotificationOrMetadata() {
        val bmpA = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.RGB_565)
        bmpA.eraseColor(android.graphics.Color.RED)
        val uriA = "content://media/external/audio/media/901"
        val uriB = "content://media/external/audio/media/902"
        com.example.ui.components.MediaThumbnailCache.put("$uriA@256x256", bmpA)

        val trackA = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }.copy(
            id = "art_track_a",
            title = "Track A",
            storageUri = uriA,
            thumbnailRes = R.drawable.ic_playfi_mark,
        )
        val trackB = trackA.copy(
            id = "art_track_b",
            title = "Track B",
            storageUri = uriB,
            thumbnailRes = R.drawable.ic_playfi_mark,
        )

        PlayFiPlaybackController.ensureInitialized(app, listOf(trackA, trackB))
        PlayFiPlaybackController.playMedia(trackA, startPositionSeconds = 0, requestService = false)

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        // Track A uses its exact cached artwork
        val metaAArt = service.getMediaSessionMetadataForTesting()!!
            .getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART)
        assertEquals(bmpA, metaAArt)

        // Switching to Track B immediately drops Track A's bitmap (must NOT leak Track A's art!)
        PlayFiPlaybackController.playMedia(trackB, startPositionSeconds = 0, requestService = false)
        val metaBArt = service.getMediaSessionMetadataForTesting()!!
            .getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART)
        assertTrue("Track B must never display Track A's stale artwork", metaBArt !== bmpA)

        controller.destroy()
        com.example.ui.components.MediaThumbnailCache.clear()
    }

    @Test
    fun togglePlayPauseFromPausedStartsPlaybackServiceAndEnablesForegroundNotification() {
        val track = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 10, requestService = false)
        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
        assertFalse(PlayFiPlaybackController.isServiceRunning)

        // Clear any previously started service intents in Robolectric shadow
        shadowOf(app).clearStartedServices()

        PlayFiPlaybackController.togglePlayPause()
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        val startedIntent = shadowOf(app).nextStartedService
        assertNotNull(
            "Resuming audio via togglePlayPause must start PlayFiPlaybackService for foreground notification",
            startedIntent,
        )
        assertEquals(PlayFiPlaybackService::class.java.name, startedIntent.component?.className)
        assertEquals(PlayFiPlaybackService.ACTION_SYNC, startedIntent.action)
    }

    @Test
    fun playlistBoundaryKeepsServiceNotificationAndSessionAliveUntilExplicitStop() {
        val songs = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }.take(2)
        val queue = songs.map { it.id }
        PlayFiPlaybackController.ensureInitialized(app, songs)
        PlayFiPlaybackController.playMedia(
            item = songs[0],
            startPositionSeconds = 0,
            queueIdsOverride = queue,
            requestService = false,
        )

        val controller = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = controller.get()
        val shadowService = shadowOf(service)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        shadowOf(android.os.Looper.getMainLooper()).idle()

        // Complete song 1 -> advances to song 2
        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(songs[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Complete song 2 -> playlist boundary (must NOT stopSelf or cancel notification or destroy MediaSession)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val atBoundary = PlayFiPlaybackController.state.value
        assertFalse(atBoundary.isPlaying)
        assertTrue(atBoundary.isSessionStopped)
        assertTrue(atBoundary.stoppedAtBoundary)
        assertTrue(atBoundary.hasLiveSession)
        assertEquals(PauseReason.STOPPED, atBoundary.pauseReason)
        assertFalse("Service must not call stopSelf() on playlist completion", shadowService.isStoppedBySelf)
        assertTrue("MediaSession must remain active at playlist boundary", service.isMediaSessionValidAndActiveForTesting())
        assertEquals(
            android.media.session.PlaybackState.STATE_STOPPED,
            service.getMediaSessionPlaybackStateForTesting()?.state,
        )
        val boundaryNotification = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
        assertNotNull("Notification must remain visible at playlist boundary", boundaryNotification)
        assertEquals(0, boundaryNotification.flags and android.app.Notification.FLAG_ONGOING_EVENT)

        // Pressing Play after boundary replays cleanly from 00:00 and clears stoppedAtBoundary
        service.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_PLAY),
            0,
            2,
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val restarted = PlayFiPlaybackController.state.value
        assertTrue(restarted.isPlaying)
        assertFalse(restarted.isSessionStopped)
        assertFalse(restarted.stoppedAtBoundary)
        assertEquals(0L, restarted.positionMs)

        // Explicit user Stop must clear stoppedAtBoundary, cancel notification, release session, and call stopSelf()
        service.onStartCommand(
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_STOP),
            0,
            3,
        )
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val stopped = PlayFiPlaybackController.state.value
        assertTrue(stopped.isSessionStopped)
        assertFalse(stopped.stoppedAtBoundary)
        assertFalse(stopped.hasLiveSession)
        assertTrue("Explicit ACTION_STOP must call stopSelf()", shadowService.isStoppedBySelf)
        assertFalse(service.isMediaSessionValidAndActiveForTesting())
        assertNull(shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID))

        controller.destroy()
    }
}
