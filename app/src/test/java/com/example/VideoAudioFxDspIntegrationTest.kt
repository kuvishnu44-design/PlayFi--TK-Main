package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiVideoAudioSync
import com.example.audio.SubState
import com.example.audio.TrebleState
import com.example.model.SampleMediaCatalog
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoAudioFxDspIntegrationTest {

    @Test
    fun trimSkipFramesComputesSampleAccurateVideoSeekOffsets() {
        // Already past target -> skip nothing
        assertEquals(0, PlayFiVideoAudioSync.computeTrimSkipFrames(1_000_000L, 1024, 48_000, 1_000_000L))
        assertEquals(0, PlayFiVideoAudioSync.computeTrimSkipFrames(1_050_000L, 1024, 48_000, 1_000_000L))
        assertEquals(0, PlayFiVideoAudioSync.computeTrimSkipFrames(500_000L, 1024, 48_000, 0L))

        // Mid-buffer straddle at 48 kHz (10 ms = 480 frames)
        assertEquals(480, PlayFiVideoAudioSync.computeTrimSkipFrames(14_990_000L, 1024, 48_000, 15_000_000L))

        // Mid-buffer straddle at 44.1 kHz (10 ms = 441 frames)
        assertEquals(441, PlayFiVideoAudioSync.computeTrimSkipFrames(9_990_000L, 1024, 44_100, 10_000_000L))

        // Entire buffer precedes target -> skip full buffer
        assertEquals(1024, PlayFiVideoAudioSync.computeTrimSkipFrames(12_000_000L, 1024, 48_000, 15_000_000L))

        // Negative PTS never traps decoding
        assertEquals(0, PlayFiVideoAudioSync.computeTrimSkipFrames(-1L, 1024, 48_000, 15_000_000L))
    }

    @Test
    fun driftGuardResyncsOnlyAboveThresholdWithCooldown() {
        assertFalse(PlayFiVideoAudioSync.shouldResyncAudio(1_000L, 1_050L, 0L, 5_000L))
        assertFalse(PlayFiVideoAudioSync.shouldResyncAudio(1_000L, 1_120L, 0L, 5_000L))
        assertTrue(PlayFiVideoAudioSync.shouldResyncAudio(1_000L, 1_121L, 0L, 5_000L))
        assertTrue(PlayFiVideoAudioSync.shouldResyncAudio(2_500L, 2_000L, 0L, 5_000L))

        // Cooldown suppresses repeated seek thrashing
        assertFalse(PlayFiVideoAudioSync.shouldResyncAudio(2_500L, 2_000L, 4_200L, 5_000L))
        assertTrue(PlayFiVideoAudioSync.shouldResyncAudio(2_500L, 2_000L, 3_799L, 5_000L))

        // Invalid timestamps ignored
        assertFalse(PlayFiVideoAudioSync.shouldResyncAudio(-1L, 1_000L, 0L, 5_000L))
        assertFalse(PlayFiVideoAudioSync.shouldResyncAudio(1_000L, -1L, 0L, 5_000L))
    }

    @Test
    fun videoDriftHysteresisSuppressesNormalLatencyAndCatchesRealDrift() {
        // Normal AudioTrack speaker/Bluetooth latency (150–350 ms) must never trigger seek thrashing
        assertFalse(
            PlayFiVideoAudioSync.shouldResyncAudio(
                videoPosMs = 5_000L,
                audioPosMs = 4_650L,
                lastResyncElapsedMs = 0L,
                nowElapsedMs = 10_000L,
                driftThresholdMs = PlayFiVideoAudioSync.VIDEO_DRIFT_RESYNC_THRESHOLD_MS,
                cooldownMs = PlayFiVideoAudioSync.VIDEO_DRIFT_RESYNC_COOLDOWN_MS,
            ),
        )
        // Sustained large drift (> 450 ms) outside 2.5 s cooldown resyncs
        assertTrue(
            PlayFiVideoAudioSync.shouldResyncAudio(
                videoPosMs = 5_000L,
                audioPosMs = 4_500L,
                lastResyncElapsedMs = 0L,
                nowElapsedMs = 10_000L,
                driftThresholdMs = PlayFiVideoAudioSync.VIDEO_DRIFT_RESYNC_THRESHOLD_MS,
                cooldownMs = PlayFiVideoAudioSync.VIDEO_DRIFT_RESYNC_COOLDOWN_MS,
            ),
        )
        // Cooldown suppresses back-to-back seeks
        assertFalse(
            PlayFiVideoAudioSync.shouldResyncAudio(
                videoPosMs = 5_000L,
                audioPosMs = 4_000L,
                lastResyncElapsedMs = 8_000L,
                nowElapsedMs = 10_000L,
                driftThresholdMs = PlayFiVideoAudioSync.VIDEO_DRIFT_RESYNC_THRESHOLD_MS,
                cooldownMs = PlayFiVideoAudioSync.VIDEO_DRIFT_RESYNC_COOLDOWN_MS,
            ),
        )
    }

    @Test
    fun audiblePositionUsesMediaTimelineFramesWithoutSpeedSkew() {
        // 48 kHz, 9600 frames queued (200 ms of media frames) => audible is chunkPts - 200 ms
        assertEquals(
            1_800L,
            PlayFiVideoAudioSync.computeAudiblePositionMs(
                chunkPtsMs = 2_000L,
                framesWrittenSinceFlush = 48_000L,
                playbackHeadFrames = 38_400L,
                bufferCapacityFrames = 24_000L,
                sampleRate = 48_000,
                basePtsMsAtFlush = 0L,
                durationMs = 60_000L,
                trackStarted = true,
            ),
        )
        // Unreset HAL head ahead of framesWrittenSinceFlush clamps queuedFrames to 0 (no negative overflow)
        assertEquals(
            2_000L,
            PlayFiVideoAudioSync.computeAudiblePositionMs(
                chunkPtsMs = 2_000L,
                framesWrittenSinceFlush = 4_800L,
                playbackHeadFrames = 500_000L,
                bufferCapacityFrames = 24_000L,
                sampleRate = 48_000,
                basePtsMsAtFlush = 1_500L,
                durationMs = 60_000L,
                trackStarted = true,
            ),
        )
        // Before track starts, return chunkPts clamped to [basePtsMsAtFlush, durationMs]
        assertEquals(
            5_000L,
            PlayFiVideoAudioSync.computeAudiblePositionMs(
                chunkPtsMs = 4_900L,
                framesWrittenSinceFlush = 4_800L,
                playbackHeadFrames = 0L,
                bufferCapacityFrames = 24_000L,
                sampleRate = 48_000,
                basePtsMsAtFlush = 5_000L,
                durationMs = 60_000L,
                trackStarted = false,
            ),
        )
    }

    @Test
    fun videoDestinationDspProcessesEqAndSubIndependentlyWithoutCrackle() {
        val sr = 48_000f
        val frames = 512
        val baseVideoCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)

        // Verify Subwoofer (42 Hz) and Equalizer (1 kHz) both boost properly on the shared DSP processor
        fun renderToneRms(cfg: com.example.audio.AudioFxConfig, hz: Double): Double {
            val proc = PlayFiDspProcessor(sr).apply { applyConfig(cfg) }
            val buf = FloatArray(frames * 2)
            var sumSq = 0.0
            var count = 0L
            for (b in 0 until 80) {
                for (i in 0 until frames) {
                    val s = (0.25 * sin(2.0 * PI * hz * (b * frames + i) / sr)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
                if (b >= 30) {
                    for (v in buf) {
                        assertTrue("Non-finite video DSP sample", v.isFinite())
                        sumSq += v.toDouble() * v
                        count++
                    }
                }
            }
            return sqrt(sumSq / count.coerceAtLeast(1L))
        }

        val flat = baseVideoCfg.copy(
            equalizer = EqualizerState(enabled = false, gainDb = 0f, bandsDb = List(10) { 0f }),
            reverb = com.example.audio.ReverbState(enabled = false),
            sub = SubState(enabled = false),
            treble = TrebleState(enabled = false),
        )
        val subBoost = flat.copy(sub = SubState(enabled = true, volumeDb = 12f, gain32HzDb = 6f, gain42HzDb = 10f, gain52HzDb = 6f))
        val eqBoost = flat.copy(equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = listOf(0f, 0f, 0f, 0f, 0f, 8f, 0f, 0f, 0f, 0f)))

        val subRmsFlat = renderToneRms(flat, 42.0)
        val subRmsOn = renderToneRms(subBoost, 42.0)
        assertTrue("Subwoofer 42 Hz must boost video audio: flat=$subRmsFlat on=$subRmsOn", subRmsOn > subRmsFlat * 2.0)

        val eqRmsFlat = renderToneRms(flat, 1000.0)
        val eqRmsOn = renderToneRms(eqBoost, 1000.0)
        assertTrue("Equalizer 1 kHz must boost video audio: flat=$eqRmsFlat on=$eqRmsOn", eqRmsOn > eqRmsFlat * 1.8)

        // Verify seek reset preserves AudioFX config and produces clean output with zero NaNs
        val seekProc = PlayFiDspProcessor(sr).apply { applyConfig(baseVideoCfg) }
        val seekBuf = FloatArray(frames * 2) { 0.3f }
        seekProc.processBlock(seekBuf, frames)
        seekProc.resetStates()
        assertEquals(baseVideoCfg, seekProc.getCurrentConfig())
        val afterReset = FloatArray(frames * 2)
        seekProc.processBlock(afterReset, frames)
        assertTrue("Buffer after seek reset must be finite and silent", afterReset.all { it.isFinite() && abs(it) < 1e-5f })
    }

    @Test
    fun videoPlaybackPublishesLiveAudioFxUpdatesToControllerInRealTime() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = PlayFiViewModel(app)
        val audioCfgBefore = vm.uiState.value.destinationConfigs[AudioFxDestination.AUDIO]
        val video = SampleMediaCatalog.items.first { it.id == "vid_alpine_village" }

        vm.openMedia(video)
        assertEquals(AudioFxDestination.VIDEO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(vm.uiState.value.audioFxConfig, PlayFiPlaybackController.audioFxConfig.value)

        // Live video Sub Volume & Mono Sub adjustments propagate directly to PlayFiPlaybackController
        val initialSubEnabled = PlayFiPlaybackController.audioFxConfig.value.sub.enabled
        if (!initialSubEnabled) {
            vm.toggleSubEnabled()
        }
        vm.updateSubVolume(14f)
        vm.toggleMonoSubEnabled()
        assertEquals(14f, PlayFiPlaybackController.audioFxConfig.value.sub.volumeDb, 0.01f)
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.sub.monoSubEnabled)

        // Opening AudioFX panel over video keeps video config active
        vm.setAudioFxScreenVisible(true)
        vm.toggleSubEnabled()
        assertFalse(PlayFiPlaybackController.audioFxConfig.value.sub.enabled)
        vm.toggleSubEnabled()
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.sub.enabled)

        // Closing video keeps unified AudioFX active seamlessly
        vm.setAudioFxScreenVisible(false)
        vm.closeVideoOverlay()
        assertEquals(AudioFxDestination.AUDIO, vm.uiState.value.activeAudioFxDestination)
        assertEquals(14f, PlayFiPlaybackController.audioFxConfig.value.sub.volumeDb, 0.01f)
        assertTrue(PlayFiPlaybackController.audioFxConfig.value.sub.monoSubEnabled)
        assertNotEquals(audioCfgBefore, PlayFiPlaybackController.audioFxConfig.value)
    }

    @Test
    fun sessionFxConfigAndVideoDriftDeadbandRemainStable() {
        // Minor drift (< 220 ms) from unity must stay at 1.0f without triggering WSOLA ripple
        assertEquals(1.0f, PlayFiVideoAudioSync.computeDriftRateCompensation(10_200L, 10_000L, 1.0f), 1e-5f)

        val sessionFx = com.example.audio.PlayFiSessionAudioFx()
        val videoFxCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO).let { cfg ->
            cfg.copy(
                masterEnabled = true,
                sub = cfg.sub.copy(enabled = true, volumeDb = 12f, gain42HzDb = 8f),
                treble = cfg.treble.copy(enabled = true, gainDb = 6f),
            )
        }
        sessionFx.applyConfig(videoFxCfg)
        sessionFx.release()
    }
}
