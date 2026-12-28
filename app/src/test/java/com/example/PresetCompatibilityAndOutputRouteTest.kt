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
        assertEquals(
            setOf(BuiltInPresets.MONO_SPEAKER_ID, BuiltInPresets.MONO_SPEAKER_REVERB_ID),
            speakerIds,
        )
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

        // Reload from fresh ViewModel & verify all 7 categories and exact DSP values persisted
        val restarted = PlayFiViewModel(app)
        val byName = restarted.uiState.value.customPresets.associateBy { it.name }
        assertEquals(AudioFxPlaybackCategory.AUDIO_ONLY, byName["Combo A"]!!.playbackCategory)
        assertEquals(-4f, byName["Combo A"]!!.gainDb, 0.001f)
        assertEquals(11f, byName["Combo A"]!!.bandsDb[0], 0.001f)
        assertEquals(9f, byName["Combo A"]!!.sub!!.volumeDb, 0.001f)
        assertEquals(ChannelMode.MONO, byName["Combo A"]!!.channel!!.mode)

        assertEquals(AudioFxPlaybackCategory.VIDEO_ONLY, byName["Combo V"]!!.playbackCategory)
        assertEquals(AudioFxPlaybackCategory.AUDIO_AND_VIDEO, byName["Combo AV"]!!.playbackCategory)
        assertEquals(AudioFxPlaybackCategory.AUDIO_AND_SPEAKER, byName["Combo AS"]!!.playbackCategory)
        assertEquals(AudioFxPlaybackCategory.VIDEO_AND_SPEAKER, byName["Combo VS"]!!.playbackCategory)
        assertEquals(AudioFxPlaybackCategory.ALL_DESTINATIONS, byName["Combo AVS"]!!.playbackCategory)
        assertEquals(AudioFxPlaybackCategory.INBUILT_SPEAKER, byName["Combo S"]!!.playbackCategory)

        // Verify Audio + Wired/USB route shows A, AV, AS, AVS only
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        restarted.openMedia(audioItem)
        assertEquals(
            setOf("Combo A", "Combo AV", "Combo AS", "Combo AVS"),
            restarted.uiState.value.visiblePresets.filter { it.isCustom }.map { it.name }.toSet(),
        )

        // Verify Video + Wired/USB route shows V, AV, VS, AVS only
        restarted.openMedia(videoItem)
        assertEquals(
            setOf("Combo V", "Combo AV", "Combo VS", "Combo AVS"),
            restarted.uiState.value.visiblePresets.filter { it.isCustom }.map { it.name }.toSet(),
        )
        // Save wired/USB video preset so we verify it is preserved when switching to built-in speaker
        restarted.selectPreset(byName["Combo V"]!!)
        assertEquals(byName["Combo V"]!!.id, restarted.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Verify Video + Inbuilt Speaker route shows VS, AVS, S (not A, V, AV, AS)
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            setOf("Combo VS", "Combo AVS", "Combo S"),
            restarted.uiState.value.visiblePresets.filter { it.isCustom }.map { it.name }.toSet(),
        )
        assertTrue(restarted.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MONO_SPEAKER_ID })

        // Applying Video & Inbuilt Speaker preset during Video on built-in speaker updates live Speaker DSP
        // WITHOUT overwriting the saved wired/USB Video config.
        restarted.selectPreset(byName["Combo VS"]!!)
        assertEquals(byName["Combo VS"]!!.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(byName["Combo VS"]!!.id, restarted.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]?.selectedPresetId)
        assertEquals(byName["Combo V"]!!.id, restarted.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Rejects Audio & Inbuilt Speaker preset during Video on built-in speaker
        restarted.selectPreset(byName["Combo AS"]!!)
        assertEquals(byName["Combo VS"]!!.id, restarted.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]?.selectedPresetId)
        assertEquals("\"Combo AS\" is for audio playback and inbuilt speaker only", restarted.uiState.value.statusMessage)

        // Verify Audio + Inbuilt Speaker route shows AS, AVS, S (not A, V, AV, VS)
        restarted.closeVideoOverlay()
        assertEquals(AudioFxDestination.SPEAKER, restarted.uiState.value.activeAudioFxDestination)
        assertEquals(
            setOf("Combo AS", "Combo AVS", "Combo S"),
            restarted.uiState.value.visiblePresets.filter { it.isCustom }.map { it.name }.toSet(),
        )

        // Switching back to Wired/USB during Video restores saved Combo V intact
        restarted.openMedia(videoItem)
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(byName["Combo V"]!!.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
    }
}
