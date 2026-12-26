package com.example

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.PlayFiSessionAudioFx
import com.example.model.MediaType
import com.example.model.SampleMediaCatalog
import com.example.service.PauseReason
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies video seek sequence isolation, PlayFiSessionAudioFx async IPC safety,
 * background app-switching stability, audio focus resilience, and MediaStore observer deferral.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioPlaybackLifecycleStabilityTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app)
    }

    @Test
    fun scenario5_videoPositionTicksDoNotTriggerSpuriousSeekRequestsWhileExplicitSeeksDo() {
        val video = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)
        vm.openMedia(video)

        val seqAfterOpen = PlayFiPlaybackController.state.value.seekRequestSeq

        // Periodic player position echoes must NEVER increment seekRequestSeq
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(1_200L, persist = false)
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(2_400L, persist = false)
        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(3_800L, persist = true)
        assertEquals(seqAfterOpen, PlayFiPlaybackController.state.value.seekRequestSeq)
        assertEquals(3_800L, PlayFiPlaybackController.state.value.positionMs)

        // Explicit user seek / skipBy MUST increment seekRequestSeq
        PlayFiPlaybackController.seekToMs(15_500L)
        assertEquals(seqAfterOpen + 1L, PlayFiPlaybackController.state.value.seekRequestSeq)
        assertEquals(15_500L, PlayFiPlaybackController.state.value.positionMs)

        PlayFiPlaybackController.skipBy(10)
        assertEquals(seqAfterOpen + 2L, PlayFiPlaybackController.state.value.seekRequestSeq)
        assertEquals(25_500L, PlayFiPlaybackController.state.value.positionMs)
    }

    @Test
    fun scenario5_sessionAudioFxHandlesRapidVideoConfigMutationsAndReleaseSafely() {
        val fx = PlayFiSessionAudioFx()
        val mp = MediaPlayer()
        var cfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)
        fx.attach(mp, cfg, ducked = false, initialTransportScale = 1f)

        for (i in 0 until 25) {
            cfg = cfg.copy(
                sub = cfg.sub.copy(
                    enabled = true,
                    volumeDb = (i % 24).toFloat(),
                    monoSubEnabled = i % 2 == 0,
                ),
                equalizer = cfg.equalizer.copy(
                    enabled = true,
                    bandsDb = List(10) { band -> ((i + band) % 12).toFloat() },
                ),
            )
            fx.applyConfig(cfg)
            fx.setDucking(i % 2 == 0)
            fx.setTransportScale(0.95f)
        }
        fx.release()
        mp.release()
    }

    @Test
    fun scenario6_backgroundAudioAppSwitchingAndStorageObserverDeferralRemainStable() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)
        vm.openMedia(track)
        PlayFiPlaybackController.seekToMs(42_500L)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Switching to other apps while audio plays keeps audio alive and does not steal CPU with foreground refreshes
        vm.onAppBackgrounded(isInPip = false, isConfigChange = false)
        vm.onAppPaused()
        assertTrue("Background audio must stay playing across app switching", PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(42_500L, PlayFiPlaybackController.state.value.positionMs)

        // Transient notification duck & transient focus loss while another app plays notifications/calls
        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isDucked)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.AUDIO_FOCUS_TRANSIENT, PlayFiPlaybackController.state.value.pauseReason)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertFalse(PlayFiPlaybackController.state.value.isDucked)
        assertEquals(PauseReason.NONE, PlayFiPlaybackController.state.value.pauseReason)

        // Verify synchronous persistence flushes latest millisecond timestamp cleanly
        PlayFiPlaybackController.seekToMs(71_250L)
        PlayFiPlaybackController.persistSession(synchronous = true)
        val prefs = app.getSharedPreferences("playfi_playback_session", Context.MODE_PRIVATE)
        assertEquals(71_250L, prefs.getLong("position_ms", -1L))

        // Return to foreground cleanly without dropping active audio
        vm.onAppForegrounded()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(track.id, PlayFiPlaybackController.state.value.currentAudioId)
    }
}
