package com.example

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxRepository
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.PlayFiPcmAudioPlayer
import com.example.model.MediaType
import com.example.model.SampleMediaCatalog
import com.example.service.PauseReason
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OutputDisconnectionRoutingTest {

    private lateinit var app: Application
    private lateinit var audioManager: AudioManager
    private lateinit var shadowAudioManager: ShadowAudioManager
    private val viewModelStore = ViewModelStore()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
        audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        shadowAudioManager = Shadow.extract(audioManager)
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        shadowOf(Looper.getMainLooper()).idle()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun createVm(): PlayFiViewModel {
        val vm = PlayFiViewModel(app)
        val key = "vm_${System.nanoTime()}"
        val provider = androidx.lifecycle.ViewModelProvider(
            viewModelStore,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = vm as T
            },
        )
        return provider[key, PlayFiViewModel::class.java]
    }

    private fun createAudioDeviceInfo(id: Int, type: Int): AudioDeviceInfo {
        val info = AudioDeviceInfoBuilder.newBuilder()
            .setType(type)
            .build()
        runCatching {
            val portField = AudioDeviceInfo::class.java.getDeclaredField("mPort").apply { isAccessible = true }
            val port = portField.get(info)
            val handleField = generateSequence(port.javaClass) { it.superclass }
                .firstNotNullOfOrNull { cls -> runCatching { cls.getDeclaredField("mHandle") }.getOrNull() }
                ?.apply { isAccessible = true }
            val handleCtor = Class.forName("android.media.AudioHandle")
                .getDeclaredConstructor(Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            handleField?.set(port, handleCtor.newInstance(id))
        }
        return info
    }

    @Test
    fun wiredEarphoneDisconnectDuringAudioPlaybackKeepsPlayingAndLoadsSpeakerAudioFx() {
        val vm = createVm()
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }

        // Start on wired/USB audio and apply distinct live AudioFX adjustments
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        vm.updateEqGain(5.5f)
        vm.updateSubVolume(12f)
        val savedWiredAudioCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]!!

        // Configure a distinct custom Inbuilt Speaker setup
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()
        val speakerPreset = BuiltInPresets.presetsFor(AudioFxDestination.SPEAKER).first()
        vm.selectPreset(speakerPreset)
        vm.updateTrebleGain(7.5f)
        val savedSpeakerCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]!!

        // Reconnect wired earphones and start playing at 42s
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 42, requestService = false)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(42_000L, PlayFiPlaybackController.state.value.positionMs)
        val seqBefore = PlayFiPlaybackController.outputRouteChangeSeq.value

        // Disconnect wired earphones (ACTION_HEADSET_PLUG state=0 + ACTION_AUDIO_BECOMING_NOISY)
        app.sendBroadcast(Intent(Intent.ACTION_HEADSET_PLUG).putExtra("state", 0))
        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(Looper.getMainLooper()).idle()

        // Playback MUST continue without pausing, muting, or resetting position
        assertTrue("Audio must keep playing on disconnect", PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.NONE, PlayFiPlaybackController.state.value.pauseReason)
        assertEquals(42_000L, PlayFiPlaybackController.state.value.positionMs)
        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, PlayFiPlaybackController.activeOutputRoute.value)
        assertTrue(PlayFiPlaybackController.inbuiltSpeakerActive.value)
        assertFalse(PlayFiPlaybackController.headphonesConnected.value)
        assertTrue(PlayFiPlaybackController.outputRouteChangeSeq.value > seqBefore)

        // Unified active AudioFX remains live across output disconnect and all presets stay visible
        assertEquals(savedSpeakerCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(savedSpeakerCfg, vm.uiState.value.audioFxConfig)
        assertEquals(savedSpeakerCfg, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO])
        assertEquals(savedSpeakerCfg, vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER])
        assertTrue(vm.uiState.value.visiblePresets.isNotEmpty())
        assertTrue(
            "All presets must remain available on Inbuilt Speaker",
            vm.uiState.value.visiblePresets.all { it.isCompatibleWith(AudioFxDestination.SPEAKER, AudioOutputRoute.INBUILT_SPEAKER) },
        )
    }

    @Test
    fun usbAudioDisconnectDuringVideoPlaybackKeepsPlayingAndPreservesVideoConfig() {
        val vm = createVm()
        val video = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }

        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        vm.openMedia(video)
        shadowOf(Looper.getMainLooper()).idle()
        vm.updateEqGain(4.0f)
        val savedVideoCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]!!
        val expectedSpeakerCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]!!

        PlayFiPlaybackController.updateVideoPositionMsFromPlayer(75_500L, persist = false)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(75_500L, PlayFiPlaybackController.state.value.positionMs)

        // Simulate USB audio device removal while AudioManager temporarily still lists speaker & stale USB ID
        val speaker = createAudioDeviceInfo(id = 10, type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val usbDac = createAudioDeviceInfo(id = 99, type = AudioDeviceInfo.TYPE_USB_HEADSET)
        shadowAudioManager.setOutputDevices(listOf(speaker, usbDac))
        PlayFiPlaybackController.handleAudioDevicesRemoved(arrayOf(usbDac))
        shadowOf(Looper.getMainLooper()).idle()

        // Must immediately ignore stale removed USB device ID and route to INBUILT_SPEAKER
        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, PlayFiPlaybackController.activeOutputRoute.value)
        assertTrue("Video must stay playing on USB disconnect", PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(75_500L, PlayFiPlaybackController.state.value.positionMs)

        // Live unified DSP config persists seamlessly when USB disconnects to built-in speaker
        assertEquals(savedVideoCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(savedVideoCfg, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO])
        assertEquals(savedVideoCfg, vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER])
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.effectiveAudioFxDestination)
        assertEquals(savedVideoCfg, vm.uiState.value.displayedAudioFxConfig)
        assertTrue(
            "All presets remain available during Video playback on speaker",
            vm.uiState.value.visiblePresets.all { it.isCompatibleWith(AudioFxDestination.VIDEO, AudioOutputRoute.INBUILT_SPEAKER) },
        )
    }

    @Test
    fun rapidConnectDisconnectCyclesPreserveSeparateConfigsWithoutMixing() {
        val vm = createVm()
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }

        // Save distinct wired audio config
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        vm.updateEqGain(6.0f)
        vm.updateSubVolume(14f)
        val audioCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]!!

        // Save distinct speaker config
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()
        vm.updateEqGain(-2.5f)
        vm.updateTrebleGain(9.0f)
        val speakerCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]!!
        assertNotEquals(audioCfg, speakerCfg)

        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 18, requestService = false)
        repeat(4) {
            PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(speakerCfg, PlayFiPlaybackController.audioFxConfig.value)
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)

            PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(speakerCfg, PlayFiPlaybackController.audioFxConfig.value)
            assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        }

        // Unified active config remains consistent without dropping or resetting across rapid switches
        assertEquals(speakerCfg, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO])
        assertEquals(speakerCfg, vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER])
        vm.flushPendingAudioFxSave()
        val repo = AudioFxRepository(app)
        assertEquals(speakerCfg.equalizer.gainDb, repo.loadConfig(AudioFxDestination.AUDIO).equalizer.gainDb, 0.01f)
        assertEquals(speakerCfg.equalizer.gainDb, repo.loadConfig(AudioFxDestination.SPEAKER).equalizer.gainDb, 0.01f)
        assertEquals(18_000L, PlayFiPlaybackController.state.value.positionMs)
    }

    @Test
    fun disconnectingWiredWhileBluetoothRemainsActiveRoutesToBluetoothNotSpeaker() {
        val speaker = createAudioDeviceInfo(id = 1, type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val bt = createAudioDeviceInfo(id = 2, type = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        val wired = createAudioDeviceInfo(id = 3, type = AudioDeviceInfo.TYPE_WIRED_HEADSET)
        shadowAudioManager.setOutputDevices(listOf(speaker, bt, wired))

        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        PlayFiPlaybackController.handleAudioDevicesRemoved(arrayOf(wired))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(AudioOutputRoute.OTHER_EXTERNAL, PlayFiPlaybackController.activeOutputRoute.value)
    }

    @Test
    fun userPausedPlaybackSwitchesToSpeakerConfigWithoutAutoResumingOnDisconnect() {
        val track = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 12, requestService = false)
        PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)

        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("User-paused track must stay paused on disconnect", PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.USER_PAUSE, PlayFiPlaybackController.state.value.pauseReason)
        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, PlayFiPlaybackController.activeOutputRoute.value)
    }

    @Test
    fun pcmAudioPlayerTracksRouteChangeAndSchedulesNonDestructiveRecovery() {
        val player = PlayFiPcmAudioPlayer(
            context = app,
            uriString = "content://example/audio/1",
            initialConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO),
            startPaused = true,
        )
        player.onOutputRouteChanged(AudioOutputRoute.WIRED_OR_USB, preferredDevice = null, forceRecovery = false)
        assertEquals(AudioOutputRoute.WIRED_OR_USB, player.currentPreferredOutputRoute())

        player.onOutputRouteChanged(AudioOutputRoute.INBUILT_SPEAKER, preferredDevice = null, forceRecovery = true)
        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, player.currentPreferredOutputRoute())
        assertTrue(player.hasPendingRouteRecovery())
        player.release()
    }
}
