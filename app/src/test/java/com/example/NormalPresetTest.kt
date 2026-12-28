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
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxElement
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.PlayFiDspProcessor
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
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
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NormalPresetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun normalAppearsFirstBeforeNormalPlusReverbAndMatchesExactParameters() {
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

        // Video preset list includes Normal, Normal + Reverb, Flat, and Flat + Sub
        val videoList = BuiltInPresets.presetsFor(AudioFxDestination.VIDEO)
        assertEquals(listOf("normal", "normal_reverb", "flat", "flat_sub", "movie", "movie_minimal_reverb", "standard_movie", "standard_movie_reverb"), videoList.map { it.id })

        val normal = BuiltInPresets.normalPreset
        assertFalse(normal.isCustom)
        assertFalse(normal.audioOnly)
        assertTrue(normal.supportsAudio)
        assertTrue(normal.supportsVideo)
        assertTrue(normal.saveForAudioAndVideo)
        assertTrue(normal.showCompatibilityIcons)

        // Equalizer: -3 dB overall, [+14, +6, 0, 0, 0, 0, 0, +1, +3, +7]
        assertEquals(-3f, normal.gainDb, 0.001f)
        assertEquals(listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 3f, 7f), normal.bandsDb)

        // Reverb: OFF
        assertFalse(normal.reverb!!.enabled)

        // Sub Bass: OFF, 0 dB volume/32/42/52, monoSub false
        val sub = normal.sub!!
        assertFalse(sub.enabled)
        assertEquals(0f, sub.volumeDb, 0.001f)
        assertEquals(0f, sub.gain32HzDb, 0.001f)
        assertEquals(0f, sub.gain42HzDb, 0.001f)
        assertEquals(0f, sub.gain52HzDb, 0.001f)
        assertFalse(sub.monoSubEnabled)

        // Treble: ON, +1 dB
        val treble = normal.treble!!
        assertTrue(treble.enabled)
        assertEquals(1f, treble.gainDb, 0.001f)

        // Channel Output: ON, Stereo
        val channel = normal.channel!!
        assertTrue(channel.enabled)
        assertEquals(ChannelMode.STEREO, channel.mode)
    }

    @Test
    fun selectingNormalDisablesReverbWetSignalAppliesExactDspAndPersistsAcrossRestart() {
        val vm = PlayFiViewModel(app)

        // First mutate settings (including Standard + Reverb + Sub & Mono channel)
        vm.selectPreset(BuiltInPresets.standardReverbSubPreset)
        vm.selectChannelMode(ChannelMode.MONO)

        // Now select Normal
        vm.selectPreset(BuiltInPresets.normalPreset)

        val cfg = vm.uiState.value.audioFxConfig
        assertEquals(cfg, PlayFiPlaybackController.audioFxConfig.value)
        assertTrue(cfg.masterEnabled)
        assertEquals("normal", cfg.selectedPresetId)

        assertTrue(cfg.equalizer.enabled)
        assertEquals(-3f, cfg.equalizer.gainDb, 0.001f)
        assertEquals(listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 3f, 7f), cfg.equalizer.bandsDb)
        assertFalse(cfg.reverb.enabled)
        assertFalse(cfg.sub.enabled)
        assertEquals(0f, cfg.sub.volumeDb, 0.001f)
        assertEquals(0f, cfg.sub.gain32HzDb, 0.001f)
        assertEquals(0f, cfg.sub.gain42HzDb, 0.001f)
        assertEquals(0f, cfg.sub.gain52HzDb, 0.001f)
        assertFalse(cfg.sub.monoSubEnabled)
        assertTrue(cfg.treble.enabled)
        assertEquals(1f, cfg.treble.gainDb, 0.001f)
        assertTrue(cfg.channel.enabled)
        assertEquals(ChannelMode.STEREO, cfg.channel.mode)

        // Verify PlayFiSmoothReverbProcessor passes dry audio unchanged with zero wet signal when Normal is active
        val reverbOnly = com.example.audio.PlayFiSmoothReverbProcessor(48_000f)
        reverbOnly.applyState(cfg.reverb, masterEnabled = true)
        val dryCheck = FloatArray(512 * 2) { idx ->
            (0.25 * sin(2.0 * PI * 1000.0 * (idx / 2) / 48_000.0)).toFloat()
        }
        val reverbCheck = dryCheck.copyOf()
        reverbOnly.processBlock(reverbCheck, 512)
        var maxWetDiff = 0f
        for (i in dryCheck.indices) {
            maxWetDiff = maxOf(maxWetDiff, abs(reverbCheck[i] - dryCheck[i]))
        }
        assertTrue("Normal preset must emit zero reverb wet signal (maxWetDiff=$maxWetDiff)", maxWetDiff < 1e-6f)

        // Verify DSP produces no reverb tail after EQ IIR settling for Normal compared to Normal + Reverb
        val sr = 48_000f
        val frames = 512
        val normalProc = PlayFiDspProcessor(sr).apply { applyConfig(cfg) }
        val reverbProc = PlayFiDspProcessor(sr).apply {
            applyConfig(
                BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
                    reverb = BuiltInPresets.defaultNormalReverbReverb(),
                ),
            )
        }
        val bufNormal = FloatArray(frames * 2)
        val bufReverb = FloatArray(frames * 2)

        // Feed a 1 kHz burst for 10 blocks, then silence for 30 blocks (~320 ms)
        for (b in 0 until 10) {
            for (i in 0 until frames) {
                val s = (0.3 * sin(2.0 * PI * 1000.0 * (b * frames + i) / sr)).toFloat()
                bufNormal[i * 2] = s
                bufNormal[i * 2 + 1] = s
                bufReverb[i * 2] = s
                bufReverb[i * 2 + 1] = s
            }
            normalProc.processBlock(bufNormal, frames)
            reverbProc.processBlock(bufReverb, frames)
        }
        var tailSqNormal = 0.0
        var tailSqReverb = 0.0
        var tailSamples = 0L
        for (b in 0 until 30) {
            bufNormal.fill(0f)
            bufReverb.fill(0f)
            normalProc.processBlock(bufNormal, frames)
            reverbProc.processBlock(bufReverb, frames)
            if (b >= 15) {
                for (i in bufNormal.indices) {
                    tailSqNormal += bufNormal[i].toDouble() * bufNormal[i]
                    tailSqReverb += bufReverb[i].toDouble() * bufReverb[i]
                    tailSamples++
                }
            }
        }
        val tailRmsNormal = sqrt(tailSqNormal / tailSamples)
        val tailRmsReverb = sqrt(tailSqReverb / tailSamples)
        assertTrue("Normal must have no reverb tail ($tailRmsNormal)", tailRmsNormal < 1e-4)
        assertTrue("Normal + Reverb must still have audible tail ($tailRmsReverb)", tailRmsReverb > 1e-3)

        // Verify persistence across app restart
        val restarted = PlayFiViewModel(app)
        assertEquals(cfg, restarted.uiState.value.audioFxConfig)
    }

    @Test
    fun normalWorksIdenticallyInBothAudioAndVideoPlaybackPipelines() {
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        // Apply Normal in Audio playback
        vm.openMedia(audioItem)
        vm.selectPreset(BuiltInPresets.normalPreset)
        val audioNormal = PlayFiPlaybackController.audioFxConfig.value
        assertEquals("normal", audioNormal.selectedPresetId)
        assertFalse(audioNormal.reverb.enabled)

        // Switch to Video playback and select Normal -> identical DSP configuration
        vm.openMedia(videoItem)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertTrue(vm.uiState.value.visiblePresets.any { it.id == "normal" })
        vm.selectPreset(BuiltInPresets.normalPreset)
        val videoNormal = PlayFiPlaybackController.audioFxConfig.value
        assertEquals(audioNormal, videoNormal)
        assertEquals("normal", videoNormal.selectedPresetId)
        assertFalse(videoNormal.reverb.enabled)

        // Change Video to custom/Normal + Reverb, then select Normal from Audio ->
        // selecting Normal saves it for BOTH Audio and Video playback
        vm.selectPreset(BuiltInPresets.normalReverbPreset)
        assertEquals("normal_reverb", vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        vm.closeVideoOverlay()
        vm.selectPreset(BuiltInPresets.normalPreset)
        assertEquals(audioNormal, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO])
        assertEquals(audioNormal, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO])

        val restarted = PlayFiViewModel(app)
        assertEquals("normal", restarted.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals("normal", restarted.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenShowsNormalFirstAndUpdatesControlsWhenSelected() {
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

        // Normal is displayed first before Normal + Reverb with both Audio and Video icons
        composeRule.onNodeWithTag("preset_normal").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_normal_audio_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_normal_video_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_normal_reverb").assertIsDisplayed()

        // Click Normal -> Reverb switch turns OFF and EQ matches -3, 14, 6, 0x5, 1, 3, 7
        composeRule.onNodeWithTag("preset_normal").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("reverb_toggle_switch").assertIsOff()
        composeRule.onNodeWithText("-3").assertIsDisplayed()
        composeRule.onNodeWithText("14").assertIsDisplayed()
        composeRule.onNodeWithText("6").assertIsDisplayed()
        composeRule.onAllNodesWithText("0").assertCountEquals(5)
        composeRule.onNodeWithText("1").assertIsDisplayed()
        composeRule.onNodeWithText("3").assertIsDisplayed()
        composeRule.onNodeWithText("7").assertIsDisplayed()
    }
}
