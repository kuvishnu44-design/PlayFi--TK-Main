package com.example

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxRepository
import com.example.audio.BuiltInPresets
import com.example.ui.PlayFiViewModel
import com.example.ui.screens.AudioFxSaveDialog
import com.example.ui.theme.PlayFiTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioFxSaveAsDefaultTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun saveNamedPresetAsDefaultForAudioPersistsAndRestoresOnReset() {
        val vm = PlayFiViewModel(app)
        vm.updateEqGain(-6f)
        vm.updateEqBand(0, 10f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(11f)
        vm.toggleReverbEnabled()
        vm.updateReverbVolume(38f)

        vm.saveAudioFxPreset(
            rawName = "My Audio Default",
            destinations = setOf(AudioFxDestination.AUDIO),
            saveAsDefault = true,
        )

        val repo = AudioFxRepository(app)
        assertTrue(repo.hasCustomDefault(AudioFxDestination.AUDIO))
        assertFalse(repo.hasCustomDefault(AudioFxDestination.VIDEO))
        assertFalse(repo.hasCustomDefault(AudioFxDestination.SPEAKER))
        assertEquals(setOf(AudioFxDestination.AUDIO), vm.uiState.value.customDefaultDestinations)
        assertEquals("Saved \"My Audio Default\" as default for Audio", vm.uiState.value.statusMessage)

        // Mutate live Audio config WITHOUT saveAsDefault, then Reset -> restores saved custom default!
        vm.updateEqGain(4f)
        vm.updateEqBand(0, -3f)
        vm.saveAudioFxPreset(
            rawName = "",
            destinations = setOf(AudioFxDestination.AUDIO),
            saveAsDefault = false,
        )
        assertEquals(4f, vm.uiState.value.audioFxConfig.equalizer.gainDb, 0.01f)

        vm.resetActiveAudioFx()
        val resetCfg = vm.uiState.value.audioFxConfig
        assertEquals(-6f, resetCfg.equalizer.gainDb, 0.01f)
        assertEquals(10f, resetCfg.equalizer.bandsDb[0], 0.01f)
        assertTrue(resetCfg.sub.enabled)
        assertEquals(11f, resetCfg.sub.volumeDb, 0.01f)
        assertEquals(38f, resetCfg.reverb.volumePercent, 0.01f)
        assertEquals("AudioFX reset to default (Audio)", vm.uiState.value.statusMessage)

        // Simulate full app restart
        val restartedVm = PlayFiViewModel(app)
        assertEquals(setOf(AudioFxDestination.AUDIO), restartedVm.uiState.value.customDefaultDestinations)
        assertEquals(-6f, restartedVm.uiState.value.audioFxConfig.equalizer.gainDb, 0.01f)
        assertEquals(10f, restartedVm.uiState.value.audioFxConfig.equalizer.bandsDb[0], 0.01f)
    }

    @Test
    fun saveUnnamedConfigAsDefaultRejectsMultipleSimultaneousDefaultsAndAllowsSeparateSaves() {
        val vm = PlayFiViewModel(app)
        vm.updateEqGain(2f)
        vm.updateEqBand(8, 6f)
        vm.toggleTrebleEnabled()
        vm.updateTrebleGain(4f)

        // Attempt to save multiple Save as Default configurations simultaneously -> rejected
        vm.saveAudioFxPreset(
            rawName = "",
            destinations = setOf(AudioFxDestination.VIDEO, AudioFxDestination.SPEAKER),
            saveAsDefault = true,
        )
        val repo = AudioFxRepository(app)
        assertFalse(repo.hasCustomDefault(AudioFxDestination.AUDIO))
        assertFalse(repo.hasCustomDefault(AudioFxDestination.VIDEO))
        assertFalse(repo.hasCustomDefault(AudioFxDestination.SPEAKER))
        assertEquals("Save as default applies to one destination at a time", vm.uiState.value.statusMessage)

        vm.saveAudioFxPreset(
            rawName = "",
            destinations = setOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO),
            saveAsDefault = true,
        )
        assertFalse(repo.hasCustomDefault(AudioFxDestination.AUDIO))
        assertFalse(repo.hasCustomDefault(AudioFxDestination.VIDEO))
        assertEquals("Save as default applies to one destination at a time", vm.uiState.value.statusMessage)

        // Save Video and Speaker defaults separately, one at a time
        vm.saveAudioFxPreset(
            rawName = "",
            destinations = setOf(AudioFxDestination.VIDEO),
            saveAsDefault = true,
        )
        vm.saveAudioFxPreset(
            rawName = "",
            destinations = setOf(AudioFxDestination.SPEAKER),
            saveAsDefault = true,
        )

        assertFalse(repo.hasCustomDefault(AudioFxDestination.AUDIO))
        assertTrue(repo.hasCustomDefault(AudioFxDestination.VIDEO))
        assertTrue(repo.hasCustomDefault(AudioFxDestination.SPEAKER))
        assertEquals(
            setOf(AudioFxDestination.VIDEO, AudioFxDestination.SPEAKER),
            vm.uiState.value.customDefaultDestinations,
        )

        // Switch to VIDEO, tweak, and Reset -> restores saved Video default
        vm.switchDestination(AudioFxDestination.VIDEO)
        vm.updateEqGain(-10f)
        vm.resetActiveAudioFx()
        assertEquals(2f, vm.uiState.value.audioFxConfig.equalizer.gainDb, 0.01f)
        assertEquals(6f, vm.uiState.value.audioFxConfig.equalizer.bandsDb[8], 0.01f)
        assertEquals(4f, vm.uiState.value.audioFxConfig.treble.gainDb, 0.01f)

        // Switch to SPEAKER, tweak, and Reset -> restores saved Speaker default
        vm.switchDestination(AudioFxDestination.SPEAKER)
        vm.updateEqGain(-12f)
        vm.resetActiveAudioFx()
        assertEquals(2f, vm.uiState.value.audioFxConfig.equalizer.gainDb, 0.01f)
        assertEquals(4f, vm.uiState.value.audioFxConfig.treble.gainDb, 0.01f)

        // Audio still resets to factory default
        vm.switchDestination(AudioFxDestination.AUDIO)
        vm.resetActiveAudioFx()
        assertEquals(
            BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO),
            vm.uiState.value.audioFxConfig,
        )
        assertEquals("AudioFX reset (Audio)", vm.uiState.value.statusMessage)
    }

    @Test
    fun savingAudioOnlyPresetAsDefaultForVideoPreservesExactValuesSafely() {
        val vm = PlayFiViewModel(app)
        vm.updateEqGain(-15f)
        vm.updateEqBand(0, 15f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(14f)
        vm.saveAudioFxPreset("Audio Only Bass", setOf(AudioFxDestination.AUDIO), saveAsDefault = false)
        val audioOnlyPreset = vm.uiState.value.customPresets.single { it.name == "Audio Only Bass" }
        vm.selectPreset(audioOnlyPreset)

        vm.saveAudioFxPreset(
            rawName = "",
            destinations = setOf(AudioFxDestination.VIDEO),
            saveAsDefault = true,
        )

        val repo = AudioFxRepository(app)
        val videoDefault = repo.loadDefaultConfig(AudioFxDestination.VIDEO)
        assertEquals("custom", videoDefault.selectedPresetId)
        assertEquals(-15f, videoDefault.equalizer.gainDb, 0.01f)
        assertEquals(15f, videoDefault.equalizer.bandsDb[0], 0.01f)
        assertTrue(videoDefault.sub.enabled)
        assertEquals(14f, videoDefault.sub.volumeDb, 0.01f)
    }

    @Test
    fun saveDialogShowsSaveAsDefaultOptionAndBadgeAndForwardsFlag() {
        var lastName: String? = null
        var lastDests: Set<AudioFxDestination>? = null
        var lastDefault = false

        composeRule.setContent {
            PlayFiTheme {
                AudioFxSaveDialog(
                    activeDestination = AudioFxDestination.AUDIO,
                    customPresets = emptyList(),
                    allPresets = BuiltInPresets.list,
                    selectedPresetId = "custom",
                    customDefaultDestinations = setOf(AudioFxDestination.AUDIO),
                    onSaveAudioFx = { name, dests, saveAsDefault ->
                        lastName = name
                        lastDests = dests
                        lastDefault = saveAsDefault
                    },
                    onSelectPreset = {},
                    onUpdateCustomPreset = {},
                    onRenameCustomPreset = { _, _ -> true },
                    onDismiss = {},
                )
            }
        }

        // Default badge shown only on Audio
        composeRule.onNodeWithTag("default_badge_dest_audio", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("save_as_default_checkbox").performScrollTo().assertIsDisplayed().assertIsOff()
        composeRule.onNodeWithText("Save Audio").assertIsDisplayed()

        // Toggle "Save as default" ON and check confirm button updates
        composeRule.onNodeWithTag("save_as_default_checkbox").performClick().assertIsOn()
        composeRule.onNodeWithText("Save Default (Audio)").assertIsDisplayed()

        // When Save as default is ON, checking Video replaces Audio (strictly single default target)
        composeRule.onNodeWithTag("save_target_checkbox_dest_video").performScrollTo().performClick()
        composeRule.onNodeWithTag("save_target_checkbox_dest_audio").performScrollTo().assertIsOff()
        composeRule.onNodeWithTag("save_target_checkbox_dest_video").performScrollTo().assertIsOn()
        composeRule.onNodeWithText("Save Default (Video)").assertIsDisplayed()

        // Quick row Save button on Inbuilt Speaker forwards saveAsDefault = true
        composeRule.onNodeWithTag("save_dest_speaker").performScrollTo().performClick()
        assertEquals("", lastName)
        assertEquals(setOf(AudioFxDestination.SPEAKER), lastDests)
        assertTrue(lastDefault)

        // Confirm button forwards the single checked destination (Video) with saveAsDefault = true
        composeRule.onNodeWithTag("audiofx_save_confirm_button").performClick()
        assertEquals(setOf(AudioFxDestination.VIDEO), lastDests)
        assertTrue(lastDefault)
    }
}
