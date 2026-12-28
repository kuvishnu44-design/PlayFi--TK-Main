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
        vm.selectPreset(BuiltInPresets.standardMoviePreset)
        assertEquals(BuiltInPresets.STANDARD_MOVIE_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Unplug headphones -> switch to INBUILT_SPEAKER while in active video playback.
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()

        val videoVisible = vm.uiState.value.visiblePresets
        val videoVisibleIds = videoVisible.map { it.id }.toSet()
        assertEquals(
            setOf(
                BuiltInPresets.MONO_SPEAKER_ID,
                BuiltInPresets.MONO_SPEAKER_REVERB_ID,
                byName["SpeakerTest VS"]!!.id,
                byName["SpeakerTest AVS"]!!.id,
                byName["SpeakerTest S"]!!.id,
            ),
            videoVisibleIds,
        )
        // Wired/USB-only and Audio+Speaker-only presets must not appear in Video AudioFX on speaker.
        assertFalse(BuiltInPresets.FLAT_ID in videoVisibleIds)
        assertFalse(BuiltInPresets.STANDARD_MOVIE_ID in videoVisibleIds)
        assertFalse(byName["SpeakerTest A"]!!.id in videoVisibleIds)
        assertFalse(byName["SpeakerTest V"]!!.id in videoVisibleIds)
        assertFalse(byName["SpeakerTest AV"]!!.id in videoVisibleIds)
        assertFalse(byName["SpeakerTest AS"]!!.id in videoVisibleIds)

        // Displayed config in Video AudioFX reflects live SPEAKER config, not stale wired/USB VIDEO config.
        assertEquals(
            PlayFiPlaybackController.audioFxConfig.value.selectedPresetId,
            vm.uiState.value.displayedAudioFxConfig.selectedPresetId,
        )

        // Selecting Mono Speaker Reverb during Video-on-speaker updates live DSP & displayed config
        // while keeping wired/USB VIDEO config intact.
        vm.selectPreset(BuiltInPresets.monoSpeakerReverbPreset)
        assertEquals(BuiltInPresets.MONO_SPEAKER_REVERB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_REVERB_ID, vm.uiState.value.displayedAudioFxConfig.selectedPresetId)
        assertEquals(BuiltInPresets.STANDARD_MOVIE_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Editing EQ slider in Video AudioFX on speaker edits SPEAKER without clobbering wired/USB VIDEO.
        vm.updateEqGain(-5f)
        assertEquals(-5f, vm.uiState.value.displayedAudioFxConfig.equalizer.gainDb, 0.001f)
        assertEquals(-5f, PlayFiPlaybackController.audioFxConfig.value.equalizer.gainDb, 0.001f)
        assertEquals(BuiltInPresets.STANDARD_MOVIE_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Selecting Video & Inbuilt Speaker custom preset applies to SPEAKER and live DSP.
        vm.selectPreset(byName["SpeakerTest VS"]!!)
        assertEquals(byName["SpeakerTest VS"]!!.id, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(byName["SpeakerTest VS"]!!.id, vm.uiState.value.displayedAudioFxConfig.selectedPresetId)
        assertEquals(BuiltInPresets.STANDARD_MOVIE_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Resetting Video AudioFX on speaker resets SPEAKER without wiping wired/USB VIDEO.
        vm.resetActiveAudioFx()
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(BuiltInPresets.STANDARD_MOVIE_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Close video overlay -> Audio Player AudioFX on built-in speaker.
        vm.closeVideoOverlay()
        vm.setAudioFxScreenVisible(true)
        assertEquals(AudioFxDestination.SPEAKER, vm.uiState.value.activeAudioFxDestination)
        val audioVisibleIds = vm.uiState.value.visiblePresets.map { it.id }.toSet()
        assertEquals(
            setOf(
                BuiltInPresets.MONO_SPEAKER_ID,
                BuiltInPresets.MONO_SPEAKER_REVERB_ID,
                byName["SpeakerTest AS"]!!.id,
                byName["SpeakerTest AVS"]!!.id,
                byName["SpeakerTest S"]!!.id,
            ),
            audioVisibleIds,
        )
        assertFalse(BuiltInPresets.FLAT_ID in audioVisibleIds)
        assertFalse(byName["SpeakerTest VS"]!!.id in audioVisibleIds)
        assertFalse(byName["SpeakerTest A"]!!.id in audioVisibleIds)
        assertFalse(byName["SpeakerTest V"]!!.id in audioVisibleIds)
        assertFalse(byName["SpeakerTest AV"]!!.id in audioVisibleIds)

        // Opening AudioFX from Videos tab (no video overlay playing) on built-in speaker
        // still shows all Video-compatible Inbuilt Speaker presets and live Speaker config.
        vm.setAudioFxScreenVisible(false)
        vm.selectTab(PlayFiTab.VIDEOS)
        vm.setAudioFxScreenVisible(true)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(videoVisibleIds, vm.uiState.value.visiblePresets.map { it.id }.toSet())
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, vm.uiState.value.displayedAudioFxConfig.selectedPresetId)

        // Reconnect wired/USB while browsing Video AudioFX from Videos tab -> live DSP restores saved VIDEO preset
        // and visiblePresets refreshes automatically to wired/USB Video presets.
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(BuiltInPresets.STANDARD_MOVIE_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(BuiltInPresets.STANDARD_MOVIE_ID, vm.uiState.value.displayedAudioFxConfig.selectedPresetId)
        assertTrue(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.STANDARD_MOVIE_ID })
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MONO_SPEAKER_ID })
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MONO_SPEAKER_REVERB_ID })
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
            BuiltInPresets.MONO_SPEAKER_ID,
            BuiltInPresets.MONO_SPEAKER_REVERB_ID,
            byName["SpeakerTest VS"]!!.id,
            byName["SpeakerTest AVS"]!!.id,
            byName["SpeakerTest S"]!!.id,
        )
        expectedIds.forEach { presetId ->
            composeRule.onNodeWithTag("audiofx_preset_bar")
                .performScrollToNode(hasTestTag("preset_$presetId"))
            composeRule.onNodeWithTag("preset_$presetId").assertIsDisplayed()
        }
        composeRule.onNodeWithTag("preset_${BuiltInPresets.FLAT_ID}").assertDoesNotExist()
        composeRule.onNodeWithTag("preset_${byName["SpeakerTest AS"]!!.id}").assertDoesNotExist()
    }
}
