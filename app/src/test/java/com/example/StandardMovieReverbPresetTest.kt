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
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxElement
import com.example.audio.AudioFxPlaybackCategory
import com.example.audio.AudioFxRepository
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiReverbAlgorithm
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.model.PlayFiTab
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import com.example.ui.screens.AudioFxScreen
import com.example.ui.theme.PlayFiTheme
import org.junit.After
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
class StandardMovieReverbPresetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application
    private val viewModelStores = mutableListOf<ViewModelStore>()

    private fun createVm(): PlayFiViewModel {
        val store = ViewModelStore()
        viewModelStores.add(store)
        val vm = PlayFiViewModel(app)
        store.put("vm", vm)
        return vm
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        viewModelStores.forEach { it.clear() }
        viewModelStores.clear()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @Test
    fun standardMovieReverbMatchesExactParametersAndStaysSeparateFromStandardMovie() {
        val list = BuiltInPresets.list
        assertEquals(18, list.size)
        assertEquals("standard_movie", list[16].id)
        assertEquals("standard_movie_reverb", list[17].id)
        assertEquals("Standard Movie + Reverb", list[17].name)

        // Video-only: appears in Video list, NOT in Audio or Speaker lists
        val videoList = BuiltInPresets.presetsFor(AudioFxDestination.VIDEO)
        val audioList = BuiltInPresets.presetsFor(AudioFxDestination.AUDIO)
        val speakerList = BuiltInPresets.presetsFor(AudioFxDestination.SPEAKER)
        assertTrue(videoList.any { it.id == BuiltInPresets.STANDARD_MOVIE_REVERB_ID })
        assertFalse(audioList.any { it.id == BuiltInPresets.STANDARD_MOVIE_REVERB_ID })
        assertFalse(speakerList.any { it.id == BuiltInPresets.STANDARD_MOVIE_REVERB_ID })

        val preset = BuiltInPresets.standardMovieReverbPreset
        assertEquals(AudioFxPlaybackCategory.VIDEO_ONLY, preset.playbackCategory)
        assertFalse(preset.isCustom)
        assertFalse(preset.audioOnly)
        assertTrue(preset.videoOnly)
        assertFalse(preset.speakerOnly)
        assertFalse(preset.supportsAudio)
        assertTrue(preset.supportsVideo)
        assertFalse(preset.supportsSpeaker)
        assertFalse(preset.saveForAudioAndVideo)
        assertFalse(preset.saveForAllDestinations)
        assertFalse(preset.saveAsDefaultForAllDestinations)
        assertTrue(preset.showCompatibilityIcons)

        // Standard Movie remains untouched (Reverb OFF)
        assertFalse(BuiltInPresets.standardMoviePreset.reverb!!.enabled)

        // Equalizer: -7 dB overall, [42:+7, 64:+3, 128:0, 256:0, 512:0, 1k:0, 2k:0, 4k:0, 8k:+7, 16k:+4]
        assertEquals(-7f, preset.gainDb, 0.001f)
        assertEquals(listOf(7f, 3f, 0f, 0f, 0f, 0f, 0f, 0f, 7f, 4f), preset.bandsDb)

        // Sub Bass: ON, Volume +8 dB, 32 Hz +10 dB, 42 Hz +15 dB, 52 Hz +10 dB
        val sub = preset.sub!!
        assertTrue(sub.enabled)
        assertEquals(8f, sub.volumeDb, 0.001f)
        assertEquals(10f, sub.gain32HzDb, 0.001f)
        assertEquals(15f, sub.gain42HzDb, 0.001f)
        assertEquals(10f, sub.gain52HzDb, 0.001f)
        assertFalse(sub.monoSubEnabled)

        // Treble: ON, +4 dB
        val treble = preset.treble!!
        assertTrue(treble.enabled)
        assertEquals(4f, treble.gainDb, 0.001f)

        // Reverb: ON, Cinematic Horizon, Volume 60%, Distance 15%, Spread 100%
        val reverb = preset.reverb!!
        assertTrue(reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, reverb.algorithmId)
        assertEquals(60f, reverb.volumePercent, 0.001f)
        assertEquals(15f, reverb.distancePercent, 0.001f)
        assertEquals(100f, reverb.spreadPercent, 0.001f)

        assertNull(preset.channel)
        assertNull(preset.adjust)
    }

    @Test
    fun standardMovieReverbAppliesToVideoOnlyAndPersistsAcrossVideoChangesAndRestart() {
        val vm = createVm()
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val video1 = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }
        val video2 = SampleMediaCatalog.items.first { it.id != video1.id && it.type == video1.type }

        // Audio destination hides and rejects Standard Movie + Reverb
        vm.openMedia(audioItem)
        assertEquals(AudioFxDestination.AUDIO, vm.uiState.value.activeAudioFxDestination)
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.STANDARD_MOVIE_REVERB_ID })
        vm.selectPreset(BuiltInPresets.standardMovieReverbPreset)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)

        // Wired/USB + Video applies Standard Movie + Reverb cleanly
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        vm.openMedia(video1)
        vm.selectChannelMode(ChannelMode.MONO)
        vm.selectPreset(BuiltInPresets.standardMovieReverbPreset)

        val live = vm.uiState.value.audioFxConfig
        assertEquals(live, PlayFiPlaybackController.audioFxConfig.value)
        assertTrue(live.masterEnabled)
        assertEquals(BuiltInPresets.STANDARD_MOVIE_REVERB_ID, live.selectedPresetId)
        assertEquals(-7f, live.equalizer.gainDb, 0.001f)
        assertEquals(listOf(7f, 3f, 0f, 0f, 0f, 0f, 0f, 0f, 7f, 4f), live.equalizer.bandsDb)
        assertTrue(live.sub.enabled)
        assertEquals(8f, live.sub.volumeDb, 0.001f)
        assertEquals(10f, live.sub.gain32HzDb, 0.001f)
        assertEquals(15f, live.sub.gain42HzDb, 0.001f)
        assertEquals(10f, live.sub.gain52HzDb, 0.001f)
        assertTrue(live.treble.enabled)
        assertEquals(4f, live.treble.gainDb, 0.001f)
        assertTrue(live.reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, live.reverb.algorithmId)
        assertEquals(60f, live.reverb.volumePercent, 0.001f)
        assertEquals(15f, live.reverb.distancePercent, 0.001f)
        assertEquals(100f, live.reverb.spreadPercent, 0.001f)
        assertEquals(ChannelMode.MONO, live.channel.mode)

        // Switching videos preserves settings exactly
        vm.openMedia(video2)
        val afterVideoSwitch = vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]!!
        assertEquals(BuiltInPresets.STANDARD_MOVIE_REVERB_ID, afterVideoSwitch.selectedPresetId)
        assertEquals(live.equalizer, afterVideoSwitch.equalizer)
        assertEquals(live.sub, afterVideoSwitch.sub)
        assertEquals(live.treble, afterVideoSwitch.treble)
        assertEquals(live.reverb, afterVideoSwitch.reverb)

        // Repository rejects under Audio and Speaker, keeps under Video
        val repo = AudioFxRepository(app)
        repo.saveConfig(AudioFxDestination.AUDIO, afterVideoSwitch)
        repo.saveConfig(AudioFxDestination.SPEAKER, afterVideoSwitch)
        assertEquals(BuiltInPresets.STANDARD_MOVIE_REVERB_ID, repo.loadConfig(AudioFxDestination.VIDEO).selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(AudioFxDestination.AUDIO).selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, repo.loadConfig(AudioFxDestination.SPEAKER).selectedPresetId)

        // Restart persistence check
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE)
            .edit()
            .putString("active_destination", AudioFxDestination.VIDEO.key)
            .commit()
        val restarted = createVm()
        restarted.selectTab(PlayFiTab.VIDEOS)
        restarted.setAudioFxScreenVisible(true)
        assertEquals(
            BuiltInPresets.STANDARD_MOVIE_REVERB_ID,
            restarted.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId,
        )
    }

    @Test
    fun dspProducesSmoothCinematicHorizonTailAndSubBoost() {
        val sr = 48_000f
        val frames = 512
        val cfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO).copy(
            selectedPresetId = BuiltInPresets.STANDARD_MOVIE_REVERB_ID,
            equalizer = BuiltInPresets.defaultStandardMovieReverbEqualizer(),
            reverb = BuiltInPresets.defaultStandardMovieReverbReverb(),
            sub = BuiltInPresets.defaultStandardMovieReverbSub(),
            treble = BuiltInPresets.defaultStandardMovieReverbTreble(),
        )

        val reverbOnly = PlayFiSmoothReverbProcessor(sr).apply {
            applyState(cfg.reverb, masterEnabled = true)
        }
        val impulse = FloatArray(frames * 2) { idx ->
            if (idx < 64) (0.25 * sin(2.0 * PI * 1000.0 * (idx / 2) / sr)).toFloat() else 0f
        }
        var maxWetTail = 0f
        for (b in 0 until 12) {
            val block = if (b == 0) impulse.copyOf() else FloatArray(frames * 2)
            reverbOnly.processBlock(block, frames)
            if (b in 2..8) {
                for (sample in block) {
                    assertTrue(sample.isFinite())
                    maxWetTail = maxOf(maxWetTail, abs(sample))
                }
            }
        }
        assertTrue("Reverb ON must emit smooth non-zero wet tail ($maxWetTail)", maxWetTail > 1e-5f)

        val withSub = PlayFiDspProcessor(sr).apply { applyConfig(cfg) }
        val withoutSub = PlayFiDspProcessor(sr).apply {
            applyConfig(cfg.copy(sub = cfg.sub.copy(enabled = false)))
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
            withSub.processBlock(bufWith, frames)
            withoutSub.processBlock(bufWithout, frames)
            if (b >= 30) {
                for (i in bufWith.indices) {
                    assertTrue(bufWith[i].isFinite() && abs(bufWith[i]) <= 1.0f)
                    sumSqWith += bufWith[i].toDouble() * bufWith[i]
                    sumSqWithout += bufWithout[i].toDouble() * bufWithout[i]
                    samples++
                }
            }
        }
        assertTrue(sqrt(sumSqWith / samples) > sqrt(sumSqWithout / samples) * 1.15)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenDisplaysStandardMovieReverbWithVideoIconOnlyAndUpdatesControls() {
        val vm = createVm()
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }
        vm.openMedia(videoItem)

        composeRule.setContent {
            PlayFiTheme {
                var activeElement by remember { mutableStateOf(AudioFxElement.REVERB) }
                var cfg by remember { mutableStateOf(vm.uiState.value.audioFxConfig) }
                AudioFxScreen(
                    config = cfg,
                    presets = vm.uiState.value.visiblePresets,
                    activeElement = activeElement,
                    activeDestination = AudioFxDestination.VIDEO,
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
            .performScrollToNode(hasTestTag("preset_standard_movie_reverb"))
        composeRule.onNodeWithTag("preset_standard_movie_reverb").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_standard_movie_reverb_video_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_standard_movie_reverb_audio_icon", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("preset_standard_movie_reverb_speaker_icon", useUnmergedTree = true).assertDoesNotExist()

        composeRule.onNodeWithTag("preset_standard_movie_reverb").performClick()
        composeRule.waitForIdle()

        // EQ: -7, 7(x2), 3, 0(x6), 4
        composeRule.onNodeWithText("-7").assertIsDisplayed()
        composeRule.onAllNodesWithText("7").assertCountEquals(2)
        composeRule.onNodeWithText("3").assertIsDisplayed()
        composeRule.onAllNodesWithText("0").assertCountEquals(6)
        composeRule.onNodeWithText("4").assertIsDisplayed()

        // Reverb ON: Cinematic Horizon, 60%, 15%, 100%
        composeRule.onNodeWithTag("reverb_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("92% · 3.85s · 32%").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("60%").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("15%").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("100%").performScrollTo().assertIsDisplayed()

        // Sub Bass ON: +8 dB, +10 dB(x2), +15 dB
        composeRule.onNodeWithTag("element_sub").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sub_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("+8 dB").performScrollTo().assertIsDisplayed()
        composeRule.onAllNodesWithText("+10 dB").assertCountEquals(2)
        composeRule.onNodeWithText("+15 dB").performScrollTo().assertIsDisplayed()

        // Treble ON: +4 dB
        composeRule.onNodeWithTag("element_treble").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("treble_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("+4 dB").performScrollTo().assertIsDisplayed()
    }
}
