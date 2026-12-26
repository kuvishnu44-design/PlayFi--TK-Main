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

    @Test
    fun repeatedNotificationPreviousNextKeepsAppAndArtworkStableWithoutNullFlash() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        PlayFiPlaybackController.resetForTesting(app)
        com.example.ui.components.MediaThumbnailCache.clear()

        val uriWithArt = "content://media/external/audio/media/5001"
        val uriNoArt1 = "content://media/external/audio/media/5002"
        val uriNoArt2 = "content://media/external/audio/media/5003"
        val bmpWithArt = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.RGB_565).apply {
            eraseColor(android.graphics.Color.rgb(10, 80, 180))
        }
        com.example.ui.components.MediaThumbnailCache.put("$uriWithArt@256x256", bmpWithArt)

        val songs = listOf(
            testSongs()[0].copy(id = "notif_art_1", title = "With Art", storageUri = uriWithArt),
            testSongs()[1].copy(id = "notif_no_art_2", title = "No Art Two", storageUri = uriNoArt1),
            testSongs()[2].copy(id = "notif_no_art_3", title = "No Art Three", storageUri = uriNoArt2),
        )
        PlayFiPlaybackController.ensureInitialized(app, songs)
        PlayFiPlaybackController.updateCatalog(songs)
        PlayFiPlaybackController.setQueue(songs.map { it.id })
        PlayFiPlaybackController.playMedia(songs[0], startPositionSeconds = 0, requestService = false)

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

        try {
            ActivityScenario.launch<MainActivity>(launchIntent).use { scenario ->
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

                val initialFgNotifRef = shadowService.lastForegroundNotification
                assertNotNull(initialFgNotifRef)
                assertNotNull("Initial notification must have a non-null largeIcon", initialFgNotifRef.getLargeIcon())
                assertSame(
                    bmpWithArt,
                    service.getMediaSessionMetadataForTesting()?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART),
                )

                // Repeatedly press Next / Previous through the notification service actions
                val sequence = listOf(
                    PlayFiPlaybackService.ACTION_NEXT to songs[1],
                    PlayFiPlaybackService.ACTION_NEXT to songs[2],
                    PlayFiPlaybackService.ACTION_PREVIOUS to songs[1],
                    PlayFiPlaybackService.ACTION_PREVIOUS to songs[0],
                    PlayFiPlaybackService.ACTION_NEXT to songs[1],
                    PlayFiPlaybackService.ACTION_NEXT to songs[2],
                    PlayFiPlaybackService.ACTION_PREVIOUS to songs[1],
                    PlayFiPlaybackService.ACTION_NEXT to songs[2],
                    PlayFiPlaybackService.ACTION_PREVIOUS to songs[1],
                    PlayFiPlaybackService.ACTION_PREVIOUS to songs[0],
                )

                var fallbackBitmapRef: android.graphics.Bitmap? = null
                var startId = 2
                for ((action, expectedSong) in sequence) {
                    service.onStartCommand(
                        Intent(app, PlayFiPlaybackService::class.java).setAction(action),
                        0,
                        startId++,
                    )

                    // Check IMMEDIATELY before async artwork coroutine completes:
                    // neither METADATA_KEY_ALBUM_ART nor notification largeIcon may ever drop to null.
                    val immediateMeta = service.getMediaSessionMetadataForTesting()
                    assertNotNull("Metadata must be updated immediately on $action", immediateMeta)
                    assertEquals(expectedSong.id, immediateMeta!!.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))
                    val immediateArt = immediateMeta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    assertNotNull("METADATA_KEY_ALBUM_ART must never drop to null on $action", immediateArt)
                    val immediateNotif = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
                    assertNotNull(immediateNotif)
                    assertNotNull("Notification largeIcon must never drop to null on $action", immediateNotif.getLargeIcon())
                    assertEquals(
                        expectedSong.title,
                        immediateNotif.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                    )

                    if (expectedSong.storageUri == uriWithArt) {
                        assertSame("Cached art track must immediately display its own artwork", bmpWithArt, immediateArt)
                    } else {
                        assertTrue("Track without art must never leak previous track's bitmap", immediateArt !== bmpWithArt)
                        if (fallbackBitmapRef == null) {
                            fallbackBitmapRef = immediateArt
                        } else {
                            assertSame(
                                "Tracks without embedded art must reuse the single stable pre-warmed fallback bitmap",
                                fallbackBitmapRef,
                                immediateArt,
                            )
                        }
                    }

                    // Let main looper settle and verify Activity, window, and foreground notification stay unchanged
                    composeRule.waitForIdle()
                    shadowOf(Looper.getMainLooper()).idle()

                    val settledMeta = service.getMediaSessionMetadataForTesting()!!
                    val settledArt = settledMeta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    assertNotNull("Settled METADATA_KEY_ALBUM_ART must remain non-null", settledArt)
                    if (expectedSong.storageUri != uriWithArt) {
                        assertSame(fallbackBitmapRef, settledArt)
                    }

                    scenario.onActivity { currentActivity ->
                        assertSame("Activity must not be recreated on notification $action", activityRef, currentActivity)
                        assertEquals(initialBrightness, currentActivity.window.attributes.screenBrightness, 0f)
                        assertEquals(initialFlags, currentActivity.window.attributes.flags)
                        assertEquals(initialStatusBarColor, currentActivity.window.statusBarColor)
                        assertEquals(initialNavBarColor, currentActivity.window.navigationBarColor)
                        val currentBg = currentActivity.window.decorView.background as? ColorDrawable
                        assertNotNull(currentBg)
                        assertEquals(expectedBgColor, currentBg!!.color)
                    }

                    // Verify notification actions never trigger Activity recreation, window mutations,
                    // or drop artwork to null during repeated Previous/Next presses.
                    assertEquals(expectedSong.id, PlayFiPlaybackController.state.value.currentAudioId)
                    assertTrue(!PlayFiPlaybackController.state.value.isSessionStopped)
                }

                // After tracks B and C are recorded as missing embedded art, repeated B <-> C transitions
                // must resolve synchronously with the exact same cached fallback bitmap and zero redundant
                // async artwork replacement.
                service.onStartCommand(
                    Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_NEXT),
                    0,
                    startId++,
                )
                val metaBAfter = service.getMediaSessionMetadataForTesting()
                val artBAfter = metaBAfter?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                val notifBAfter = shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)
                assertNotNull(artBAfter)
                assertNotNull(notifBAfter?.getLargeIcon())
                assertSame(fallbackBitmapRef, artBAfter)
                assertEquals(songs[1].id, metaBAfter?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))

                // Playable tracks (no unplayable synthetic content URI) must stay continuously foregrounded
                // and NEVER re-invoke startForeground() across repeated notification Previous/Next presses.
                val playableSongs = testSongs()
                PlayFiPlaybackController.updateCatalog(playableSongs)
                PlayFiPlaybackController.setQueue(playableSongs.map { it.id })
                PlayFiPlaybackController.playMedia(playableSongs[0], startPositionSeconds = 0, requestService = false)
                composeRule.waitForIdle()
                shadowOf(Looper.getMainLooper()).idle()

                val steadyFgNotifRef = shadowService.lastForegroundNotification
                assertNotNull(steadyFgNotifRef)
                val steadyActions = listOf(
                    PlayFiPlaybackService.ACTION_NEXT to playableSongs[1],
                    PlayFiPlaybackService.ACTION_NEXT to playableSongs[2],
                    PlayFiPlaybackService.ACTION_PREVIOUS to playableSongs[1],
                    PlayFiPlaybackService.ACTION_PREVIOUS to playableSongs[0],
                    PlayFiPlaybackService.ACTION_NEXT to playableSongs[1],
                    PlayFiPlaybackService.ACTION_PREVIOUS to playableSongs[0],
                )
                for ((action, target) in steadyActions) {
                    service.onStartCommand(
                        Intent(app, PlayFiPlaybackService::class.java).setAction(action),
                        0,
                        startId++,
                    )
                    composeRule.waitForIdle()
                    shadowOf(Looper.getMainLooper()).idle()
                    assertSame(
                        "Notification $action must update via notify() instead of repeated startForeground()",
                        steadyFgNotifRef,
                        shadowService.lastForegroundNotification,
                    )
                    assertEquals(target.id, service.getMediaSessionMetadataForTesting()?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))
                    assertNotNull(service.getMediaSessionMetadataForTesting()?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART))
                    assertNotNull(shadowOf(nm).getNotification(PlayFiPlaybackService.NOTIFICATION_ID)?.getLargeIcon())
                    assertTrue(PlayFiPlaybackController.state.value.isPlaying)
                }
            }
        } finally {
            serviceController.destroy()
            com.example.ui.components.MediaThumbnailCache.clear()
        }
    }
}
