package com.example

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.model.PlayFiTab
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import com.example.ui.screens.AudioFxScreen
import com.example.ui.theme.PlayFiTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class InbuiltSpeakerPresetVisibilityTest {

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

    private fun seedAllSevenCustomCombos(vm: PlayFiViewModel) {
        vm.switchDestination(AudioFxDestination.AUDIO)
        vm.updateEqGain(-3f)
        vm.saveAudioFxPreset("SpeakerTest A", setOf(AudioFxDestination.AUDIO), saveAsDefault = false)
        vm.saveAudioFxPreset(
            "SpeakerTest AV",
            setOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO),
            saveAsDefault = false,
        )
        vm.saveAudioFxPreset(
            "SpeakerTest AS",
            setOf(AudioFxDestination.AUDIO, AudioFxDestination.SPEAKER),
            saveAsDefault = false,
        )
        vm.saveAudioFxPreset(
            "SpeakerTest AVS",
            setOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO, AudioFxDestination.SPEAKER),
            saveAsDefault = false,
        )
        vm.switchDestination(AudioFxDestination.VIDEO)
        vm.updateEqGain(1f)
        vm.saveAudioFxPreset("SpeakerTest V", setOf(AudioFxDestination.VIDEO), saveAsDefault = false)
        vm.saveAudioFxPreset(
            "SpeakerTest VS",
            setOf(AudioFxDestination.VIDEO, AudioFxDestination.SPEAKER),
            saveAsDefault = false,
        )
        vm.switchDestination(AudioFxDestination.SPEAKER)
        vm.updateEqGain(-1f)
        vm.saveAudioFxPreset("SpeakerTest S", setOf(AudioFxDestination.SPEAKER), saveAsDefault = false)
    }

    @Test
    fun bothAudioAndVideoAudioFxShowAllCompatibleInbuiltSpeakerPresetsAndApplyWithoutOverwritingWiredConfigs() {
        val vm = PlayFiViewModel(app)
        seedAllSevenCustomCombos(vm)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }
        val byName = vm.uiState.value.customPresets.associateBy { it.name }

        // Save distinct wired/USB presets for Audio and Video first.
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()

        vm.openMedia(audioItem)
        vm.selectPreset(byName["SpeakerTest A"]!!)
        assertEquals(byName["SpeakerTest A"]!!.id, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)

        vm.openMedia(videoItem)
        vm.selectPreset(byName["SpeakerTest V"]!!)
        assertEquals(byName["SpeakerTest V"]!!.id, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Unplug headphones -> switch to INBUILT_SPEAKER while in active video playback.
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()

        val videoVisible = vm.uiState.value.visiblePresets
        val videoVisibleIds = videoVisible.map { it.id }.toSet()
        val allExpectedIds = setOf(BuiltInPresets.FLAT_ID) + byName.values.map { it.id }.toSet()
        assertEquals(allExpectedIds, videoVisibleIds)

        // Displayed config in Video AudioFX matches live unified DSP config.
        assertEquals(
            PlayFiPlaybackController.audioFxConfig.value.selectedPresetId,
            vm.uiState.value.displayedAudioFxConfig.selectedPresetId,
        )

        // Selecting any custom preset during Video-on-speaker updates live DSP & displayed config universally.
        vm.selectPreset(byName["SpeakerTest VS"]!!)
        assertEquals(byName["SpeakerTest VS"]!!.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(byName["SpeakerTest VS"]!!.id, vm.uiState.value.displayedAudioFxConfig.selectedPresetId)
        assertEquals(byName["SpeakerTest VS"]!!.id, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Editing EQ slider in Video AudioFX on speaker updates live DSP universally.
        vm.updateEqGain(-5f)
        assertEquals(-5f, vm.uiState.value.displayedAudioFxConfig.equalizer.gainDb, 0.001f)
        assertEquals(-5f, PlayFiPlaybackController.audioFxConfig.value.equalizer.gainDb, 0.001f)
        assertEquals(-5f, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.equalizer?.gainDb ?: 0f, 0.001f)

        // Selecting AVS custom preset applies universally to live DSP.
        vm.selectPreset(byName["SpeakerTest AVS"]!!)
        assertEquals(byName["SpeakerTest AVS"]!!.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(byName["SpeakerTest AVS"]!!.id, vm.uiState.value.displayedAudioFxConfig.selectedPresetId)
        assertEquals(byName["SpeakerTest AVS"]!!.id, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Resetting Video AudioFX on speaker resets unified config to Flat.
        vm.resetActiveAudioFx()
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Close video overlay -> Audio Player AudioFX on built-in speaker shows all presets universally.
        vm.closeVideoOverlay()
        vm.setAudioFxScreenVisible(true)
        assertEquals(allExpectedIds, vm.uiState.value.visiblePresets.map { it.id }.toSet())

        // Opening AudioFX from Videos tab (no video overlay playing) on built-in speaker shows all presets.
        vm.setAudioFxScreenVisible(false)
        vm.selectTab(PlayFiTab.VIDEOS)
        vm.setAudioFxScreenVisible(true)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(allExpectedIds, vm.uiState.value.visiblePresets.map { it.id }.toSet())
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.displayedAudioFxConfig.selectedPresetId)

        // Reconnect wired/USB -> keeps active unified config and all presets remain visible.
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(allExpectedIds, vm.uiState.value.visiblePresets.map { it.id }.toSet())
    }

    @Test
    fun audioFxScreenRendersAllCompatibleInbuiltSpeakerPresetChips() {
        val vm = PlayFiViewModel(app)
        seedAllSevenCustomCombos(vm)
        val byName = vm.uiState.value.customPresets.associateBy { it.name }

        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()
        vm.selectTab(PlayFiTab.VIDEOS)
        vm.setAudioFxScreenVisible(true)

        val state = vm.uiState.value
        composeRule.setContent {
            PlayFiTheme(darkTheme = true) {
                AudioFxScreen(
                    config = state.displayedAudioFxConfig,
                    presets = state.visiblePresets,
                    activeElement = state.activeAudioFxElement,
                    activeDestination = state.activeAudioFxDestination,
                    activeOutputRoute = state.activeOutputRoute,
                    onBack = {},
                    onToggleMaster = {},
                    onSelectPreset = {},
                    onUpdateCustomPreset = {},
                    onRenameCustomPreset = { _, _ -> true },
                    onUpdateEqGain = {},
                    onUpdateEqBand = { _, _ -> },
                    onSelectElement = {},
                    onToggleSub = {},
                    onUpdateSubVolume = {},
                    onUpdateSub32Hz = {},
                    onUpdateSub42Hz = {},
                    onUpdateSub52Hz = {},
                    onToggleTreble = {},
                    onUpdateTrebleGain = {},
                    onToggleChannel = {},
                    onSelectChannelMode = {},
                    onToggleAdjust = {},
                    onSelectAdjustPosition = {},
                    onOpenSaveDialog = {},
                    onResetAudioFx = {},
                    onOpenAbout = {},
                    onOpenPrivacyPolicy = {},
                )
            }
        }

        val expectedIds = listOf(
            BuiltInPresets.FLAT_ID,
            byName["SpeakerTest A"]!!.id,
            byName["SpeakerTest AS"]!!.id,
            byName["SpeakerTest VS"]!!.id,
            byName["SpeakerTest AVS"]!!.id,
            byName["SpeakerTest S"]!!.id,
        )
        expectedIds.forEach { presetId ->
            composeRule.onNodeWithTag("audiofx_preset_bar")
                .performScrollToNode(hasTestTag("preset_$presetId"))
            composeRule.onNodeWithTag("preset_$presetId").assertIsDisplayed()
        }
    }
}
