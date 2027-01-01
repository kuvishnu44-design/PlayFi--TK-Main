package com.example

import android.app.Application
import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxRepository
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.PlayFiDspProcessor
import com.example.model.MediaType
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import com.example.ui.components.PlayFiVideoGlRenderer
import com.example.ui.components.PlayFiVideoGlTextureView
import com.example.ui.components.shouldIgnoreStalePreviewSeekComplete
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoStuckingAndFlatRouteTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @Test
    fun stalePreviewSeekCompleteIsIgnoredWhileTrueSeekCompletionAdvancesBarrier() {
        // User scrubbed from 12s (previewMs) and released at 48s (targetMs).
        // A late keyframe callback arrives near 12s while the final 48s seek is still in flight.
        assertTrue(
            shouldIgnoreStalePreviewSeekComplete(
                previewMs = 12_000L,
                previewAgeMs = 180L,
                targetMs = 48_000L,
                actualMs = 11_920L,
            ),
        )

        // True completion near 48s must NOT be ignored.
        assertFalse(
            shouldIgnoreStalePreviewSeekComplete(
                previewMs = 12_000L,
                previewAgeMs = 220L,
                targetMs = 48_000L,
                actualMs = 47_600L,
            ),
        )

        // Expired preview (> 1000ms) or close preview-to-target (<= 2000ms) never blocks completion.
        assertFalse(
            shouldIgnoreStalePreviewSeekComplete(
                previewMs = 12_000L,
                previewAgeMs = 1_500L,
                targetMs = 48_000L,
                actualMs = 12_000L,
            ),
        )
        assertFalse(
            shouldIgnoreStalePreviewSeekComplete(
                previewMs = 47_000L,
                previewAgeMs = 100L,
                targetMs = 48_000L,
                actualMs = 47_000L,
            ),
        )
        assertFalse(
            shouldIgnoreStalePreviewSeekComplete(
                previewMs = -1L,
                previewAgeMs = 50L,
                targetMs = 48_000L,
                actualMs = 12_000L,
            ),
        )
    }

    @Test
    fun glTextureViewSynchronouslyNotifiesSurfaceDestroyedBeforeReturningTrue() {
        val destroyedSurfaces = mutableListOf<Surface>()
        val view = PlayFiVideoGlTextureView(
            context = app,
            onSurfaceReady = {},
            onSurfaceDestroyed = { destroyedSurfaces += it },
        )
        val rendererField = PlayFiVideoGlTextureView::class.java.getDeclaredField("renderer")
        rendererField.isAccessible = true
        val renderer = rendererField.get(view) as PlayFiVideoGlRenderer

        val outputTexture = SurfaceTexture(1)
        val surface = Surface(outputTexture)
        val videoSurfaceField = PlayFiVideoGlRenderer::class.java.getDeclaredField("videoSurface")
        videoSurfaceField.isAccessible = true
        videoSurfaceField.set(renderer, surface)

        try {
            val allowFree = view.onSurfaceTextureDestroyed(outputTexture)
            assertTrue(allowFree)
            // Must already be detached and delivered synchronously (no async post waiting after true)
            assertEquals(1, destroyedSurfaces.size)
            assertSame(surface, destroyedSurfaces.single())

            // Idempotent subsequent detach notifies zero additional times
            val secondDetach = renderer.detachFromWindowBegin()
            assertEquals(null, secondDetach)
            assertEquals(1, destroyedSurfaces.size)
        } finally {
            runCatching { surface.release() }
            runCatching { outputTexture.release() }
        }
    }

    @Test
    fun saveFlatPresetAcrossAudioVideoAndSpeakerAvoidsDuplicateAndSupportsPerDestinationDefault() {
        val vm = PlayFiViewModel(app)
        val repo = AudioFxRepository(app)

        // Move away from Flat then manually return to 0 across all controls, or select Flat directly
        vm.updateEqGain(5f)
        // Attempting to save "Flat" while parameters are boosted must be rejected cleanly
        vm.saveAudioFxPreset(
            rawName = "Flat",
            destinations = setOf(
                AudioFxDestination.AUDIO,
                AudioFxDestination.VIDEO,
                AudioFxDestination.SPEAKER,
            ),
            saveAsDefault = false,
        )
        assertEquals("Preset \"Flat\" already exists", vm.uiState.value.statusMessage)
        assertTrue(vm.uiState.value.customPresets.none { it.id == "custom_flat" })

        // Reset/select Flat cleanly, then save Flat for Audio, Video, and Inbuilt Speaker
        vm.selectPreset(BuiltInPresets.flatPreset)
        vm.saveAudioFxPreset(
            rawName = "Flat",
            destinations = setOf(
                AudioFxDestination.AUDIO,
                AudioFxDestination.VIDEO,
                AudioFxDestination.SPEAKER,
            ),
            saveAsDefault = false,
        )
        assertTrue(vm.uiState.value.customPresets.none { it.id == "custom_flat" })
        assertEquals("Saved \"Flat\" for all playback", vm.uiState.value.statusMessage)
        AudioFxDestination.entries.forEach { dest ->
            assertEquals(BuiltInPresets.FLAT_ID, vm.uiState.value.destinationConfigs[dest]?.selectedPresetId)
            assertEquals(BuiltInPresets.FLAT_ID, repo.loadConfig(dest).selectedPresetId)
        }

        // Save Flat as default individually for Audio, Video, and Inbuilt Speaker
        AudioFxDestination.entries.forEach { dest ->
            vm.saveAudioFxPreset(
                rawName = "Flat",
                destinations = setOf(dest),
                saveAsDefault = true,
            )
            assertEquals("Saved \"Flat\" as default", vm.uiState.value.statusMessage)
            assertTrue(repo.hasCustomDefault(dest))
            assertEquals(BuiltInPresets.FLAT_ID, repo.loadDefaultConfig(dest).selectedPresetId)
        }

        // Quick-chip saveCustomPreset("Flat") also normalizes to built-in Flat without duplicate
        vm.saveCustomPreset("Flat")
        assertTrue(vm.uiState.value.customPresets.none { it.id == "custom_flat" })
        assertEquals("Saved \"Flat\" for all playback", vm.uiState.value.statusMessage)

        // Restart persistence check across all 3 destinations
        val restarted = PlayFiViewModel(app)
        AudioFxDestination.entries.forEach { dest ->
            assertEquals(BuiltInPresets.FLAT_ID, restarted.uiState.value.destinationConfigs[dest]?.selectedPresetId)
            assertTrue(dest in restarted.uiState.value.customDefaultDestinations)
        }
    }

    @Test
    fun flatPresetDeliversUnifiedNeutralAudioForAudioAndVideoInEarphonesAndInbuiltSpeaker() {
        val vm = PlayFiViewModel(app)
        val audioItem = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        val videoItem = SampleMediaCatalog.items.first { it.type == MediaType.VIDEO }

        // Test all 4 route+media combinations:
        // Audio+Earphone, Video+Earphone, Audio+Inbuilt Speaker, Video+Inbuilt Speaker
        val matrix = listOf(
            audioItem to AudioOutputRoute.WIRED_OR_USB,
            videoItem to AudioOutputRoute.WIRED_OR_USB,
            audioItem to AudioOutputRoute.INBUILT_SPEAKER,
            videoItem to AudioOutputRoute.INBUILT_SPEAKER,
        )

        for ((item, route) in matrix) {
            PlayFiPlaybackController.setActiveOutputRouteInternal(route)
            vm.openMedia(item)
            vm.selectPreset(BuiltInPresets.flatPreset)

            val live = PlayFiPlaybackController.audioFxConfig.value
            assertEquals(BuiltInPresets.FLAT_ID, live.selectedPresetId)
            assertTrue(live.masterEnabled)
            assertEquals(0f, live.equalizer.gainDb, 0.001f)
            assertFalse(live.reverb.enabled)
            assertFalse(live.sub.enabled)
            assertFalse(live.treble.enabled)

            // Verify DSP remains transparent on both earphone (headphonesConnected = true)
            // and inbuilt speaker (headphonesConnected = false) routes
            val sr = 48_000f
            val frames = 512
            val dsp = PlayFiDspProcessor(sr).apply {
                setHeadphonesConnected(route == AudioOutputRoute.WIRED_OR_USB)
                applyConfig(live)
            }
            val pcm = FloatArray(frames * 2)
            for (block in 0 until 12) {
                for (i in 0 until frames) {
                    val sample = (0.25 * sin(2.0 * PI * 440.0 * (block * frames + i) / sr)).toFloat()
                    pcm[i * 2] = sample
                    pcm[i * 2 + 1] = sample
                }
                dsp.processBlock(pcm, frames)
            }
            var maxAbs = 0f
            for (i in 0 until frames) {
                assertTrue(pcm[i * 2].isFinite())
                assertTrue(pcm[i * 2 + 1].isFinite())
                maxAbs = maxOf(maxAbs, abs(pcm[i * 2]), abs(pcm[i * 2 + 1]))
            }
            assertEquals(0.25f, maxAbs, 0.015f)
        }
    }
}
