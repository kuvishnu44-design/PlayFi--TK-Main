package com.example

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxPlaybackCategory
import com.example.audio.AudioFxRepository
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.PlayFiReverbAlgorithm
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MonoSpeakerReverbPresetTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @After
    fun tearDown() {
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @Test
    fun monoSpeakerReverbMatchesExactSettingsAndPreservesOriginalMonoSpeaker() {
        val list = BuiltInPresets.list
        assertEquals(19, list.size)

        val preset = BuiltInPresets.monoSpeakerReverbPreset
        val base = BuiltInPresets.monoSpeakerPreset

        assertNotSame(base, preset)
        assertEquals("mono_speaker_reverb", preset.id)
        assertEquals("Mono Speaker Reverb", preset.name)
        assertEquals(preset.id, list[18].id)
        assertEquals(preset.name, list[18].name)

        // Destination: Inbuilt Speaker only
        assertFalse(preset.isCustom)
        assertFalse(preset.audioOnly)
        assertFalse(preset.videoOnly)
        assertTrue(preset.speakerOnly)
        assertFalse(preset.supportsAudio)
        assertFalse(preset.supportsVideo)
        assertTrue(preset.supportsSpeaker)
        assertEquals(setOf(AudioFxDestination.SPEAKER), preset.compatibleDestinations)
        assertEquals(AudioFxPlaybackCategory.INBUILT_SPEAKER, preset.playbackCategory)
        assertTrue(preset.isSpeakerPreset)

        // Equalizer exact values
        assertEquals(0f, preset.gainDb, 0.001f)
        assertEquals(
            listOf(8f, 5f, 2f, 2f, 1f, 1f, 1f, 1f, 4f, 7f),
            preset.bandsDb,
        )

        // Reverb exact values
        val reverb = preset.reverb!!
        assertTrue(reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, reverb.algorithmId)
        assertEquals(56f, reverb.volumePercent, 0.001f)
        assertEquals(10f, reverb.distancePercent, 0.001f)
        assertEquals(85f, reverb.spreadPercent, 0.001f)

        // Copied Sub Bass, Treble, and Channel unchanged from Mono Speaker
        assertEquals(base.sub, preset.sub)
        assertEquals(base.treble, preset.treble)
        assertEquals(base.channel, preset.channel)
        assertEquals(ChannelMode.MONO, preset.channel!!.mode)
        assertTrue(preset.channel!!.enabled)
        assertNull(preset.adjust)

        // Original Mono Speaker untouched
        assertEquals("mono_speaker", base.id)
        assertEquals("Mono Speaker", base.name)
        assertFalse(base.reverb!!.enabled)
        assertEquals(0f, base.reverb!!.volumePercent, 0.001f)
    }

    @Test
    fun monoSpeakerReverbAppliesOnlyOnInbuiltSpeakerAndPersistsAcrossReload() {
        val speakerList = BuiltInPresets.presetsFor(AudioFxDestination.SPEAKER)
        val audioList = BuiltInPresets.presetsFor(AudioFxDestination.AUDIO)
        val videoList = BuiltInPresets.presetsFor(AudioFxDestination.VIDEO)
        assertTrue(speakerList.any { it.id == BuiltInPresets.MONO_SPEAKER_REVERB_ID })
        assertTrue(speakerList.any { it.id == BuiltInPresets.MONO_SPEAKER_ID })
        assertFalse(audioList.any { it.id == BuiltInPresets.MONO_SPEAKER_REVERB_ID })
        assertFalse(videoList.any { it.id == BuiltInPresets.MONO_SPEAKER_REVERB_ID })

        val vm = PlayFiViewModel(app)

        // Rejected on wired/USB audio
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        shadowOf(Looper.getMainLooper()).idle()
        vm.switchDestination(AudioFxDestination.AUDIO)
        assertFalse(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MONO_SPEAKER_REVERB_ID })
        vm.selectPreset(BuiltInPresets.monoSpeakerReverbPreset)
        assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]?.selectedPresetId)

        // Applied on inbuilt speaker
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.INBUILT_SPEAKER)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AudioFxDestination.SPEAKER, vm.uiState.value.activeAudioFxDestination)
        assertTrue(vm.uiState.value.visiblePresets.any { it.id == BuiltInPresets.MONO_SPEAKER_REVERB_ID })
        vm.selectPreset(BuiltInPresets.monoSpeakerReverbPreset)

        val live = PlayFiPlaybackController.audioFxConfig.value
        assertEquals(BuiltInPresets.MONO_SPEAKER_REVERB_ID, live.selectedPresetId)
        assertEquals(0f, live.equalizer.gainDb, 0.001f)
        assertEquals(listOf(8f, 5f, 2f, 2f, 1f, 1f, 1f, 1f, 4f, 7f), live.equalizer.bandsDb)
        assertTrue(live.reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, live.reverb.algorithmId)
        assertEquals(56f, live.reverb.volumePercent, 0.001f)
        assertEquals(10f, live.reverb.distancePercent, 0.001f)
        assertEquals(85f, live.reverb.spreadPercent, 0.001f)
        assertFalse(live.sub.enabled)
        assertFalse(live.treble.enabled)
        assertTrue(live.channel.enabled)
        assertEquals(ChannelMode.MONO, live.channel.mode)

        // Repository rejects MONO_SPEAKER_REVERB_ID on Audio/Video, restores on Speaker
        val repo = AudioFxRepository(app)
        repo.saveConfig(AudioFxDestination.AUDIO, live)
        repo.saveConfig(AudioFxDestination.VIDEO, live)
        assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(AudioFxDestination.AUDIO).selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(AudioFxDestination.VIDEO).selectedPresetId)

        val persisted = repo.loadConfig(AudioFxDestination.SPEAKER)
        assertEquals(BuiltInPresets.MONO_SPEAKER_REVERB_ID, persisted.selectedPresetId)
        assertEquals(56f, persisted.reverb.volumePercent, 0.001f)
        assertEquals(10f, persisted.reverb.distancePercent, 0.001f)
        assertEquals(85f, persisted.reverb.spreadPercent, 0.001f)
    }
}
