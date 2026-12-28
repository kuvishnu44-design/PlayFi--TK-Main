package com.example

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxRepository
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioFxSavedPresetActionsTest {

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

    @Test
    fun updateCustomPresetOverwritesEqValuesPreservesIdNameAndPersists() {
        val vm = createVm()
        vm.updateEqGain(3f)
        vm.updateEqBand(0, 8f)
        vm.updateEqBand(5, -2f)
        vm.saveCustomPreset("Night Drive")

        val saved = vm.uiState.value.customPresets.single()
        assertEquals("Night Drive", saved.name)
        assertEquals(3f, saved.gainDb, 0.01f)
        assertEquals(8f, saved.bandsDb[0], 0.01f)
        assertEquals(-2f, saved.bandsDb[5], 0.01f)

        // Tweak live EQ (selection flips to "custom") and update the saved preset in place
        vm.updateEqGain(6f)
        vm.updateEqBand(0, 12f)
        vm.updateEqBand(5, 4f)
        assertEquals("custom", vm.uiState.value.audioFxConfig.selectedPresetId)

        vm.updateCustomPreset(saved.id)

        val updated = vm.uiState.value.customPresets.single()
        assertEquals(saved.id, updated.id)
        assertEquals("Night Drive", updated.name)
        assertEquals(6f, updated.gainDb, 0.01f)
        assertEquals(12f, updated.bandsDb[0], 0.01f)
        assertEquals(4f, updated.bandsDb[5], 0.01f)
        assertEquals(saved.id, vm.uiState.value.audioFxConfig.selectedPresetId)
        assertEquals("Updated preset \"Night Drive\"", vm.uiState.value.statusMessage)

        // Reload from repository to verify persistence
        val reloaded = AudioFxRepository(app).loadCustomPresets().single()
        assertEquals(updated, reloaded)
    }

    @Test
    fun renameCustomPresetPreservesIdValuesSelectionAndOrder() {
        val vm = createVm()
        vm.updateEqGain(2f)
        vm.updateEqBand(1, 5f)
        vm.saveCustomPreset("First Mix")
        val firstId = vm.uiState.value.customPresets[0].id

        vm.updateEqGain(-1f)
        vm.updateEqBand(2, 7f)
        vm.saveCustomPreset("Second Mix")
        val secondId = vm.uiState.value.customPresets[1].id

        vm.selectPreset(vm.uiState.value.customPresets[0])
        assertTrue(vm.renameCustomPreset(firstId, "  Warm Studio  "))

        val list = vm.uiState.value.customPresets
        assertEquals(2, list.size)
        assertEquals(firstId, list[0].id)
        assertEquals("Warm Studio", list[0].name)
        assertEquals(2f, list[0].gainDb, 0.01f)
        assertEquals(5f, list[0].bandsDb[1], 0.01f)
        assertEquals(secondId, list[1].id)
        assertEquals(firstId, vm.uiState.value.audioFxConfig.selectedPresetId)
        assertEquals("Renamed preset to \"Warm Studio\"", vm.uiState.value.statusMessage)

        val reloaded = AudioFxRepository(app).loadCustomPresets()
        assertEquals("Warm Studio", reloaded[0].name)
        assertEquals(firstId, reloaded[0].id)

        // Creating a new preset with the old name must NOT overwrite the renamed preset
        vm.saveCustomPreset("First Mix")
        val afterNew = vm.uiState.value.customPresets
        assertEquals(3, afterNew.size)
        assertEquals("Warm Studio", afterNew[0].name)
        assertEquals("First Mix", afterNew[2].name)
        assertNotEquals(afterNew[0].id, afterNew[2].id)
    }

    @Test
    fun renameRejectsBlankAndCaseInsensitiveDuplicateNames() {
        val vm = createVm()
        vm.saveCustomPreset("Vocal Glow")
        vm.saveCustomPreset("Deep Punch")
        val target = vm.uiState.value.customPresets[0]

        assertFalse(vm.renameCustomPreset(target.id, "   "))
        assertFalse(vm.renameCustomPreset(target.id, "deep punch"))
        assertFalse(vm.renameCustomPreset(target.id, "normal + reverb"))
        assertEquals("Vocal Glow", vm.uiState.value.customPresets[0].name)

        // Renaming to the exact same name is a clean no-op
        assertTrue(vm.renameCustomPreset(target.id, "Vocal Glow"))
        assertEquals("Vocal Glow", vm.uiState.value.customPresets[0].name)
    }

    @Test
    fun monoSubToggleUpdatesStateAndPersistsAcrossDestinations() {
        val vm = createVm()
        assertFalse(vm.uiState.value.audioFxConfig.sub.monoSubEnabled)

        vm.toggleMonoSubEnabled()
        assertTrue(vm.uiState.value.audioFxConfig.sub.monoSubEnabled)
        vm.flushPendingAudioFxSave()

        val reloaded = AudioFxRepository(app).loadConfig(com.example.audio.AudioFxDestination.AUDIO)
        assertTrue(reloaded.sub.monoSubEnabled)

        vm.toggleMonoSubEnabled()
        assertFalse(vm.uiState.value.audioFxConfig.sub.monoSubEnabled)
        vm.flushPendingAudioFxSave()
        assertFalse(AudioFxRepository(app).loadConfig(com.example.audio.AudioFxDestination.AUDIO).sub.monoSubEnabled)
    }

    @Test
    fun saveAudioFxPresetPersistsToSelectedAudioVideoAndSpeakerDestinations() {
        val vm = createVm()
        vm.toggleSubEnabled()
        vm.updateSubVolume(14f)
        vm.updateEqBand(1, 5f)

        // Save with custom preset name to both AUDIO and VIDEO only (leaving SPEAKER independent)
        val speakerBefore = AudioFxRepository(app).loadConfig(com.example.audio.AudioFxDestination.SPEAKER)
        vm.saveAudioFxPreset(
            rawName = "Cinema Mix",
            destinations = setOf(
                com.example.audio.AudioFxDestination.AUDIO,
                com.example.audio.AudioFxDestination.VIDEO,
            ),
        )

        val repo = AudioFxRepository(app)
        val savedAudio = repo.loadConfig(com.example.audio.AudioFxDestination.AUDIO)
        val savedVideo = repo.loadConfig(com.example.audio.AudioFxDestination.VIDEO)
        val savedSpeaker = repo.loadConfig(com.example.audio.AudioFxDestination.SPEAKER)

        assertTrue(savedAudio.sub.enabled)
        assertEquals(14f, savedAudio.sub.volumeDb, 0.01f)
        assertTrue(savedVideo.sub.enabled)
        assertEquals(14f, savedVideo.sub.volumeDb, 0.01f)
        assertEquals(5f, savedVideo.equalizer.bandsDb[1], 0.01f)
        assertEquals(speakerBefore, savedSpeaker)
        assertEquals(1, vm.uiState.value.customPresets.size)
        assertEquals("Cinema Mix", vm.uiState.value.customPresets[0].name)

        // Save AudioFX without a preset name to SPEAKER
        vm.saveAudioFxPreset(
            rawName = "",
            destinations = setOf(com.example.audio.AudioFxDestination.SPEAKER),
        )
        val updatedSpeaker = repo.loadConfig(com.example.audio.AudioFxDestination.SPEAKER)
        assertTrue(updatedSpeaker.sub.enabled)
        assertEquals(14f, updatedSpeaker.sub.volumeDb, 0.01f)
    }
}
