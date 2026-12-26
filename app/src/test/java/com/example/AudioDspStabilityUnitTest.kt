package com.example

import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiUnderrunMonitor
import com.example.audio.PlayFiVideoAudioSync
import com.example.audio.PlayFiVolumeRampScheduler
import com.example.audio.SubState
import com.example.audio.TrebleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Comprehensive verification of all 8 PlayFi DSP stability, independence, sync,
 * low-end Android 9+ allocation/CPU, and long-duration playback requirements.
 */
class AudioDspStabilityUnitTest {

    private val sr = 48_000f

    private fun baseFlatConfig() = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
        masterEnabled = true,
        equalizer = EqualizerState(enabled = false, gainDb = 0f, bandsDb = List(EqualizerState.BAND_COUNT) { 0f }),
        reverb = com.example.audio.ReverbState(enabled = false),
        sub = SubState(enabled = false),
        treble = TrebleState(enabled = false),
    )

    private fun fillMusicalProgram(buffer: FloatArray, blockIndex: Long, frames: Int, srHz: Double = 48_000.0) {
        for (i in 0 until frames) {
            val idx = blockIndex * frames + i
            val t = idx / srHz
            val kickPhase = t % 0.5
            val kick = if (kickPhase < 0.22) {
                exp(-kickPhase * 14.0) * sin(2.0 * PI * (38.0 + 65.0 * exp(-kickPhase * 30.0)) * kickPhase)
            } else {
                0.0
            }
            val sub = 0.28 * sin(2.0 * PI * 42.0 * t) + 0.18 * sin(2.0 * PI * 52.0 * t)
            val mid = 0.20 * sin(2.0 * PI * 440.0 * t) + 0.14 * sin(2.0 * PI * 1100.0 * t)
            val air = 0.08 * sin(2.0 * PI * 4800.0 * t)
            val l = (0.35 * kick + sub + mid + air).coerceIn(-0.95, 0.95).toFloat()
            val r = (0.35 * kick + sub + mid * 0.92 + air * 1.08).coerceIn(-0.95, 0.95).toFloat()
            buffer[i * 2] = l
            buffer[i * 2 + 1] = r
        }
    }

    // Repeated Subwoofer and Mono Sub adjustments during continuous playback
    @Test
    fun scenario2_repeatedSubwooferAdjustmentsAreClickFreeAndPreserveMidrange() {
        val frames = 512
        val procWithChanges = PlayFiDspProcessor(sr)
        val procSubSweeps = PlayFiDspProcessor(sr)
        val procSubOff = PlayFiDspProcessor(sr)

        val baseNoSub = baseFlatConfig()
        procWithChanges.applyConfig(baseNoSub)
        procSubSweeps.applyConfig(baseNoSub)
        procSubOff.applyConfig(baseNoSub)

        val bufMusic = FloatArray(frames * 2)
        val bufSweep = FloatArray(frames * 2)
        val bufOff = FloatArray(frames * 2)
        var maxD2 = 0f
        var kinks = 0
        var prev1 = 0f
        var prev2 = 0f
        var sweepRmsSumSq = 0.0
        var offRmsSumSq = 0.0

        // Rapidly drag Subwoofer Volume (2..24 dB), 32/42/52 Hz sliders, and Mono Sub toggle
        for (b in 0 until 160) {
            val subVol = (2 + (b * 7) % 23).toFloat()
            val g32 = ((b * 5) % 25).toFloat()
            val g42 = ((b * 9) % 25).toFloat()
            val g52 = ((b * 11) % 25).toFloat()
            val subState = SubState(
                enabled = true,
                volumeDb = subVol,
                gain32HzDb = g32,
                gain42HzDb = g42,
                gain52HzDb = g52,
                monoSubEnabled = (b % 12) >= 6,
            )
            procWithChanges.applyConfig(baseNoSub.copy(sub = subState))
            procSubSweeps.applyConfig(baseNoSub.copy(sub = subState))

            // Music signal test: no clicks/crackles during rapid Sub adjustments
            fillMusicalProgram(bufMusic, b.toLong(), frames)
            procWithChanges.processBlock(bufMusic, frames)

            // Pure 1 kHz test: verify midrange level is unaffected by Sub sweeps
            for (i in 0 until frames) {
                val t = (b * frames + i) / sr.toDouble()
                val s = (0.28 * sin(2.0 * PI * 1000.0 * t)).toFloat()
                bufSweep[i * 2] = s; bufSweep[i * 2 + 1] = s
                bufOff[i * 2] = s; bufOff[i * 2 + 1] = s
            }
            procSubSweeps.processBlock(bufSweep, frames)
            procSubOff.processBlock(bufOff, frames)

            if (b >= 30) {
                for (i in 0 until frames) {
                    val y = bufMusic[i * 2]
                    assertTrue(y.isFinite())
                    if (b > 30 || i >= 2) {
                        val d2 = abs(y - 2f * prev1 + prev2)
                        if (d2 > maxD2) maxD2 = d2
                        if (d2 > 0.25f) kinks++
                    }
                    prev2 = prev1
                    prev1 = y

                    sweepRmsSumSq += bufSweep[i * 2].toDouble() * bufSweep[i * 2]
                    offRmsSumSq += bufOff[i * 2].toDouble() * bufOff[i * 2]
                }
            }
        }
        val midRmsDeltaDb = 20.0 * log10((sqrt(sweepRmsSumSq) / sqrt(offRmsSumSq.coerceAtLeast(1e-12))).coerceAtLeast(1e-9))
        assertEquals("Zero crackle kinks during repeated Sub adjustments (maxD2=$maxD2)", 0, kinks)
        assertTrue(
            "Subwoofer adjustments must not alter 1 kHz dry level (delta=$midRmsDeltaDb dB)",
            abs(midRmsDeltaDb) < 0.05,
        )
    }

    // 5. Video audio drift rate compensation avoids harsh seek resets
    @Test
    fun scenario5_videoDriftRateCompensationConvergesSmoothlyWithoutSeekThrashing() {
        // Within converged deadband -> exactly unity
        assertEquals(1.0f, PlayFiVideoAudioSync.computeDriftRateCompensation(10_040L, 10_000L, 1.0f), 1e-5f)
        // Below nudge threshold when already at unity -> stay at unity (ignore normal jitter)
        assertEquals(1.0f, PlayFiVideoAudioSync.computeDriftRateCompensation(10_110L, 10_000L, 1.0f), 1e-5f)
        // Once actively correcting, stay active down to CONVERGED_MS (75 ms) so it pulls all the way in
        val pullIn = PlayFiVideoAudioSync.computeDriftRateCompensation(10_100L, 10_000L, 1.015f)
        assertTrue("Active hysteresis must continue pulling drift in until <75ms: $pullIn", pullIn > 1.0f && pullIn <= 1.025f)
        // Audio lagging behind video (+300 ms) -> speed up smoothly
        val speedUp = PlayFiVideoAudioSync.computeDriftRateCompensation(10_300L, 10_000L, 1.0f)
        assertTrue("Expected slight speed-up for lag: $speedUp", speedUp in 1.005f..1.025f)
        // Audio ahead of video (-300 ms) -> slow down smoothly
        val slowDown = PlayFiVideoAudioSync.computeDriftRateCompensation(10_000L, 10_300L, 1.0f)
        assertTrue("Expected slight slow-down for lead: $slowDown", slowDown in 0.975f..0.995f)
        // Audible timestamp subtracts buffered AudioTrack queue frames accurately
        val audibleMs = PlayFiVideoAudioSync.computeAudiblePositionMs(
            chunkPtsMs = 20_500L,
            framesWrittenSinceFlush = 48_000L,
            playbackHeadFrames = 43_200L, // 4,800 frames queued = 100 ms at 48 kHz
            bufferCapacityFrames = 24_000L,
            sampleRate = 48_000,
            basePtsMsAtFlush = 0L,
            durationMs = 60_000L,
            trackStarted = true,
        )
        assertEquals(20_400L, audibleMs)
    }

    // 7. Android 9+ low-end device optimization: CPU budget & zero steady-state allocations
    @Test
    fun scenario7_lowEndCpuBudgetAndZeroSteadyStateAllocations() {
        val frames = 1024 // ~21.33 ms real-time budget at 48 kHz
        val rtBudgetNs = (frames.toDouble() / 48_000.0) * 1e9
        val proc = PlayFiDspProcessor(sr)
        val fullCfg = baseFlatConfig().copy(
            equalizer = EqualizerState(
                enabled = true,
                gainDb = 3f,
                bandsDb = listOf(4f, 3f, 2f, 0f, -1f, 0f, 2f, 3f, 4f, 4f),
            ),
            sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 12f, gain42HzDb = 10f, gain52HzDb = 8f, monoSubEnabled = true),
            treble = TrebleState(enabled = true, gainDb = 6f),
        )
        proc.applyConfig(fullCfg)
        val buf = FloatArray(frames * 2)

        // Warm up JIT thoroughly before measuring
        for (b in 0 until 200) {
            fillMusicalProgram(buf, b.toLong(), frames)
            proc.processBlock(buf, frames)
        }

        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        @Suppress("DEPRECATION")
        val tid = Thread.currentThread().id
        val allocBefore = bean?.getThreadAllocatedBytes(tid) ?: -1L
        val t0 = System.nanoTime()
        val measureBlocks = 400
        for (b in 200 until 200 + measureBlocks) {
            fillMusicalProgram(buf, b.toLong(), frames)
            proc.processBlock(buf, frames)
        }
        val elapsedNs = System.nanoTime() - t0
        val allocAfter = bean?.getThreadAllocatedBytes(tid) ?: -1L

        val avgBlockNs = elapsedNs.toDouble() / measureBlocks
        val cpuPct = (avgBlockNs / rtBudgetNs) * 100.0
        println("Scenario 7 Benchmark (1024f @ 48 kHz Full FX): avg=${"%.3f".format(avgBlockNs / 1e6)} ms (${"%.2f".format(cpuPct)}% of 21.33 ms RT budget)")
        assertTrue("Full DSP block took ${"%.2f".format(cpuPct)}% of real-time budget (limit 15%)", cpuPct < 15.0)
        if (allocBefore >= 0L && allocAfter >= 0L) {
            val bytesAllocated = allocAfter - allocBefore
            assertEquals(
                "PlayFiDspProcessor.processBlock must allocate ZERO heap bytes in steady state (got $bytesAllocated B)",
                0L,
                bytesAllocated,
            )
        }

        // Verify PlayFiVolumeRampScheduler completes multi-step fade cleanly without skipping end target
        val done = CountDownLatch(1)
        val stepsObserved = mutableListOf<Float>()
        PlayFiVolumeRampScheduler.scheduleRamp(
            startGain = 0f,
            targetGain = 1f,
            durationMs = 16,
            stepIntervalMs = 2L,
            isStillValid = { true },
            onStep = { stepsObserved.add(it) },
            onComplete = { done.countDown() },
        )
        assertTrue("Ramp failed to finish in time", done.await(1, TimeUnit.SECONDS))
        assertTrue("Ramp must emit steps and land at exact 1f", stepsObserved.isNotEmpty() && abs(stepsObserved.last() - 1f) < 1e-4f)
    }

    // 8. Long-duration continuous playback + PlayFiUnderrunMonitor adaptive prefill recovery
    @Test
    fun scenario8_longDurationDspStabilityAndUnderrunRecoveryMonitor() {
        val frames = 1024
        val totalBlocks = 12_000 // 12,000 * 1024 / 48000 = 256 seconds (>4 minutes) continuous audio
        val proc = PlayFiDspProcessor(sr)
        val cfg = baseFlatConfig().copy(
            equalizer = EqualizerState(enabled = true, gainDb = 2f, bandsDb = listOf(5f, 3f, 0f, -2f, 0f, 1f, 3f, 4f, 4f, 2f)),
            sub = SubState(enabled = true, volumeDb = 18f, gain32HzDb = 14f, gain42HzDb = 12f, gain52HzDb = 10f, monoSubEnabled = true),
        )
        proc.applyConfig(cfg)
        val buf = FloatArray(frames * 2)

        var peakMax = 0f
        for (b in 0 until totalBlocks) {
            if (b % 500 == 0 && b > 0) {
                val vol = ((b / 500) * 3 % 25).toFloat()
                proc.applyConfig(
                    cfg.copy(
                        sub = cfg.sub.copy(
                            volumeDb = vol,
                            monoSubEnabled = ((b / 500) % 2) == 0,
                        ),
                    ),
                )
            }
            fillMusicalProgram(buf, b.toLong(), frames)
            proc.processBlock(buf, frames)
            val samplePeak = maxOf(abs(buf[0]), abs(buf[frames]))
            assertTrue("Non-finite audio at long-duration block $b", buf[0].isFinite() && buf[frames].isFinite())
            if (samplePeak > peakMax) peakMax = samplePeak
        }
        assertTrue("Long-duration playback must maintain audible bounded level (peak=$peakMax)", peakMax in 0.1f..1.0f)

        // Underrun monitor escalation & reset verification
        val monitor = PlayFiUnderrunMonitor(stepMs = 40L, maxExtraPrefillMs = 180L)
        assertFalse(monitor.recordUnderruns(0))
        assertEquals(0, monitor.totalUnderruns)
        assertEquals(0L, monitor.adaptiveExtraPrefillMs)

        assertTrue(monitor.recordUnderruns(2))
        assertEquals(2, monitor.totalUnderruns)
        assertEquals(1, monitor.recoveryCount)
        assertEquals(40L, monitor.adaptiveExtraPrefillMs)

        repeat(6) { monitor.recordUnderruns(1) }
        assertEquals(8, monitor.totalUnderruns)
        assertEquals(7, monitor.recoveryCount)
        assertEquals(180L, monitor.adaptiveExtraPrefillMs)

        monitor.resetSession()
        assertEquals(0, monitor.totalUnderruns)
        assertEquals(0, monitor.recoveryCount)
        assertEquals(0L, monitor.adaptiveExtraPrefillMs)

        // Live underrun re-prefill policy verification
        // 1. Single isolated underrun while plenty of buffer remains -> smooth fade-in only, no pause/rebuffer
        assertFalse(
            monitor.shouldRebufferOnUnderrun(
                nowMs = 1_000L,
                delta = 1,
                queuedFrames = 24_000L,
                minSafeFrames = 7_680L,
                isPlayingState = true,
            ),
        )
        // 2. Second underrun within 3 s (foreground app contention) -> triggers re-prefill cushion rebuild
        assertTrue(
            monitor.shouldRebufferOnUnderrun(
                nowMs = 2_200L,
                delta = 1,
                queuedFrames = 24_000L,
                minSafeFrames = 7_680L,
                isPlayingState = true,
            ),
        )
        // 3. After >3 s recovery gap with plenty of frames, isolated underrun does not rebuffer
        assertFalse(
            monitor.shouldRebufferOnUnderrun(
                nowMs = 6_500L,
                delta = 1,
                queuedFrames = 20_000L,
                minSafeFrames = 7_680L,
                isPlayingState = true,
            ),
        )
        // 4. Low queued frames (buffer drained below min safe cushion) -> triggers rebuffer immediately
        assertTrue(
            monitor.shouldRebufferOnUnderrun(
                nowMs = 12_000L,
                delta = 1,
                queuedFrames = 4_000L,
                minSafeFrames = 7_680L,
                isPlayingState = true,
            ),
        )
        // 5. Burst underrun (delta >= 2) or non-playing HAL state -> triggers rebuffer immediately
        assertTrue(
            monitor.shouldRebufferOnUnderrun(
                nowMs = 20_000L,
                delta = 2,
                queuedFrames = 20_000L,
                minSafeFrames = 7_680L,
                isPlayingState = true,
            ),
        )
        assertTrue(
            monitor.shouldRebufferOnUnderrun(
                nowMs = 30_000L,
                delta = 1,
                queuedFrames = 20_000L,
                minSafeFrames = 7_680L,
                isPlayingState = false,
            ),
        )
        monitor.resetSession()
        assertFalse(
            monitor.shouldRebufferOnUnderrun(
                nowMs = 30_500L,
                delta = 1,
                queuedFrames = 20_000L,
                minSafeFrames = 7_680L,
                isPlayingState = true,
            ),
        )
    }
}
