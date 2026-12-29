package com.example

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AdjustPosition
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxRepository
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.EqualizerState
import com.example.audio.PlayFiReverbAlgorithm
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioFxPersistenceAcrossTrackChangesTest {

    private lateinit var app: Application
    private val viewModelStores = mutableListOf<ViewModelStore>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @After
    fun tearDown() {
        viewModelStores.forEach { it.clear() }
        viewModelStores.clear()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    private fun createVm(): PlayFiViewModel {
        val store = ViewModelStore()
        viewModelStores.add(store)
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                return PlayFiViewModel(app) as T
            }
        }
        return ViewModelProvider(store, factory)[PlayFiViewModel::class.java]
    }

    private fun testAudios(count: Int = 4, folder: String = "Folder A"): List<MediaItem> =
        (1..count).map { idx ->
            MediaItem(
                id = "fx_aud_${folder}_$idx",
                title = "$folder Track $idx",
                date = "2026-01-01",
                fileSize = "5 MB",
                sizeBytesMb = 5f,
                format = "FLAC",
                duration = "03:00",
                durationSeconds = 180,
                type = MediaType.AUDIO,
                thumbnailRes = R.drawable.ic_playfi_mark,
                folder = folder,
                artistOrChannel = "$folder Artist $idx",
            )
        }

    private fun testVideos(count: Int = 3): List<MediaItem> =
        (1..count).map { idx ->
            MediaItem(
                id = "fx_vid_$idx",
                title = "Video $idx",
                date = "2026-01-01",
                fileSize = "25 MB",
                sizeBytesMb = 25f,
                format = "MP4",
                duration = "05:00",
                durationSeconds = 300,
                type = MediaType.VIDEO,
                thumbnailRes = R.drawable.ic_playfi_mark,
                folder = "Videos",
                artistOrChannel = "Channel $idx",
            )
        }

    @Test
    fun selectedPresetRemainsActiveAcrossNextPreviousAutoAdvancePlaylistAndFolderPlayback() {
        val folderA = testAudios(3, "AlbumA")
        val folderB = testAudios(2, "AlbumB")
        val allTracks = folderA + folderB
        val vm = createVm()
        vm.setMediaItemsForTesting(allTracks)

        // Customize + save a preset and start Folder A playback
        vm.updateEqGain(-15f)
        vm.updateEqBand(0, 15f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(12f)
        vm.toggleReverbEnabled()
        vm.updateReverbVolume(69f)
        vm.saveAudioFxPreset("Deep Sub Reverb Custom", setOf(AudioFxDestination.AUDIO), saveAsDefault = false)
        val expectedCfg = vm.uiState.value.audioFxConfig
        assertEquals(vm.uiState.value.customPresets.single().id, expectedCfg.selectedPresetId)

        vm.openMediaWithQueue(folderA[0], folderA.map { it.id })
        assertEquals(expectedCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(expectedCfg, vm.uiState.value.audioFxConfig)

        // Next
        vm.nextTrack()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(folderA[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(expectedCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(expectedCfg, vm.uiState.value.audioFxConfig)

        // Previous (switches playback direction to reverse)
        vm.previousTrack()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(folderA[0].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(expectedCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(expectedCfg, vm.uiState.value.audioFxConfig)

        // Automatic track completion continues in active reverse direction (1 -> 3)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(folderA[2].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(expectedCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(expectedCfg, vm.uiState.value.audioFxConfig)

        // Next switches back to forward direction (3 -> 1), then auto-advance (1 -> 2)
        vm.nextTrack()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(folderA[0].id, PlayFiPlaybackController.state.value.currentAudioId)
        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(folderA[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(expectedCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(expectedCfg, vm.uiState.value.audioFxConfig)

        // Switch to Folder B / playlist queue
        vm.openMediaWithQueue(folderB[0], folderB.map { it.id })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(folderB[0].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(expectedCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(expectedCfg, vm.uiState.value.audioFxConfig)

        // Complete Folder B track 1 -> Folder B track 2
        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(folderB[1].id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(expectedCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(expectedCfg, vm.uiState.value.audioFxConfig)
    }

    @Test
    fun customizedEqSubReverbTrebleChannelAndAdjustPersistAcrossTrackTransitionsAndDeviceCallbacks() {
        val tracks = testAudios(3, "Custom")
        val vm = createVm()
        vm.setMediaItemsForTesting(tracks)
        vm.openMediaWithQueue(tracks[0], tracks.map { it.id })

        // Start from Flat, then customize EVERY DSP control
        vm.selectPreset(BuiltInPresets.flatPreset)
        vm.updateEqGain(-4f)
        vm.updateEqBand(0, 11f)
        vm.updateEqBand(1, 3f)
        vm.updateEqBand(2, -2f)
        vm.updateEqBand(9, 8f)
        vm.toggleSubEnabled() // on
        vm.updateSubVolume(14f)
        vm.updateSub32Hz(7f)
        vm.updateSub42Hz(5f)
        vm.updateSub52Hz(3f)
        vm.toggleMonoSubEnabled()
        vm.toggleReverbEnabled()
        vm.selectReverbAlgorithm(PlayFiReverbAlgorithm.VELVET_BLOOM.id)
        vm.updateReverbVolume(45f)
        vm.updateReverbDistance(62f)
        vm.updateReverbSpread(78f)
        vm.toggleTrebleEnabled()
        vm.updateTrebleGain(6f)
        vm.selectChannelMode(ChannelMode.MONO)
        vm.selectAdjustPosition(AdjustPosition.LEFT)

        val customized = vm.uiState.value.audioFxConfig
        assertEquals("custom", customized.selectedPresetId)
        assertEquals(customized, PlayFiPlaybackController.audioFxConfig.value)

        // Immediately simulate transient empty-output AudioDeviceCallback BEFORE debounce save fires
        PlayFiPlaybackController.setHeadphonesConnectedInternal(connected = false, inbuiltSpeakerActive = false)
        assertEquals(customized, PlayFiPlaybackController.audioFxConfig.value)

        // Immediately advance through Next, Auto-Complete, and Previous BEFORE debounce completes
        vm.nextTrack()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(customized, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(customized, vm.uiState.value.audioFxConfig)

        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(customized, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(customized, vm.uiState.value.audioFxConfig)

        vm.previousTrack()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(customized, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(customized, vm.uiState.value.audioFxConfig)

        // Simulate app pause / restart
        vm.onAppPaused()
        val restarted = createVm()
        assertEquals(customized, restarted.uiState.value.audioFxConfig)
        assertEquals(customized, PlayFiPlaybackController.audioFxConfig.value)
    }

    @Test
    fun deviceRouteSwitchUsesLiveInMemoryConfigInsteadOfStaleDiskPreferences() {
        val tracks = testAudios(2, "Routing")
        val vm = createVm()
        vm.setMediaItemsForTesting(tracks)

        // Establish headphones connected -> AUDIO active
        PlayFiPlaybackController.setHeadphonesConnectedInternal(connected = true, inbuiltSpeakerActive = false)
        vm.openMediaWithQueue(tracks[0], tracks.map { it.id })

        // Edit AUDIO EQ/Sub WITHOUT flushing disk prefs yet (inside 250ms debounce window)
        vm.updateEqGain(-7f)
        vm.updateEqBand(0, 12f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(10f)
        val liveAudioCfg = vm.uiState.value.audioFxConfig

        // Unplug headphones -> switch to SPEAKER -> unified live config remains active without reverting
        PlayFiPlaybackController.setHeadphonesConnectedInternal(connected = false, inbuiltSpeakerActive = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, PlayFiPlaybackController.activeOutputRoute.value)
        assertEquals(liveAudioCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(liveAudioCfg, vm.uiState.value.audioFxConfig)

        // Reconnect headphones -> MUST keep the exact live edit, NOT stale Flat from disk
        PlayFiPlaybackController.setHeadphonesConnectedInternal(connected = true, inbuiltSpeakerActive = false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioOutputRoute.WIRED_OR_USB, PlayFiPlaybackController.activeOutputRoute.value)
        assertEquals(liveAudioCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(liveAudioCfg, vm.uiState.value.audioFxConfig)
    }

    @Test
    fun deviceRouteCallbackWhileEditingVideoDoesNotOverwriteVideoConfig() {
        val videos = testVideos(2)
        val vm = createVm()
        vm.setMediaItemsForTesting(videos)
        vm.switchDestination(AudioFxDestination.VIDEO)
        vm.toggleReverbEnabled()
        vm.updateReverbVolume(25f)
        vm.updateEqBand(1, 9f)
        val videoCfg = vm.uiState.value.audioFxConfig

        // Toggle speaker/headphones while on VIDEO destination with no overlay active
        PlayFiPlaybackController.setHeadphonesConnectedInternal(connected = false, inbuiltSpeakerActive = true)
        shadowOf(Looper.getMainLooper()).idle()
        PlayFiPlaybackController.setHeadphonesConnectedInternal(connected = true, inbuiltSpeakerActive = false)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(videoCfg, PlayFiPlaybackController.audioFxConfig.value)
        assertEquals(videoCfg, vm.uiState.value.audioFxConfig)

        // Switching across consecutive videos preserves VIDEO config
        vm.openMedia(videos[0])
        assertEquals(videoCfg, PlayFiPlaybackController.audioFxConfig.value)
        vm.nextVideo()
        assertEquals(videoCfg, PlayFiPlaybackController.audioFxConfig.value)
        vm.previousVideo(forcePrevious = true)
        assertEquals(videoCfg, PlayFiPlaybackController.audioFxConfig.value)
    }

    @Test
    fun savingSecondDefaultCompletelyReplacesFirstDefaultWithoutMixingAndPreservesFirstPreset() {
        val vm = createVm()

        // Configure and save Preset A as default for AUDIO
        vm.updateEqGain(-8f)
        vm.updateEqBand(0, 14f)
        vm.updateEqBand(1, 8f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(15f)
        vm.updateSub32Hz(10f)
        vm.toggleReverbEnabled()
        vm.updateReverbVolume(55f)
        vm.toggleTrebleEnabled()
        vm.updateTrebleGain(4f)
        vm.selectChannelMode(ChannelMode.MONO)
        vm.saveAudioFxPreset("Preset A", setOf(AudioFxDestination.AUDIO), saveAsDefault = true)
        val presetAId = vm.uiState.value.customPresets.single { it.name == "Preset A" }.id

        // Configure completely different Preset B (Sub OFF, Reverb OFF, Treble OFF, Stereo, different EQ)
        // and save as default for AUDIO
        vm.selectPreset(BuiltInPresets.flatPreset)
        vm.updateEqGain(3f)
        vm.updateEqBand(4, -5f)
        vm.updateEqBand(8, 7f)
        vm.selectChannelMode(ChannelMode.STEREO)
        vm.saveAudioFxPreset("Preset B", setOf(AudioFxDestination.AUDIO), saveAsDefault = true)
        val presetBId = vm.uiState.value.customPresets.single { it.name == "Preset B" }.id
        val presetBSnapshot = vm.uiState.value.audioFxConfig
        assertEquals(presetBId, presetBSnapshot.selectedPresetId)

        // Verify repository holds ONLY Preset B as active default (no mixing from Preset A)
        val repo = AudioFxRepository(app)
        val defaultAudio = repo.loadDefaultConfig(AudioFxDestination.AUDIO)
        assertEquals(presetBSnapshot, defaultAudio)
        assertEquals(presetBId, defaultAudio.selectedPresetId)
        assertEquals(3f, defaultAudio.equalizer.gainDb, 0.001f)
        assertEquals(0f, defaultAudio.equalizer.bandsDb[0], 0.001f)
        assertEquals(-5f, defaultAudio.equalizer.bandsDb[4], 0.001f)
        assertEquals(7f, defaultAudio.equalizer.bandsDb[8], 0.001f)
        assertFalse(defaultAudio.sub.enabled)
        assertEquals(0f, defaultAudio.sub.volumeDb, 0.001f)
        assertFalse(defaultAudio.reverb.enabled)
        assertFalse(defaultAudio.treble.enabled)
        assertEquals(ChannelMode.STEREO, defaultAudio.channel.mode)

        // Preset A remains selectable in customPresets without being treated as active default
        val savedNames = vm.uiState.value.customPresets.map { it.name }
        assertEquals(listOf("Preset A", "Preset B"), savedNames)
        assertNotEquals(presetAId, defaultAudio.selectedPresetId)

        // Mutate live config, reset -> restores EXACTLY Preset B snapshot
        vm.updateEqGain(-12f)
        vm.toggleSubEnabled()
        vm.updateSubVolume(12f)
        vm.resetActiveAudioFx()
        assertEquals(presetBSnapshot, vm.uiState.value.audioFxConfig)
        assertEquals(presetBSnapshot, PlayFiPlaybackController.audioFxConfig.value)

        // Restart app -> still loads Preset B cleanly
        val restarted = createVm()
        assertEquals(presetBSnapshot, restarted.uiState.value.audioFxConfig)
        assertEquals(listOf("Preset A", "Preset B"), restarted.uiState.value.customPresets.map { it.name })
    }

    @Test
    fun partialSavedConfigNeverMixesFieldsFromCustomDefault() {
        val repo = AudioFxRepository(app)
        val customDefault = AudioFxConfig(
            selectedPresetId = "custom_default_a",
            equalizer = EqualizerState(enabled = true, gainDb = -10f, bandsDb = List(10) { 9f }),
            reverb = ReverbState(enabled = true, volumePercent = 80f, distancePercent = 70f, spreadPercent = 90f),
            sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 12f, gain42HzDb = 10f, gain52HzDb = 8f, monoSubEnabled = true),
            treble = TrebleState(enabled = true, gainDb = 9f),
        )
        repo.saveDefaultConfig(AudioFxDestination.AUDIO, customDefault)

        // Store a partial JSON config missing sub/treble/reverb
        val partialJson = JSONObject().apply {
            put("masterEnabled", true)
            put("selectedPresetId", "custom_partial")
            put(
                "equalizer",
                JSONObject().apply {
                    put("enabled", true)
                    put("gainDb", 2.0)
                    put("bands", org.json.JSONArray(List(10) { 0.0 }))
                },
            )
        }
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE)
            .edit()
            .putString("config_dest_audio", partialJson.toString())
            .commit()

        val loaded = repo.loadConfig(AudioFxDestination.AUDIO)
        assertEquals("custom_partial", loaded.selectedPresetId)
        assertEquals(2f, loaded.equalizer.gainDb, 0.001f)
        // Missing modules must fall back to factory defaults, NEVER bleed from customDefault!
        assertFalse(loaded.sub.enabled)
        assertEquals(0f, loaded.sub.volumeDb, 0.001f)
        assertFalse(loaded.reverb.enabled)
        assertFalse(loaded.treble.enabled)
    }

    @Test
    fun saveCustomPresetAndUpdateCustomPresetImmediatelySyncPlaybackController() {
        val vm = createVm()
        vm.updateEqGain(4f)
        vm.updateEqBand(2, 6f)
        vm.saveCustomPreset("Studio Reference")
        val savedId = vm.uiState.value.customPresets.single().id

        assertEquals(savedId, vm.uiState.value.audioFxConfig.selectedPresetId)
        assertEquals(savedId, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(4f, PlayFiPlaybackController.audioFxConfig.value.equalizer.gainDb, 0.001f)

        vm.updateEqGain(-3f)
        vm.updateEqBand(2, -4f)
        assertEquals("custom", PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        vm.updateCustomPreset(savedId)
        assertEquals(savedId, vm.uiState.value.audioFxConfig.selectedPresetId)
        assertEquals(savedId, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
        assertEquals(-3f, PlayFiPlaybackController.audioFxConfig.value.equalizer.gainDb, 0.001f)
        assertEquals(-4f, PlayFiPlaybackController.audioFxConfig.value.equalizer.bandsDb[2], 0.001f)
    }

    @Test
    fun audioAndVideoDestinationsMaintainIndependentConfigsAndDefaultsAcrossSwitching() {
        val tracks = testAudios(2, "Mix")
        val videos = testVideos(2)
        val vm = createVm()
        vm.setMediaItemsForTesting(tracks + videos)

        // Customize & save Audio default
        vm.toggleSubEnabled()
        vm.updateSubVolume(12f)
        vm.updateEqBand(0, 12f)
        vm.saveAudioFxPreset("Audio Fav", setOf(AudioFxDestination.AUDIO), saveAsDefault = true)
        val audioCfg = vm.uiState.value.audioFxConfig

        // Switch to Video, customize & save Video default (unified live config applies to both)
        vm.openMedia(videos[0])
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        vm.toggleTrebleEnabled()
        vm.updateTrebleGain(8f)
        vm.saveAudioFxPreset("Video Fav", setOf(AudioFxDestination.VIDEO), saveAsDefault = true)
        val videoCfg = vm.uiState.value.audioFxConfig

        assertNotEquals(audioCfg, videoCfg)

        // Return to Audio -> unified live config stays active seamlessly
        vm.openMedia(tracks[0])
        assertEquals(AudioFxDestination.AUDIO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(videoCfg, vm.uiState.value.audioFxConfig)
        assertEquals(videoCfg, PlayFiPlaybackController.audioFxConfig.value)

        // Return to Video -> exact same unified config remains active
        vm.openMedia(videos[1])
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(videoCfg, vm.uiState.value.audioFxConfig)
        assertEquals(videoCfg, PlayFiPlaybackController.audioFxConfig.value)

        // Restart preserves unified active config and saved per-destination defaults
        val restarted = createVm()
        assertEquals(videoCfg, restarted.uiState.value.destinationConfigs[AudioFxDestination.VIDEO])
        assertEquals(videoCfg, restarted.uiState.value.destinationConfigs[AudioFxDestination.AUDIO])
        val repo = AudioFxRepository(app)
        assertEquals(audioCfg, repo.loadDefaultConfig(AudioFxDestination.AUDIO))
        assertEquals(videoCfg, repo.loadDefaultConfig(AudioFxDestination.VIDEO))
    }
}
