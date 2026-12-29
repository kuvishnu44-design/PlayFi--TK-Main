package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AdjustPosition
import com.example.model.SampleMediaCatalog
import com.example.model.VideoColorAdjustState
import com.example.ui.PlayFiViewModel
import com.example.ui.components.buildVideoColorFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoPlayerIntegrationTest {

    @Test
    fun colorAdjustmentFilterAppliesEachSettingIndependently() {
        assertNull(buildVideoColorFilter(VideoColorAdjustState()))

        assertNotNull(buildVideoColorFilter(VideoColorAdjustState(brightnessEnabled = true, brightness = 40f)))
        assertNotNull(buildVideoColorFilter(VideoColorAdjustState(saturationEnabled = true, saturation = 150f)))
        assertNotNull(buildVideoColorFilter(VideoColorAdjustState(contrastEnabled = true, contrast = 135f)))
        assertNotNull(buildVideoColorFilter(VideoColorAdjustState(vibranceEnabled = true, vibrance = 60f)))
        assertNotNull(buildVideoColorFilter(VideoColorAdjustState(smoothEnabled = true, smooth = 50f)))

        // Disabled toggles must not affect output even when slider values are non-default
        assertNull(
            buildVideoColorFilter(
                VideoColorAdjustState(
                    brightnessEnabled = false,
                    brightness = 80f,
                    saturationEnabled = false,
                    saturation = 180f,
                    contrastEnabled = false,
                    contrast = 160f,
                    vibranceEnabled = false,
                    vibrance = 90f,
                    smoothEnabled = false,
                    smooth = 70f,
                ),
            ),
        )
    }

    @Test
    fun videoPlayerSwitchesAudioFxToVideoWithoutOverwritingAudio() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = PlayFiViewModel(app)

        val initialAudioCfg = vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]
        val video = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        // Open video -> active AudioFX destination switches to VIDEO
        vm.openMedia(video)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)

        // Mutate Video AudioFX (including Adjust L/C/R)
        vm.selectAdjustPosition(AdjustPosition.LEFT)
        vm.toggleMasterAudioFx()
        assertEquals(AdjustPosition.LEFT, vm.uiState.value.audioFxConfig.adjust.position)
        assertNotEquals(initialAudioCfg?.adjust?.position, vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO]?.adjust?.position)

        // Audio destination mirrors unified live AudioFX state
        assertEquals(vm.uiState.value.destinationConfigs[AudioFxDestination.VIDEO], vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO])

        // Closing video keeps unified AudioFX state active cleanly
        vm.closeVideoOverlay()
        assertEquals(AudioFxDestination.AUDIO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(AdjustPosition.LEFT, vm.uiState.value.audioFxConfig.adjust.position)
        assertTrue(vm.uiState.value.activeVideo == null)
    }
}
