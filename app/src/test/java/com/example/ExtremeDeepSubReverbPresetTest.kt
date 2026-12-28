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
import com.example.audio.AudioFxConfig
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
class ExtremeDeepSubReverbPresetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun extremeDeepSubReverbMatchesExactParametersAndAudioOnlyCompatibility() {
        val list = BuiltInPresets.list
        assertEquals(19, list.size)
        assertEquals("extreme_deep_sub", list[8].id)
        assertEquals("extreme_deep_sub_reverb", list[9].id)
        assertEquals("Extreme Deep Sub + Reverb", list[9].name)

        // Audio-only: must NOT appear in Video preset list
        val videoList = BuiltInPresets.presetsFor(AudioFxDestination.VIDEO)
        assertFalse(videoList.any { it.id == BuiltInPresets.EXTREME_DEEP_SUB_REVERB_ID })

        val preset = BuiltInPresets.extremeDeepSubReverbPreset
        assertFalse(preset.isCustom)
        assertTrue(preset.audioOnly)
        assertTrue(preset.supportsAudio)
        assertFalse(preset.supportsVideo)
        assertFalse(preset.supportsSpeaker)
        assertFalse(preset.saveForAudioAndVideo)
        assertFalse(preset.saveForAllDestinations)
        assertTrue(preset.showCompatibilityIcons)

        // 1. Equalizer: ON, -20 dB overall, [15, 6, 0, 0, 0, 0, 0, 1, 5, 10]
        assertEquals(-20f, preset.gainDb, 0.001f)
        assertEquals(listOf(15f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 5f, 10f), preset.bandsDb)

        // 2. Reverb: ON, Cinematic Horizon, Volume 48%, Distance 48%, Spread 100%
        val reverb = preset.reverb!!
        assertTrue(reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, reverb.algorithmId)
        assertEquals(48f, reverb.volumePercent, 0.001f)
        assertEquals(48f, reverb.distancePercent, 0.001f)
        assertEquals(100f, reverb.spreadPercent, 0.001f)

        // 3. Sub Bass: ON, Volume +12 dB, 32 Hz +13 dB, 42 Hz +18 dB, 52 Hz +13 dB, Mono Sub ON
        val sub = preset.sub!!
        assertTrue(sub.enabled)
        assertEquals(12f, sub.volumeDb, 0.001f)
        assertEquals(13f, sub.gain32HzDb, 0.001f)
        assertEquals(18f, sub.gain42HzDb, 0.001f)
        assertEquals(13f, sub.gain52HzDb, 0.001f)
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
    fun selectingExtremeDeepSubReverbAppliesForAudioOnlyPreservesExtremeDeepSubAndPersistsAcrossRestart() {
        val vm = PlayFiViewModel(app)

        vm.switchDestination(AudioFxDestination.AUDIO)
        vm.selectChannelMode(ChannelMode.MONO)
        vm.selectPreset(BuiltInPresets.extremeDeepSubReverbPreset)

        val audioCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]!!
        assertEquals(BuiltInPresets.EXTREME_DEEP_SUB_REVERB_ID, audioCfg.selectedPresetId)
        assertTrue(audioCfg.masterEnabled)
        assertTrue(audioCfg.equalizer.enabled)
        assertEquals(-20f, audioCfg.equalizer.gainDb, 0.001f)
        assertEquals(listOf(15f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 5f, 10f), audioCfg.equalizer.bandsDb)

        // Reverb: ON, Cinematic Horizon, Volume 48%, Distance 48%, Spread 100%
        assertTrue(audioCfg.reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, audioCfg.reverb.algorithmId)
        assertEquals(48f, audioCfg.reverb.volumePercent, 0.001f)
        assertEquals(48f, audioCfg.reverb.distancePercent, 0.001f)
        assertEquals(100f, audioCfg.reverb.spreadPercent, 0.001f)

        // Sub Bass & Treble
        assertTrue(audioCfg.sub.enabled)
        assertEquals(12f, audioCfg.sub.volumeDb, 0.001f)
        assertEquals(13f, audioCfg.sub.gain32HzDb, 0.001f)
        assertEquals(18f, audioCfg.sub.gain42HzDb, 0.001f)
        assertEquals(13f, audioCfg.sub.gain52HzDb, 0.001f)
        assertTrue(audioCfg.sub.monoSubEnabled)
        assertTrue(audioCfg.treble.enabled)
        assertEquals(2f, audioCfg.treble.gainDb, 0.001f)
        assertEquals(ChannelMode.MONO, audioCfg.channel.mode)
        assertEquals(BuiltInPresets.EXTREME_DEEP_SUB_REVERB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Extreme Deep Sub remains completely unchanged (Reverb OFF)
        assertFalse(BuiltInPresets.extremeDeepSubPreset.reverb!!.enabled)

        // Video and Speaker stay on Flat unchanged; Video rejects audio-only preset
        vm.switchDestination(AudioFxDestination.VIDEO)
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.EXTREME_DEEP_SUB_REVERB_ID })
        vm.selectPreset(BuiltInPresets.extremeDeepSubReverbPreset)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]?.selectedPresetId)

        // Repository rejects audio-only preset under Video or Speaker
        val repo = AudioFxRepository(app)
        repo.saveConfig(AudioFxDestination.VIDEO, audioCfg)
        repo.saveConfig(AudioFxDestination.SPEAKER, audioCfg)
        assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(AudioFxDestination.VIDEO).selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, repo.loadConfig(AudioFxDestination.SPEAKER).selectedPresetId)

        // Restart persistence check for Audio
        val restarted = PlayFiViewModel(app)
        val loadedAudio = repo.loadConfig(AudioFxDestination.AUDIO)
        assertEquals(
            BuiltInPresets.EXTREME_DEEP_SUB_REVERB_ID,
            restarted.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId,
        )
        assertEquals(BuiltInPresets.EXTREME_DEEP_SUB_REVERB_ID, loadedAudio.selectedPresetId)
        assertEquals(-20f, loadedAudio.equalizer.gainDb, 0.001f)
        assertEquals(listOf(15f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 5f, 10f), loadedAudio.equalizer.bandsDb)
        assertTrue(loadedAudio.reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, loadedAudio.reverb.algorithmId)
        assertEquals(48f, loadedAudio.reverb.volumePercent, 0.001f)
        assertEquals(48f, loadedAudio.reverb.distancePercent, 0.001f)
        assertEquals(100f, loadedAudio.reverb.spreadPercent, 0.001f)
        assertTrue(loadedAudio.sub.enabled)
        assertEquals(12f, loadedAudio.sub.volumeDb, 0.001f)
        assertEquals(13f, loadedAudio.sub.gain32HzDb, 0.001f)
        assertEquals(18f, loadedAudio.sub.gain42HzDb, 0.001f)
        assertEquals(13f, loadedAudio.sub.gain52HzDb, 0.001f)
        assertTrue(loadedAudio.sub.monoSubEnabled)
        assertTrue(loadedAudio.treble.enabled)
        assertEquals(2f, loadedAudio.treble.gainDb, 0.001f)
        assertEquals(ChannelMode.MONO, loadedAudio.channel.mode)
    }

    @Test
    fun extremeDeepSubReverbDspProducesSmoothReverbTailSubBassBoostAndMonoSub() {
        val sr = 48_000f
        val frames = 512
        val flatCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        val preset = BuiltInPresets.extremeDeepSubReverbPreset
        val cfg = flatCfg.copy(
            selectedPresetId = preset.id,
            equalizer = flatCfg.equalizer.copy(enabled = true, gainDb = preset.gainDb, bandsDb = preset.bandsDb),
            reverb = preset.reverb!!,
            sub = preset.sub!!,
            treble = preset.treble!!,
        )

        // 1. Reverb ON (Cinematic Horizon, 48% / 48% / 100%) => audible smooth ambient decay tail
        val reverbDsp = PlayFiSmoothReverbProcessor(sr)
        reverbDsp.applyState(preset.reverb!!, masterEnabled = true)
        val inLeft = FloatArray(frames * 8)
        val inRight = FloatArray(frames * 8)
        inLeft[0] = 0.6f
        inRight[0] = 0.6f
        val outLeft = FloatArray(frames * 8)
        val outRight = FloatArray(frames * 8)
        reverbDsp.processStereo(inLeft, inRight, outLeft, outRight, frames * 8)
        var tailPeak = 0f
        for (i in 200 until frames * 8) {
            assertTrue(outLeft[i].isFinite() && outRight[i].isFinite())
            tailPeak = maxOf(tailPeak, abs(outLeft[i]), abs(outRight[i]))
        }
        assertTrue("Reverb ON must produce smooth wet tail ($tailPeak)", tailPeak > 1e-4f)

        // 2. Strong 42 Hz sub-bass boost with zero clipping
        fun measure42HzRmsAndPeak(targetCfg: AudioFxConfig): Pair<Double, Float> {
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
        val (extremeReverbRms, extremeReverbPeak) = measure42HzRmsAndPeak(cfg)
        assertTrue("Extreme Deep Sub + Reverb must strongly boost 42 Hz sub-bass", extremeReverbRms > flatRms * 2.0)
        assertTrue("42 Hz sub-bass output must stay unclipped ($extremeReverbPeak)", extremeReverbPeak <= 1.0f)

        // 3. Mono Sub collapses out-of-phase 40 Hz stereo sub-bass difference
        val monoDsp = PlayFiDspProcessor(sr).apply { applyConfig(cfg) }
        val monoBuf = FloatArray(frames * 2)
        for (b in 0 until 45) {
            for (i in 0 until frames) {
                val s = (0.08 * sin(2.0 * PI * 40.0 * (b * frames + i) / sr)).toFloat()
                monoBuf[i * 2] = s
                monoBuf[i * 2 + 1] = -s
            }
            monoDsp.processBlock(monoBuf, frames)
        }
        var maxMonoDiff = 0f
        for (i in 0 until frames) {
            maxMonoDiff = maxOf(maxMonoDiff, abs(monoBuf[i * 2] - monoBuf[i * 2 + 1]))
        }
        assertTrue("Mono Sub must collapse stereo L-R phase difference at 40 Hz ($maxMonoDiff)", maxMonoDiff < 0.03f)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenDisplaysExtremeDeepSubReverbWithAudioIconOnlyAndAppliesAllControlsWhenSelected() {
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

        // Scroll to Extreme Deep Sub + Reverb and verify ONLY the Audio icon is displayed
        composeRule.onNodeWithTag("audiofx_preset_bar")
            .performScrollToNode(hasTestTag("preset_extreme_deep_sub_reverb"))
        composeRule.onNodeWithTag("preset_extreme_deep_sub_reverb").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_extreme_deep_sub_reverb_audio_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_extreme_deep_sub_reverb_video_icon", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("preset_extreme_deep_sub_reverb_speaker_icon", useUnmergedTree = true).assertDoesNotExist()

        // Select Extreme Deep Sub + Reverb and verify EQ, Reverb ON, Sub Bass, and Treble controls update immediately
        composeRule.onNodeWithTag("preset_extreme_deep_sub_reverb").performClick()
        composeRule.waitForIdle()

        // 1. EQ values: -20, 15, 6, 0(x5), 1, 5, 10
        composeRule.onNodeWithText("-20").assertIsDisplayed()
        composeRule.onNodeWithText("15").assertIsDisplayed()
        composeRule.onNodeWithText("6").assertIsDisplayed()
        composeRule.onAllNodesWithText("0").assertCountEquals(5)
        composeRule.onNodeWithText("1").assertIsDisplayed()
        composeRule.onNodeWithText("5").assertIsDisplayed()
        composeRule.onNodeWithText("10").assertIsDisplayed()

        // 2. Reverb ON: Cinematic Horizon, Volume 48%, Distance 48%, Spread 100%
        composeRule.onNodeWithTag("reverb_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("Cinematic Horizon").assertIsDisplayed()
        composeRule.onAllNodesWithText("48%").assertCountEquals(2)
        composeRule.onNodeWithText("100%").assertIsDisplayed()

        // 3. Sub Bass: ON, +12 dB (Volume), +13 dB (32 Hz & 52 Hz), +18 dB (42 Hz), Mono Sub ON
        composeRule.onNodeWithTag("element_sub").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sub_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("+12 dB").assertIsDisplayed()
        composeRule.onAllNodesWithText("+13 dB").assertCountEquals(2)
        composeRule.onNodeWithText("+18 dB").assertIsDisplayed()
        composeRule.onNodeWithTag("sub_mono_toggle_switch").assertIsOn()

        // 4. Treble: ON, +2 dB
        composeRule.onNodeWithTag("element_treble").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("treble_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("+2 dB").assertIsDisplayed()
    }
}
