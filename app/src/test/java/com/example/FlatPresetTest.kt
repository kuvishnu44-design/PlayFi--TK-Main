package com.example

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AdjustPosition
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxElement
import com.example.audio.AudioFxRepository
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import com.example.ui.screens.AudioFxSaveDialog
import com.example.ui.screens.AudioFxScreen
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FlatPresetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun flatIsSoleBuiltInPresetAndIsDefaultAcrossAllDestinations() {
        val list = BuiltInPresets.list
        assertEquals(1, list.size)
        assertEquals("flat", list[0].id)
        assertEquals("Flat", list[0].name)

        val flat = BuiltInPresets.flatPreset
        assertFalse(flat.isCustom)
        assertFalse(flat.audioOnly)
        assertTrue(flat.supportsAudio)
        assertTrue(flat.supportsVideo)
        assertTrue(flat.supportsSpeaker)
        assertTrue(flat.saveForAudioAndVideo)
        assertTrue(flat.saveForAllDestinations)
        assertFalse(flat.saveAsDefaultForAllDestinations)
        assertTrue(flat.showCompatibilityIcons)

        // 1. Equalizer: ON, 0 dB overall, all 10 bands 0 dB
        assertEquals(0f, flat.gainDb, 0.001f)
        assertEquals(List(10) { 0f }, flat.bandsDb)

        // 2. Reverb: OFF, 0% wet
        assertFalse(flat.reverb!!.enabled)
        assertEquals(0f, flat.reverb.volumePercent, 0.001f)

        // 3. Sub Bass: OFF
        val sub = flat.sub!!
        assertFalse(sub.enabled)
        assertEquals(0f, sub.volumeDb, 0.001f)
        assertEquals(0f, sub.gain32HzDb, 0.001f)
        assertEquals(0f, sub.gain42HzDb, 0.001f)
        assertEquals(0f, sub.gain52HzDb, 0.001f)
        assertFalse(sub.monoSubEnabled)

        // 4. Treble: OFF
        assertFalse(flat.treble!!.enabled)
        assertEquals(0f, flat.treble.gainDb, 0.001f)

        // 5. Channel Output & Adjust: explicitly neutral (STEREO / CENTER)
        assertTrue(flat.channel!!.enabled)
        assertEquals(ChannelMode.STEREO, flat.channel.mode)
        assertTrue(flat.adjust!!.enabled)
        assertEquals(AdjustPosition.CENTER, flat.adjust.position)

        // Default config across Audio, Video, and Inbuilt Speaker is Flat
        AudioFxDestination.entries.forEach { dest ->
            val cfg = BuiltInPresets.defaultConfigFor(dest)
            assertTrue(cfg.masterEnabled)
            assertEquals(BuiltInPresets.FLAT_ID, cfg.selectedPresetId)
            assertTrue(cfg.equalizer.enabled)
            assertEquals(0f, cfg.equalizer.gainDb, 0.001f)
            assertEquals(List(10) { 0f }, cfg.equalizer.bandsDb)
            assertFalse(cfg.reverb.enabled)
            assertEquals(0f, cfg.reverb.volumePercent, 0.001f)
            assertFalse(cfg.sub.enabled)
            assertFalse(cfg.treble.enabled)
        }
    }

    @Test
    fun appStartsWithFlatAcrossAudioVideoSpeakerAndDoesNotSwitchOnModeChange() {
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        // Automatically loaded Flat across Audio, Video, and Inbuilt Speaker
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]?.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.audioFxConfig.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Switching playback modes keeps Flat across Audio, Video, and Speaker
        vm.openMedia(audioItem)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        vm.openMedia(videoItem)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        vm.switchDestination(AudioFxDestination.SPEAKER)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
    }

    @Test
    fun selectingFlatAppliesToActiveDestinationPreservesChannelAndPersistsAcrossRestart() {
        val vm = PlayFiViewModel(app)

        // Move Audio, Video, and Speaker away from Flat and set custom Channel Output
        vm.switchDestination(AudioFxDestination.VIDEO)
        vm.updateEqGain(4f)
        vm.toggleReverbEnabled()

        vm.switchDestination(AudioFxDestination.SPEAKER)
        vm.updateEqGain(-3f)
        vm.toggleSubEnabled()
        vm.selectChannelMode(ChannelMode.MONO)

        vm.switchDestination(AudioFxDestination.AUDIO)
        vm.updateEqGain(6f)
        vm.toggleSubEnabled()
        vm.selectChannelMode(ChannelMode.MONO)

        // Select Flat on each destination -> restores full neutral Flat (including STEREO & CENTER)
        vm.selectAdjustPosition(AdjustPosition.LEFT)
        vm.selectPreset(BuiltInPresets.flatPreset)
        vm.switchDestination(AudioFxDestination.VIDEO)
        vm.selectPreset(BuiltInPresets.flatPreset)
        vm.switchDestination(AudioFxDestination.SPEAKER)
        vm.selectPreset(BuiltInPresets.flatPreset)

        val audioCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]!!
        val videoCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]!!
        val speakerCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]!!

        listOf(audioCfg, videoCfg, speakerCfg).forEach { cfg ->
            assertEquals(BuiltInPresets.FLAT_ID, cfg.selectedPresetId)
            assertTrue(cfg.masterEnabled)
            assertTrue(cfg.equalizer.enabled)
            assertEquals(0f, cfg.equalizer.gainDb, 0.001f)
            assertEquals(List(10) { 0f }, cfg.equalizer.bandsDb)
            assertFalse(cfg.reverb.enabled)
            assertEquals(0f, cfg.reverb.volumePercent, 0.001f)
            assertFalse(cfg.sub.enabled)
            assertEquals(0f, cfg.sub.volumeDb, 0.001f)
            assertFalse(cfg.treble.enabled)
            assertEquals(0f, cfg.treble.gainDb, 0.001f)
            assertTrue(cfg.channel.enabled)
            assertEquals(ChannelMode.STEREO, cfg.channel.mode)
            assertTrue(cfg.adjust.enabled)
            assertEquals(AdjustPosition.CENTER, cfg.adjust.position)
        }

        // Restart persistence check — Flat does NOT create custom Save as Default entries
        val restarted = PlayFiViewModel(app)
        val repo = AudioFxRepository(app)
        AudioFxDestination.entries.forEach { dest ->
            assertEquals(BuiltInPresets.FLAT_ID, restarted.uiState.value.destinationConfigs[dest]?.selectedPresetId)
            assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(dest).selectedPresetId)
            assertFalse(repo.hasCustomDefault(dest))
        }
        assertTrue(restarted.uiState.value.customDefaultDestinations.isEmpty())
        assertEquals(ChannelMode.STEREO, repo.loadConfig(AudioFxDestination.AUDIO).channel.mode)
        assertEquals(AdjustPosition.CENTER, repo.loadConfig(AudioFxDestination.AUDIO).adjust.position)

        // Resetting each destination restores its Flat factory default
        AudioFxDestination.entries.forEach { dest ->
            restarted.switchDestination(dest)
            restarted.updateEqGain(5f)
            restarted.resetActiveAudioFx()
            assertEquals(BuiltInPresets.FLAT_ID, restarted.uiState.value.audioFxConfig.selectedPresetId)
        }
    }

    @Test
    fun flatDspProcessesNeutralTransparentOutputWithZeroReverbSubOrTreble() {
        val sr = 48_000f
        val frames = 512
        val flatCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)

        // Reverb processor emits strictly 0% wet signal
        val reverbOnly = PlayFiSmoothReverbProcessor(sr).apply {
            applyState(flatCfg.reverb, masterEnabled = true)
        }
        val input = FloatArray(frames * 2) { idx ->
            (0.25 * sin(2.0 * PI * 440.0 * (idx / 2) / sr)).toFloat()
        }
        val reverbOut = input.copyOf()
        reverbOnly.processBlock(reverbOut, frames)
        for (i in input.indices) {
            assertEquals(input[i], reverbOut[i], 1e-6f)
        }

        // Full DSP processor stays finite, unity-transparent (no boost/cut/reverb tail)
        val dsp = PlayFiDspProcessor(sr).apply { applyConfig(flatCfg) }
        val buf = FloatArray(frames * 2)
        for (b in 0 until 20) {
            for (i in 0 until frames) {
                val s = (0.25 * sin(2.0 * PI * 440.0 * (b * frames + i) / sr)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            dsp.processBlock(buf, frames)
        }
        var maxPeak = 0f
        for (i in 0 until frames) {
            assertTrue(buf[i * 2].isFinite())
            maxPeak = maxOf(maxPeak, abs(buf[i * 2]))
        }
        assertEquals(0.25f, maxPeak, 0.015f)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenDisplaysFlatWithThreeCompatibilityIcons() {
        val vm = PlayFiViewModel(app)

        composeRule.setContent {
            PlayFiTheme {
                var activeElement by remember { mutableStateOf(AudioFxElement.REVERB) }
                var cfg by remember { mutableStateOf(vm.uiState.value.audioFxConfig) }
                AudioFxScreen(
                    config = cfg,
                    presets = vm.uiState.value.visiblePresets,
                    activeElement = activeElement,
                    activeDestination = AudioFxDestination.AUDIO,
                    onBack = {},
                    onToggleMaster = {},
                    onSelectPreset = { preset ->
                        vm.selectPreset(preset)
                        cfg = vm.uiState.value.audioFxConfig
                    },
                    onUpdateCustomPreset = {},
                    onRenameCustomPreset = { _, _ -> true },
                    onUpdateEqGain = {},
                    onUpdateEqBand = { _, _ -> },
                    onSelectElement = { activeElement = it },
                    onToggleReverb = {},
                    onUpdateReverbVolume = {},
                    onUpdateReverbDistance = {},
                    onUpdateReverbSpread = {},
                    onToggleSub = {},
                    onToggleMonoSub = {},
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
                )
            }
        }
        composeRule.waitForIdle()

        // Verify Flat shows Audio, Video, and Speaker compatibility icons
        composeRule.onNodeWithTag("audiofx_preset_bar")
            .performScrollToNode(hasTestTag("preset_flat"))
        composeRule.onNodeWithTag("preset_flat").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_flat_audio_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_flat_video_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_flat_speaker_icon", useUnmergedTree = true).assertIsDisplayed()

        // Select Flat and verify all 11 EQ columns are 0 dB and Reverb, Sub, and Treble are OFF
        composeRule.onNodeWithTag("preset_flat").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("0").assertCountEquals(11)
        composeRule.onNodeWithTag("reverb_toggle_switch").assertIsOff()
        composeRule.onNodeWithText("0%").assertIsDisplayed()

        composeRule.onNodeWithTag("element_sub").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sub_toggle_switch").assertIsOff()

        composeRule.onNodeWithTag("element_treble").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("treble_toggle_switch").assertIsOff()
    }

    @Test
    fun saveDialogPreselectsAllThreeDestinationsForFlat() {
        var savedDests: Set<AudioFxDestination>? = null
        var savedAsDefault = false

        composeRule.setContent {
            PlayFiTheme {
                AudioFxSaveDialog(
                    activeDestination = AudioFxDestination.AUDIO,
                    customPresets = emptyList(),
                    allPresets = BuiltInPresets.list,
                    selectedPresetId = BuiltInPresets.FLAT_ID,
                    customDefaultDestinations = emptySet(),
                    onSaveAudioFx = { _, dests, saveAsDefault ->
                        savedDests = dests
                        savedAsDefault = saveAsDefault
                    },
                    onSelectPreset = {},
                    onUpdateCustomPreset = {},
                    onRenameCustomPreset = { _, _ -> true },
                    onDismiss = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("save_target_checkbox_dest_audio").performScrollTo().assertIsOn()
        composeRule.onNodeWithTag("save_target_checkbox_dest_video").performScrollTo().assertIsOn()
        composeRule.onNodeWithTag("save_target_checkbox_dest_speaker").performScrollTo().assertIsOn()
        composeRule.onNodeWithTag("save_as_default_checkbox").performScrollTo().assertIsOff()
        composeRule.onNodeWithText("Save (3)").assertIsDisplayed()

        composeRule.onNodeWithTag("audiofx_save_confirm_button").performClick()
        assertEquals(
            setOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO, AudioFxDestination.SPEAKER),
            savedDests,
        )
        assertFalse(savedAsDefault)
    }

    @Test
    fun flatResetsAllFxAndMutedBalanceAcrossAllFourPlaybackDeviceCombos() {
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        val combos = listOf(
            audioItem to AudioOutputRoute.INBUILT_SPEAKER,
            audioItem to AudioOutputRoute.WIRED_OR_USB,
            videoItem to AudioOutputRoute.INBUILT_SPEAKER,
            videoItem to AudioOutputRoute.WIRED_OR_USB,
        )

        for ((item, route) in combos) {
            PlayFiPlaybackController.setActiveOutputRouteInternal(route)
            vm.openMedia(item)

            // Dirty every single AudioFX module including MONO and LEFT (which silences right side)
            vm.toggleMasterAudioFx()
            vm.updateEqGain(6f)
            vm.updateEqBand(0, 10f)
            vm.toggleReverbEnabled()
            vm.updateReverbVolume(85f)
            vm.toggleSubEnabled()
            vm.updateSubVolume(12f)
            vm.toggleMonoSubEnabled()
            vm.toggleTrebleEnabled()
            vm.updateTrebleGain(8f)
            vm.selectChannelMode(ChannelMode.MONO)
            vm.selectAdjustPosition(AdjustPosition.LEFT)

            // Select Flat -> must immediately restore completely neutral, unmuted state
            vm.selectPreset(BuiltInPresets.flatPreset)

            val live = PlayFiPlaybackController.audioFxConfig.value
            assertTrue("Combo ${item.type}+$route: masterEnabled", live.masterEnabled)
            assertEquals("Combo ${item.type}+$route: presetId", BuiltInPresets.FLAT_ID, live.selectedPresetId)
            assertTrue("Combo ${item.type}+$route: eq enabled", live.equalizer.enabled)
            assertEquals("Combo ${item.type}+$route: eq gain", 0f, live.equalizer.gainDb, 0.001f)
            assertEquals("Combo ${item.type}+$route: eq bands", List(10) { 0f }, live.equalizer.bandsDb)
            assertFalse("Combo ${item.type}+$route: reverb off", live.reverb.enabled)
            assertEquals("Combo ${item.type}+$route: reverb vol", 0f, live.reverb.volumePercent, 0.001f)
            assertFalse("Combo ${item.type}+$route: sub off", live.sub.enabled)
            assertFalse("Combo ${item.type}+$route: monoSub off", live.sub.monoSubEnabled)
            assertEquals("Combo ${item.type}+$route: sub vol", 0f, live.sub.volumeDb, 0.001f)
            assertFalse("Combo ${item.type}+$route: treble off", live.treble.enabled)
            assertEquals("Combo ${item.type}+$route: treble gain", 0f, live.treble.gainDb, 0.001f)
            assertTrue("Combo ${item.type}+$route: channel enabled", live.channel.enabled)
            assertEquals("Combo ${item.type}+$route: channel stereo", ChannelMode.STEREO, live.channel.mode)
            assertTrue("Combo ${item.type}+$route: adjust enabled", live.adjust.enabled)
            assertEquals("Combo ${item.type}+$route: adjust center", AdjustPosition.CENTER, live.adjust.position)

            // Switching route after Flat must keep Flat active
            val nextRoute = if (route == AudioOutputRoute.INBUILT_SPEAKER) {
                AudioOutputRoute.WIRED_OR_USB
            } else {
                AudioOutputRoute.INBUILT_SPEAKER
            }
            PlayFiPlaybackController.setActiveOutputRouteInternal(nextRoute)
            assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        }

        // Verify updateCustomPreset syncs all destinations uniformly
        vm.updateEqBand(3, 7f)
        vm.saveCustomPreset("Unified Custom")
        val presetId = vm.uiState.value.customPresets.single { it.name == "Unified Custom" }.id
        vm.updateEqBand(3, 11f)
        vm.updateCustomPreset(presetId)
        AudioFxDestination.entries.forEach { dest ->
            assertEquals(11f, vm.uiState.value.destinationConfigs[dest]?.equalizer?.bandsDb?.get(3) ?: 0f, 0.001f)
        }
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }
}
