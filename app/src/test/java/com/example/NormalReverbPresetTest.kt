package com.example

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxElement
import com.example.audio.AudioFxRepository
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiReverbAlgorithm
import com.example.model.EqPreset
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NormalReverbPresetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun expectedNormalReverbConfig() = com.example.audio.AudioFxConfig(
        masterEnabled = true,
        selectedPresetId = BuiltInPresets.NORMAL_REVERB_ID,
        equalizer = BuiltInPresets.defaultNormalReverbEqualizer(),
        reverb = BuiltInPresets.defaultNormalReverbReverb(),
        sub = BuiltInPresets.defaultNormalReverbSub(),
        treble = BuiltInPresets.defaultNormalReverbTreble(),
        channel = BuiltInPresets.defaultNormalReverbChannel(),
        adjust = com.example.audio.AdjustState(enabled = true, position = com.example.audio.AdjustPosition.CENTER),
    )

    @Test
    fun builtInPresetsContainOnlyNormalReverbWithExactSettings() {
        val presets = BuiltInPresets.list
        assertEquals(16, presets.size)

        assertEquals("normal", presets[0].id)
        assertEquals("Normal", presets[0].name)

        val preset = presets[1]
        assertEquals("normal_reverb", preset.id)
        assertEquals("Normal + Reverb", preset.name)
        assertFalse(preset.isCustom)
        assertFalse(preset.audioOnly)
        assertEquals("flat", presets[2].id)
        assertEquals("Flat", presets[2].name)
        assertEquals("flat_sub", presets[3].id)
        assertEquals("Flat + Sub", presets[3].name)
        assertEquals("standard_sub", presets[4].id)
        assertEquals("Standard + Sub", presets[4].name)
        assertEquals("standard_reverb_sub", presets[5].id)
        assertEquals("Standard + Reverb + Sub", presets[5].name)
        assertEquals("deep_sub", presets[6].id)
        assertEquals("Deep Sub", presets[6].name)
        assertEquals("deep_sub_reverb", presets[7].id)
        assertEquals("Deep Sub + Reverb", presets[7].name)
        assertEquals("extreme_deep_sub", presets[8].id)
        assertEquals("Extreme Deep Sub", presets[8].name)
        assertEquals("extreme_deep_sub_reverb", presets[9].id)
        assertEquals("Extreme Deep Sub + Reverb", presets[9].name)

        assertEquals(
            listOf(
                EqPreset.NORMAL,
                EqPreset.NORMAL_REVERB,
                EqPreset.FLAT,
                EqPreset.FLAT_SUB,
                EqPreset.STANDARD_SUB,
                EqPreset.STANDARD_REVERB_SUB,
                EqPreset.DEEP_SUB,
                EqPreset.DEEP_SUB_REVERB,
                EqPreset.EXTREME_DEEP_SUB,
                EqPreset.EXTREME_DEEP_SUB_REVERB,
                EqPreset.DREAM_NIGHT,
            ),
            EqPreset.entries,
        )
        assertEquals("Normal + Reverb", EqPreset.NORMAL_REVERB.label)

        // 1. Equalizer: enabled, Overall Gain = -3 dB, bands = [+14, +6, 0, 0, 0, 0, 0, +1, +3, +7]
        assertEquals(-3f, preset.gainDb, 0.001f)
        assertEquals(listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 3f, 7f), preset.bandsDb)

        // Verify Normal + Reverb preset fields directly
        val cfg = expectedNormalReverbConfig()
        assertTrue(cfg.masterEnabled)
        assertEquals("normal_reverb", cfg.selectedPresetId)

        assertTrue(cfg.equalizer.enabled)
        assertEquals(-3f, cfg.equalizer.gainDb, 0.001f)
        assertEquals(
            listOf(14f, 6f, 0f, 0f, 0f, 0f, 0f, 1f, 3f, 7f),
            cfg.equalizer.bandsDb,
        )

        // 2. Reverb: ON, Cathedral Air, Volume 72%, Distance 35%, Spread 79%
        assertTrue(preset.reverb!!.enabled)
        assertEquals(PlayFiReverbAlgorithm.CATHEDRAL_AIR.id, preset.reverb!!.algorithmId)
        assertEquals(72f, preset.reverb!!.volumePercent, 0.001f)
        assertEquals(35f, preset.reverb!!.distancePercent, 0.001f)
        assertEquals(79f, preset.reverb!!.spreadPercent, 0.001f)

        // 3. Sub Bass: OFF, Volume 0 dB, 32 Hz 0 dB, 42 Hz 0 dB, preserve defaults
        assertFalse(preset.sub!!.enabled)
        assertEquals(0f, preset.sub!!.volumeDb, 0.001f)
        assertEquals(0f, preset.sub!!.gain32HzDb, 0.001f)
        assertEquals(0f, preset.sub!!.gain42HzDb, 0.001f)
        assertEquals(0f, preset.sub!!.gain52HzDb, 0.001f)
        assertFalse(preset.sub!!.monoSubEnabled)

        // 4. Treble: ON, Gain +1 dB
        assertTrue(preset.treble!!.enabled)
        assertEquals(1f, preset.treble!!.gainDb, 0.001f)

        // 5. Channel: ON, Stereo
        assertTrue(preset.channel!!.enabled)
        assertEquals(ChannelMode.STEREO, preset.channel!!.mode)
    }

    @Test
    fun selectingNormalReverbImmediatelyAppliesAllSettingsToDspAndController() {
        val vm = PlayFiViewModel(app)

        // Mutate every module away from Normal + Reverb
        vm.updateEqGain(8f)
        vm.updateEqBand(0, -10f)
        vm.updateEqBand(9, -12f)
        vm.toggleReverbEnabled()
        vm.updateReverbVolume(12f)
        vm.updateReverbDistance(88f)
        vm.updateReverbSpread(15f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(14f)
        vm.updateSub32Hz(9f)
        vm.updateSub42Hz(7f)
        vm.updateSub52Hz(5f)
        vm.toggleMonoSubEnabled()
        vm.toggleTrebleEnabled()
        vm.updateTrebleGain(16f)
        vm.selectChannelMode(ChannelMode.MONO)
        vm.toggleChannelEnabled()
        vm.toggleMasterAudioFx()

        assertFalse(vm.uiState.value.audioFxConfig.masterEnabled)
        assertEquals("custom", vm.uiState.value.audioFxConfig.selectedPresetId)

        // Select Normal + Reverb preset
        vm.selectPreset(BuiltInPresets.normalReverbPreset)

        val expected = expectedNormalReverbConfig()
        assertEquals(expected, vm.uiState.value.audioFxConfig)
        assertEquals(expected, PlayFiPlaybackController.audioFxConfig.value)

        // Verify actual DSP engine receives and processes the exact Normal + Reverb config cleanly
        val processor = PlayFiDspProcessor(48_000f)
        processor.applyConfig(PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(expected, processor.getCurrentConfig())

        val frames = 512
        val buf = FloatArray(frames * 2)
        for (block in 0 until 12) {
            for (i in 0 until frames) {
                val t = (block * frames + i).toDouble() / 48_000.0
                val s = (0.35 * sin(2.0 * PI * 440.0 * t)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            processor.processBlock(buf, frames)
            assertTrue(buf.all { it.isFinite() && abs(it) <= 1.0f })
        }
    }

    @Test
    fun repositorySavesRestoresFullPresetParametersAndMigratesRemovedPresets() {
        val repo = AudioFxRepository(app)
        val prefs = app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE)

        // Simulate legacy removed preset ID stored before update
        prefs.edit().putString(
            "config_dest_audio",
            """{"masterEnabled":true,"selectedPresetId":"bass","equalizer":{"enabled":true,"gainDb":0,"bands":[6,4,0,0,0,0,0,0,0,0]}}""",
        ).commit()

        val migrated = repo.loadConfig(AudioFxDestination.AUDIO)
        assertEquals(BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO), migrated)

        // Save and restore a custom preset carrying all EQ, Reverb, Sub, Treble, and Channel values
        val vm = PlayFiViewModel(app)
        vm.updateEqGain(2f)
        vm.updateEqBand(1, 5f)
        vm.updateReverbVolume(62f)
        vm.updateReverbDistance(55f)
        vm.updateReverbSpread(80f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(6f)
        vm.updateSub32Hz(4f)
        vm.updateTrebleGain(3f)
        vm.selectChannelMode(ChannelMode.MONO)

        val capturedConfig = vm.uiState.value.audioFxConfig
        vm.saveAudioFxPreset("Custom Venue", setOf(AudioFxDestination.AUDIO, AudioFxDestination.VIDEO))

        val savedCustom = vm.uiState.value.customPresets.single { it.name == "Custom Venue" }
        assertEquals(capturedConfig.reverb, savedCustom.reverb)
        assertEquals(capturedConfig.sub, savedCustom.sub)
        assertEquals(capturedConfig.treble, savedCustom.treble)
        assertEquals(capturedConfig.channel, savedCustom.channel)

        // Switch to Normal + Reverb, then back to Custom Venue -> every parameter restores accurately
        vm.selectPreset(BuiltInPresets.normalReverbPreset)
        assertEquals(
            expectedNormalReverbConfig(),
            vm.uiState.value.audioFxConfig,
        )

        val reloadedPresets = AudioFxRepository(app).loadCustomPresets()
        vm.selectPreset(reloadedPresets.single { it.id == savedCustom.id })
        val restored = vm.uiState.value.audioFxConfig
        assertEquals(capturedConfig.equalizer, restored.equalizer)
        assertEquals(capturedConfig.reverb, restored.reverb)
        assertEquals(capturedConfig.sub, restored.sub)
        assertEquals(capturedConfig.treble, restored.treble)
        assertEquals(capturedConfig.channel, restored.channel)
    }

    @Test
    fun switchingBetweenAudioAndVideoKeepsNormalReverbSettingsInBothPlayers() {
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        val expectedNormalReverb = expectedNormalReverbConfig()

        // Audio player starts on Flat; select Normal + Reverb and verify it applies to both Audio & Video
        vm.openMedia(audioItem)
        vm.selectPreset(BuiltInPresets.normalReverbPreset)
        assertEquals(AudioFxDestination.AUDIO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(expectedNormalReverb.equalizer, PlayFiPlaybackController.audioFxConfig.value.equalizer)
        assertEquals(expectedNormalReverb.reverb, PlayFiPlaybackController.audioFxConfig.value.reverb)
        assertEquals(expectedNormalReverb.sub, PlayFiPlaybackController.audioFxConfig.value.sub)
        assertEquals(expectedNormalReverb.treble, PlayFiPlaybackController.audioFxConfig.value.treble)
        assertEquals(expectedNormalReverb.channel, PlayFiPlaybackController.audioFxConfig.value.channel)

        // Switch to Video player -> Video also uses exact Normal + Reverb values
        vm.openMedia(videoItem)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        val videoDspCfg = PlayFiPlaybackController.audioFxConfig.value
        assertEquals("normal_reverb", videoDspCfg.selectedPresetId)
        assertEquals(expectedNormalReverb.equalizer, videoDspCfg.equalizer)
        assertEquals(expectedNormalReverb.reverb, videoDspCfg.reverb)
        assertEquals(expectedNormalReverb.sub, videoDspCfg.sub)
        assertEquals(expectedNormalReverb.treble, videoDspCfg.treble)
        assertEquals(expectedNormalReverb.channel, videoDspCfg.channel)

        // Switch back to Audio player -> neither destination was reset or altered
        vm.openMedia(audioItem)
        assertEquals(AudioFxDestination.AUDIO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(expectedNormalReverb, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals("normal_reverb", vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Re-open Video -> still Normal + Reverb
        vm.openMedia(videoItem)
        assertEquals("normal_reverb", PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(PlayFiReverbAlgorithm.CATHEDRAL_AIR.id, PlayFiPlaybackController.audioFxConfig.value.reverb.algorithmId)
        assertEquals(72f, PlayFiPlaybackController.audioFxConfig.value.reverb.volumePercent, 0.01f)
        assertEquals(35f, PlayFiPlaybackController.audioFxConfig.value.reverb.distancePercent, 0.01f)
        assertEquals(79f, PlayFiPlaybackController.audioFxConfig.value.reverb.spreadPercent, 0.01f)

        // Change Video to Normal (reverb OFF), then switch back to Audio and select Normal + Reverb ->
        // selecting Normal + Reverb saves it for BOTH Audio and Video playback
        vm.selectPreset(BuiltInPresets.normalPreset)
        assertEquals("normal", vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)
        vm.closeVideoOverlay()
        vm.selectPreset(BuiltInPresets.normalReverbPreset)

        assertEquals(expectedNormalReverb, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO])
        assertEquals(expectedNormalReverb, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO])
        val repo = AudioFxRepository(app)
        assertEquals(expectedNormalReverb, repo.loadConfig(AudioFxDestination.AUDIO))
        assertEquals(expectedNormalReverb, repo.loadConfig(AudioFxDestination.VIDEO))
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenDisplaysOnlyNormalReverbAndMatchesExactAppliedControlValues() {
        val cfg = expectedNormalReverbConfig()

        composeRule.setContent {
            PlayFiTheme {
                AudioFxScreen(
                    config = cfg,
                    presets = BuiltInPresets.list,
                    activeElement = AudioFxElement.REVERB,
                    activeDestination = AudioFxDestination.AUDIO,
                    onBack = {},
                    onToggleMaster = {},
                    onSelectPreset = {},
                    onUpdateCustomPreset = {},
                    onRenameCustomPreset = { _, _ -> true },
                    onUpdateEqGain = {},
                    onUpdateEqBand = { _, _ -> },
                    onSelectElement = {},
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

        // Normal and Normal + Reverb exist in order, with Audio + Video compatibility icons beside Normal + Reverb
        composeRule.onNodeWithTag("preset_normal").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_normal_reverb").assertIsDisplayed()
        composeRule.onNodeWithText("Normal + Reverb").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_normal_reverb_audio_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_normal_reverb_video_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onAllNodesWithText("Bass").assertCountEquals(0)
        composeRule.onAllNodesWithText("Vocal").assertCountEquals(0)

        // EQ readout values match -3 dB overall and +14, +6, 0, 0, 0, 0, 0, +1, +3, +7 bands
        composeRule.onNodeWithTag("audiofx_eq_grid").assertIsDisplayed()
        composeRule.onNodeWithText("-3").assertIsDisplayed()
        composeRule.onNodeWithText("14").assertIsDisplayed()
        composeRule.onNodeWithText("6").assertIsDisplayed()
        composeRule.onAllNodesWithText("0").assertCountEquals(5)
        composeRule.onNodeWithText("1").assertIsDisplayed()
        composeRule.onNodeWithText("3").assertIsDisplayed()
        composeRule.onNodeWithText("7").assertIsDisplayed()

        // Reverb values match ON, Cathedral Air, 72%, 35%, 79%
        composeRule.onNodeWithTag("reverb_toggle_switch").assertIsDisplayed()
        composeRule.onNodeWithText("Cathedral Air").assertIsDisplayed()
        composeRule.onNodeWithText("72%").assertIsDisplayed()
        composeRule.onNodeWithText("35%").assertIsDisplayed()
        composeRule.onNodeWithText("79%").assertIsDisplayed()
    }
}
