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
import androidx.compose.ui.test.performScrollTo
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
class DevotionalReverbPresetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun devotionalReverbMatchesExactParametersAndAudioOnlyCompatibility() {
        val list = BuiltInPresets.list
        assertEquals(19, list.size)
        assertEquals("devotional", list[13].id)
        assertEquals("devotional_reverb", list[14].id)
        assertEquals("Devotional Reverb", list[14].name)

        // Audio-only: must NOT appear in Video preset list
        val videoList = BuiltInPresets.presetsFor(AudioFxDestination.VIDEO)
        assertFalse(videoList.any { it.id == BuiltInPresets.DEVOTIONAL_REVERB_ID })

        val preset = BuiltInPresets.devotionalReverbPreset
        assertFalse(preset.isCustom)
        assertTrue(preset.audioOnly)
        assertFalse(preset.videoOnly)
        assertTrue(preset.supportsAudio)
        assertFalse(preset.supportsVideo)
        assertFalse(preset.supportsSpeaker)
        assertFalse(preset.saveForAudioAndVideo)
        assertFalse(preset.saveForAllDestinations)
        assertTrue(preset.showCompatibilityIcons)

        // 1. Equalizer: Gain -8 dB, [42:+15, 64:+7, 128:+2, 256:+3, 512:+3, 1k:+1, 2k:+1, 4k:+1, 8k:+9, 16k:+5]
        assertEquals(-8f, preset.gainDb, 0.001f)
        assertEquals(listOf(15f, 7f, 2f, 3f, 3f, 1f, 1f, 1f, 9f, 5f), preset.bandsDb)

        // 2. Reverb: ON, Velvet Bloom, Volume 53%, Distance 12%, Spread 95%
        val reverb = preset.reverb!!
        assertTrue(reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.VELVET_BLOOM.id, reverb.algorithmId)
        assertEquals(53f, reverb.volumePercent, 0.001f)
        assertEquals(12f, reverb.distancePercent, 0.001f)
        assertEquals(95f, reverb.spreadPercent, 0.001f)

        // 3. Sub Bass: ON, Volume +10 dB, 32 Hz +9 dB, 42 Hz +12 dB, 52 Hz +9 dB, Mono Sub ON
        val sub = preset.sub!!
        assertTrue(sub.enabled)
        assertEquals(10f, sub.volumeDb, 0.001f)
        assertEquals(9f, sub.gain32HzDb, 0.001f)
        assertEquals(12f, sub.gain42HzDb, 0.001f)
        assertEquals(9f, sub.gain52HzDb, 0.001f)
        assertTrue(sub.monoSubEnabled)

        // 4. Unspecified sections remain null so existing values are preserved
        assertNull(preset.treble)
        assertNull(preset.channel)
        assertNull(preset.adjust)
    }

    @Test
    fun selectingDevotionalReverbAppliesForAudioOnlyAndPersistsAcrossRestart() {
        val vm = PlayFiViewModel(app)

        vm.switchDestination(AudioFxDestination.AUDIO)
        vm.selectChannelMode(ChannelMode.MONO)
        vm.toggleTrebleEnabled()
        vm.updateTrebleGain(4f)
        vm.selectPreset(BuiltInPresets.devotionalReverbPreset)

        val audioCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]!!
        assertEquals(BuiltInPresets.DEVOTIONAL_REVERB_ID, audioCfg.selectedPresetId)
        assertTrue(audioCfg.masterEnabled)
        assertTrue(audioCfg.equalizer.enabled)
        assertEquals(-8f, audioCfg.equalizer.gainDb, 0.001f)
        assertEquals(listOf(15f, 7f, 2f, 3f, 3f, 1f, 1f, 1f, 9f, 5f), audioCfg.equalizer.bandsDb)

        assertTrue(audioCfg.reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.VELVET_BLOOM.id, audioCfg.reverb.algorithmId)
        assertEquals(53f, audioCfg.reverb.volumePercent, 0.001f)
        assertEquals(12f, audioCfg.reverb.distancePercent, 0.001f)
        assertEquals(95f, audioCfg.reverb.spreadPercent, 0.001f)

        assertTrue(audioCfg.sub.enabled)
        assertEquals(10f, audioCfg.sub.volumeDb, 0.001f)
        assertEquals(9f, audioCfg.sub.gain32HzDb, 0.001f)
        assertEquals(12f, audioCfg.sub.gain42HzDb, 0.001f)
        assertEquals(9f, audioCfg.sub.gain52HzDb, 0.001f)
        assertTrue(audioCfg.sub.monoSubEnabled)

        // Unspecified Treble and Channel remain preserved
        assertTrue(audioCfg.treble.enabled)
        assertEquals(4f, audioCfg.treble.gainDb, 0.001f)
        assertEquals(ChannelMode.MONO, audioCfg.channel.mode)
        assertEquals(BuiltInPresets.DEVOTIONAL_REVERB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Video and Speaker stay on Flat; Video rejects audio-only preset
        vm.switchDestination(AudioFxDestination.VIDEO)
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.DEVOTIONAL_REVERB_ID })
        vm.selectPreset(BuiltInPresets.devotionalReverbPreset)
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
            BuiltInPresets.DEVOTIONAL_REVERB_ID,
            restarted.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId,
        )
        assertEquals(BuiltInPresets.DEVOTIONAL_REVERB_ID, loadedAudio.selectedPresetId)
        assertEquals(-8f, loadedAudio.equalizer.gainDb, 0.001f)
        assertEquals(listOf(15f, 7f, 2f, 3f, 3f, 1f, 1f, 1f, 9f, 5f), loadedAudio.equalizer.bandsDb)
        assertTrue(loadedAudio.reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.VELVET_BLOOM.id, loadedAudio.reverb.algorithmId)
        assertEquals(53f, loadedAudio.reverb.volumePercent, 0.001f)
        assertEquals(12f, loadedAudio.reverb.distancePercent, 0.001f)
        assertEquals(95f, loadedAudio.reverb.spreadPercent, 0.001f)
        assertTrue(loadedAudio.sub.enabled)
        assertEquals(10f, loadedAudio.sub.volumeDb, 0.001f)
        assertEquals(9f, loadedAudio.sub.gain32HzDb, 0.001f)
        assertEquals(12f, loadedAudio.sub.gain42HzDb, 0.001f)
        assertEquals(9f, loadedAudio.sub.gain52HzDb, 0.001f)
        assertTrue(loadedAudio.sub.monoSubEnabled)
        assertEquals(ChannelMode.MONO, loadedAudio.channel.mode)
    }

    @Test
    fun devotionalReverbDspProducesSmoothWetTailSubBassBoostAndMonoSub() {
        val sr = 48_000f
        val frames = 512
        val flatCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        val preset = BuiltInPresets.devotionalReverbPreset
        val cfg = flatCfg.copy(
            selectedPresetId = preset.id,
            equalizer = flatCfg.equalizer.copy(enabled = true, gainDb = preset.gainDb, bandsDb = preset.bandsDb),
            reverb = preset.reverb!!,
            sub = preset.sub!!,
        )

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
        val (devotionalRms, devotionalPeak) = measure42HzRmsAndPeak(cfg)
        assertTrue("Devotional Reverb must strongly boost 42 Hz sub-bass", devotionalRms > flatRms * 1.5)
        assertTrue("42 Hz sub-bass output must stay unclipped ($devotionalPeak)", devotionalPeak <= 1.0f)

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
    fun audioFxScreenDisplaysDevotionalReverbWithAudioIconOnlyAndAppliesAllControlsWhenSelected() {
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

        composeRule.onNodeWithTag("audiofx_preset_bar")
            .performScrollToNode(hasTestTag("preset_devotional_reverb"))
        composeRule.onNodeWithTag("preset_devotional_reverb").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_devotional_reverb_audio_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_devotional_reverb_video_icon", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("preset_devotional_reverb_speaker_icon", useUnmergedTree = true).assertDoesNotExist()

        composeRule.onNodeWithTag("preset_devotional_reverb").performClick()
        composeRule.waitForIdle()

        // 1. EQ values: -8, 15, 7, 2, 3(x2), 1(x3), 9, 5
        composeRule.onNodeWithText("-8").assertIsDisplayed()
        composeRule.onNodeWithText("15").assertIsDisplayed()
        composeRule.onNodeWithText("7").assertIsDisplayed()
        composeRule.onNodeWithText("2").assertIsDisplayed()
        composeRule.onAllNodesWithText("3").assertCountEquals(2)
        composeRule.onAllNodesWithText("1").assertCountEquals(3)
        composeRule.onNodeWithText("9").assertIsDisplayed()
        composeRule.onNodeWithText("5").assertIsDisplayed()

        // 2. Reverb ON: Velvet Bloom, Volume 53%, Distance 12%, Spread 95%
        composeRule.onNodeWithTag("reverb_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("Velvet Bloom").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("53%").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("12%").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("95%").performScrollTo().assertIsDisplayed()

        // 3. Sub Bass: ON, Volume +10 dB, 32 Hz +9 dB, 42 Hz +12 dB, 52 Hz +9 dB, Mono Sub ON
        composeRule.onNodeWithTag("element_sub").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sub_toggle_switch").assertIsOn()
        composeRule.onNodeWithTag("sub_mono_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("+10 dB").performScrollTo().assertIsDisplayed()
        composeRule.onAllNodesWithText("+9 dB").assertCountEquals(2)
        composeRule.onNodeWithText("+12 dB").performScrollTo().assertIsDisplayed()
    }
}
