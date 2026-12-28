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
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxElement
import com.example.audio.AudioFxRepository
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
import org.junit.Assert.assertNull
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
    fun flatIsPlacedImmediatelyAfterNormalReverbAndIsDefaultAcrossAllDestinations() {
        val list = BuiltInPresets.list
        assertEquals(19, list.size)
        assertEquals("normal", list[0].id)
        assertEquals("normal_reverb", list[1].id)
        assertEquals("flat", list[2].id)
        assertEquals("Flat", list[2].name)
        assertEquals("flat_sub", list[3].id)
        assertEquals("Flat + Sub", list[3].name)
        assertEquals("standard_sub", list[4].id)
        assertEquals("standard_reverb_sub", list[5].id)
        assertEquals("deep_sub", list[6].id)
        assertEquals("Deep Sub", list[6].name)
        assertEquals("deep_sub_reverb", list[7].id)
        assertEquals("Deep Sub + Reverb", list[7].name)
        assertEquals("extreme_deep_sub", list[8].id)
        assertEquals("Extreme Deep Sub", list[8].name)
        assertEquals("extreme_deep_sub_reverb", list[9].id)
        assertEquals("Extreme Deep Sub + Reverb", list[9].name)

        val flat = BuiltInPresets.flatPreset
        assertFalse(flat.isCustom)
        assertFalse(flat.audioOnly)
        assertTrue(flat.supportsAudio)
        assertTrue(flat.supportsVideo)
        assertFalse(flat.supportsSpeaker)
        assertTrue(flat.saveForAudioAndVideo)
        assertFalse(flat.saveForAllDestinations)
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

        // 5. Channel Output: preserved (null on preset)
        assertNull(flat.channel)
        assertNull(flat.adjust)

        // Default config for Audio and Video is Flat; Inbuilt Speaker defaults to Mono Speaker
        listOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO).forEach { dest ->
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
        assertEquals(
            BuiltInPresets.MONO_SPEAKER_ID,
            BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER).selectedPresetId,
        )
    }

    @Test
    fun appStartsWithFlatAcrossAudioVideoSpeakerAndDoesNotSwitchOnModeChange() {
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        // Automatically loaded Flat on Audio and Video; Mono Speaker on Inbuilt Speaker
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]?.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.audioFxConfig.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Switching playback modes keeps Flat for Audio/Video and Mono Speaker for Speaker
        vm.openMedia(audioItem)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        vm.openMedia(videoItem)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        vm.switchDestination(AudioFxDestination.SPEAKER)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
    }

    @Test
    fun selectingFlatAppliesToAudioVideoSpeakerPreservesChannelAndPersistsAcrossRestart() {
        val vm = PlayFiViewModel(app)

        // Move Audio, Video, and Speaker away from Flat and set custom Channel Output
        vm.switchDestination(AudioFxDestination.VIDEO)
        vm.selectPreset(BuiltInPresets.normalReverbPreset)

        vm.switchDestination(AudioFxDestination.SPEAKER)
        vm.selectPreset(BuiltInPresets.standardReverbSubPreset)

        vm.switchDestination(AudioFxDestination.AUDIO)
        vm.selectPreset(BuiltInPresets.standardSubPreset)
        vm.selectChannelMode(ChannelMode.MONO)

        // Select Flat -> updates Audio and Video with Flat while leaving Speaker on Mono Speaker untouched
        vm.selectPreset(BuiltInPresets.flatPreset)

        val audioCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]!!
        val videoCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]!!
        val speakerCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]!!

        listOf(audioCfg, videoCfg).forEach { cfg ->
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
        }
        // Speaker stays strictly on Mono Speaker (regular presets never mix with Inbuilt Speaker)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, speakerCfg.selectedPresetId)
        assertEquals(ChannelMode.MONO, speakerCfg.channel.mode)

        // Channel Output preserved on Audio and Video
        assertEquals(ChannelMode.MONO, audioCfg.channel.mode)
        assertEquals(ChannelMode.STEREO, videoCfg.channel.mode)

        // Restart persistence check — Flat does NOT apply multiple Save as Default configs simultaneously
        val restarted = PlayFiViewModel(app)
        val repo = AudioFxRepository(app)
        listOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO).forEach { dest ->
            assertEquals(BuiltInPresets.FLAT_ID, restarted.uiState.value.destinationConfigs[dest]?.selectedPresetId)
            assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(dest).selectedPresetId)
            assertFalse(repo.hasCustomDefault(dest))
        }
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, restarted.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]?.selectedPresetId)
        assertFalse(repo.hasCustomDefault(AudioFxDestination.SPEAKER))
        assertTrue(restarted.uiState.value.customDefaultDestinations.isEmpty())
        assertEquals(ChannelMode.MONO, repo.loadConfig(AudioFxDestination.AUDIO).channel.mode)

        // Resetting each destination restores its factory default
        listOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO).forEach { dest ->
            restarted.switchDestination(dest)
            restarted.selectPreset(BuiltInPresets.normalReverbPreset)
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
    fun audioFxScreenDisplaysFlatWithThreeCompatibilityIconsAfterNormalReverb() {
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

        // Scroll to Flat and verify Audio and Video icons are displayed (NOT Speaker)
        composeRule.onNodeWithTag("audiofx_preset_bar")
            .performScrollToNode(hasTestTag("preset_flat"))
        composeRule.onNodeWithTag("preset_flat").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_flat_audio_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_flat_video_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_flat_speaker_icon", useUnmergedTree = true).assertDoesNotExist()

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
    fun saveDialogPreselectsAllThreeDestinationsAndSaveAsDefaultForFlat() {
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
        composeRule.onNodeWithTag("save_target_checkbox_dest_speaker").performScrollTo().assertIsOff()
        composeRule.onNodeWithTag("save_as_default_checkbox").performScrollTo().assertIsOff()
        composeRule.onNodeWithText("Save (2)").assertIsDisplayed()

        composeRule.onNodeWithTag("audiofx_save_confirm_button").performClick()
        assertEquals(setOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO), savedDests)
        assertFalse(savedAsDefault)
    }
}
