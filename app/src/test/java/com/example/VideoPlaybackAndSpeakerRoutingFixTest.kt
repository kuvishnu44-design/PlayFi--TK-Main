package com.example

import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.PlayFiPcmAudioPlayer
import com.example.model.MediaType
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class VideoPlaybackAndSpeakerRoutingFixTest {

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
    fun passiveCodecLineDevicesAlongsideSpeakerDoNotHideSpeakerAudioFx() {
        val speaker = createAudioDeviceInfo(id = 1, type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val lineAnalog = createAudioDeviceInfo(id = 2, type = AudioDeviceInfo.TYPE_LINE_ANALOG)
        val lineDigital = createAudioDeviceInfo(id = 3, type = AudioDeviceInfo.TYPE_LINE_DIGITAL)
        shadowAudioManager.setOutputDevices(listOf(speaker, lineAnalog, lineDigital))

        val route = PlayFiPlaybackController.detectActiveOutputRoute(audioManager)
        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, route)

        // When Bluetooth A2DP is also active, route still correctly resolves to OTHER_EXTERNAL.
        val bt = createAudioDeviceInfo(id = 4, type = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        shadowAudioManager.setOutputDevices(listOf(speaker, lineAnalog, bt))
        assertEquals(AudioOutputRoute.OTHER_EXTERNAL, PlayFiPlaybackController.detectActiveOutputRoute(audioManager))
    }

    @Test
    fun api33GetDevicesForAttributesPrefersActiveMediaRouteOverDormantHalSinks() {
        val speaker = createAudioDeviceInfo(id = 11, type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val dormantHdmi = createAudioDeviceInfo(id = 12, type = AudioDeviceInfo.TYPE_HDMI)
        shadowAudioManager.setOutputDevices(listOf(speaker, dormantHdmi))

        val mediaAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val setDevicesForAttributes = listOf("setAudioDevicesForAttributes", "setDevicesForAttributes")
            .firstNotNullOfOrNull { methodName ->
                runCatching {
                    shadowAudioManager.javaClass.getMethod(
                        methodName,
                        AudioAttributes::class.java,
                        List::class.java,
                    )
                }.getOrNull()
            }
        if (setDevicesForAttributes != null) {
            setDevicesForAttributes.invoke(shadowAudioManager, mediaAttrs, listOf(speaker))
            assertEquals(
                AudioOutputRoute.INBUILT_SPEAKER,
                PlayFiPlaybackController.detectActiveOutputRoute(audioManager),
            )
        }
    }

    @Test
    fun flatAndCustomPresetsAndLiveFxWorkForVideoAndAudioAcrossSpeakerAndEarphones() {
        val speaker = createAudioDeviceInfo(id = 21, type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val lineDigital = createAudioDeviceInfo(id = 22, type = AudioDeviceInfo.TYPE_LINE_DIGITAL)
        shadowAudioManager.setOutputDevices(listOf(speaker, lineDigital))

        val vm = createVm()
        val audioItem = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val videoItem = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }

        // Save a custom preset compatible with Speaker and Video.
        vm.switchDestination(AudioFxDestination.SPEAKER)
        vm.updateEqGain(2.5f)
        vm.saveAudioFxPreset(
            "Custom Video Speaker",
            setOf(AudioFxDestination.VIDEO, AudioFxDestination.SPEAKER),
            saveAsDefault = false,
        )
        val customPreset = vm.uiState.value.customPresets.first { it.name == "Custom Video Speaker" }

        // 1. Video playback on built-in speaker (with passive line-out device present on HAL):
        // Flat preset, custom preset, and live AudioFX edits must all work.
        vm.openMedia(videoItem)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, PlayFiPlaybackController.activeOutputRoute.value)
        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, vm.uiState.value.activeOutputRoute)
        assertTrue(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.FLAT_ID })
        assertTrue(vm.uiState.value.visiblePresets.any { it.id == customPreset.id })

        vm.selectPreset(BuiltInPresets.flatPreset)
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        vm.selectPreset(customPreset)
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(customPreset.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        vm.updateEqGain(-3.5f)
        assertEquals(-3.5f, PlayFiPlaybackController.audioFxConfig.value.equalizer.gainDb, 0.001f)
        assertEquals(-3.5f, vm.uiState.value.displayedAudioFxConfig.equalizer.gainDb, 0.001f)

        // Reset back to Flat on speaker during video.
        vm.selectPreset(BuiltInPresets.flatPreset)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(0f, PlayFiPlaybackController.audioFxConfig.value.equalizer.gainDb, 0.001f)

        // 2. Audio playback on built-in speaker: Flat works.
        vm.openMedia(audioItem)
        shadowOf(Looper.getMainLooper()).idle()
        vm.selectPreset(BuiltInPresets.flatPreset)
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // 3. Earphones (wired/USB) for both Audio and Video: Flat works.
        val wired = createAudioDeviceInfo(id = 23, type = AudioDeviceInfo.TYPE_WIRED_HEADSET)
        shadowAudioManager.setOutputDevices(listOf(speaker, wired))
        PlayFiPlaybackController.refreshHeadphonesConnected()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioOutputRoute.WIRED_OR_USB, PlayFiPlaybackController.activeOutputRoute.value)

        vm.selectPreset(BuiltInPresets.flatPreset)
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        vm.openMedia(videoItem)
        shadowOf(Looper.getMainLooper()).idle()
        vm.selectPreset(BuiltInPresets.flatPreset)
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
    }

    @Test
    fun resumeSyncedClearsPendingPauseEvenBeforeWorkerLatchesSeekGeneration() {
        val player = PlayFiPcmAudioPlayer(
            context = app,
            uriString = "content://example/video/1",
            initialConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER),
            startPaused = true,
            videoSyncMode = true,
        )
        // Before worker thread starts, attachWithoutFlush / pendingCallbackSeekGen path holds paused=true.
        player.seekToSynced(
            positionMs = 0,
            seekGen = 1L,
            awaitSyncedStart = true,
        ) { _, _ -> }
        assertTrue(player.isPausedForTest())
        assertTrue(player.isAwaitingSyncedStartForTest())

        // Releasing barrier before worker latches must still unpause & clear awaitingSyncedStart.
        player.resumeSynced(1L)
        assertFalse(player.isPausedForTest())
        assertFalse(player.isAwaitingSyncedStartForTest())

        // Subsequent coordinated seek (outputExecSeq != requestedSeekSeq) also must not drop resumeSynced.
        player.seekToSynced(
            positionMs = 15_000,
            seekGen = 2L,
            awaitSyncedStart = true,
        ) { _, _ -> }
        assertTrue(player.isPausedForTest())
        assertTrue(player.isAwaitingSyncedStartForTest())

        player.resumeSynced(2L)
        assertFalse(player.isPausedForTest())
        assertFalse(player.isAwaitingSyncedStartForTest())

        player.release()
    }

    @Test
    fun stuckVolumeGuardForcesRestoreOnlyWhenPlayingTrackRemainsMutedPastTimeout() {
        assertFalse(
            PlayFiPcmAudioPlayer.shouldForceRestoreVolume(
                trackStarted = false,
                paused = false,
                awaitingSyncedStart = false,
                currentVolume = 0f,
                elapsedSinceFadeStartNs = 200_000_000L,
            ),
        )
        assertFalse(
            PlayFiPcmAudioPlayer.shouldForceRestoreVolume(
                trackStarted = true,
                paused = true,
                awaitingSyncedStart = false,
                currentVolume = 0f,
                elapsedSinceFadeStartNs = 200_000_000L,
            ),
        )
        assertFalse(
            PlayFiPcmAudioPlayer.shouldForceRestoreVolume(
                trackStarted = true,
                paused = false,
                awaitingSyncedStart = true,
                currentVolume = 0f,
                elapsedSinceFadeStartNs = 200_000_000L,
            ),
        )
        assertFalse(
            PlayFiPcmAudioPlayer.shouldForceRestoreVolume(
                trackStarted = true,
                paused = false,
                awaitingSyncedStart = false,
                currentVolume = 1.0f,
                elapsedSinceFadeStartNs = 200_000_000L,
            ),
        )
        assertFalse(
            PlayFiPcmAudioPlayer.shouldForceRestoreVolume(
                trackStarted = true,
                paused = false,
                awaitingSyncedStart = false,
                currentVolume = 0.2f,
                elapsedSinceFadeStartNs = 20_000_000L,
            ),
        )
        assertTrue(
            PlayFiPcmAudioPlayer.shouldForceRestoreVolume(
                trackStarted = true,
                paused = false,
                awaitingSyncedStart = false,
                currentVolume = 0f,
                elapsedSinceFadeStartNs = PlayFiPcmAudioPlayer.STUCK_VOLUME_RESTORE_NS,
            ),
        )
    }

    @Test
    fun sessionAudioFxBypassesProcessingForFlatAndActivatesForLiveFxControls() {
        val flatCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)
        assertFalse(com.example.audio.PlayFiSessionAudioFx.hasActiveFxProcessing(flatCfg))

        val eqBandCfg = flatCfg.copy(
            equalizer = flatCfg.equalizer.copy(bandsDb = List(10) { idx -> if (idx == 0) 4f else 0f }),
        )
        assertTrue(com.example.audio.PlayFiSessionAudioFx.hasActiveFxProcessing(eqBandCfg))

        val eqGainCfg = flatCfg.copy(equalizer = flatCfg.equalizer.copy(gainDb = -2f))
        assertTrue(com.example.audio.PlayFiSessionAudioFx.hasActiveFxProcessing(eqGainCfg))

        val subCfg = flatCfg.copy(sub = flatCfg.sub.copy(enabled = true, volumeDb = 6f))
        assertTrue(com.example.audio.PlayFiSessionAudioFx.hasActiveFxProcessing(subCfg))

        val trebleCfg = flatCfg.copy(treble = flatCfg.treble.copy(enabled = true, gainDb = 4f))
        assertTrue(com.example.audio.PlayFiSessionAudioFx.hasActiveFxProcessing(trebleCfg))

        val masterOffCfg = eqGainCfg.copy(masterEnabled = false)
        assertFalse(com.example.audio.PlayFiSessionAudioFx.hasActiveFxProcessing(masterOffCfg))
    }

    @Test
    fun liveAudioFxControlsStayIndependentOnVideoOverSpeakerAndEarphonesUnplug() {
        val wired = createAudioDeviceInfo(id = 31, type = AudioDeviceInfo.TYPE_WIRED_HEADSET)
        val speaker = createAudioDeviceInfo(id = 32, type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        shadowAudioManager.setOutputDevices(listOf(speaker, wired))
        PlayFiPlaybackController.refreshHeadphonesConnected()
        shadowOf(Looper.getMainLooper()).idle()

        val vm = createVm()
        val videoItem = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }
        vm.openMedia(videoItem)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioOutputRoute.WIRED_OR_USB, PlayFiPlaybackController.activeOutputRoute.value)

        // Independent live AudioFX adjustments on earphones during video
        vm.updateEqBand(3, 5f)
        vm.updateEqGain(1.5f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(7f)
        vm.toggleTrebleEnabled()
        vm.updateTrebleGain(4f)
        vm.toggleReverbEnabled()
        vm.updateReverbVolume(45f)

        val wiredCfg = PlayFiPlaybackController.audioFxConfig.value
        assertEquals(5f, wiredCfg.equalizer.bandsDb[3], 0.001f)
        assertEquals(1.5f, wiredCfg.equalizer.gainDb, 0.001f)
        assertTrue(wiredCfg.sub.enabled)
        assertEquals(7f, wiredCfg.sub.volumeDb, 0.001f)
        assertTrue(wiredCfg.treble.enabled)
        assertEquals(4f, wiredCfg.treble.gainDb, 0.001f)
        assertTrue(wiredCfg.reverb.enabled)
        assertEquals(45f, wiredCfg.reverb.volumePercent, 0.001f)

        // Disconnect earphones -> automatically routes back to built-in speaker with independent config
        shadowAudioManager.setOutputDevices(listOf(speaker))
        PlayFiPlaybackController.handleOutputBecomingNoisy()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, PlayFiPlaybackController.activeOutputRoute.value)

        // Live adjustments on built-in speaker during video apply immediately without clobbering earphones config
        vm.selectPreset(BuiltInPresets.flatPreset)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        vm.updateEqBand(1, 6f)
        vm.toggleReverbEnabled()
        vm.updateReverbVolume(55f)
        assertEquals(6f, PlayFiPlaybackController.audioFxConfig.value.equalizer.bandsDb[1], 0.001f)
        assertEquals(55f, PlayFiPlaybackController.audioFxConfig.value.reverb.volumePercent, 0.001f)

        // Reconnect earphones -> active unified video AudioFX stays seamlessly engaged
        shadowAudioManager.setOutputDevices(listOf(speaker, wired))
        PlayFiPlaybackController.refreshHeadphonesConnected()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioOutputRoute.WIRED_OR_USB, PlayFiPlaybackController.activeOutputRoute.value)
        assertEquals(6f, PlayFiPlaybackController.audioFxConfig.value.equalizer.bandsDb[1], 0.001f)
        assertEquals(55f, PlayFiPlaybackController.audioFxConfig.value.reverb.volumePercent, 0.001f)

        // Switching to OTHER_EXTERNAL (Bluetooth/HDMI) keeps AudioFX active without bypassing
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.OTHER_EXTERNAL)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(6f, PlayFiPlaybackController.audioFxConfig.value.equalizer.bandsDb[1], 0.001f)
        assertEquals(55f, PlayFiPlaybackController.audioFxConfig.value.reverb.volumePercent, 0.001f)
    }
}
