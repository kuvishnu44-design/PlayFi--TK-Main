package com.example

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.media.MediaMetadata
import android.os.Looper
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.content.ContextCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.service.PlayFiPlaybackController
import com.example.service.PlayFiPlaybackService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp-xxhdpi")
class TrackNavigationStabilityTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private fun testSongs(): List<MediaItem> = listOf(
        MediaItem(
            id = "nav_track_1",
            title = "Midnight Drift",
            date = "2025-01-01",
            fileSize = "5 MB",
            sizeBytesMb = 5f,
            format = "MP3",
            duration = "03:00",
            durationSeconds = 180,
            type = MediaType.AUDIO,
            thumbnailRes = R.drawable.ic_playfi_mark,
            folder = "Music",
            artistOrChannel = "Artist One",
        ),
        MediaItem(
            id = "nav_track_2",
            title = "Cobalt Horizon",
            date = "2025-01-02",
            fileSize = "6 MB",
            sizeBytesMb = 6f,
            format = "FLAC",
            duration = "04:00",
            durationSeconds = 240,
            type = MediaType.AUDIO,
            thumbnailRes = R.drawable.ic_playfi_mark,
            folder = "Music",
            artistOrChannel = "Artist Two",
        ),
        MediaItem(
            id = "nav_track_3",
            title = "Deep Pulse",
            date = "2025-01-03",
            fileSize = "7 MB",
            sizeBytesMb = 7f,
            format = "MP3",
            duration = "03:30",
            durationSeconds = 210,
            type = MediaType.AUDIO,
            thumbnailRes = R.drawable.ic_playfi_mark,
            folder = "Music",
            artistOrChannel = "Artist Three",
        ),
    )

    @Test
    fun repeatedPreviousNextKeepsActivityWindowAndForegroundNotificationStable() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        PlayFiPlaybackController.resetForTesting(app)
        val songs = testSongs()
        PlayFiPlaybackController.ensureInitialized(app, songs)
        PlayFiPlaybackController.updateCatalog(songs)
        PlayFiPlaybackController.setQueue(songs.map { it.id })
        PlayFiPlaybackController.playMedia(songs[0], startPositionSeconds = 0, requestService = false)
        assertEquals(songs.map { it.id }, PlayFiPlaybackController.state.value.queueIds)
        assertEquals(false, PlayFiPlaybackController.state.value.shuffleEnabled)

        val serviceController = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = serviceController.get()
        val shadowService = shadowOf(service)
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val expectedBgColor = ContextCompat.getColor(app, R.color.playfi_notif_bg_black)

        val launchIntent = Intent(app, MainActivity::class.java)
            .putExtra(PlayFiPlaybackService.EXTRA_OPEN_AUDIO_PLAYER, true)

        ActivityScenario.launch<MainActivity>(launchIntent).use { scenario ->
            try {
                composeRule.waitForIdle()
                shadowOf(Looper.getMainLooper()).idle()

                lateinit var activityRef: MainActivity
                var initialBrightness = 0f
                var initialFlags = 0
                var initialStatusBarColor = 0
                var initialNavBarColor = 0
                scenario.onActivity { activity ->
                    activityRef = activity
                    initialBrightness = activity.window.attributes.screenBrightness
                    initialFlags = activity.window.attributes.flags
                    initialStatusBarColor = activity.window.statusBarColor
                    initialNavBarColor = activity.window.navigationBarColor
                    val initialBg = activity.window.decorView.background as? ColorDrawable
                    assertNotNull("Window background must be an opaque ColorDrawable", initialBg)
                    assertEquals(expectedBgColor, initialBg!!.color)
                }

                // Initial foreground promotion happened once
                val initialFgNotifRef = shadowService.lastForegroundNotification
                assertNotNull(initialFgNotifRef)

                // Perform 12 rapid Next / Previous switches through the real Compose buttons
                val expectedSequence = listOf(
                    songs[1], songs[2], songs[1], songs[0],
                    songs[1], songs[2], songs[1], songs[0],
                    songs[1], songs[2], songs[1], songs[0],
                )
                for (target in expectedSequence) {
                    val curIdx = songs.indexOfFirst { it.id == PlayFiPlaybackController.state.value.currentAudioId }
                    val targetIdx = songs.indexOfFirst { it.id == target.id }
                    val tag = if (targetIdx > curIdx) "player_next_button" else "player_previous_button"
                    composeRule.onNodeWithTag(tag).performClick()
                    composeRule.waitForIdle()
                    shadowOf(Looper.getMainLooper()).idle()

                    // Activity instance and window properties must remain strictly unchanged
                    scenario.onActivity { currentActivity ->
                        assertSame("Activity must not be recreated on track change", activityRef, currentActivity)
                        assertEquals(initialBrightness, currentActivity.window.attributes.screenBrightness, 0f)
                        assertEquals(initialFlags, currentActivity.window.attributes.flags)
                        assertEquals(initialStatusBarColor, currentActivity.window.statusBarColor)
                        assertEquals(initialNavBarColor, currentActivity.window.navigationBarColor)
                        val currentBg = currentActivity.window.decorView.background as? ColorDrawable
                        assertNotNull(currentBg)
                        assertEquals(expectedBgColor, currentBg!!.color)
                    }
                    assertNull(PlayFiPlaybackController.state.value.activeVideoOverlayId)

                    // Service must NOT re-invoke startForeground on already-foregrounded track switches
                    assertSame(
                        "Service must update notification via notify() instead of repeated startForeground()",
                        initialFgNotifRef,
                        shadowService.lastForegroundNotification,
                    )

                    // Metadata and live NotificationManager notification stay synchronized
                    val s = PlayFiPlaybackController.state.value
                    assertEquals(
                        "tag=$tag queue=${s.queueIds} catalog=${s.catalog.map { it.id }} shuffle=${s.shuffleEnabled} playing=${s.isPlaying} dir=${s.playbackDirection}",
                        target.id,
                        s.currentAudioId,
                    )
                    assertEquals(
                        target.id,
                        service.getMediaSessionMetadataForTesting()?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
                    )
                    val liveNotif = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
                    assertNotNull(liveNotif)
                    assertEquals(
                        target.title,
                        liveNotif.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                    )
                    assertTrue(PlayFiPlaybackController.state.value.isPlaying)
                }
            } finally {
                serviceController.destroy()
            }
        }
    }
}
