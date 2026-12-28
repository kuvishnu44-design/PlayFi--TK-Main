package com.example

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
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
import com.example.audio.PlayFiReverbAlgorithm
import com.example.model.SampleMediaCatalog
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
class StandardReverbSubPresetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun builtInPresetOrderAndExactStandardReverbSubSettings() {
        val list = BuiltInPresets.list
        assertEquals(19, list.size)
        assertEquals("normal", list[0].id)
        assertEquals("Normal", list[0].name)
        assertEquals("normal_reverb", list[1].id)
        assertEquals("Normal + Reverb", list[1].name)
        assertEquals("flat", list[2].id)
        assertEquals("Flat", list[2].name)
        assertEquals("flat_sub", list[3].id)
        assertEquals("Flat + Sub", list[3].name)
        assertEquals("standard_sub", list[4].id)
        assertEquals("Standard + Sub", list[4].name)
        assertEquals("standard_reverb_sub", list[5].id)
        assertEquals("Standard Sub + Reverb", list[5].name)
        assertEquals("deep_sub", list[6].id)
        assertEquals("Deep Sub", list[6].name)
        assertEquals("deep_sub_reverb", list[7].id)
        assertEquals("Deep Sub + Reverb", list[7].name)
        assertEquals("extreme_deep_sub", list[8].id)
        assertEquals("Extreme Deep Sub", list[8].name)
        assertEquals("extreme_deep_sub_reverb", list[9].id)
        assertEquals("Extreme Deep Sub + Reverb", list[9].name)

        val preset = BuiltInPresets.standardReverbSubPreset
        assertFalse(preset.isCustom)
        assertTrue(preset.audioOnly)
        assertTrue(preset.supportsAudio)
        assertFalse(preset.supportsVideo)
        assertFalse(preset.supportsSpeaker)
        assertFalse(preset.saveForAudioAndVideo)
        assertFalse(preset.saveForAllDestinations)
        assertTrue(preset.showCompatibilityIcons)

        // 1. Equalizer: ON, -5 dB overall, [+14, +6, 0, 0, +2, +2, +2, +2, +10, +5]
        assertEquals(-5f, preset.gainDb, 0.001f)
        assertEquals(listOf(14f, 6f, 0f, 0f, 2f, 2f, 2f, 2f, 10f, 5f), preset.bandsDb)

        // 2. Reverb: ON, Concert Stage, Volume 34%, Distance 59%, Spread 83%
        val reverb = preset.reverb!!
        assertTrue(reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CONCERT_STAGE.id, reverb.algorithmId)
        assertEquals(34f, reverb.volumePercent, 0.001f)
        assertEquals(59f, reverb.distancePercent, 0.001f)
        assertEquals(83f, reverb.spreadPercent, 0.001f)

        // 3. Sub Bass: ON, Volume +15 dB, 32Hz +8 dB, 42Hz +8 dB, 52Hz +15 dB, Mono Sub ON
        val sub = preset.sub!!
        assertTrue(sub.enabled)
        assertEquals(15f, sub.volumeDb, 0.001f)
        assertEquals(8f, sub.gain32HzDb, 0.001f)
        assertEquals(8f, sub.gain42HzDb, 0.001f)
        assertEquals(15f, sub.gain52HzDb, 0.001f)
        assertTrue(sub.monoSubEnabled)

        // 4. Treble: ON, Gain +2 dB
        val treble = preset.treble!!
        assertTrue(treble.enabled)
        assertEquals(2f, treble.gainDb, 0.001f)

        // 5. Channel Output: must not specify or change channel config
        assertNull(preset.channel)
        assertNull(preset.adjust)
    }

    @Test
    fun selectingPresetUpdatesDspPreservesChannelAndPersistsAcrossRestart() {
        val vm = PlayFiViewModel(app)

        // Set a distinct Channel Output configuration first — must NOT be overwritten by Standard Sub + Reverb
        vm.selectChannelMode(ChannelMode.MONO)
        assertEquals(ChannelMode.MONO, vm.uiState.value.audioFxConfig.channel.mode)

        vm.selectPreset(BuiltInPresets.standardReverbSubPreset)

        val live = vm.uiState.value.audioFxConfig
        val controllerCfg = PlayFiPlaybackController.audioFxConfig.value
        assertEquals(live, controllerCfg)
        assertTrue(live.masterEnabled)
        assertEquals("standard_reverb_sub", live.selectedPresetId)

        // Verify Equalizer
        assertTrue(live.equalizer.enabled)
        assertEquals(-5f, live.equalizer.gainDb, 0.001f)
        assertEquals(listOf(14f, 6f, 0f, 0f, 2f, 2f, 2f, 2f, 10f, 5f), live.equalizer.bandsDb)

        // Verify Reverb
        assertTrue(live.reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CONCERT_STAGE.id, live.reverb.algorithmId)
        assertEquals(34f, live.reverb.volumePercent, 0.001f)
        assertEquals(59f, live.reverb.distancePercent, 0.001f)
        assertEquals(83f, live.reverb.spreadPercent, 0.001f)

        // Verify Sub Bass + Mono Sub
        assertTrue(live.sub.enabled)
        assertEquals(15f, live.sub.volumeDb, 0.001f)
        assertEquals(8f, live.sub.gain32HzDb, 0.001f)
        assertEquals(8f, live.sub.gain42HzDb, 0.001f)
        assertEquals(15f, live.sub.gain52HzDb, 0.001f)
        assertTrue(live.sub.monoSubEnabled)

        // Verify Treble
        assertTrue(live.treble.enabled)
        assertEquals(2f, live.treble.gainDb, 0.001f)

        // Verify Channel Output was preserved untouched
        assertTrue(live.channel.enabled)
        assertEquals(ChannelMode.MONO, live.channel.mode)

        // Simulate app restart via a brand-new ViewModel reading from SharedPreferences
        val restartedVm = PlayFiViewModel(app)
        val restored = restartedVm.uiState.value.audioFxConfig
        assertEquals(live, restored)
        assertEquals("standard_reverb_sub", restored.selectedPresetId)
        assertEquals(ChannelMode.MONO, restored.channel.mode)
    }

    @Test
    fun dspProcessorExecutesSubBassBoostMonoSubAndReverbForPreset() {
        val sr = 48_000f
        val frames = 512
        val baseCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
            selectedPresetId = BuiltInPresets.STANDARD_REVERB_SUB_ID,
            equalizer = BuiltInPresets.defaultStandardReverbSubEqualizer(),
            reverb = BuiltInPresets.defaultStandardReverbSubReverb(),
            sub = BuiltInPresets.defaultStandardReverbSubSub(),
            treble = BuiltInPresets.defaultStandardReverbSubTreble(),
        )

        // Measure 42 Hz output RMS with Sub ON vs Sub OFF
        val withSubProc = PlayFiDspProcessor(sr).apply { applyConfig(baseCfg) }
        val withoutSubProc = PlayFiDspProcessor(sr).apply {
            applyConfig(baseCfg.copy(sub = baseCfg.sub.copy(enabled = false)))
        }
        assertEquals(baseCfg, withSubProc.getCurrentConfig())

        val bufWith = FloatArray(frames * 2)
        val bufWithout = FloatArray(frames * 2)
        var sumSqWith = 0.0
        var sumSqWithout = 0.0
        var samples = 0L

        for (b in 0 until 60) {
            for (i in 0 until frames) {
                val t = (b * frames + i).toDouble() / sr
                val s = (0.02 * sin(2.0 * PI * 42.0 * t)).toFloat()
                bufWith[i * 2] = s
                bufWith[i * 2 + 1] = s
                bufWithout[i * 2] = s
                bufWithout[i * 2 + 1] = s
            }
            withSubProc.processBlock(bufWith, frames)
            withoutSubProc.processBlock(bufWithout, frames)
            if (b >= 30) {
                for (i in bufWith.indices) {
                    assertTrue(bufWith[i].isFinite() && abs(bufWith[i]) <= 1.0f)
                    sumSqWith += bufWith[i].toDouble() * bufWith[i]
                    sumSqWithout += bufWithout[i].toDouble() * bufWithout[i]
                    samples++
                }
            }
        }
        val rmsWith = sqrt(sumSqWith / samples)
        val rmsWithout = sqrt(sumSqWithout / samples)
        assertTrue("Sub Bass DSP must boost 42 Hz: with=$rmsWith without=$rmsWithout", rmsWith > rmsWithout * 1.10)

        // Verify Mono Sub sums <52 Hz stereo sub-bass to mono cleanly
        val monoSubCheckProc = PlayFiDspProcessor(sr).apply {
            applyConfig(
                baseCfg.copy(
                    equalizer = baseCfg.equalizer.copy(enabled = false),
                    reverb = baseCfg.reverb.copy(enabled = false),
                    treble = baseCfg.treble.copy(enabled = false),
                ),
            )
        }
        val subBuf = FloatArray(frames * 2)
        for (b in 0 until 60) {
            for (i in 0 until frames) {
                val t = (b * frames + i).toDouble() / sr
                subBuf[i * 2] = (0.25 * sin(2.0 * PI * 40.0 * t)).toFloat()
                subBuf[i * 2 + 1] = 0f
            }
            monoSubCheckProc.processBlock(subBuf, frames)
        }
        var maxSubLrDiff = 0f
        for (i in 0 until frames) {
            maxSubLrDiff = maxOf(maxSubLrDiff, abs(subBuf[i * 2] - subBuf[i * 2 + 1]))
        }
        assertTrue("Mono Sub must center 40 Hz energy across L/R, diff=$maxSubLrDiff", maxSubLrDiff < 0.02f)
    }

    @Test
    fun presetIsAudioPlaybackOnlyAndNeverAppliesAutomaticallyToVideo() {
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        // Default startup uses Flat for both Audio and Video (never auto-applying Standard + Reverb + Sub)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertTrue(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.STANDARD_REVERB_SUB_ID })

        // Select Standard + Reverb + Sub for Audio playback
        vm.openMedia(audioItem)
        vm.selectPreset(BuiltInPresets.standardReverbSubPreset)
        assertEquals(BuiltInPresets.STANDARD_REVERB_SUB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Switch to Video playback -> Video stays on Flat and hides Standard + Reverb + Sub
        vm.openMedia(videoItem)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.STANDARD_REVERB_SUB_ID })

        // Attempting to apply Standard + Reverb + Sub while Video is active must NOT alter Video config
        vm.selectPreset(BuiltInPresets.standardReverbSubPreset)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.audioFxConfig.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        // Returning to Audio restores Standard + Reverb + Sub intact, and Video prefs stay on Flat
        vm.closeVideoOverlay()
        assertEquals(AudioFxDestination.AUDIO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(BuiltInPresets.STANDARD_REVERB_SUB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, AudioFxRepository(app).loadConfig(AudioFxDestination.VIDEO).selectedPresetId)

        // Even if Video or Speaker prefs were manually tampered with standard_reverb_sub, AudioFxRepository rejects it
        val prefs = app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE)
        prefs.edit()
            .putString(
                "config_dest_video",
                """{"masterEnabled":true,"selectedPresetId":"standard_reverb_sub"}""",
            )
            .putString(
                "config_dest_speaker",
                """{"masterEnabled":true,"selectedPresetId":"standard_reverb_sub"}""",
            )
            .commit()
        val repo = AudioFxRepository(app)
        assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(AudioFxDestination.VIDEO).selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, repo.loadConfig(AudioFxDestination.SPEAKER).selectedPresetId)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenDisplaysBothPresetsInOrderAndRendersExactValuesWhenSelected() {
        val vm = PlayFiViewModel(app)

        composeRule.setContent {
            PlayFiTheme {
                var activeElement by remember {
                    mutableStateOf(AudioFxElement.REVERB)
                }
                var cfg by remember {
                    mutableStateOf(vm.uiState.value.audioFxConfig)
                }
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

        // Normal, Normal + Reverb, and Standard + Reverb + Sub present in exact order
        composeRule.onNodeWithTag("preset_normal").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_normal_reverb").assertIsDisplayed()
        composeRule.onNodeWithTag("audiofx_preset_bar")
            .performScrollToNode(hasTestTag("preset_standard_reverb_sub"))
        composeRule.onNodeWithTag("preset_standard_reverb_sub").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_standard_reverb_sub_audio_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_standard_reverb_sub_video_icon", useUnmergedTree = true).assertDoesNotExist()

        // Tap Standard + Reverb + Sub
        composeRule.onNodeWithTag("preset_standard_reverb_sub").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("preset_standard_reverb_sub_audio_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_standard_reverb_sub_video_icon", useUnmergedTree = true).assertDoesNotExist()

        // Verify EQ values: -5 overall, +14, +6, 0(x2), +2(x4), +10, +5
        composeRule.onNodeWithText("-5").assertIsDisplayed()
        composeRule.onNodeWithText("14").assertIsDisplayed()
        composeRule.onNodeWithText("6").assertIsDisplayed()
        composeRule.onAllNodesWithText("0").assertCountEquals(2)
        composeRule.onAllNodesWithText("2").assertCountEquals(4)
        composeRule.onNodeWithText("10").assertIsDisplayed()
        composeRule.onNodeWithText("5").assertIsDisplayed()

        // Verify Reverb values: Concert Stage, 34%, 59%, 83%
        composeRule.onNodeWithText("Concert Stage").assertIsDisplayed()
        composeRule.onNodeWithText("34%").assertIsDisplayed()
        composeRule.onNodeWithText("59%").assertIsDisplayed()
        composeRule.onNodeWithText("83%").assertIsDisplayed()

        // Switch to Sub tab -> Volume +15 dB, 32Hz +8 dB, 42Hz +8 dB, 52Hz +15 dB, Mono Sub ON
        composeRule.onNodeWithTag("element_sub").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("+15 dB").assertCountEquals(2)
        composeRule.onAllNodesWithText("+8 dB").assertCountEquals(2)

        // Switch to Treble tab -> +2 dB
        composeRule.onNodeWithTag("element_treble").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("+2 dB").performScrollTo().assertIsDisplayed()
    }
}
