package com.example

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.session.PlaybackState
import android.os.Looper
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
class PlaylistBoundarySequentialPlaybackTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    private fun create50Songs(): List<MediaItem> {
        val template = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        return (1..50).map { index ->
            MediaItem(
                id = "song_$index",
                title = "Song $index",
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
    }

    @Test
    fun scenario1_forwardPlayback50SongsAdvances1To50AndStopsWithoutLooping() {
        val songs = create50Songs()
        val songIds = songs.map { it.id }

        val vm = PlayFiViewModel(app)
        PlayFiPlaybackController.updateCatalog(songs)
        PlayFiPlaybackController.setQueue(songIds)

        // Start playing Song 1 (index 0)
        PlayFiPlaybackController.playMedia(songs[0], startPositionSeconds = 0, requestService = false)

        val serviceController = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = serviceController.get()
        val shadowService = shadowOf(service)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("song_1", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(PlaybackDirection.FORWARD, PlayFiPlaybackController.state.value.playbackDirection)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(vm.uiState.value.isPlaying)
        assertTrue(service.isMediaSessionValidAndActiveForTesting())

        // Complete songs 1 -> 2 -> 3 ... -> 50 sequentially
        for (songNum in 2..50) {
            PlayFiPlaybackController.handleAudioTrackCompleted()
            assertEquals("song_$songNum", PlayFiPlaybackController.state.value.currentAudioId)
            assertEquals(PlaybackDirection.FORWARD, PlayFiPlaybackController.state.value.playbackDirection)
            assertTrue(
                "Playback must continue when Song $songNum starts (must NOT stop prematurely at index ${songNum - 1})",
                PlayFiPlaybackController.state.value.isPlaying,
            )
            assertFalse(PlayFiPlaybackController.state.value.isSessionStopped)
        }
        shadowOf(Looper.getMainLooper()).idle()

        // Confirm Song 50 (index 49) is actively playing before completion
        assertEquals("song_50", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals("song_50", vm.uiState.value.currentAudioId)
        assertTrue(vm.uiState.value.isPlaying)
        assertNotNull(shadowService.lastForegroundNotification)

        // Song 50 finishes -> playback MUST STOP completely (do not wrap to song_1)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(Looper.getMainLooper()).idle()

        val finalSnap = PlayFiPlaybackController.state.value
        assertEquals("song_50", finalSnap.currentAudioId)
        assertEquals(PlaybackDirection.FORWARD, finalSnap.playbackDirection)
        assertFalse(finalSnap.isPlaying)
        assertTrue(finalSnap.isSessionStopped)
        assertEquals(PauseReason.STOPPED, finalSnap.pauseReason)
        assertEquals(180, finalSnap.positionSeconds)

        // Player UI, MediaSession, and notification reflect STOPPED state
        assertFalse(vm.uiState.value.isPlaying)
        assertEquals("song_50", vm.uiState.value.currentAudioId)
        assertEquals(PlaybackState.STATE_STOPPED, service.getMediaSessionPlaybackStateForTesting()?.state)
        assertFalse(service.isMediaSessionValidAndActiveForTesting())
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNull(shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID))
        assertTrue(shadowService.isStoppedBySelf)

        // Player does not automatically restart after boundary stop (even on focus gain or another completion signal)
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertEquals("song_50", PlayFiPlaybackController.state.value.currentAudioId)

        serviceController.destroy()
    }

    @Test
    fun scenario2_reversePlayback50DownTo1AndStopsWithoutLoopingOrReversing() {
        val songs = create50Songs()
        val songIds = songs.map { it.id }

        val vm = PlayFiViewModel(app)
        PlayFiPlaybackController.updateCatalog(songs)
        PlayFiPlaybackController.setQueue(songIds)

        // Start playing Song 50 (index 49), then activate reverse playback via Previous (-> Song 49)
        // or starting in REVERSE directly -> verify both paths!
        PlayFiPlaybackController.playMedia(
            item = songs[49],
            startPositionSeconds = 0,
            requestService = false,
            playbackDirectionOverride = PlaybackDirection.REVERSE,
        )

        val serviceController = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = serviceController.get()
        val shadowService = shadowOf(service)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("song_50", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(PlaybackDirection.REVERSE, PlayFiPlaybackController.state.value.playbackDirection)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Automatically play 49, 48, 47 ... down to Song 1
        for (songNum in 49 downTo 1) {
            PlayFiPlaybackController.handleAudioTrackCompleted()
            assertEquals("song_$songNum", PlayFiPlaybackController.state.value.currentAudioId)
            assertEquals(PlaybackDirection.REVERSE, PlayFiPlaybackController.state.value.playbackDirection)
            assertTrue(
                "Playback must continue when Song $songNum starts in reverse (must NOT stop prematurely)",
                PlayFiPlaybackController.state.value.isPlaying,
            )
            assertFalse(PlayFiPlaybackController.state.value.isSessionStopped)
        }
        shadowOf(Looper.getMainLooper()).idle()

        // Confirm Song 1 (index 0) is actively playing before completion
        assertEquals("song_1", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals("song_1", vm.uiState.value.currentAudioId)
        assertTrue(vm.uiState.value.isPlaying)

        // Song 1 finishes -> MUST STOP completely (do NOT wrap to song_50 or reverse to song_2)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(Looper.getMainLooper()).idle()

        val finalSnap = PlayFiPlaybackController.state.value
        assertEquals("song_1", finalSnap.currentAudioId)
        assertEquals(PlaybackDirection.REVERSE, finalSnap.playbackDirection)
        assertFalse(finalSnap.isPlaying)
        assertTrue(finalSnap.isSessionStopped)
        assertEquals(PauseReason.STOPPED, finalSnap.pauseReason)
        assertEquals(180, finalSnap.positionSeconds)

        // Player UI, MediaSession, and notification reflect STOPPED state
        assertFalse(vm.uiState.value.isPlaying)
        assertEquals("song_1", vm.uiState.value.currentAudioId)
        assertEquals(PlaybackState.STATE_STOPPED, service.getMediaSessionPlaybackStateForTesting()?.state)
        assertFalse(service.isMediaSessionValidAndActiveForTesting())
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNull(shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID))
        assertTrue(shadowService.isStoppedBySelf)

        // Player does not automatically restart after boundary stop
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertEquals("song_1", PlayFiPlaybackController.state.value.currentAudioId)

        serviceController.destroy()
    }

    @Test
    fun legacyPersistedRepeatAllIsDisabledAndManualBoundaryClicksDoNotWrap() {
        val songs = create50Songs()
        val songIds = songs.map { it.id }

        // Simulate an upgraded install that had RepeatMode.ALL persisted in SharedPreferences
        app.getSharedPreferences("playfi_playback_session", Context.MODE_PRIVATE)
            .edit()
            .putString("repeat_mode", RepeatMode.ALL.name)
            .commit()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = false)
        PlayFiPlaybackController.ensureInitialized(app, songs)
        assertEquals(RepeatMode.OFF, PlayFiPlaybackController.state.value.repeatMode)

        val vm = PlayFiViewModel(app)
        PlayFiPlaybackController.updateCatalog(songs)
        PlayFiPlaybackController.setQueue(songIds)

        // Cycle repeat mode repeatedly -> RepeatMode.ALL is never reachable
        repeat(4) {
            vm.cycleRepeatMode()
            assertFalse(PlayFiPlaybackController.state.value.repeatMode == RepeatMode.ALL)
            assertFalse(vm.uiState.value.repeatMode == RepeatMode.ALL)
        }
        assertEquals(RepeatMode.OFF, PlayFiPlaybackController.state.value.repeatMode)

        // Manual Next at Song 50 stays at Song 50 (never wraps to Song 1)
        PlayFiPlaybackController.playMedia(songs[49], startPositionSeconds = 12, requestService = false)
        vm.nextTrack()
        assertEquals("song_50", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(0, PlayFiPlaybackController.state.value.positionSeconds)

        // After stopping at Song 50, manual Next stays stopped on Song 50 without restarting/wrapping
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        vm.nextTrack()
        assertEquals("song_50", PlayFiPlaybackController.state.value.currentAudioId)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)

        // Manual Previous at Song 1 stays at Song 1 (never wraps to Song 50)
        PlayFiPlaybackController.playMedia(songs[0], startPositionSeconds = 15, requestService = false)
        vm.previousTrack()
        assertEquals("song_1", PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(0, PlayFiPlaybackController.state.value.positionSeconds)

        // Completing Song 1 in reverse stops cleanly on Song 1, and manual Previous stays stopped
        PlayFiPlaybackController.handleAudioTrackCompleted()
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        vm.previousTrack()
        assertEquals("song_1", PlayFiPlaybackController.state.value.currentAudioId)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
    }

    @Test
    fun videoBoundaryStopsCleanlyWithoutWrappingInForwardAndReverse() {
        val videos = SampleMediaCatalog.items.filter { it.type == MediaType.VIDEO }
        assertTrue(videos.size >= 3)
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)

        // Forward: start at last video -> onVideoCompleted() stops cleanly without wrapping to first video
        vm.openMedia(videos.last())
        assertTrue(vm.uiState.value.isPlaying)
        vm.nextVideo() // manual Next at boundary stays on last video
        assertEquals(videos.last().id, vm.uiState.value.activeVideoOverlayId)
        vm.onVideoCompleted()
        assertEquals(videos.last().id, vm.uiState.value.activeVideoOverlayId)
        assertFalse(vm.uiState.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertEquals(PauseReason.STOPPED, PlayFiPlaybackController.state.value.pauseReason)

        // Reverse: move back to first video -> onVideoCompleted() stops cleanly without wrapping to last video
        vm.openMedia(videos[1])
        vm.previousVideo()
        assertEquals(videos[0].id, vm.uiState.value.activeVideoOverlayId)
        assertTrue(vm.uiState.value.isPlaying)
        vm.onVideoCompleted()
        assertEquals(videos[0].id, vm.uiState.value.activeVideoOverlayId)
        assertFalse(vm.uiState.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertEquals(PauseReason.STOPPED, PlayFiPlaybackController.state.value.pauseReason)
    }
}
