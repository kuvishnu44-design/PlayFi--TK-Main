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
class StandardSubPresetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun builtInPresetOrderAndExactStandardSubSettings() {
        val list = BuiltInPresets.list
        assertEquals(16, list.size)
        assertEquals("normal", list[0].id)
        assertEquals("normal_reverb", list[1].id)
        assertEquals("flat", list[2].id)
        assertEquals("Flat", list[2].name)
        assertEquals("flat_sub", list[3].id)
        assertEquals("Flat + Sub", list[3].name)
        assertEquals("standard_sub", list[4].id)
        assertEquals("Standard + Sub", list[4].name)
        assertEquals("standard_reverb_sub", list[5].id)
        assertEquals("Standard + Reverb + Sub", list[5].name)
        assertEquals("deep_sub", list[6].id)
        assertEquals("Deep Sub", list[6].name)
        assertEquals("deep_sub_reverb", list[7].id)
        assertEquals("Deep Sub + Reverb", list[7].name)
        assertEquals("extreme_deep_sub", list[8].id)
        assertEquals("Extreme Deep Sub", list[8].name)
        assertEquals("extreme_deep_sub_reverb", list[9].id)
        assertEquals("Extreme Deep Sub + Reverb", list[9].name)

        // Audio-only: must NOT appear in Video preset list
        val videoList = BuiltInPresets.presetsFor(AudioFxDestination.VIDEO)
        assertEquals(listOf("normal", "normal_reverb", "flat", "flat_sub", "movie", "movie_minimal_reverb"), videoList.map { it.id })

        val preset = BuiltInPresets.standardSubPreset
        assertFalse(preset.isCustom)
        assertTrue(preset.audioOnly)
        assertTrue(preset.supportsAudio)
        assertFalse(preset.supportsVideo)
        assertFalse(preset.supportsSpeaker)
        assertFalse(preset.saveForAudioAndVideo)
        assertFalse(preset.saveForAllDestinations)
        assertTrue(preset.showCompatibilityIcons)

        // 1. Equalizer: ON, -5 dB overall, [+14, +6, 0, 0, 0, 0, 0, +1, +4, +9]
        assertEquals(-5f, preset.gainDb, 0.001f)
        assertEquals(listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 4f, 9f), preset.bandsDb)

        // 2. Reverb: OFF, wet signal 0%
        val reverb = preset.reverb!!
        assertFalse(reverb.enabled)
        assertEquals(0f, reverb.volumePercent, 0.001f)

        // 3. Sub Bass: ON, Volume +12 dB, 32Hz +15 dB, 42Hz +18 dB, 52Hz +15 dB, Mono Sub ON
        val sub = preset.sub!!
        assertTrue(sub.enabled)
        assertEquals(12f, sub.volumeDb, 0.001f)
        assertEquals(15f, sub.gain32HzDb, 0.001f)
        assertEquals(18f, sub.gain42HzDb, 0.001f)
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

        // Never auto-applied on startup (startup uses Flat)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.audioFxConfig.selectedPresetId)

        // Set a distinct Channel Output configuration first — must NOT be overwritten by Standard + Sub
        vm.selectChannelMode(ChannelMode.MONO)
        assertEquals(ChannelMode.MONO, vm.uiState.value.audioFxConfig.channel.mode)

        vm.selectPreset(BuiltInPresets.standardSubPreset)

        val live = vm.uiState.value.audioFxConfig
        val controllerCfg = PlayFiPlaybackController.audioFxConfig.value
        assertEquals(live, controllerCfg)
        assertTrue(live.masterEnabled)
        assertEquals("standard_sub", live.selectedPresetId)

        // Verify Equalizer
        assertTrue(live.equalizer.enabled)
        assertEquals(-5f, live.equalizer.gainDb, 0.001f)
        assertEquals(listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 4f, 9f), live.equalizer.bandsDb)

        // Verify Reverb completely OFF and 0% wet
        assertFalse(live.reverb.enabled)
        assertEquals(0f, live.reverb.volumePercent, 0.001f)

        // Verify Sub Bass + Mono Sub
        assertTrue(live.sub.enabled)
        assertEquals(12f, live.sub.volumeDb, 0.001f)
        assertEquals(15f, live.sub.gain32HzDb, 0.001f)
        assertEquals(18f, live.sub.gain42HzDb, 0.001f)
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
        assertEquals("standard_sub", restored.selectedPresetId)
        assertEquals(ChannelMode.MONO, restored.channel.mode)
        assertFalse(restored.reverb.enabled)
        assertEquals(0f, restored.reverb.volumePercent, 0.001f)
    }

    @Test
    fun worksInBothAudioAndVideoPlaybackWithoutAutoApplying() {
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        // Default startup keeps Flat for both Audio and Video
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Select Standard + Sub in Audio playback -> Video remains unaffected until explicitly selected
        vm.openMedia(audioItem)
        assertTrue(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.STANDARD_SUB_ID })
        vm.selectPreset(BuiltInPresets.standardSubPreset)
        assertEquals(BuiltInPresets.STANDARD_SUB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Switch to Video playback -> Audio-only Standard + Sub must NOT appear and must be rejected
        vm.openMedia(videoItem)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.STANDARD_SUB_ID })
        assertEquals(BuiltInPresets.FLAT_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        vm.selectPreset(BuiltInPresets.standardSubPreset)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]?.selectedPresetId)

        // Repository preserves Standard + Sub only for Audio and rejects it for Video and Speaker
        val repo = AudioFxRepository(app)
        val audioCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]!!
        repo.saveConfig(AudioFxDestination.VIDEO, audioCfg)
        repo.saveConfig(AudioFxDestination.SPEAKER, audioCfg)
        assertEquals(BuiltInPresets.STANDARD_SUB_ID, repo.loadConfig(AudioFxDestination.AUDIO).selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(AudioFxDestination.VIDEO).selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, repo.loadConfig(AudioFxDestination.SPEAKER).selectedPresetId)
    }

    @Test
    fun dspDisablesReverbCompletelyAndProcessesSubBassMonoSubAndTrebleCleanly() {
        val sr = 48_000f
        val frames = 512
        val baseCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
            selectedPresetId = BuiltInPresets.STANDARD_SUB_ID,
            equalizer = BuiltInPresets.defaultStandardSubEqualizer(),
            reverb = BuiltInPresets.defaultStandardSubReverb(),
            sub = BuiltInPresets.defaultStandardSubSub(),
            treble = BuiltInPresets.defaultStandardSubTreble(),
        )

        // 1. Reverb processor emits 0% wet signal (strictly dry passthrough)
        val reverbOnly = PlayFiSmoothReverbProcessor(sr).apply {
            applyState(baseCfg.reverb, masterEnabled = true)
        }
        val dryCheck = FloatArray(frames * 2) { idx ->
            (0.25 * sin(2.0 * PI * 1000.0 * (idx / 2) / sr)).toFloat()
        }
        val reverbCheck = dryCheck.copyOf()
        reverbOnly.processBlock(reverbCheck, frames)
        var maxWetDiff = 0f
        for (i in dryCheck.indices) {
            maxWetDiff = maxOf(maxWetDiff, abs(reverbCheck[i] - dryCheck[i]))
        }
        assertTrue("Standard + Sub must emit zero reverb wet signal (maxWetDiff=$maxWetDiff)", maxWetDiff < 1e-6f)

        // 2. Full DSP emits zero reverb tail after burst (allow high-gain 32-52 Hz sub IIR filters to settle)
        val stdSubProc = PlayFiDspProcessor(sr).apply { applyConfig(baseCfg) }
        val burstBuf = FloatArray(frames * 2)
        for (b in 0 until 10) {
            for (i in 0 until frames) {
                val s = (0.3 * sin(2.0 * PI * 1000.0 * (b * frames + i) / sr)).toFloat()
                burstBuf[i * 2] = s
                burstBuf[i * 2 + 1] = s
            }
            stdSubProc.processBlock(burstBuf, frames)
        }
        var tailSq = 0.0
        var tailSamples = 0L
        for (b in 0 until 45) {
            burstBuf.fill(0f)
            stdSubProc.processBlock(burstBuf, frames)
            if (b >= 30) {
                for (v in burstBuf) {
                    assertTrue(v.isFinite() && abs(v) <= 1.0f)
                    tailSq += v.toDouble() * v
                    tailSamples++
                }
            }
        }
        val tailRms = sqrt(tailSq / tailSamples)
        assertTrue("Standard + Sub must have no reverb tail ($tailRms)", tailRms < 1e-4)

        // 3. Sub Bass DSP boosts 42 Hz & Mono Sub centers stereo sub-bass
        val withSubProc = PlayFiDspProcessor(sr).apply { applyConfig(baseCfg) }
        val withoutSubProc = PlayFiDspProcessor(sr).apply {
            applyConfig(baseCfg.copy(sub = baseCfg.sub.copy(enabled = false)))
        }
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

        // 4. Treble DSP boosts 12 kHz cleanly without clipping
        val trebleOnProc = PlayFiDspProcessor(sr).apply { applyConfig(baseCfg) }
        val trebleOffProc = PlayFiDspProcessor(sr).apply {
            applyConfig(baseCfg.copy(treble = baseCfg.treble.copy(enabled = false)))
        }
        var sumSqTrOn = 0.0
        var sumSqTrOff = 0.0
        var trSamples = 0L
        for (b in 0 until 40) {
            for (i in 0 until frames) {
                val t = (b * frames + i).toDouble() / sr
                val s = (0.12 * sin(2.0 * PI * 12000.0 * t)).toFloat()
                bufWith[i * 2] = s
                bufWith[i * 2 + 1] = s
                bufWithout[i * 2] = s
                bufWithout[i * 2 + 1] = s
            }
            trebleOnProc.processBlock(bufWith, frames)
            trebleOffProc.processBlock(bufWithout, frames)
            if (b >= 20) {
                for (i in bufWith.indices) {
                    assertTrue(bufWith[i].isFinite() && abs(bufWith[i]) <= 1.0f)
                    sumSqTrOn += bufWith[i].toDouble() * bufWith[i]
                    sumSqTrOff += bufWithout[i].toDouble() * bufWithout[i]
                    trSamples++
                }
            }
        }
        assertTrue("Treble +2 dB must boost 12 kHz", sqrt(sumSqTrOn / trSamples) > sqrt(sumSqTrOff / trSamples) * 1.10)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenDisplaysStandardSubWithAudioAndVideoIconsAndUpdatesControls() {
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

        // Scroll to Standard + Sub and verify ONLY the Audio icon is displayed (no Video or Speaker icon)
        composeRule.onNodeWithTag("audiofx_preset_bar")
            .performScrollToNode(hasTestTag("preset_standard_sub"))
        composeRule.onNodeWithTag("preset_standard_sub").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_standard_sub_audio_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_standard_sub_video_icon", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("preset_standard_sub_speaker_icon", useUnmergedTree = true).assertDoesNotExist()

        // Tap Standard + Sub
        composeRule.onNodeWithTag("preset_standard_sub").performClick()
        composeRule.waitForIdle()

        // Verify EQ values: -5 overall, +14, +6, 0(x5), +1, +4, +9
        composeRule.onNodeWithText("-5").assertIsDisplayed()
        composeRule.onNodeWithText("14").assertIsDisplayed()
        composeRule.onNodeWithText("6").assertIsDisplayed()
        composeRule.onAllNodesWithText("0").assertCountEquals(5)
        composeRule.onNodeWithText("1").assertIsDisplayed()
        composeRule.onNodeWithText("4").assertIsDisplayed()
        composeRule.onNodeWithText("9").assertIsDisplayed()

        // Verify Reverb is OFF with 0% wet signal
        composeRule.onNodeWithTag("reverb_toggle_switch").assertIsOff()
        composeRule.onNodeWithText("0%").assertIsDisplayed()

        // Switch to Sub tab -> Sub ON, Volume +12 dB, 32Hz +15 dB, 42Hz +18 dB, 52Hz +15 dB, Mono Sub ON
        composeRule.onNodeWithTag("element_sub").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sub_toggle_switch").assertIsOn()
        composeRule.onNodeWithTag("sub_mono_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("+12 dB").performScrollTo().assertIsDisplayed()
        composeRule.onAllNodesWithText("+15 dB").assertCountEquals(2)
        composeRule.onNodeWithText("+18 dB").performScrollTo().assertIsDisplayed()

        // Switch to Treble tab -> Treble ON, +2 dB
        composeRule.onNodeWithTag("element_treble").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("treble_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("+2 dB").performScrollTo().assertIsDisplayed()
    }
}
