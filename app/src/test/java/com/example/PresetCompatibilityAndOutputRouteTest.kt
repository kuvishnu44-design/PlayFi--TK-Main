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
    fun builtInPresetsAreStrictlySeparatedByCategoryAndNeverMixSpeakerWithRegular() {
        val audioIds = BuiltInPresets.presetsFor(AudioFxDestination.AUDIO).map { it.id }.toSet()
        val videoIds = BuiltInPresets.presetsFor(AudioFxDestination.VIDEO).map { it.id }.toSet()
        val speakerIds = BuiltInPresets.presetsFor(AudioFxDestination.SPEAKER).map { it.id }.toSet()

        // Speaker list contains ONLY Inbuilt Speaker presets
        assertEquals(setOf(BuiltInPresets.MONO_SPEAKER_ID), speakerIds)
        assertTrue(audioIds.intersect(speakerIds).isEmpty())
        assertTrue(videoIds.intersect(speakerIds).isEmpty())

        // Audio & Video presets appear in both Audio and Video
        assertEquals(AudioFxPlaybackCategory.AUDIO_AND_VIDEO, BuiltInPresets.normalPreset.playbackCategory)
        assertEquals(AudioFxPlaybackCategory.AUDIO_AND_VIDEO, BuiltInPresets.flatPreset.playbackCategory)
        assertTrue(BuiltInPresets.FLAT_ID in audioIds && BuiltInPresets.FLAT_ID in videoIds)
        assertFalse(BuiltInPresets.FLAT_ID in speakerIds)

        // Audio-only presets appear ONLY in Audio
        assertEquals(AudioFxPlaybackCategory.AUDIO_ONLY, BuiltInPresets.standardReverbSubPreset.playbackCategory)
        assertTrue(BuiltInPresets.STANDARD_REVERB_SUB_ID in audioIds)
        assertFalse(BuiltInPresets.STANDARD_REVERB_SUB_ID in videoIds)
        assertFalse(BuiltInPresets.STANDARD_REVERB_SUB_ID in speakerIds)

        // Video-only presets appear ONLY in Video
        assertEquals(AudioFxPlaybackCategory.VIDEO_ONLY, BuiltInPresets.moviePreset.playbackCategory)
        assertTrue(BuiltInPresets.MOVIE_ID in videoIds)
        assertFalse(BuiltInPresets.MOVIE_ID in audioIds)
        assertFalse(BuiltInPresets.MOVIE_ID in speakerIds)

        // Repository rejects regular preset stored under SPEAKER and speaker preset under AUDIO/VIDEO
        val repo = AudioFxRepository(app)
        repo.saveConfig(AudioFxDestination.SPEAKER, BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO))
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, repo.loadConfig(AudioFxDestination.SPEAKER).selectedPresetId)
    }

    @Test
    fun outputRouteGatesPresetSelectionAndSwitchesLiveDspWithoutOverwritingSavedConfigs() {
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        // 1. Wired / USB active: regular Audio preset allowed, Speaker preset rejected
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioOutputRoute.WIRED_OR_USB, vm.uiState.value.activeOutputRoute)

        vm.openMedia(audioItem)
        vm.selectPreset(BuiltInPresets.standardReverbSubPreset)
        assertEquals(BuiltInPresets.STANDARD_REVERB_SUB_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)

        // Attempt to apply Inbuilt Speaker preset on wired/USB -> rejected without overwriting
        vm.selectPreset(BuiltInPresets.monoSpeakerPreset)
        assertEquals(BuiltInPresets.STANDARD_REVERB_SUB_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals("\"Mono Speaker\" is for inbuilt speaker only", vm.uiState.value.statusMessage)

        // 2. Switch to Video on wired/USB -> select Movie (Video-only)
        vm.openMedia(videoItem)
        vm.selectPreset(BuiltInPresets.moviePreset)
        assertEquals(BuiltInPresets.MOVIE_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertEquals(BuiltInPresets.MOVIE_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Unplug during Video playback -> live DSP switches to Speaker config WITHOUT overwriting saved Video config
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(BuiltInPresets.MOVIE_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Attempt to apply regular Video preset while built-in speaker is active -> rejected
        vm.selectPreset(BuiltInPresets.movieMinimalReverbPreset)
        assertEquals(BuiltInPresets.MOVIE_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertEquals("\"Movie Reverb\" requires wired headphones or USB audio", vm.uiState.value.statusMessage)

        // Switch to external audio (e.g. Bluetooth/HDMI) -> live DSP bypassed, saved configs preserved
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.OTHER_EXTERNAL)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(BuiltInPresets.STANDARD_REVERB_SUB_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals(BuiltInPresets.MOVIE_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Reconnect wired/USB -> exact saved Video config immediately restored to DSP
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.masterEnabled)
        assertEquals(BuiltInPresets.MOVIE_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Return to Audio -> exact saved Audio config immediately restored
        vm.closeVideoOverlay()
        assertEquals(BuiltInPresets.STANDARD_REVERB_SUB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Switch Audio output to built-in speaker -> switches to Speaker destination & Mono Speaker
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioFxDestination.SPEAKER, vm.uiState.value.activeAudioFxDestination)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
    }

    @Test
    fun customPresetsPersistExactPlaybackCategoryAndValuesAndPreventMixing() {
        val vm = PlayFiViewModel(app)

        // Save Audio-only custom preset
        vm.updateEqGain(-4f)
        vm.updateEqBand(0, 11f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(9f)
        vm.selectChannelMode(ChannelMode.MONO)
        vm.saveAudioFxPreset("Bass Club", setOf(AudioFxDestination.AUDIO), saveAsDefault = false)

        // Save Video-only custom preset
        vm.switchDestination(AudioFxDestination.VIDEO)
        vm.updateEqGain(1f)
        vm.saveAudioFxPreset("Cinema Night", setOf(AudioFxDestination.VIDEO), saveAsDefault = false)

        // Save Audio & Video custom preset
        vm.saveAudioFxPreset("Balanced All", setOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO), saveAsDefault = false)

        // Save Inbuilt Speaker custom preset
        vm.switchDestination(AudioFxDestination.SPEAKER)
        vm.updateEqGain(-2f)
        vm.saveAudioFxPreset("Desk Speaker", setOf(AudioFxDestination.SPEAKER), saveAsDefault = false)

        // Mixing regular and Speaker in a single save is rejected
        vm.saveAudioFxPreset("Bad Mix", setOf(AudioFxDestination.AUDIO, AudioFxDestination.SPEAKER), saveAsDefault = false)
        assertEquals(4, vm.uiState.value.customPresets.size)

        // Reload from fresh ViewModel & verify categories and exact DSP values persisted
        val restarted = PlayFiViewModel(app)
        val byName = restarted.uiState.value.customPresets.associateBy { it.name }
        assertEquals(AudioFxPlaybackCategory.AUDIO_ONLY, byName["Bass Club"]!!.playbackCategory)
        assertEquals(-4f, byName["Bass Club"]!!.gainDb, 0.001f)
        assertEquals(11f, byName["Bass Club"]!!.bandsDb[0], 0.001f)
        assertEquals(9f, byName["Bass Club"]!!.sub!!.volumeDb, 0.001f)
        assertEquals(ChannelMode.MONO, byName["Bass Club"]!!.channel!!.mode)

        assertEquals(AudioFxPlaybackCategory.VIDEO_ONLY, byName["Cinema Night"]!!.playbackCategory)
        assertEquals(AudioFxPlaybackCategory.AUDIO_AND_VIDEO, byName["Balanced All"]!!.playbackCategory)
        assertEquals(AudioFxPlaybackCategory.INBUILT_SPEAKER, byName["Desk Speaker"]!!.playbackCategory)

        // Verify visible presets for each destination strictly respect categories
        restarted.switchDestination(AudioFxDestination.AUDIO)
        val audioCustomNames = restarted.uiState.value.visiblePresets.filter { it.isCustom }.map { it.name }.toSet()
        assertEquals(setOf("Bass Club", "Balanced All"), audioCustomNames)

        restarted.switchDestination(AudioFxDestination.VIDEO)
        val videoCustomNames = restarted.uiState.value.visiblePresets.filter { it.isCustom }.map { it.name }.toSet()
        assertEquals(setOf("Cinema Night", "Balanced All"), videoCustomNames)

        restarted.switchDestination(AudioFxDestination.SPEAKER)
        val speakerCustomNames = restarted.uiState.value.visiblePresets.filter { it.isCustom }.map { it.name }.toSet()
        assertEquals(setOf("Desk Speaker"), speakerCustomNames)
    }
}
