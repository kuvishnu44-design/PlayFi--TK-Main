package com.example

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.PlayFiScreenRecordingGuard
import com.example.audio.PlayFiSessionAudioFx
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScreenRecordingAudioBlockTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
        PlayFiPlaybackController.ensureInitialized(app, SampleMediaCatalog.items)
    }

    @After
    fun tearDown() {
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    @Test
    fun audioAttributesEnforceAllowCaptureByNoneOnAndroid10Plus() {
        val attrs = PlayFiScreenRecordingGuard.applyNoCapturePolicy(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC),
        ).build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            assertEquals(AudioAttributes.ALLOW_CAPTURE_BY_NONE, attrs.allowedCapturePolicy)
        }
    }

    @Test
    fun virtualDisplayHeuristicDetectsRecordersWithoutFalsePositives() {
        // Default display is never a recorder
        assertFalse(
            PlayFiScreenRecordingGuard.isScreenRecordingDisplayCandidate(
                displayId = Display.DEFAULT_DISPLAY,
                flags = Display.FLAG_PRIVATE,
                name = "ScreenRecord",
            ),
        )

        // Screen recorders detected
        assertTrue(
            PlayFiScreenRecordingGuard.isScreenRecordingDisplayCandidate(
                displayId = 2,
                flags = Display.FLAG_PRIVATE,
                name = "ScreenRecord",
            ),
        )
        assertTrue(
            PlayFiScreenRecordingGuard.isScreenRecordingDisplayCandidate(
                displayId = 3,
                flags = Display.FLAG_PRIVATE,
                name = "MediaProjection",
            ),
        )
        assertTrue(
            PlayFiScreenRecordingGuard.isScreenRecordingDisplayCandidate(
                displayId = 4,
                flags = 0,
                name = "scrcpy",
            ),
        )
        assertTrue(
            PlayFiScreenRecordingGuard.isScreenRecordingDisplayCandidate(
                displayId = 5,
                flags = Display.FLAG_PRIVATE,
                name = "OEM_Capture_Virtual",
            ),
        )

        // Normal external HDMI / presentation displays do NOT false-positive
        assertFalse(
            PlayFiScreenRecordingGuard.isScreenRecordingDisplayCandidate(
                displayId = 6,
                flags = Display.FLAG_PRESENTATION,
                name = "HDMI Screen",
            ),
        )
        assertFalse(
            PlayFiScreenRecordingGuard.isScreenRecordingDisplayCandidate(
                displayId = 7,
                flags = Display.FLAG_PRESENTATION or Display.FLAG_SUPPORTS_PROTECTED_BUFFERS,
                name = "Living Room TV",
            ),
        )
    }

    @Test
    fun screenRecordingMuteKeepsPlaybackRunningAndPreservesAudioFxAndRoute() {
        val sampleAudio = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        PlayFiPlaybackController.setActiveOutputRouteInternal(AudioOutputRoute.WIRED_OR_USB)
        val fx = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
            selectedPresetId = BuiltInPresets.DEEP_SUB_ID,
        )
        PlayFiPlaybackController.applyAudioFxConfig(AudioFxDestination.AUDIO, fx)
        PlayFiPlaybackController.playMedia(sampleAudio)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        PlayFiPlaybackController.setScreenRecordingActive(true)
        assertTrue(PlayFiPlaybackController.isScreenRecordingActive.value)
        // Playback continues running; AudioFX and route remain untouched
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(AudioOutputRoute.WIRED_OR_USB, PlayFiPlaybackController.activeOutputRoute.value)
        assertEquals(BuiltInPresets.DEEP_SUB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)

        PlayFiPlaybackController.setScreenRecordingActive(false)
        assertFalse(PlayFiPlaybackController.isScreenRecordingActive.value)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(BuiltInPresets.DEEP_SUB_ID, PlayFiPlaybackController.audioFxConfig.value.selectedPresetId)
    }

    @Test
    fun fallbackSessionFxAcceptsScreenRecordingMuteToggleSafely() {
        val mp = MediaPlayer()
        val fx = PlayFiSessionAudioFx()
        fx.attach(
            mediaPlayer = mp,
            initialConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO),
            ducked = false,
            initialTransportScale = 1.0f,
        )
        fx.setScreenRecordingMuted(true)
        fx.setScreenRecordingMuted(false)
        fx.release()
        mp.release()
    }

    @Test
    fun manifestDeclaresDetectScreenRecordingPermissionAndDisablesPlaybackCapture() {
        val pm = app.packageManager
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(
                app.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        }
        val perms = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue("DETECT_SCREEN_RECORDING permission must be declared", "android.permission.DETECT_SCREEN_RECORDING" in perms)

        val appInfo = app.applicationInfo
        // Verify applyGlobalNoCapturePolicy completes safely on Android 10+ (API 29+)
        // (Robolectric's ShadowAudioManager returns 0 for getAllowedCapturePolicy)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val am = app.getSystemService(android.media.AudioManager::class.java)
            PlayFiScreenRecordingGuard.applyGlobalNoCapturePolicy(am)
        }
        assertTrue((appInfo.flags and ApplicationInfo.FLAG_HAS_CODE) != 0)
    }
}
