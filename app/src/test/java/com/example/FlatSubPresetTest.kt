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
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxElement
import com.example.audio.AudioFxRepository
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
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
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FlatSubPresetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun flatSubIsPlacedImmediatelyAfterFlatWithExactSettingsAndCompatibility() {
        val list = BuiltInPresets.list
        assertEquals(19, list.size)
        assertEquals("normal", list[0].id)
        assertEquals("normal_reverb", list[1].id)
        assertEquals("flat", list[2].id)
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

        // Compatible with both Audio and Video playback
        val videoList = BuiltInPresets.presetsFor(AudioFxDestination.VIDEO)
        assertEquals(listOf("normal", "normal_reverb", "flat", "flat_sub", "movie", "movie_minimal_reverb", "standard_movie", "standard_movie_reverb"), videoList.map { it.id })

        val preset = BuiltInPresets.flatSubPreset
        assertFalse(preset.isCustom)
        assertFalse(preset.audioOnly)
        assertTrue(preset.supportsAudio)
        assertTrue(preset.supportsVideo)
        assertFalse(preset.supportsSpeaker)
        assertTrue(preset.saveForAudioAndVideo)
        assertFalse(preset.saveForAllDestinations)
        assertTrue(preset.showCompatibilityIcons)

        // 1. Equalizer: ON, 0 dB overall, all 10 bands 0 dB
        assertEquals(0f, preset.gainDb, 0.001f)
        assertEquals(List(10) { 0f }, preset.bandsDb)

        // 2. Reverb: OFF, 0% wet
        val reverb = preset.reverb!!
        assertFalse(reverb.enabled)
        assertEquals(0f, reverb.volumePercent, 0.001f)

        // 3. Sub Bass: ON, Volume +12 dB, 32 Hz +12 dB, 42 Hz +12 dB, 52 Hz +12 dB, Mono Sub ON
        val sub = preset.sub!!
        assertTrue(sub.enabled)
        assertEquals(12f, sub.volumeDb, 0.001f)
        assertEquals(12f, sub.gain32HzDb, 0.001f)
        assertEquals(12f, sub.gain42HzDb, 0.001f)
        assertEquals(12f, sub.gain52HzDb, 0.001f)
        assertTrue(sub.monoSubEnabled)

        // 4. Treble: OFF
        val treble = preset.treble!!
        assertFalse(treble.enabled)
        assertEquals(0f, treble.gainDb, 0.001f)

        // 5. Channel & Adjust preserved (null on preset)
        assertNull(preset.channel)
        assertNull(preset.adjust)
    }

    @Test
    fun selectingFlatSubAppliesImmediatelyToAudioAndVideoPreservesChannelAndPersistsAcrossRestart() {
        val vm = PlayFiViewModel(app)

        // App starts with Flat unchanged as default
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.audioFxConfig.selectedPresetId)

        // Audio destination: customize Channel Output -> Mono, select Flat + Sub
        vm.switchDestination(AudioFxDestination.AUDIO)
        vm.selectChannelMode(ChannelMode.MONO)
        vm.selectPreset(BuiltInPresets.flatSubPreset)

        val audioCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]!!
        assertEquals(BuiltInPresets.FLAT_SUB_ID, audioCfg.selectedPresetId)
        assertTrue(audioCfg.masterEnabled)
        assertTrue(audioCfg.equalizer.enabled)
        assertEquals(0f, audioCfg.equalizer.gainDb, 0.001f)
        assertEquals(List(10) { 0f }, audioCfg.equalizer.bandsDb)
        assertFalse(audioCfg.reverb.enabled)
        assertEquals(0f, audioCfg.reverb.volumePercent, 0.001f)
        assertTrue(audioCfg.sub.enabled)
        assertEquals(12f, audioCfg.sub.volumeDb, 0.001f)
        assertEquals(12f, audioCfg.sub.gain32HzDb, 0.001f)
        assertEquals(12f, audioCfg.sub.gain42HzDb, 0.001f)
        assertEquals(12f, audioCfg.sub.gain52HzDb, 0.001f)
        assertTrue(audioCfg.sub.monoSubEnabled)
        assertFalse(audioCfg.treble.enabled)
        assertEquals(0f, audioCfg.treble.gainDb, 0.001f)
        assertEquals(ChannelMode.MONO, audioCfg.channel.mode)
        assertEquals(BuiltInPresets.FLAT_SUB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Selecting Flat + Sub saves for BOTH Audio and Video (and leaves Inbuilt Speaker on Flat)
        val videoCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]!!
        assertEquals(BuiltInPresets.FLAT_SUB_ID, videoCfg.selectedPresetId)
        assertTrue(videoCfg.sub.enabled)
        assertEquals(12f, videoCfg.sub.volumeDb, 0.001f)
        assertEquals(12f, videoCfg.sub.gain32HzDb, 0.001f)
        assertEquals(12f, videoCfg.sub.gain42HzDb, 0.001f)
        assertEquals(12f, videoCfg.sub.gain52HzDb, 0.001f)
        assertTrue(videoCfg.sub.monoSubEnabled)
        assertFalse(videoCfg.reverb.enabled)
        assertFalse(videoCfg.treble.enabled)
        assertEquals(ChannelMode.STEREO, videoCfg.channel.mode)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]?.selectedPresetId)

        // Repository rejects Flat + Sub under Inbuilt Speaker
        val repo = AudioFxRepository(app)
        repo.saveConfig(AudioFxDestination.SPEAKER, audioCfg)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, repo.loadConfig(AudioFxDestination.SPEAKER).selectedPresetId)

        // Restart persistence check
        val restarted = PlayFiViewModel(app)
        assertEquals(BuiltInPresets.FLAT_SUB_ID, restarted.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_SUB_ID, restarted.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, restarted.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]?.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_SUB_ID, repo.loadConfig(AudioFxDestination.AUDIO).selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_SUB_ID, repo.loadConfig(AudioFxDestination.VIDEO).selectedPresetId)
        assertEquals(12f, repo.loadConfig(AudioFxDestination.AUDIO).sub.volumeDb, 0.001f)
        assertEquals(12f, repo.loadConfig(AudioFxDestination.AUDIO).sub.gain32HzDb, 0.001f)
        assertEquals(12f, repo.loadConfig(AudioFxDestination.AUDIO).sub.gain42HzDb, 0.001f)
        assertEquals(12f, repo.loadConfig(AudioFxDestination.AUDIO).sub.gain52HzDb, 0.001f)
        assertTrue(repo.loadConfig(AudioFxDestination.AUDIO).sub.monoSubEnabled)
        assertEquals(ChannelMode.MONO, repo.loadConfig(AudioFxDestination.AUDIO).channel.mode)
    }

    @Test
    fun flatSubDspBoostsSubBassCleanlyWithZeroReverbAndFlatMidHighs() {
        val sr = 48_000f
        val frames = 512
        val flatCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        val preset = BuiltInPresets.flatSubPreset
        val flatSubCfg = flatCfg.copy(
            selectedPresetId = preset.id,
            equalizer = flatCfg.equalizer.copy(enabled = true, gainDb = preset.gainDb, bandsDb = preset.bandsDb),
            reverb = preset.reverb!!,
            sub = preset.sub!!,
            treble = preset.treble!!,
        )

        // 1. Reverb processor emits strictly 0% wet signal
        val reverbOnly = PlayFiSmoothReverbProcessor(sr).apply {
            applyState(flatSubCfg.reverb, masterEnabled = true)
        }
        val input = FloatArray(frames * 2) { idx ->
            (0.25 * sin(2.0 * PI * 440.0 * (idx / 2) / sr)).toFloat()
        }
        val reverbOut = input.copyOf()
        reverbOnly.processBlock(reverbOut, frames)
        for (i in input.indices) {
            assertEquals(input[i], reverbOut[i], 1e-6f)
        }

        // 2. 42 Hz sub-bass tone gets strong clean boost vs Flat, without clipping
        fun measureRmsAndPeak(cfg: com.example.audio.AudioFxConfig, freqHz: Double, amp: Double): Pair<Double, Float> {
            val dsp = PlayFiDspProcessor(sr).apply { applyConfig(cfg) }
            val buf = FloatArray(frames * 2)
            var sumSq = 0.0
            var count = 0
            var peak = 0f
            for (b in 0 until 40) {
                for (i in 0 until frames) {
                    val s = (amp * sin(2.0 * PI * freqHz * (b * frames + i) / sr)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                dsp.processBlock(buf, frames)
                if (b >= 20) {
                    for (i in 0 until frames) {
                        val l = buf[i * 2]
                        assertTrue("DSP output must remain finite", l.isFinite())
                        peak = maxOf(peak, abs(l))
                        sumSq += (l * l).toDouble()
                        count++
                    }
                }
            }
            return sqrt(sumSq / count) to peak
        }

        val (flat42Rms, _) = measureRmsAndPeak(flatCfg, 42.0, 0.08)
        val (sub42Rms, sub42Peak) = measureRmsAndPeak(flatSubCfg, 42.0, 0.08)
        assertTrue(
            "Flat + Sub must strongly boost 42 Hz sub-bass (flat=$flat42Rms, flatSub=$sub42Rms)",
            sub42Rms > flat42Rms * 2.5,
        )
        assertTrue("42 Hz sub-bass output must stay unclipped ($sub42Peak)", sub42Peak <= 1.0f)

        // 3. Midrange (1 kHz) and upper highs (10 kHz) remain flat/unboosted (EQ 0 dB, Treble OFF)
        val (flat1kRms, _) = measureRmsAndPeak(flatCfg, 1000.0, 0.20)
        val (sub1kRms, _) = measureRmsAndPeak(flatSubCfg, 1000.0, 0.20)
        assertEquals(flat1kRms, sub1kRms, 0.015)

        val (flat10kRms, _) = measureRmsAndPeak(flatCfg, 10000.0, 0.20)
        val (sub10kRms, _) = measureRmsAndPeak(flatSubCfg, 10000.0, 0.20)
        assertEquals(flat10kRms, sub10kRms, 0.015)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenDisplaysFlatSubWithAudioAndVideoIconsAndUpdatesAllControls() {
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

        // Scroll to Flat + Sub and verify Audio & Video icons (and no Speaker icon)
        composeRule.onNodeWithTag("audiofx_preset_bar")
            .performScrollToNode(hasTestTag("preset_flat_sub"))
        composeRule.onNodeWithTag("preset_flat_sub").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_flat_sub_audio_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_flat_sub_video_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_flat_sub_speaker_icon", useUnmergedTree = true).assertDoesNotExist()

        // Select Flat + Sub and verify EQ, Reverb, Sub Bass, and Treble controls update immediately
        composeRule.onNodeWithTag("preset_flat_sub").performClick()
        composeRule.waitForIdle()

        // 1. EQ: 0 dB across Overall Gain + all 10 bands
        composeRule.onAllNodesWithText("0").assertCountEquals(11)

        // 2. Reverb: OFF, 0%
        composeRule.onNodeWithTag("reverb_toggle_switch").assertIsOff()
        composeRule.onNodeWithText("0%").assertIsDisplayed()

        // 3. Sub Bass: ON, +12 dB (Volume, 32 Hz, 42 Hz, 52 Hz), Mono Sub ON
        composeRule.onNodeWithTag("element_sub").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sub_toggle_switch").assertIsOn()
        composeRule.onAllNodesWithText("+12 dB").assertCountEquals(4)
        composeRule.onNodeWithTag("sub_mono_toggle_switch").assertIsOn()

        // 4. Treble: OFF
        composeRule.onNodeWithTag("element_treble").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("treble_toggle_switch").assertIsOff()
    }
}
