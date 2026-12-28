package com.example

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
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
import com.example.audio.PlayFiReverbAlgorithm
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
class DeepSubReverbPresetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun deepSubReverbMatchesExactParametersAndAudioOnlyCompatibility() {
        val list = BuiltInPresets.list
        assertEquals(16, list.size)
        assertEquals("deep_sub", list[6].id)
        assertEquals("deep_sub_reverb", list[7].id)
        assertEquals("Deep Sub + Reverb", list[7].name)
        assertEquals("extreme_deep_sub", list[8].id)
        assertEquals("Extreme Deep Sub", list[8].name)
        assertEquals("extreme_deep_sub_reverb", list[9].id)
        assertEquals("Extreme Deep Sub + Reverb", list[9].name)

        // Audio-only: must NOT appear in Video preset list
        val videoList = BuiltInPresets.presetsFor(AudioFxDestination.VIDEO)
        assertFalse(videoList.any { it.id == BuiltInPresets.DEEP_SUB_REVERB_ID })

        val preset = BuiltInPresets.deepSubReverbPreset
        assertFalse(preset.isCustom)
        assertTrue(preset.audioOnly)
        assertTrue(preset.supportsAudio)
        assertFalse(preset.supportsVideo)
        assertFalse(preset.supportsSpeaker)
        assertFalse(preset.saveForAudioAndVideo)
        assertFalse(preset.saveForAllDestinations)
        assertTrue(preset.showCompatibilityIcons)

        // 1. Equalizer: ON, -15 dB overall, [15, 7, 0, 0, 0, 0, 0, 1, 9, 6]
        assertEquals(-15f, preset.gainDb, 0.001f)
        assertEquals(listOf(15f, 7f, 0f, 0f, 0f, 0f, 0f, 1f, 9f, 6f), preset.bandsDb)

        // 2. Reverb: ON, Cinematic Horizon, Volume 69%, Distance 10%, Spread 96%
        val reverb = preset.reverb!!
        assertTrue(reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, reverb.algorithmId)
        assertEquals(69f, reverb.volumePercent, 0.001f)
        assertEquals(10f, reverb.distancePercent, 0.001f)
        assertEquals(96f, reverb.spreadPercent, 0.001f)

        // 3. Sub Bass: ON, Volume +12 dB, 32 Hz +13 dB, 42 Hz +16 dB, 52 Hz +10 dB, Mono Sub ON
        val sub = preset.sub!!
        assertTrue(sub.enabled)
        assertEquals(12f, sub.volumeDb, 0.001f)
        assertEquals(13f, sub.gain32HzDb, 0.001f)
        assertEquals(16f, sub.gain42HzDb, 0.001f)
        assertEquals(10f, sub.gain52HzDb, 0.001f)
        assertTrue(sub.monoSubEnabled)

        // 4. Treble: ON, +2 dB
        val treble = preset.treble!!
        assertTrue(treble.enabled)
        assertEquals(2f, treble.gainDb, 0.001f)

        // 5. Channel & Adjust preserved
        assertNull(preset.channel)
        assertNull(preset.adjust)
    }

    @Test
    fun selectingDeepSubReverbAppliesForAudioOnlyAndPersistsAcrossRestart() {
        val vm = PlayFiViewModel(app)

        vm.switchDestination(AudioFxDestination.AUDIO)
        vm.selectChannelMode(ChannelMode.MONO)
        vm.selectPreset(BuiltInPresets.deepSubReverbPreset)

        val audioCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]!!
        assertEquals(BuiltInPresets.DEEP_SUB_REVERB_ID, audioCfg.selectedPresetId)
        assertTrue(audioCfg.masterEnabled)
        assertTrue(audioCfg.equalizer.enabled)
        assertEquals(-15f, audioCfg.equalizer.gainDb, 0.001f)
        assertEquals(listOf(15f, 7f, 0f, 0f, 0f, 0f, 0f, 1f, 9f, 6f), audioCfg.equalizer.bandsDb)
        assertTrue(audioCfg.reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, audioCfg.reverb.algorithmId)
        assertEquals(69f, audioCfg.reverb.volumePercent, 0.001f)
        assertEquals(10f, audioCfg.reverb.distancePercent, 0.001f)
        assertEquals(96f, audioCfg.reverb.spreadPercent, 0.001f)
        assertTrue(audioCfg.sub.enabled)
        assertEquals(12f, audioCfg.sub.volumeDb, 0.001f)
        assertEquals(13f, audioCfg.sub.gain32HzDb, 0.001f)
        assertEquals(16f, audioCfg.sub.gain42HzDb, 0.001f)
        assertEquals(10f, audioCfg.sub.gain52HzDb, 0.001f)
        assertTrue(audioCfg.sub.monoSubEnabled)
        assertTrue(audioCfg.treble.enabled)
        assertEquals(2f, audioCfg.treble.gainDb, 0.001f)
        assertEquals(ChannelMode.MONO, audioCfg.channel.mode)
        assertEquals(BuiltInPresets.DEEP_SUB_REVERB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, PlayFiPlaybackController.audioFxConfig.value.reverb.algorithmId)

        // Video and Speaker stay on Flat unchanged; Video rejects audio-only preset
        vm.switchDestination(AudioFxDestination.VIDEO)
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.DEEP_SUB_REVERB_ID })
        vm.selectPreset(BuiltInPresets.deepSubReverbPreset)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]?.selectedPresetId)

        // Restart persistence check
        val restarted = PlayFiViewModel(app)
        val repo = AudioFxRepository(app)
        val loadedAudio = repo.loadConfig(AudioFxDestination.AUDIO)
        assertEquals(BuiltInPresets.DEEP_SUB_REVERB_ID, restarted.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals(BuiltInPresets.DEEP_SUB_REVERB_ID, loadedAudio.selectedPresetId)
        assertEquals(-15f, loadedAudio.equalizer.gainDb, 0.001f)
        assertEquals(listOf(15f, 7f, 0f, 0f, 0f, 0f, 0f, 1f, 9f, 6f), loadedAudio.equalizer.bandsDb)
        assertTrue(loadedAudio.reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, loadedAudio.reverb.algorithmId)
        assertEquals(69f, loadedAudio.reverb.volumePercent, 0.001f)
        assertEquals(10f, loadedAudio.reverb.distancePercent, 0.001f)
        assertEquals(96f, loadedAudio.reverb.spreadPercent, 0.001f)
        assertEquals(12f, loadedAudio.sub.volumeDb, 0.001f)
        assertEquals(13f, loadedAudio.sub.gain32HzDb, 0.001f)
        assertEquals(16f, loadedAudio.sub.gain42HzDb, 0.001f)
        assertEquals(10f, loadedAudio.sub.gain52HzDb, 0.001f)
        assertTrue(loadedAudio.sub.monoSubEnabled)
        assertEquals(2f, loadedAudio.treble.gainDb, 0.001f)
        assertEquals(ChannelMode.MONO, loadedAudio.channel.mode)
        assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(AudioFxDestination.VIDEO).selectedPresetId)
    }

    @Test
    fun deepSubReverbDspEmitsActiveReverbTailAndCleanMonoSubBassBoost() {
        val sr = 48_000f
        val frames = 512
        val flatCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        val preset = BuiltInPresets.deepSubReverbPreset
        val cfg = flatCfg.copy(
            selectedPresetId = preset.id,
            equalizer = flatCfg.equalizer.copy(enabled = true, gainDb = preset.gainDb, bandsDb = preset.bandsDb),
            reverb = preset.reverb!!,
            sub = preset.sub!!,
            treble = preset.treble!!,
        )

        // 1. Reverb processor selects Cinematic Horizon and generates real ambient wet tail after impulse
        val reverbOnly = PlayFiSmoothReverbProcessor(sr).apply {
            applyState(cfg.reverb, masterEnabled = true)
        }
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, reverbOnly.getAlgorithmId())
        val impulseBlock = FloatArray(frames * 2)
        impulseBlock[0] = 0.6f
        impulseBlock[1] = 0.6f
        reverbOnly.processBlock(impulseBlock, frames)
        var tailEnergy = 0.0
        for (b in 0 until 12) {
            val tailBlock = FloatArray(frames * 2)
            reverbOnly.processBlock(tailBlock, frames)
            for (sample in tailBlock) {
                assertTrue(sample.isFinite())
                tailEnergy += (sample * sample).toDouble()
            }
        }
        assertTrue("Reverb should emit non-zero ambient tail ($tailEnergy)", tailEnergy > 1e-5)

        // 2. 42 Hz sub-bass tone receives strong clean boost without clipping
        fun measure42HzRmsAndPeak(targetCfg: com.example.audio.AudioFxConfig): Pair<Double, Float> {
            val dsp = PlayFiDspProcessor(sr).apply { applyConfig(targetCfg) }
            val buf = FloatArray(frames * 2)
            var sumSq = 0.0
            var count = 0
            var peak = 0f
            for (b in 0 until 45) {
                for (i in 0 until frames) {
                    val s = (0.05 * sin(2.0 * PI * 42.0 * (b * frames + i) / sr)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                dsp.processBlock(buf, frames)
                if (b >= 25) {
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

        val (flatRms, _) = measure42HzRmsAndPeak(flatCfg)
        val (deepRevRms, deepRevPeak) = measure42HzRmsAndPeak(cfg)
        assertTrue("Deep Sub + Reverb must strongly boost 42 Hz sub-bass", deepRevRms > flatRms * 2.0)
        assertTrue("42 Hz sub-bass output must stay unclipped ($deepRevPeak)", deepRevPeak <= 1.0f)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenDisplaysDeepSubReverbWithAudioIconOnlyAndUpdatesAllControls() {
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

        // Scroll to Deep Sub + Reverb and verify ONLY the Audio icon is displayed
        composeRule.onNodeWithTag("audiofx_preset_bar")
            .performScrollToNode(hasTestTag("preset_deep_sub_reverb"))
        composeRule.onNodeWithTag("preset_deep_sub_reverb").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_deep_sub_reverb_audio_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_deep_sub_reverb_video_icon", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("preset_deep_sub_reverb_speaker_icon", useUnmergedTree = true).assertDoesNotExist()

        // Select Deep Sub + Reverb and verify EQ, Reverb, Sub Bass, and Treble controls update immediately
        composeRule.onNodeWithTag("preset_deep_sub_reverb").performClick()
        composeRule.waitForIdle()

        // 1. EQ values: -15, 15, 7, 0(x5), 1, 9, 6
        composeRule.onNodeWithText("-15").assertIsDisplayed()
        composeRule.onNodeWithText("15").assertIsDisplayed()
        composeRule.onNodeWithText("7").assertIsDisplayed()
        composeRule.onAllNodesWithText("0").assertCountEquals(5)
        composeRule.onNodeWithText("1").assertIsDisplayed()
        composeRule.onNodeWithText("9").assertIsDisplayed()
        composeRule.onNodeWithText("6").assertIsDisplayed()

        // 2. Reverb: ON, Cinematic Horizon, 69%, 10%, 96%
        composeRule.onNodeWithTag("reverb_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("Cinematic Horizon").assertIsDisplayed()
        composeRule.onNodeWithText("69%").assertIsDisplayed()
        composeRule.onNodeWithText("10%").assertIsDisplayed()
        composeRule.onNodeWithText("96%").assertIsDisplayed()

        // 3. Sub Bass: ON, +12 dB (Volume), +13 dB (32 Hz), +16 dB (42 Hz), +10 dB (52 Hz), Mono Sub ON
        composeRule.onNodeWithTag("element_sub").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sub_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("+12 dB").assertIsDisplayed()
        composeRule.onNodeWithText("+13 dB").assertIsDisplayed()
        composeRule.onNodeWithText("+16 dB").assertIsDisplayed()
        composeRule.onNodeWithText("+10 dB").assertIsDisplayed()
        composeRule.onNodeWithTag("sub_mono_toggle_switch").assertIsOn()

        // 4. Treble: ON, +2 dB
        composeRule.onNodeWithTag("element_treble").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("treble_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("+2 dB").assertIsDisplayed()
    }
}
