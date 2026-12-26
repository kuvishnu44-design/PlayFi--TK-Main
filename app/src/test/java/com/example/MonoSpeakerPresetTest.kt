package com.example

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxRepository
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import com.example.ui.screens.AudioFxSaveDialog
import com.example.ui.theme.PlayFiTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MonoSpeakerPresetTest {

    @get:Rule
    val composeRule = createComposeRule()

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
    fun monoSpeakerPresetHasExactSettingsAndIsSpeakerOnlyDefault() {
        val preset = BuiltInPresets.monoSpeakerPreset
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, preset.id)
        assertEquals("Mono Speaker", preset.name)
        assertFalse(preset.isCustom)
        assertFalse(preset.audioOnly)
        assertFalse(preset.videoOnly)
        assertTrue(preset.speakerOnly)
        assertFalse(preset.supportsAudio)
        assertFalse(preset.supportsVideo)
        assertTrue(preset.supportsSpeaker)
        assertFalse(preset.saveForAudioAndVideo)
        assertFalse(preset.saveForAllDestinations)
        assertFalse(preset.saveAsDefaultForAllDestinations)
        assertTrue(preset.showCompatibilityIcons)

        // Exact Equalizer settings
        assertEquals(0f, preset.gainDb, 0.001f)
        assertEquals(
            listOf(8f, 5f, 2f, 2f, 1f, 1f, 1f, 1f, 4f, 7f),
            preset.bandsDb,
        )

        // Reverb, Sub Bass, Treble: OFF
        assertNotNull(preset.reverb)
        assertFalse(preset.reverb!!.enabled)
        assertNotNull(preset.sub)
        assertFalse(preset.sub!!.enabled)
        assertNotNull(preset.treble)
        assertFalse(preset.treble!!.enabled)

        // Channel Output: ON, Mode: Mono
        assertNotNull(preset.channel)
        assertTrue(preset.channel!!.enabled)
        assertEquals(ChannelMode.MONO, preset.channel!!.mode)

        // Default config for Inbuilt Speaker is Mono Speaker; Audio & Video stay Flat unchanged
        val speakerDefault = BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER)
        assertTrue(speakerDefault.masterEnabled)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, speakerDefault.selectedPresetId)
        assertTrue(speakerDefault.equalizer.enabled)
        assertEquals(0f, speakerDefault.equalizer.gainDb, 0.001f)
        assertEquals(
            listOf(8f, 5f, 2f, 2f, 1f, 1f, 1f, 1f, 4f, 7f),
            speakerDefault.equalizer.bandsDb,
        )
        assertFalse(speakerDefault.reverb.enabled)
        assertFalse(speakerDefault.sub.enabled)
        assertFalse(speakerDefault.treble.enabled)
        assertTrue(speakerDefault.channel.enabled)
        assertEquals(ChannelMode.MONO, speakerDefault.channel.mode)

        assertEquals(BuiltInPresets.FLAT_ID, BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO).selectedPresetId)

        // Visibility strictly scoped to Inbuilt Speaker
        assertTrue(BuiltInPresets.presetsFor(AudioFxDestination.SPEAKER).any { it.id == BuiltInPresets.MONO_SPEAKER_ID })
        assertFalse(BuiltInPresets.presetsFor(AudioFxDestination.AUDIO).any { it.id == BuiltInPresets.MONO_SPEAKER_ID })
        assertFalse(BuiltInPresets.presetsFor(AudioFxDestination.VIDEO).any { it.id == BuiltInPresets.MONO_SPEAKER_ID })

        // Repository rejects MONO_SPEAKER_ID on Audio and Video, accepts on Speaker
        val repo = AudioFxRepository(app)
        repo.saveConfig(AudioFxDestination.AUDIO, speakerDefault)
        repo.saveConfig(AudioFxDestination.VIDEO, speakerDefault)
        repo.saveConfig(AudioFxDestination.SPEAKER, speakerDefault)
        assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(AudioFxDestination.AUDIO).selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(AudioFxDestination.VIDEO).selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, repo.loadConfig(AudioFxDestination.SPEAKER).selectedPresetId)
    }

    @Test
    fun monoSpeakerAppliesAutomaticallyWhenAudioPlaysThroughInbuiltSpeaker() {
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }

        // Select rejected on AUDIO destination
        vm.switchDestination(AudioFxDestination.AUDIO)
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MONO_SPEAKER_ID })
        vm.selectPreset(BuiltInPresets.monoSpeakerPreset)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)

        // Select rejected on VIDEO destination
        vm.switchDestination(AudioFxDestination.VIDEO)
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MONO_SPEAKER_ID })
        vm.selectPreset(BuiltInPresets.monoSpeakerPreset)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Simulate inbuilt speaker becoming active (headphones disconnected)
        PlayFiPlaybackController.setHeadphonesConnectedInternal(connected = false, inbuiltSpeakerActive = true)
        vm.openMedia(audioItem)

        val liveCfg = PlayFiPlaybackController.audioFxConfig.value
        assertEquals(AudioFxDestination.SPEAKER, vm.uiState.value.activeAudioFxDestination)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, liveCfg.selectedPresetId)
        assertTrue(liveCfg.equalizer.enabled)
        assertEquals(0f, liveCfg.equalizer.gainDb, 0.001f)
        assertEquals(listOf(8f, 5f, 2f, 2f, 1f, 1f, 1f, 1f, 4f, 7f), liveCfg.equalizer.bandsDb)
        assertFalse(liveCfg.reverb.enabled)
        assertFalse(liveCfg.sub.enabled)
        assertFalse(liveCfg.treble.enabled)
        assertTrue(liveCfg.channel.enabled)
        assertEquals(ChannelMode.MONO, liveCfg.channel.mode)

        // Connecting headphones switches back to AUDIO config without changing Audio preset
        PlayFiPlaybackController.setHeadphonesConnectedInternal(connected = true, inbuiltSpeakerActive = false)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Mutating speaker and resetting restores Mono Speaker default
        vm.switchDestination(AudioFxDestination.SPEAKER)
        vm.updateEqGain(-6f)
        vm.resetActiveAudioFx()
        val resetSpeaker = vm.uiState.value.audioFxConfig
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, resetSpeaker.selectedPresetId)
        assertEquals(0f, resetSpeaker.equalizer.gainDb, 0.001f)
        assertEquals(listOf(8f, 5f, 2f, 2f, 1f, 1f, 1f, 1f, 4f, 7f), resetSpeaker.equalizer.bandsDb)
        assertEquals(ChannelMode.MONO, resetSpeaker.channel.mode)
    }

    @Test
    fun saveDialogPreselectsInbuiltSpeakerForMonoSpeakerPreset() {
        composeRule.setContent {
            PlayFiTheme {
                AudioFxSaveDialog(
                    activeDestination = AudioFxDestination.SPEAKER,
                    customPresets = emptyList(),
                    allPresets = BuiltInPresets.list,
                    selectedPresetId = BuiltInPresets.MONO_SPEAKER_ID,
                    customDefaultDestinations = emptySet(),
                    onSaveAudioFx = { _, _, _ -> },
                    onSelectPreset = {},
                    onUpdateCustomPreset = {},
                    onRenameCustomPreset = { _, _ -> true },
                    onDismiss = {},
                )
            }
        }
        composeRule.onNodeWithTag("save_target_checkbox_dest_speaker").performScrollTo().assertIsDisplayed().assertIsOn()
    }
}
