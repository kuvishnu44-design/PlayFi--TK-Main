package com.example

import android.app.Application
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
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
class PlaybackFocusAndResumeTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app)
    }

    @Test
    fun coldStartHydrationPreservesPersistedAudioIdQueueAndMillisecondPosition() {
        val audios = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }
        val target = audios[1]
        val queueIds = listOf(audios[2].id, target.id, audios[0].id)

        // Persist an active session with a non-zero millisecond position
        PlayFiPlaybackController.ensureInitialized(app, audios)
        PlayFiPlaybackController.setQueue(queueIds)
        PlayFiPlaybackController.playMedia(
            item = target,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 63_450L,
        )
        PlayFiPlaybackController.toggleShuffle()
        val expectedShuffled = PlayFiPlaybackController.state.value.shuffledQueueIds
        PlayFiPlaybackController.persistSession()

        // Simulate cold process restart where catalog is initially empty during MediaStore scan
        val prefs = app.getSharedPreferences("playfi_playback_session", Context.MODE_PRIVATE)
        val savedCopy = prefs.all.toMap()
        PlayFiPlaybackController.resetForTesting(app)
        val editor = prefs.edit()
        savedCopy.forEach { (k, v) ->
            when (v) {
                is String -> editor.putString(k, v)
                is Int -> editor.putInt(k, v)
                is Long -> editor.putLong(k, v)
                is Boolean -> editor.putBoolean(k, v)
                is Float -> editor.putFloat(k, v)
            }
        }
        editor.commit()

        PlayFiPlaybackController.ensureInitialized(app, emptyList())
        assertEquals(target.id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(63_450L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(63, PlayFiPlaybackController.state.value.positionSeconds)
        assertEquals(queueIds, PlayFiPlaybackController.state.value.queueIds)
        assertEquals(expectedShuffled, PlayFiPlaybackController.state.value.shuffledQueueIds)

        // Async catalog arrives later -> must NOT reset position or track
        PlayFiPlaybackController.updateCatalog(audios)
        assertEquals(target.id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(63_450L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(63, PlayFiPlaybackController.state.value.positionSeconds)
        assertEquals(queueIds, PlayFiPlaybackController.state.value.queueIds)
        assertEquals(expectedShuffled, PlayFiPlaybackController.state.value.shuffledQueueIds)
    }

    @Test
    fun transientDuckLowersVolumeWithoutPausingAndGainRestoresIt() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 25, requestService = false)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isDucked)
        assertEquals(PauseReason.NONE, PlayFiPlaybackController.state.value.pauseReason)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertFalse(PlayFiPlaybackController.state.value.isDucked)
    }

    @Test
    fun transientFocusLossPausesAtExactPositionAndAutoResumesOnGainWhileKeepingForegroundService() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val customFx: AudioFxConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).let {
            it.copy(equalizer = it.equalizer.copy(gainDb = 4.5f))
        }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.applyAudioFxConfig(customFx)
        PlayFiPlaybackController.playMedia(
            item = track,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 48_720L,
        )

        val serviceController = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = serviceController.get()
        val shadowService = shadowOf(service)
        shadowOf(Looper.getMainLooper()).idle()

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        shadowOf(Looper.getMainLooper()).idle()

        val pausedSnap = PlayFiPlaybackController.state.value
        assertFalse(pausedSnap.isPlaying)
        assertFalse(pausedSnap.isSessionStopped)
        assertEquals(PauseReason.AUDIO_FOCUS_TRANSIENT, pausedSnap.pauseReason)
        assertEquals(48_720L, pausedSnap.positionMs)
        assertTrue(PlayFiPlaybackController.isResumeOnFocusGainForTesting)
        assertFalse(shadowService.isStoppedBySelf)
        assertNotNull(shadowService.lastForegroundNotification)

        // Gain focus back -> auto-resumes from exact saved position and preserves AudioFX
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        shadowOf(Looper.getMainLooper()).idle()

        val resumedSnap = PlayFiPlaybackController.state.value
        assertTrue(resumedSnap.isPlaying)
        assertEquals(PauseReason.NONE, resumedSnap.pauseReason)
        assertEquals(48_720L, resumedSnap.positionMs)
        assertEquals(customFx, PlayFiPlaybackController.audioFxConfig.value)

        serviceController.destroy()
    }

    @Test
    fun permanentFocusLossNeverStopsPlayFiOrAutoResumesOnLaterGain() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(
            item = track,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 91_250L,
        )

        val serviceController = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = serviceController.get()
        val shadowService = shadowOf(service)
        shadowOf(Looper.getMainLooper()).idle()

        // External video app (e.g., YouTube) takes permanent audio focus
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        shadowOf(Looper.getMainLooper()).idle()

        val lostSnap = PlayFiPlaybackController.state.value
        assertFalse(lostSnap.isPlaying)
        assertFalse("Permanent focus loss must NOT stop PlayFi session", lostSnap.isSessionStopped)
        assertEquals(PauseReason.AUDIO_FOCUS_PERMANENT, lostSnap.pauseReason)
        assertEquals(91_250L, lostSnap.positionMs)
        assertFalse(PlayFiPlaybackController.isResumeOnFocusGainForTesting)
        assertFalse("Service must NOT terminate during external video playback", shadowService.isStoppedBySelf)

        // Sticky restart behavior keeps service recoverable when paused
        val stickyMode = service.onStartCommand(null, 0, 2)
        assertEquals(Service.START_STICKY, stickyMode)

        // Notification remains visible with Play button so user can resume cleanly
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
        assertNotNull(notif)
        assertEquals("Play", notif.actions[1].title.toString())

        // Later AUDIOFOCUS_GAIN must NOT force playback to auto-resume after permanent loss
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(91_250L, PlayFiPlaybackController.state.value.positionMs)

        // Manual Play resumes right at the preserved position (never restarting from 0)
        PlayFiPlaybackController.resumePlayback(notifyService = true, userInitiated = true)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(91_250L, PlayFiPlaybackController.state.value.positionMs)

        serviceController.destroy()
    }

    @Test
    fun transientLossUpgradedToPermanentLossDoesNotAutoResume() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 33, requestService = false)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(PauseReason.AUDIO_FOCUS_TRANSIENT, PlayFiPlaybackController.state.value.pauseReason)
        assertTrue(PlayFiPlaybackController.isResumeOnFocusGainForTesting)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(PauseReason.AUDIO_FOCUS_PERMANENT, PlayFiPlaybackController.state.value.pauseReason)
        assertFalse(PlayFiPlaybackController.isResumeOnFocusGainForTesting)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(33_000L, PlayFiPlaybackController.state.value.positionMs)
    }

    @Test
    fun userPauseAndBecomingNoisyNeverAutoResumeOnFocusGain() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 20, requestService = false)

        // User-initiated pause
        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
        assertEquals(PauseReason.USER_PAUSE, PlayFiPlaybackController.state.value.pauseReason)
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(20_000L, PlayFiPlaybackController.state.value.positionMs)

        // Headphone unplug (ACTION_AUDIO_BECOMING_NOISY)
        PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.BECOMING_NOISY)
        assertEquals(PauseReason.BECOMING_NOISY, PlayFiPlaybackController.state.value.pauseReason)
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(20_000L, PlayFiPlaybackController.state.value.positionMs)
    }

    @Test
    fun videoPlaybackResumesAcrossBackgroundingPipAndReopenAndRespectsExternalFocusLoss() {
        val videos = SampleMediaCatalog.items.filter { it.type == MediaType.VIDEO }
        val video = videos.first()
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)

        vm.openMedia(video)
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(54_800L, persist = true)
        assertTrue(vm.uiState.value.isPlaying)
        assertEquals(54_800L, PlayFiPlaybackController.state.value.positionMs)

        // Entering PiP or config change (rotation) must NOT pause video
        vm.onAppBackgrounded(isInPip = true, isConfigChange = false)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        vm.onAppBackgrounded(isInPip = false, isConfigChange = true)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Normal backgrounding pauses video with LIFECYCLE_BACKGROUND and saves exact ms
        vm.onAppBackgrounded(isInPip = false, isConfigChange = false)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.LIFECYCLE_BACKGROUND, PlayFiPlaybackController.state.value.pauseReason)
        assertEquals(54_800L, PlayFiPlaybackController.getSavedVideoResumePositionMs(video.id))

        // Returning to PlayFi with no external focus interruption resumes at exact ms
        vm.onAppForegrounded()
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(54_800L, PlayFiPlaybackController.state.value.positionMs)

        // Backgrounding + external YouTube AUDIOFOCUS_LOSS -> returning keeps video PAUSED at exact ms
        vm.onAppBackgrounded(isInPip = false, isConfigChange = false)
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(PauseReason.AUDIO_FOCUS_PERMANENT, PlayFiPlaybackController.state.value.pauseReason)
        vm.onAppForegrounded()
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(54_800L, PlayFiPlaybackController.state.value.positionMs)

        // Closing and reopening video restores saved position (does NOT restart from 0)
        vm.closeVideoOverlay()
        assertEquals(54_800L, PlayFiPlaybackController.getSavedVideoResumePositionMs(video.id))
        vm.openMedia(video)
        assertEquals(54_800L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(54, vm.uiState.value.positionSeconds)

        // Minimizing to floating player and re-tapping same video expands without resetting position
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(72_300L, persist = true)
        vm.minimizeVideoToFloatingPlayer()
        assertTrue(vm.uiState.value.isVideoMinimizedInApp)
        vm.openMedia(video)
        assertFalse(vm.uiState.value.isVideoMinimizedInApp)
        assertEquals(72_300L, PlayFiPlaybackController.state.value.positionMs)

        // Skipping to next video clears finished video's resume position and starts next at 0
        if (videos.size > 1) {
            vm.nextVideo()
            assertEquals(0L, PlayFiPlaybackController.getSavedVideoResumePositionMs(video.id))
            assertEquals(videos[1].id, vm.uiState.value.activeVideoOverlayId)
        }
    }

    @Test
    fun subSecondVideoUpdatesDoNotSpamStateFlowAndSkipByUsesLiveMs() {
        val video = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)
        vm.openMedia(video)

        // Move to a whole second boundary first so state records 12_000 ms (12 s)
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(12_000L, persist = false)
        assertEquals(12_000L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(12, PlayFiPlaybackController.state.value.positionSeconds)

        // Sub-second ticks inside second 12 must NOT churn StateFlow positionMs
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(12_250L, persist = false)
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(12_500L, persist = false)
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(12_750L, persist = false)
        assertEquals(12_000L, PlayFiPlaybackController.state.value.positionMs)

        // skipBy(+10) must still use the live millisecond timestamp (12_750 + 10_000 = 22_750)
        PlayFiPlaybackController.skipBy(10)
        assertEquals(22_750L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(22, PlayFiPlaybackController.state.value.positionSeconds)

        // Explicit persist = true flushes exact sub-second position immediately
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(22_910L, persist = true)
        assertEquals(22_910L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(22_910L, PlayFiPlaybackController.getSavedVideoResumePositionMs(video.id))
    }

    @Test
    fun videoPlaybackDoesNotOverwritePersistedAudioPositionAndClosingRestoresAudio() {
        val audio = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val video = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)

        // Start audio at 82_400 ms and pause
        PlayFiPlaybackController.playMedia(
            item = audio,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 82_400L,
        )
        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)

        val prefs = app.getSharedPreferences("playfi_playback_session", Context.MODE_PRIVATE)
        assertEquals(82_400L, prefs.getLong("position_ms", -1L))

        // Open video, advance to 41_750 ms, persist session during active video overlay
        vm.openMedia(video)
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(41_750L, persist = false)
        PlayFiPlaybackController.persistSession(synchronous = true)

        // Persisted audio resume position must remain untouched at 82_400 ms
        assertEquals(82_400L, prefs.getLong("position_ms", -1L))
        assertEquals(82, prefs.getInt("position_seconds", -1))

        // Closing video saves exact live video position AND restores audio track + position
        vm.closeVideoOverlay()
        assertEquals(41_750L, PlayFiPlaybackController.getSavedVideoResumePositionMs(video.id))
        assertEquals(audio.id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(82_400L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(82, PlayFiPlaybackController.state.value.positionSeconds)
    }

    @Test
    fun incompleteCatalogPreservesPersistedExternalAudioIdAndPosition() {
        val audios = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }
        val externalId = "ext_sd_track_999"
        val prefs = app.getSharedPreferences("playfi_playback_session", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("current_audio_id", externalId)
            .putLong("position_ms", 115_300L)
            .putInt("position_seconds", 115)
            .commit()

        PlayFiPlaybackController.ensureInitialized(app, emptyList())
        // First scan returns only internal tracks — external SD track has not arrived yet
        PlayFiPlaybackController.updateCatalog(audios)

        assertEquals(externalId, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(115_300L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(115, PlayFiPlaybackController.state.value.positionSeconds)
    }

    @Test
    fun tappingSamePausedAudioTrackResumesWhileDifferentTrackStartsAtZero() {
        val audios = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }
        val first = audios[0]
        val second = audios[1]
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)

        PlayFiPlaybackController.playMedia(
            item = first,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 67_500L,
        )
        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)

        // Tapping the same paused audio track must resume from saved position
        vm.openMedia(first)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(first.id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(67_500L, PlayFiPlaybackController.state.value.positionMs)

        // Tapping a different audio track must start at 0
        vm.openMedia(second)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(second.id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(0L, PlayFiPlaybackController.state.value.positionMs)
    }

    @Test
    fun onAppPausedFlushesLiveAudioAndVideoPositionsSynchronously() {
        val audio = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val video = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        val prefs = app.getSharedPreferences("playfi_playback_session", Context.MODE_PRIVATE)
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)

        // Audio case
        PlayFiPlaybackController.playMedia(
            item = audio,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 53_200L,
        )
        vm.onAppPaused()
        assertEquals(53_200L, prefs.getLong("position_ms", -1L))

        // Video case (sub-second live video position not yet persisted)
        vm.openMedia(video)
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(29_640L, persist = false)
        vm.onAppPaused()
        assertEquals(29_640L, PlayFiPlaybackController.getSavedVideoResumePositionMs(video.id))
        assertEquals(53_200L, prefs.getLong("position_ms", -1L))
    }

    @Test
    fun explicitStopNeverAutoResumesOnAudioFocusGain() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(
            item = track,
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 44_100L,
        )

        PlayFiPlaybackController.stopAndCloseSession()
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isSessionStopped)
        assertEquals(PauseReason.STOPPED, PlayFiPlaybackController.state.value.pauseReason)
        assertFalse(PlayFiPlaybackController.isResumeOnFocusGainForTesting)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.STOPPED, PlayFiPlaybackController.state.value.pauseReason)
        assertEquals(44_100L, PlayFiPlaybackController.state.value.positionMs)
    }
}

