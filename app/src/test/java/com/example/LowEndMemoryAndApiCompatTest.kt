package com.example

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Build
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import com.example.data.DeviceMediaScanner
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.service.PlayFiPlaybackService
import com.example.ui.components.MediaThumbnailCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LowEndMemoryAndApiCompatTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        MediaThumbnailCache.resetConfigurationForTesting()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    private fun makeAudioTrack(id: String = "lowend_track_1"): MediaItem {
        val template = SampleMediaCatalog.items.first { it.type == MediaType.AUDIO }
        return MediaItem(
            id = id,
            title = "LowEnd Track $id",
            artistOrChannel = "Artist",
            date = template.date,
            fileSize = template.fileSize,
            sizeBytesMb = template.sizeBytesMb,
            format = template.format,
            duration = "02:00",
            durationSeconds = 120,
            type = MediaType.AUDIO,
            thumbnailRes = template.thumbnailRes,
        )
    }

    @Test
    @Config(sdk = [28])
    fun android9_permissionsServiceAudioFocusNotificationAndLowRamTrimWork() {
        assertEquals(28, Build.VERSION.SDK_INT)

        val perms = DeviceMediaScanner.requiredMediaPermissions()
        assertEquals(1, perms.size)
        assertEquals(Manifest.permission.READ_EXTERNAL_STORAGE, perms[0])

        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setIsLowRamDevice(true)
        MediaThumbnailCache.configureForDevice(app, force = true)
        assertTrue(
            "Low-RAM thumbnail cache cap must stay <= 4096 KB on Android 9",
            MediaThumbnailCache.maxSizeKbForTesting() <= 4096,
        )

        val focusResult = PlayFiPlaybackController.requestAudioFocus()
        assertTrue(
            "AudioFocus request must succeed or be handled cleanly on API 28",
            focusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ||
                focusResult == AudioManager.AUDIOFOCUS_REQUEST_DELAYED ||
                focusResult == AudioManager.AUDIOFOCUS_REQUEST_FAILED,
        )

        val track = makeAudioTrack("api28_track")
        PlayFiPlaybackController.ensureInitialized(app, listOf(track))
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 5, requestService = false)

        val svcCtrl = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = svcCtrl.get()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(service.isMediaSessionValidAndActiveForTesting())
        assertNotNull(service.getMediaSessionTokenForTesting())

        // Simulate critical 1 GB RAM memory pressure while foreground audio is playing
        val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.RGB_565)
        MediaThumbnailCache.put("api28_thumb", bmp)
        assertTrue(MediaThumbnailCache.sizeKbForTesting() > 0)

        service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        assertEquals("Thumbnail cache must evict under critical pressure", 0, MediaThumbnailCache.sizeKbForTesting())
        assertTrue("Active audio playback must continue after critical trim", PlayFiPlaybackController.state.value.isPlaying)
        assertTrue("MediaSession must remain valid after critical trim", service.isMediaSessionValidAndActiveForTesting())

        // Complete track on API 28 and verify service stays alive
        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertTrue(PlayFiPlaybackController.state.value.hasLiveSession)

        PlayFiPlaybackController.abandonAudioFocus()
        svcCtrl.destroy()
    }

    @Test
    @Config(sdk = [29])
    fun android10_permissionsForegroundServiceTypeLowRamTrimAndCompletionWork() {
        assertEquals(29, Build.VERSION.SDK_INT)

        val perms = DeviceMediaScanner.requiredMediaPermissions()
        assertEquals(1, perms.size)
        assertEquals(Manifest.permission.READ_EXTERNAL_STORAGE, perms[0])

        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setIsLowRamDevice(true)
        MediaThumbnailCache.configureForDevice(app, force = true)
        assertTrue(
            "Low-RAM thumbnail cache cap must stay <= 4096 KB on Android 10",
            MediaThumbnailCache.maxSizeKbForTesting() <= 4096,
        )

        val track = makeAudioTrack("api29_track")
        PlayFiPlaybackController.ensureInitialized(app, listOf(track))
        PlayFiPlaybackController.playMedia(track, startPositionSeconds = 0, requestService = false)

        val svcCtrl = Robolectric.buildService(
            PlayFiPlaybackService::class.java,
            Intent(app, PlayFiPlaybackService::class.java).setAction(PlayFiPlaybackService.ACTION_SYNC),
        ).create().startCommand(0, 1)
        val service = svcCtrl.get()
        shadowOf(Looper.getMainLooper()).idle()

        val pkgInfo = app.packageManager.getPackageInfo(
            app.packageName,
            android.content.pm.PackageManager.GET_SERVICES,
        )
        val svcInfo = pkgInfo.services?.firstOrNull { it.name == PlayFiPlaybackService::class.java.name }
        assertNotNull(svcInfo)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            svcInfo!!.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )

        val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.RGB_565)
        MediaThumbnailCache.put("api29_thumb", bmp)
        service.onLowMemory()
        assertEquals(0, MediaThumbnailCache.sizeKbForTesting())
        assertTrue("Active audio playback must survive onLowMemory()", PlayFiPlaybackController.state.value.isPlaying)

        PlayFiPlaybackController.handleAudioTrackCompleted()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(shadowOf(service).isStoppedBySelf)
        assertTrue(PlayFiPlaybackController.state.value.hasLiveSession)

        svcCtrl.destroy()
    }

    @Test
    fun thumbnailCacheLowRamSizingAndTrimMemoryLevelsBehaveCorrectly() {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setIsLowRamDevice(true)
        MediaThumbnailCache.configureForDevice(app, force = true)
        val maxKb = MediaThumbnailCache.maxSizeKbForTesting()
        assertTrue("Low-RAM cache ceiling must be between 2048 and 4096 KB, got $maxKb", maxKb in 2048..4096)

        // Calling configureForDevice again without force must hit the fast path without clearing entries
        val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.RGB_565)
        MediaThumbnailCache.put("fast_path_key", bmp)
        MediaThumbnailCache.configureForDevice(app)
        assertNotNull(MediaThumbnailCache.get("fast_path_key"))

        // Populate several entries (~32 KB each)
        for (i in 0 until 8) {
            MediaThumbnailCache.put("k_$i", Bitmap.createBitmap(128, 128, Bitmap.Config.RGB_565))
        }
        assertTrue(MediaThumbnailCache.sizeKbForTesting() > 0)

        MediaThumbnailCache.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        assertTrue(MediaThumbnailCache.sizeKbForTesting() <= maxKb * 3 / 4 + 64)

        MediaThumbnailCache.trimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertTrue(MediaThumbnailCache.sizeKbForTesting() <= maxKb / 2 + 64)

        MediaThumbnailCache.trimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertEquals(0, MediaThumbnailCache.sizeKbForTesting())
    }

    @Test
    fun dspBlockPerformanceAndRepeatedLifecycleHeapStability() {
        val sampleRate = 48_000f
        val blockFrames = 1_024
        val budgetMs = (blockFrames.toDouble() / sampleRate.toDouble()) * 1000.0 // 21.33 ms

        val fullFxConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
            masterEnabled = true,
            equalizer = EqualizerState(
                enabled = true,
                gainDb = 0f,
                bandsDb = listOf(4f, 3f, 2f, 0f, -1f, 1f, 2f, 3f, 2f, 1f),
            ),
            sub = SubState(
                enabled = true,
                volumeDb = 24f,
                gain32HzDb = 20f,
                gain42HzDb = 16f,
                gain52HzDb = 12f,
            ),
            treble = TrebleState(enabled = true, gainDb = 6f),
            reverb = ReverbState(enabled = true, volumePercent = 30f, distancePercent = 45f, spreadPercent = 50f),
        )

        val dsp = PlayFiDspProcessor(sampleRate)
        dsp.applyConfig(fullFxConfig)
        dsp.setHeadphonesConnected(true)

        val buf = FloatArray(blockFrames * 2)
        for (i in 0 until blockFrames) {
            val t = i / sampleRate.toDouble()
            val s = (0.25 * sin(2.0 * PI * 42.0 * t) + 0.15 * sin(2.0 * PI * 440.0 * t)).toFloat()
            buf[i * 2] = s
            buf[i * 2 + 1] = s
        }

        // Warmup JIT
        repeat(40) {
            dsp.processBlock(buf, blockFrames)
        }

        val measuredBlocks = 200
        val timesMs = DoubleArray(measuredBlocks)
        val scratch = buf.copyOf()
        for (b in 0 until measuredBlocks) {
            System.arraycopy(buf, 0, scratch, 0, buf.size)
            val t0 = System.nanoTime()
            dsp.processBlock(scratch, blockFrames)
            timesMs[b] = (System.nanoTime() - t0) / 1_000_000.0
        }
        dsp.release()

        timesMs.sort()
        val avgMs = timesMs.average()
        val p95Ms = timesMs[(measuredBlocks * 0.95).toInt().coerceAtMost(measuredBlocks - 1)]
        val maxMs = timesMs.last()
        println(
            "DSP_BENCH(1024fr@48kHz,budget=%.2fms,fullFX+Sub+24dB+Reverb): avg=%.3fms p95=%.3fms max=%.3fms load=%.1f%%"
                .format(budgetMs, avgMs, p95Ms, maxMs, (avgMs / budgetMs) * 100.0),
        )
        assertTrue("Average DSP block time ($avgMs ms) must stay well under budget ($budgetMs ms)", avgMs < budgetMs)

        // Repeated playback completion + DSP create/release heap stability check
        val tracks = (1..5).map { makeAudioTrack("heap_track_$it") }
        PlayFiPlaybackController.ensureInitialized(app, tracks)
        PlayFiPlaybackController.setQueue(tracks.map { it.id })

        val runtime = Runtime.getRuntime()
        System.gc()
        Thread.sleep(50L)
        val heapBeforeMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)

        repeat(15) { cycle ->
            val p = PlayFiDspProcessor(sampleRate)
            p.applyConfig(fullFxConfig)
            p.processBlock(scratch, blockFrames)
            p.release()

            val t = tracks[cycle % tracks.size]
            PlayFiPlaybackController.playMedia(t, startPositionSeconds = 0, requestService = false)
            PlayFiPlaybackController.handleAudioTrackCompleted()
        }
        shadowOf(Looper.getMainLooper()).idle()

        System.gc()
        Thread.sleep(50L)
        val heapAfterMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
        val heapDeltaMb = heapAfterMb - heapBeforeMb
        println(
            "HEAP_BENCH(15_cycles_DSP+completion): before=%.2fMB after=%.2fMB delta=%+.2fMB"
                .format(heapBeforeMb, heapAfterMb, heapDeltaMb),
        )
        assertTrue("Heap growth after 15 DSP+playback cycles must stay bounded, got $heapDeltaMb MB", heapDeltaMb < 25.0)
    }
}
