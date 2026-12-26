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
class MoviePresetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun moviePresetMatchesExactParametersAndVideoOnlyCompatibility() {
        val list = BuiltInPresets.list
        assertEquals(16, list.size)
        assertEquals("movie", list[11].id)
        assertEquals("Movie", list[11].name)

        // Video-only: must appear in Video preset list and NOT in Audio or Speaker preset lists
        val videoList = BuiltInPresets.presetsFor(AudioFxDestination.VIDEO)
        val audioList = BuiltInPresets.presetsFor(AudioFxDestination.AUDIO)
        val speakerList = BuiltInPresets.presetsFor(AudioFxDestination.SPEAKER)
        assertTrue(videoList.any { it.id == BuiltInPresets.MOVIE_ID })
        assertFalse(audioList.any { it.id == BuiltInPresets.MOVIE_ID })
        assertFalse(speakerList.any { it.id == BuiltInPresets.MOVIE_ID })

        val preset = BuiltInPresets.moviePreset
        assertFalse(preset.isCustom)
        assertFalse(preset.audioOnly)
        assertTrue(preset.videoOnly)
        assertFalse(preset.supportsAudio)
        assertTrue(preset.supportsVideo)
        assertFalse(preset.supportsSpeaker)
        assertFalse(preset.saveForAudioAndVideo)
        assertFalse(preset.saveForAllDestinations)
        assertTrue(preset.showCompatibilityIcons)

        // Equalizer: Gain -5 dB, [42:+7, 64:+4, 128:+2, 256:+2, 512:+2, 1k:+2, 2k:+2, 4k:+2, 8k:+6, 16k:+11]
        assertEquals(-5f, preset.gainDb, 0.001f)
        assertEquals(listOf(7f, 4f, 2f, 2f, 2f, 2f, 2f, 2f, 6f, 11f), preset.bandsDb)

        // Reverb: OFF, wet signal 0%
        val reverb = preset.reverb!!
        assertFalse(reverb.enabled)
        assertEquals(0f, reverb.volumePercent, 0.001f)

        // Sub Bass: ON, Volume +6 dB, 32Hz +10 dB, 42Hz +13 dB, 52Hz +5 dB, Mono Sub ON
        val sub = preset.sub!!
        assertTrue(sub.enabled)
        assertEquals(6f, sub.volumeDb, 0.001f)
        assertEquals(10f, sub.gain32HzDb, 0.001f)
        assertEquals(13f, sub.gain42HzDb, 0.001f)
        assertEquals(5f, sub.gain52HzDb, 0.001f)
        assertTrue(sub.monoSubEnabled)

        // Treble: ON, Gain +3 dB
        val treble = preset.treble!!
        assertTrue(treble.enabled)
        assertEquals(3f, treble.gainDb, 0.001f)

        // Channel and Adjust remain untouched
        assertNull(preset.channel)
        assertNull(preset.adjust)
    }

    @Test
    fun moviePresetIsSavedAndSelectableForVideoOnly() {
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val videoItem = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        // Startup defaults remain Flat
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Audio destination must hide and reject Movie preset
        vm.openMedia(audioItem)
        assertEquals(AudioFxDestination.AUDIO, vm.uiState.value.activeAudioFxDestination)
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MOVIE_ID })
        vm.selectPreset(BuiltInPresets.moviePreset)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)

        // Switch to Video playback -> Movie appears and applies cleanly
        vm.openMedia(videoItem)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertTrue(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MOVIE_ID })

        vm.selectChannelMode(ChannelMode.MONO)
        vm.selectPreset(BuiltInPresets.moviePreset)

        val live = vm.uiState.value.audioFxConfig
        assertEquals(live, PlayFiPlaybackController.audioFxConfig.value)
        assertTrue(live.masterEnabled)
        assertEquals(BuiltInPresets.MOVIE_ID, live.selectedPresetId)
        assertEquals(-5f, live.equalizer.gainDb, 0.001f)
        assertEquals(listOf(7f, 4f, 2f, 2f, 2f, 2f, 2f, 2f, 6f, 11f), live.equalizer.bandsDb)
        assertFalse(live.reverb.enabled)
        assertEquals(0f, live.reverb.volumePercent, 0.001f)
        assertTrue(live.sub.enabled)
        assertEquals(6f, live.sub.volumeDb, 0.001f)
        assertEquals(10f, live.sub.gain32HzDb, 0.001f)
        assertEquals(13f, live.sub.gain42HzDb, 0.001f)
        assertEquals(5f, live.sub.gain52HzDb, 0.001f)
        assertTrue(live.sub.monoSubEnabled)
        assertTrue(live.treble.enabled)
        assertEquals(3f, live.treble.gainDb, 0.001f)
        assertEquals(ChannelMode.MONO, live.channel.mode)

        // Audio and Speaker remain unaffected
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.SPEAKER]?.selectedPresetId)

        // Repository preserves Movie only for Video and rejects it for Audio and Speaker
        val repo = AudioFxRepository(app)
        val videoCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]!!
        repo.saveConfig(AudioFxDestination.AUDIO, videoCfg)
        repo.saveConfig(AudioFxDestination.SPEAKER, videoCfg)
        assertEquals(BuiltInPresets.MOVIE_ID, repo.loadConfig(AudioFxDestination.VIDEO).selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(AudioFxDestination.AUDIO).selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, repo.loadConfig(AudioFxDestination.SPEAKER).selectedPresetId)
    }

    @Test
    fun dspProcessesMoviePresetCleanlyWithReverbOffAndSubTrebleOn() {
        val sr = 48_000f
        val frames = 512
        val baseCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO).copy(
            selectedPresetId = BuiltInPresets.MOVIE_ID,
            equalizer = BuiltInPresets.defaultMovieEqualizer(),
            reverb = BuiltInPresets.defaultMovieReverb(),
            sub = BuiltInPresets.defaultMovieSub(),
            treble = BuiltInPresets.defaultMovieTreble(),
        )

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
        assertTrue("Movie must emit zero reverb wet signal (maxWetDiff=$maxWetDiff)", maxWetDiff < 1e-6f)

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
        assertTrue("Movie Sub Bass must boost 42 Hz", sqrt(sumSqWith / samples) > sqrt(sumSqWithout / samples) * 1.10)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenDisplaysMovieWithVideoIconOnlyAndUpdatesControls() {
        val vm = PlayFiViewModel(app)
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

        // Scroll to Movie and verify ONLY the Video icon is displayed beside the name
        composeRule.onNodeWithTag("audiofx_preset_bar")
            .performScrollToNode(hasTestTag("preset_movie"))
        composeRule.onNodeWithTag("preset_movie").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_movie_video_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_movie_audio_icon", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("preset_movie_speaker_icon", useUnmergedTree = true).assertDoesNotExist()

        // Select Movie
        composeRule.onNodeWithTag("preset_movie").performClick()
        composeRule.waitForIdle()

        // Equalizer values: -5, 7, 4, 2(x6), 6, 11
        composeRule.onNodeWithText("-5").assertIsDisplayed()
        composeRule.onNodeWithText("7").assertIsDisplayed()
        composeRule.onNodeWithText("4").assertIsDisplayed()
        composeRule.onAllNodesWithText("2").assertCountEquals(6)
        composeRule.onNodeWithText("6").assertIsDisplayed()
        composeRule.onNodeWithText("11").assertIsDisplayed()

        // Reverb OFF
        composeRule.onNodeWithTag("reverb_toggle_switch").assertIsOff()
        composeRule.onNodeWithText("0%").assertIsDisplayed()

        // Sub Bass ON, Volume +6 dB, 32Hz +10 dB, 42Hz +13 dB, 52Hz +5 dB, Mono Sub ON
        composeRule.onNodeWithTag("element_sub").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sub_toggle_switch").assertIsOn()
        composeRule.onNodeWithTag("sub_mono_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("+6 dB").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("+10 dB").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("+13 dB").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("+5 dB").performScrollTo().assertIsDisplayed()

        // Treble ON, +3 dB
        composeRule.onNodeWithTag("element_treble").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("treble_toggle_switch").assertIsOn()
        composeRule.onNodeWithText("+3 dB").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun moviePresetAppearsFromVideosTabAndStaysHiddenInAudioModeAfterRestart() {
        val vm = PlayFiViewModel(app)

        // Open AudioFX while browsing the Videos tab (without actively playing a video yet)
        vm.selectTab(com.example.model.PlayFiTab.VIDEOS)
        vm.setAudioFxScreenVisible(true)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertTrue(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MOVIE_ID })

        // Select Movie -> saved permanently for Video with Reverb OFF
        vm.selectPreset(BuiltInPresets.moviePreset)
        val videoCfg = vm.uiState.value.audioFxConfig
        assertEquals(BuiltInPresets.MOVIE_ID, videoCfg.selectedPresetId)
        assertFalse(videoCfg.reverb.enabled)

        // Closing AudioFX restores Audio destination where Movie is hidden
        vm.setAudioFxScreenVisible(false)
        assertEquals(AudioFxDestination.AUDIO, vm.uiState.value.activeAudioFxDestination)
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MOVIE_ID })

        // Simulate app restart with active destination persisted as VIDEO
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE)
            .edit()
            .putString("active_destination", AudioFxDestination.VIDEO.key)
            .commit()
        val restarted = PlayFiViewModel(app)
        assertEquals(BuiltInPresets.MOVIE_ID, restarted.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.selectedPresetId)

        // Opening AudioFX from Audio tab never exposes Movie even if VIDEO was last persisted
        restarted.selectTab(com.example.model.PlayFiTab.AUDIO_PLAYER)
        restarted.setAudioFxScreenVisible(true)
        assertEquals(AudioFxDestination.AUDIO, restarted.uiState.value.activeAudioFxDestination)
        assertFalse(restarted.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MOVIE_ID })
        restarted.setAudioFxScreenVisible(false)

        // Opening AudioFX from Videos tab restores Movie immediately
        restarted.selectTab(com.example.model.PlayFiTab.VIDEOS)
        restarted.setAudioFxScreenVisible(true)
        assertEquals(AudioFxDestination.VIDEO, restarted.uiState.value.activeAudioFxDestination)
        assertEquals(BuiltInPresets.MOVIE_ID, restarted.uiState.value.audioFxConfig.selectedPresetId)
        assertTrue(restarted.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MOVIE_ID })
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenAutoScrollsSelectedMoviePresetIntoView() {
        val vm = PlayFiViewModel(app)
        vm.selectTab(com.example.model.PlayFiTab.VIDEOS)
        vm.setAudioFxScreenVisible(true)
        vm.selectPreset(BuiltInPresets.moviePreset)

        composeRule.setContent {
            PlayFiTheme {
                AudioFxScreen(
                    config = vm.uiState.value.audioFxConfig,
                    presets = vm.uiState.value.visiblePresets,
                    activeElement = AudioFxElement.REVERB,
                    activeDestination = AudioFxDestination.VIDEO,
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

        // Movie must already be scrolled into view with its Video icon visible
        composeRule.onNodeWithTag("preset_movie").assertIsDisplayed()
        composeRule.onNodeWithTag("preset_movie_video_icon", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("preset_movie_audio_icon", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("reverb_toggle_switch").assertIsOff()
    }
}
