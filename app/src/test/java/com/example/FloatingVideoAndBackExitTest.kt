package com.example

import android.app.Application
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.example.model.PlayFiTab
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FloatingVideoAndBackExitTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app)
    }

    @Test
    fun mainActivitySupportsPictureInPictureInManifest() {
        val pkgInfo = app.packageManager.getPackageInfo(
            app.packageName,
            PackageManager.GET_ACTIVITIES,
        )
        val mainActivity = pkgInfo.activities?.firstOrNull {
            it.name == MainActivity::class.java.name
        }
        assertNotNull("MainActivity must be registered", mainActivity)
        val parser = app.assets.openXmlResourceParser("AndroidManifest.xml")
        var foundPipTrue = false
        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (event == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "activity") {
                val name = parser.getAttributeValue("http://schemas.android.com/apk/res/android", "name")
                if (name == MainActivity::class.java.name || name == ".MainActivity") {
                    val pip = parser.getAttributeBooleanValue(
                        "http://schemas.android.com/apk/res/android",
                        "supportsPictureInPicture",
                        false,
                    )
                    foundPipTrue = pip
                }
            }
            event = parser.next()
        }
        parser.close()
        assertTrue("MainActivity must declare supportsPictureInPicture=true", foundPipTrue)
    }

    @Test
    fun inAppFloatingVideoPreservesPlaybackPositionAcrossNavigationAndExpand() {
        val vm = PlayFiViewModel(app)
        val video = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        vm.openMedia(video)
        vm.seekTo(123)
        assertEquals(video.id, vm.uiState.value.activeVideoOverlayId)
        assertFalse(vm.uiState.value.isVideoMinimizedInApp)
        assertTrue(vm.uiState.value.isPlaying)

        // Minimize to in-app floating video player
        vm.minimizeVideoToFloatingPlayer()
        assertTrue(vm.uiState.value.isVideoMinimizedInApp)
        assertEquals(video.id, vm.uiState.value.activeVideoOverlayId)
        assertEquals(123, vm.uiState.value.positionSeconds)
        assertTrue(vm.uiState.value.isPlaying)

        // Navigating across Home, Audio, Videos, Library, and AudioFX keeps mini player active
        vm.selectTab(PlayFiTab.HOME)
        assertEquals(video.id, vm.uiState.value.activeVideoOverlayId)
        vm.selectTab(PlayFiTab.AUDIO_PLAYER)
        assertEquals(video.id, vm.uiState.value.activeVideoOverlayId)
        vm.selectTab(PlayFiTab.LIBRARY)
        assertEquals(video.id, vm.uiState.value.activeVideoOverlayId)
        vm.setAudioFxScreenVisible(true)
        assertEquals(video.id, vm.uiState.value.activeVideoOverlayId)
        assertTrue(vm.uiState.value.isVideoMinimizedInApp)
        assertEquals(123, vm.uiState.value.positionSeconds)

        // Expand back to full-screen preserving video & exact playback position
        vm.expandVideoFromFloatingPlayer()
        assertFalse(vm.uiState.value.isVideoMinimizedInApp)
        assertFalse(vm.uiState.value.isAudioFxScreenVisible)
        assertEquals(video.id, vm.uiState.value.activeVideoOverlayId)
        assertEquals(123, vm.uiState.value.positionSeconds)
        assertTrue(vm.uiState.value.isPlaying)

        // Entering and exiting Android PiP preserves playback position and state
        vm.setInPictureInPicture(true)
        assertTrue(vm.uiState.value.isInPictureInPicture)
        assertEquals(123, vm.uiState.value.positionSeconds)
        assertTrue(vm.uiState.value.isPlaying)

        vm.setInPictureInPicture(false)
        assertFalse(vm.uiState.value.isInPictureInPicture)
        assertEquals(video.id, vm.uiState.value.activeVideoOverlayId)
        assertEquals(123, vm.uiState.value.positionSeconds)
        assertTrue(vm.uiState.value.isPlaying)

        // Closing mini player stops video and clears state cleanly
        vm.closeVideoOverlay()
        assertNull(vm.uiState.value.activeVideoOverlayId)
        assertFalse(vm.uiState.value.isVideoMinimizedInApp)
        assertFalse(vm.uiState.value.isInPictureInPicture)
        assertFalse(vm.uiState.value.isPlaying)
    }

    @Test
    fun exitMessageStringExistsAndBackgroundAudioSurvivesViewModelClear() {
        assertEquals("Press back again to exit", app.getString(R.string.msg_press_back_again_exit))

        val audio = SampleMediaCatalog.items.first { it.id == "aud_golden_horizon" }
        val vm = PlayFiViewModel(app)
        vm.openMedia(audio)
        vm.seekTo(55)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)

        // Simulate Activity exit (ViewModel cleared) — background audio must keep playing
        val clearMethod = androidx.lifecycle.ViewModel::class.java.getDeclaredMethod("onCleared")
        clearMethod.isAccessible = true
        clearMethod.invoke(vm)

        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(audio.id, PlayFiPlaybackController.state.value.currentAudioId)
        assertEquals(55, PlayFiPlaybackController.state.value.positionSeconds)
    }
}
