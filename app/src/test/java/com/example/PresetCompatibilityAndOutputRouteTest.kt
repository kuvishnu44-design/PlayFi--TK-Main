package com.example

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxPlaybackCategory
import com.example.audio.AudioFxRepository
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PresetCompatibilityAndOutputRouteTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @After
    fun tearDown() {
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @Test
    fun builtInPresetsContainsOnlyFlatSupportingAllDestinations() {
        val audioIds = BuiltInPresets.presetsFor(AudioFxDestination.AUDIO).map { it.id }.toSet()
        val videoIds = BuiltInPresets.presetsFor(AudioFxDestination.VIDEO).map { it.id }.toSet()
        val speakerIds = BuiltInPresets.presetsFor(AudioFxDestination.SPEAKER).map { it.id }.toSet()

        assertEquals(listOf(BuiltInPresets.flatPreset), BuiltInPresets.list)
        assertEquals(AudioFxPlaybackCategory.ALL_DESTINATIONS, BuiltInPresets.flatPreset.playbackCategory)
        assertEquals(setOf(BuiltInPresets.FLAT_ID), audioIds)
        assertEquals(setOf(BuiltInPresets.FLAT_ID), videoIds)
        assertEquals(setOf(BuiltInPresets.FLAT_ID), speakerIds)
    }

    @Test
    fun outputRouteGatesPresetSelectionAndSwitchesLiveDspWithoutOverwritingSavedConfigs() {
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        // Seed destination-specific custom presets
        vm.updateEqGain(-3f)
        vm.saveAudioFxPreset("Custom Audio", setOf(AudioFxDestination.AUDIO), saveAsDefault = false)
        vm.switchDestination(AudioFxDestination.VIDEO)
        vm.updateEqGain(2f)
        vm.saveAudioFxPreset("Custom Video", setOf(AudioFxDestination.VIDEO), saveAsDefault = false)
        vm.saveAudioFxPreset("Custom Video Alt", setOf(AudioFxDestination.VIDEO), saveAsDefault = false)
        vm.switchDestination(AudioFxDestination.SPEAKER)
        vm.updateEqGain(-1f)
        vm.saveAudioFxPreset("Custom Speaker", setOf(AudioFxDestination.SPEAKER), saveAsDefault = false)

        val byName = vm.uiState.value.customPresets.associateBy { it.name }
        val audioPreset = byName["Custom Audio"]!!
        val videoPreset = byName["Custom Video"]!!
        val videoAltPreset = byName["Custom Video Alt"]!!
        val speakerPreset = byName["Custom Speaker"]!!

        // 1. Wired / USB active: all presets allowed universally (including Speaker-saved preset)
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioOutputRoute.WIRED_OR_USB, vm.uiState.value.activeOutputRoute)

        vm.openMedia(audioItem)
        vm.selectPreset(audioPreset)
        assertEquals(audioPreset.id, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)

        // Speaker preset applies freely on wired/USB without restriction
        vm.selectPreset(speakerPreset)
        assertEquals(speakerPreset.id, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals(speakerPreset.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // 2. Switch to Video on wired/USB -> select Custom Video
        vm.openMedia(videoItem)
        vm.selectPreset(videoPreset)
        assertEquals(videoPreset.id, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertEquals(videoPreset.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Unplug during Video playback -> unified live DSP stays active without reverting or disabling
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(videoPreset.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(videoPreset.id, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Video preset applies freely on built-in speaker without rejection
        vm.selectPreset(videoAltPreset)
        assertEquals(videoAltPreset.id, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertEquals(videoAltPreset.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Switch to external audio (e.g. Bluetooth/HDMI) -> DSP stays active (never bypassed)
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.OTHER_EXTERNAL)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(videoAltPreset.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Reconnect wired/USB -> active unified preset stays live
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(videoAltPreset.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Return to Audio -> unified preset remains live
        vm.closeVideoOverlay()
        assertEquals(videoAltPreset.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Switch Audio output to built-in speaker -> unified preset remains live without bypass
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(videoAltPreset.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
    }

    @Test
    fun allSevenDestinationCombinationsPersistAndFilterByPlaybackTypeAndRoute() {
        val vm = PlayFiViewModel(app)

        // 1. Audio only
        vm.updateEqGain(-4f)
        vm.updateEqBand(0, 11f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(9f)
        vm.selectChannelMode(ChannelMode.MONO)
        vm.saveAudioFxPreset("Combo A", setOf(AudioFxDestination.AUDIO), saveAsDefault = false)

        // 2. Video only
        vm.switchDestination(AudioFxDestination.VIDEO)
        vm.updateEqGain(1f)
        vm.saveAudioFxPreset("Combo V", setOf(AudioFxDestination.VIDEO), saveAsDefault = false)

        // 3. Audio & Video
        vm.saveAudioFxPreset("Combo AV", setOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO), saveAsDefault = false)

        // 4. Audio & Inbuilt Speaker
        vm.saveAudioFxPreset("Combo AS", setOf(AudioFxDestination.AUDIO, AudioFxDestination.SPEAKER), saveAsDefault = false)

        // 5. Video & Inbuilt Speaker
        vm.saveAudioFxPreset("Combo VS", setOf(AudioFxDestination.VIDEO, AudioFxDestination.SPEAKER), saveAsDefault = false)

        // 6. Audio & Video & Inbuilt Speaker
        vm.saveAudioFxPreset(
            "Combo AVS",
            setOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO, AudioFxDestination.SPEAKER),
            saveAsDefault = false,
        )

        // 7. Inbuilt Speaker only
        vm.switchDestination(AudioFxDestination.SPEAKER)
        vm.updateEqGain(-2f)
        vm.saveAudioFxPreset("Combo S", setOf(AudioFxDestination.SPEAKER), saveAsDefault = false)

        assertEquals(7, vm.uiState.value.customPresets.size)

        // Reload from fresh ViewModel & verify all 7 custom presets persist as universally available
        val restarted = PlayFiViewModel(app)
        val byName = restarted.uiState.value.customPresets.associateBy { it.name }
        val allNames = setOf("Combo A", "Combo V", "Combo AV", "Combo AS", "Combo VS", "Combo AVS", "Combo S")
        allNames.forEach { name ->
            assertEquals(AudioFxPlaybackCategory.ALL_DESTINATIONS, byName[name]!!.playbackCategory)
        }
        assertEquals(-4f, byName["Combo A"]!!.gainDb, 0.001f)
        assertEquals(11f, byName["Combo A"]!!.bandsDb[0], 0.001f)
        assertEquals(9f, byName["Combo A"]!!.sub!!.volumeDb, 0.001f)
        assertEquals(ChannelMode.MONO, byName["Combo A"]!!.channel!!.mode)

        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        // Audio + Wired/USB route shows ALL custom presets + Flat
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        restarted.openMedia(audioItem)
        assertEquals(
            allNames,
            restarted.uiState.value.visiblePresets.filter { it.isCustom }.map { it.name }.toSet(),
        )

        // Video + Wired/USB route shows ALL custom presets + Flat
        restarted.openMedia(videoItem)
        assertEquals(
            allNames,
            restarted.uiState.value.visiblePresets.filter { it.isCustom }.map { it.name }.toSet(),
        )
        restarted.selectPreset(byName["Combo V"]!!)
        assertEquals(byName["Combo V"]!!.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Video + Inbuilt Speaker route shows ALL custom presets + Flat
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            allNames,
            restarted.uiState.value.visiblePresets.filter { it.isCustom }.map { it.name }.toSet(),
        )
        assertTrue(restarted.uiState.value.visiblePresets.any { it.id == BuiltInPresets.FLAT_ID })

        // Applying any preset during Video on built-in speaker updates unified live DSP immediately
        restarted.selectPreset(byName["Combo VS"]!!)
        assertEquals(byName["Combo VS"]!!.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        restarted.selectPreset(byName["Combo AS"]!!)
        assertEquals(byName["Combo AS"]!!.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Audio + Inbuilt Speaker route shows ALL custom presets
        restarted.closeVideoOverlay()
        assertEquals(
            allNames,
            restarted.uiState.value.visiblePresets.filter { it.isCustom }.map { it.name }.toSet(),
        )

        // Switching back to Wired/USB during Video preserves active unified preset
        restarted.openMedia(videoItem)
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(byName["Combo AS"]!!.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
    }
}
