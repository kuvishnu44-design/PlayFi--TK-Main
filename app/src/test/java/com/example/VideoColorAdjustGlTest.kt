package com.example

import android.app.Application
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.example.model.SampleMediaCatalog
import com.example.model.VideoColorAdjustState
import com.example.model.VideoSizeMode
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import com.example.ui.components.PlayFiVideoGlRenderer
import com.example.ui.components.VideoColorAdjustPanel
import com.example.ui.components.VideoColorShaderReference
import com.example.ui.components.VideoColorShaderUniforms
import com.example.ui.components.buildVideoColorFilter
import com.example.ui.screens.VideoPlayerScreen
import com.example.ui.theme.PlayFiTheme
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoColorAdjustGlTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app)
    }

    @Test
    fun uniformsMapAllFourControlsAndIdentityCorrectly() {
        val defaultUniforms = VideoColorShaderUniforms.fromState(VideoColorAdjustState())
        assertTrue(defaultUniforms.isIdentity)
        assertEquals(0f, defaultUniforms.brightness, 0.0001f)
        assertEquals(1f, defaultUniforms.contrast, 0.0001f)
        assertEquals(1f, defaultUniforms.saturation, 0.0001f)
        assertEquals(0f, defaultUniforms.vibrance, 0.0001f)
        assertEquals(0f, defaultUniforms.smooth, 0.0001f)

        val custom = VideoColorShaderUniforms.fromState(
            VideoColorAdjustState(
                brightnessEnabled = true,
                brightness = -65f,
                saturationEnabled = true,
                saturation = 200f,
                contrastEnabled = true,
                contrast = 0f,
                vibranceEnabled = true,
                vibrance = 85f,
                smoothEnabled = true,
                smooth = 40f,
            ),
        )
        assertFalse(custom.isIdentity)
        assertEquals(-0.65f, custom.brightness, 0.0001f)
        assertEquals(2.0f, custom.saturation, 0.0001f)
        assertEquals(0.0f, custom.contrast, 0.0001f)
        assertEquals(0.85f, custom.vibrance, 0.0001f)
        assertEquals(0.40f, custom.smooth, 0.0001f)

        // Disabled toggles must revert their channel to identity even with non-default slider values
        val disabled = VideoColorShaderUniforms.fromState(
            VideoColorAdjustState(
                brightnessEnabled = false,
                brightness = 100f,
                saturationEnabled = false,
                saturation = 0f,
                contrastEnabled = false,
                contrast = 200f,
                vibranceEnabled = false,
                vibrance = -100f,
                smoothEnabled = false,
                smooth = 100f,
            ),
        )
        assertTrue(disabled.isIdentity)
    }

    @Test
    fun shaderColorProcessingVerifiesBrightnessContrastSaturationAndVibrance() {
        val sampleR = 0.55f
        val sampleG = 0.35f
        val sampleB = 0.25f

        // 1. Identity leaves pixel unchanged
        val identityOut = VideoColorShaderReference.processRgb(
            sampleR,
            sampleG,
            sampleB,
            VideoColorShaderUniforms.fromState(VideoColorAdjustState()),
        )
        assertEquals(sampleR, identityOut[0], 0.0001f)
        assertEquals(sampleG, identityOut[1], 0.0001f)
        assertEquals(sampleB, identityOut[2], 0.0001f)

        // 2. Brightness (-100 to +100): monotonic darkening & brightening
        val darkOut = VideoColorShaderReference.processRgb(
            sampleR,
            sampleG,
            sampleB,
            VideoColorShaderUniforms.fromState(VideoColorAdjustState(brightnessEnabled = true, brightness = -60f)),
        )
        val brightOut = VideoColorShaderReference.processRgb(
            sampleR,
            sampleG,
            sampleB,
            VideoColorShaderUniforms.fromState(VideoColorAdjustState(brightnessEnabled = true, brightness = 60f)),
        )
        assertTrue(darkOut[0] < sampleR && darkOut[1] < sampleG && darkOut[2] < sampleB)
        assertTrue(brightOut[0] > sampleR && brightOut[1] > sampleG && brightOut[2] > sampleB)

        // 3. Saturation (0% to 200%): 0% produces grayscale, 200% increases chroma
        val grayOut = VideoColorShaderReference.processRgb(
            sampleR,
            sampleG,
            sampleB,
            VideoColorShaderUniforms.fromState(VideoColorAdjustState(saturationEnabled = true, saturation = 0f)),
        )
        assertEquals(grayOut[0], grayOut[1], 0.0002f)
        assertEquals(grayOut[1], grayOut[2], 0.0002f)

        val highSatOut = VideoColorShaderReference.processRgb(
            sampleR,
            sampleG,
            sampleB,
            VideoColorShaderUniforms.fromState(VideoColorAdjustState(saturationEnabled = true, saturation = 200f)),
        )
        val origChroma = chromaOf(floatArrayOf(sampleR, sampleG, sampleB))
        val highSatChroma = chromaOf(highSatOut)
        assertTrue("200% saturation must visibly increase chroma", highSatChroma > origChroma + 0.15f)

        // 4. Contrast (0% to 200%): 0% flattens to mid-gray, 40% reduces separation, 180% increases separation
        val loTone = floatArrayOf(0.30f, 0.30f, 0.30f)
        val hiTone = floatArrayOf(0.70f, 0.70f, 0.70f)

        val flatLo = VideoColorShaderReference.processRgb(
            loTone[0], loTone[1], loTone[2],
            VideoColorShaderUniforms.fromState(VideoColorAdjustState(contrastEnabled = true, contrast = 0f)),
        )
        val flatHi = VideoColorShaderReference.processRgb(
            hiTone[0], hiTone[1], hiTone[2],
            VideoColorShaderUniforms.fromState(VideoColorAdjustState(contrastEnabled = true, contrast = 0f)),
        )
        assertEquals(0.5f, flatLo[0], 0.0001f)
        assertEquals(0.5f, flatHi[0], 0.0001f)

        val lowConLo = VideoColorShaderReference.processRgb(
            loTone[0], loTone[1], loTone[2],
            VideoColorShaderUniforms.fromState(VideoColorAdjustState(contrastEnabled = true, contrast = 40f)),
        )
        val lowConHi = VideoColorShaderReference.processRgb(
            hiTone[0], hiTone[1], hiTone[2],
            VideoColorShaderUniforms.fromState(VideoColorAdjustState(contrastEnabled = true, contrast = 40f)),
        )
        val highConLo = VideoColorShaderReference.processRgb(
            loTone[0], loTone[1], loTone[2],
            VideoColorShaderUniforms.fromState(VideoColorAdjustState(contrastEnabled = true, contrast = 180f)),
        )
        val highConHi = VideoColorShaderReference.processRgb(
            hiTone[0], hiTone[1], hiTone[2],
            VideoColorShaderUniforms.fromState(VideoColorAdjustState(contrastEnabled = true, contrast = 180f)),
        )
        assertTrue((lowConHi[0] - lowConLo[0]) < (hiTone[0] - loTone[0]))
        assertTrue((highConHi[0] - highConLo[0]) > (hiTone[0] - loTone[0]))

        // Compose thumbnail fallback must also honor 0% contrast cleanly
        assertNotNull(buildVideoColorFilter(VideoColorAdjustState(contrastEnabled = true, contrast = 0f)))

        // 5. Vibrance (-100 to +100): selectively boosts muted colors more than vivid colors, preserves grays
        val neutralGray = VideoColorShaderReference.processRgb(
            0.5f, 0.5f, 0.5f,
            VideoColorShaderUniforms.fromState(VideoColorAdjustState(vibranceEnabled = true, vibrance = 100f)),
        )
        assertEquals(neutralGray[0], neutralGray[1], 0.0001f)
        assertEquals(neutralGray[1], neutralGray[2], 0.0001f)

        val mutedColor = floatArrayOf(0.42f, 0.52f, 0.45f) // chroma = 0.10
        val vividColor = floatArrayOf(0.15f, 0.85f, 0.25f) // chroma = 0.70
        val vibPlusUniforms = VideoColorShaderUniforms.fromState(
            VideoColorAdjustState(vibranceEnabled = true, vibrance = 100f),
        )
        val boostedMuted = VideoColorShaderReference.processRgb(mutedColor[0], mutedColor[1], mutedColor[2], vibPlusUniforms)
        val boostedVivid = VideoColorShaderReference.processRgb(vividColor[0], vividColor[1], vividColor[2], vibPlusUniforms)
        val mutedGain = chromaOf(boostedMuted) / chromaOf(mutedColor)
        val vividGain = chromaOf(boostedVivid) / chromaOf(vividColor)
        assertTrue(
            "Positive vibrance must enhance muted colors relatively more than vivid colors (muted=$mutedGain vs vivid=$vividGain)",
            mutedGain > vividGain + 0.35f,
        )

        val vibMinusUniforms = VideoColorShaderUniforms.fromState(
            VideoColorAdjustState(vibranceEnabled = true, vibrance = -80f),
        )
        val reducedMuted = VideoColorShaderReference.processRgb(mutedColor[0], mutedColor[1], mutedColor[2], vibMinusUniforms)
        assertTrue(chromaOf(reducedMuted) < chromaOf(mutedColor))
    }

    @Test
    fun glShaderSourceContainsRequiredOesAndColorUniforms() {
        val frag = PlayFiVideoGlRenderer.FRAGMENT_SHADER
        val vert = PlayFiVideoGlRenderer.VERTEX_SHADER
        assertTrue(vert.contains("uTexMatrix"))
        assertTrue(vert.contains("uScale"))
        assertTrue(frag.contains("GL_OES_EGL_image_external"))
        assertTrue(frag.contains("samplerExternalOES"))
        assertTrue(frag.contains("uBrightness"))
        assertTrue(frag.contains("uContrast"))
        assertTrue(frag.contains("uSaturation"))
        assertTrue(frag.contains("uVibrance"))
    }

    @Test
    fun colorAdjustmentsPersistAcrossPauseResumeFullscreenAndResetImmediately() {
        val vm = PlayFiViewModel(app)
        val video = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        vm.openMedia(video)
        vm.updateVideoColorAdjust {
            it.copy(
                brightnessEnabled = true,
                brightness = 35f,
                saturationEnabled = true,
                saturation = 145f,
                contrastEnabled = true,
                contrast = 25f,
                vibranceEnabled = true,
                vibrance = 70f,
            )
        }
        val expected = vm.uiState.value.videoColorAdjust
        assertTrue(expected.hasActiveAdjustment)

        // Pause & Resume playback
        vm.togglePlayPause()
        assertFalse(vm.uiState.value.isPlaying)
        assertEquals(expected, vm.uiState.value.videoColorAdjust)
        vm.togglePlayPause()
        assertTrue(vm.uiState.value.isPlaying)
        assertEquals(expected, vm.uiState.value.videoColorAdjust)

        // Minimize (exit fullscreen) & Expand (enter fullscreen)
        vm.minimizeVideoToFloatingPlayer()
        assertEquals(expected, vm.uiState.value.videoColorAdjust)
        vm.expandVideoFromFloatingPlayer()
        assertEquals(expected, vm.uiState.value.videoColorAdjust)

        // Reset restores defaults immediately without stopping playback
        vm.resetVideoColorAdjust()
        assertEquals(VideoColorAdjustState(), vm.uiState.value.videoColorAdjust)
        assertTrue(vm.uiState.value.isPlaying)
    }

    @Test
    fun paletteIconAndContrastRangeAndResetWorkInComposeUi() {
        var currentAdjust = VideoColorAdjustState()
        val video = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }
        var togglePlayCount = 0

        composeRule.setContent {
            PlayFiTheme {
                VideoPlayerScreen(
                    video = video,
                    playlistVideos = listOf(video),
                    isPlaying = true,
                    positionSeconds = 12,
                    videoSizeMode = VideoSizeMode.FIT,
                    playbackSpeed = 1.0f,
                    closedCaptionsEnabled = false,
                    colorAdjust = currentAdjust,
                    audioFxEnabled = false,
                    isAudioFxOpen = false,
                    onClose = {},
                    onTogglePlayPause = { togglePlayCount++ },
                    onPreviousVideo = {},
                    onNextVideo = {},
                    onSeekTo = {},
                    onSkipBy = {},
                    onSelectVideoSize = {},
                    onSelectPlaybackSpeed = {},
                    onToggleClosedCaptions = {},
                    onUpdateColorAdjust = { transform -> currentAdjust = transform(currentAdjust) },
                    onResetColorAdjust = { currentAdjust = VideoColorAdjustState() },
                    onSelectVideo = {},
                    onOpenAudioFx = {},
                    onOpenCast = {},
                    onOpenSleepTimer = {},
                    onShowDetails = {},
                    onShare = {},
                    onToggleFavorite = {},
                    onAddToPlaylist = {},
                    onRequestDelete = {},
                    onMinimizeToFloating = {},
                    onEnterPip = {},
                    onVideoCompleted = {},
                )
            }
        }

        // Toolbar shows the Colour Adjustment Palette button and opens the panel on click
        assertEquals("Palette icon name check", "Rounded.Palette", Icons.Rounded.Palette.name)
        composeRule.onNodeWithTag("video_color_adjust_button").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Colour Adjustment").assertIsDisplayed()
        composeRule.onNodeWithTag("video_color_adjust_button").performClick()
        composeRule.onNodeWithTag("video_color_adjust_panel").assertIsDisplayed()

        // Contrast slider must support full 0% .. 200% range (including < 50%)
        val contrastRange = composeRule
            .onNodeWithTag("adjust_contrast_slider")
            .fetchSemanticsNode()
            .config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(ProgressBarRangeInfo(100f, 0f..200f, 0), contrastRange)

        // Move Contrast to 15% and Brightness to +45, then Reset without toggling playback
        composeRule.onNodeWithTag("adjust_contrast_slider")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(15f) }
        composeRule.onNodeWithTag("adjust_brightness_slider")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(45f) }
        composeRule.waitForIdle()
        assertTrue(currentAdjust.contrastEnabled)
        assertEquals(15f, currentAdjust.contrast, 0.5f)
        assertTrue(currentAdjust.brightnessEnabled)
        assertEquals(45f, currentAdjust.brightness, 0.5f)

        composeRule.onNodeWithTag("color_adjust_reset_button").performClick()
        composeRule.waitForIdle()
        assertEquals(VideoColorAdjustState(), currentAdjust)
        assertEquals(0, togglePlayCount)
    }

    @Test
    fun colorAdjustPanelSlidersReflectExactRequiredRanges() {
        var state = VideoColorAdjustState()
        composeRule.setContent {
            PlayFiTheme {
                VideoColorAdjustPanel(
                    state = state,
                    onUpdate = { fn -> state = fn(state) },
                    onReset = { state = VideoColorAdjustState() },
                    onClose = {},
                )
            }
        }

        val bRange = composeRule.onNodeWithTag("adjust_brightness_slider")
            .fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].range
        val sRange = composeRule.onNodeWithTag("adjust_saturation_slider")
            .fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].range
        val cRange = composeRule.onNodeWithTag("adjust_contrast_slider")
            .fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].range
        val vRange = composeRule.onNodeWithTag("adjust_vibrance_slider")
            .fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].range

        assertEquals(-100f, bRange.start, 0.001f)
        assertEquals(100f, bRange.endInclusive, 0.001f)
        assertEquals(0f, sRange.start, 0.001f)
        assertEquals(200f, sRange.endInclusive, 0.001f)
        assertEquals(0f, cRange.start, 0.001f)
        assertEquals(200f, cRange.endInclusive, 0.001f)
        assertEquals(-100f, vRange.start, 0.001f)
        assertEquals(100f, vRange.endInclusive, 0.001f)
        assertTrue(abs(bRange.start + 100f) < 0.001f)
    }

    @Test
    fun glRendererDrainPendingFrameOnlyReturnsFalseWithoutSurfaceAndCaptureIsAllowed() {
        val renderer = PlayFiVideoGlRenderer(
            requestRenderCallback = {},
            onSurfaceReady = {},
            onSurfaceDestroyed = {},
        )
        assertFalse(renderer.drainPendingFrameOnly())

        val pkgFlags = android.content.pm.PackageManager.GET_PERMISSIONS
        val pkgInfo = app.packageManager.getPackageInfo(app.packageName, pkgFlags)
        val permissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertFalse(
            "DETECT_SCREEN_RECORDING permission must be removed",
            "android.permission.DETECT_SCREEN_RECORDING" in permissions,
        )
    }

    private fun chromaOf(rgb: FloatArray): Float {
        val mx = max(rgb[0], max(rgb[1], rgb[2]))
        val mn = min(rgb[0], min(rgb[1], rgb[2]))
        return mx - mn
    }
}
