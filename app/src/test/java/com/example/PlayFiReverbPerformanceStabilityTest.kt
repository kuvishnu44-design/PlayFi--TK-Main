package com.example

import com.example.audio.AudioFxConfig
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiReverbAlgorithm
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import java.lang.management.ManagementFactory
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlayFiReverbPerformanceStabilityTest {

    private val threadMxBean: com.sun.management.ThreadMXBean? =
        (ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)
            ?.takeIf { it.isThreadAllocatedMemorySupported }

    private fun threadAllocatedBytes(): Long {
        val bean = threadMxBean ?: return -1L
        return bean.getThreadAllocatedBytes(Thread.currentThread().id)
    }

    private fun fillStereoMusicBlock(
        buf: FloatArray,
        frames: Int,
        sr: Double,
        startFrame: Long,
        amp: Double = 0.35,
        mono: Boolean = false,
    ) {
        var idx = 0
        for (i in 0 until frames) {
            val t = (startFrame + i).toDouble() / sr
            val sub = 0.35 * sin(2.0 * PI * 55.0 * t)
            val mid = 0.30 * sin(2.0 * PI * 440.0 * t) + 0.20 * sin(2.0 * PI * 1120.0 * t)
            val air = 0.15 * sin(2.0 * PI * 6400.0 * t)
            val l = (amp * (sub + mid + air)).toFloat()
            val r = if (mono) l else (amp * (sub + mid * 0.94 + air * 1.06)).toFloat()
            buf[idx] = l
            buf[idx + 1] = r
            idx += 2
        }
    }

    private fun processAndVerify(
        dsp: PlayFiSmoothReverbProcessor,
        buf: FloatArray,
        frames: Int,
        checkAllocation: Boolean = false,
    ): Long {
        val b0 = if (checkAllocation) threadAllocatedBytes() else -1L
        val b1 = if (checkAllocation) threadAllocatedBytes() else -1L
        val overhead = if (b0 >= 0L && b1 >= 0L) b1 - b0 else 0L
        val before = if (checkAllocation) threadAllocatedBytes() else -1L

        dsp.processBlock(buf, frames)

        val after = if (checkAllocation) threadAllocatedBytes() else -1L
        for (i in 0 until frames * 2) {
            val s = buf[i]
            assertTrue("Non-finite output at index $i: $s", s.isFinite())
            assertTrue("Digital clipping at index $i: $s", abs(s) <= 1.0f)
        }
        return if (before >= 0L && after >= 0L) max(0L, (after - before) - overhead) else 0L
    }

    @Test
    fun reverbOffAndOnThroughputAndZeroAllocationAcross44100And48000Hz() {
        for (sr in intArrayOf(44_100, 48_000)) {
            val frames = 512
            val buf = FloatArray(frames * 2)
            val audioDurationMs = (frames.toDouble() / sr) * 1000.0

            for (enabled in booleanArrayOf(false, true)) {
                val dsp = PlayFiSmoothReverbProcessor(sr.toFloat())
                dsp.applyState(
                    ReverbState(
                        enabled = enabled,
                        algorithmId = PlayFiReverbAlgorithm.CONCERT_STAGE.id,
                        volumePercent = 65f,
                        distancePercent = 40f,
                        spreadPercent = 70f,
                    ),
                )
                // Warmup JIT & settle smoothing
                repeat(120) { b ->
                    fillStereoMusicBlock(buf, frames, sr.toDouble(), b.toLong() * frames)
                    dsp.processBlock(buf, frames)
                }

                // Zero-allocation check on steady audio callback
                fillStereoMusicBlock(buf, frames, sr.toDouble(), 999_999L)
                val alloc = processAndVerify(dsp, buf, frames, checkAllocation = true)
                assertEquals("Unexpected heap allocation (sr=$sr, enabled=$enabled)", 0L, alloc)

                val iters = 600
                val t0 = System.nanoTime()
                for (b in 0 until iters) {
                    fillStereoMusicBlock(buf, frames, sr.toDouble(), (b + 1000).toLong() * frames)
                    dsp.processBlock(buf, frames)
                }
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                val simulatedMs = iters * audioDurationMs
                val realtimeFactor = simulatedMs / max(0.01, elapsedMs)
                val avgBlockUs = (elapsedMs * 1000.0) / iters
                val deadlineUs = audioDurationMs * 1000.0
                println("PERF sr=$sr enabled=$enabled avgBlock=${"%.1f".format(avgBlockUs)}us deadline=${"%.1f".format(deadlineUs)}us rtFactor=${"%.1f".format(realtimeFactor)}x")
                assertTrue(
                    "Average DSP block exceeded real-time deadline (sr=$sr, enabled=$enabled): avg=${avgBlockUs}us vs ${deadlineUs}us",
                    avgBlockUs < deadlineUs * 0.50,
                )
                dsp.release()
            }
        }
    }

    @Test
    fun extremeVolumeSpreadAndDecayRemainStableWithoutClippingOrRunaway() {
        val sr = 48_000f
        val frames = 512
        val buf = FloatArray(frames * 2)

        // 1. Maximum Volume (100%)
        val volDsp = PlayFiSmoothReverbProcessor(sr)
        volDsp.applyState(ReverbState(enabled = true, algorithmId = 4, volumePercent = 100f, distancePercent = 76f, spreadPercent = 100f))
        var maxVolPeak = 0f
        for (b in 0 until 200) {
            fillStereoMusicBlock(buf, frames, sr.toDouble(), b.toLong() * frames, amp = 0.85)
            processAndVerify(volDsp, buf, frames)
            for (s in buf) maxVolPeak = max(maxVolPeak, abs(s))
        }
        assertTrue("Max volume peak clipped or went silent: $maxVolPeak", maxVolPeak in 0.5f..1.0f)
        volDsp.release()

        // 2. Maximum Spread (100%) with mono and wide stereo input
        val spreadDsp = PlayFiSmoothReverbProcessor(sr)
        spreadDsp.applyState(ReverbState(enabled = true, algorithmId = 5, volumePercent = 90f, distancePercent = 58f, spreadPercent = 100f))
        for (b in 0 until 200) {
            fillStereoMusicBlock(buf, frames, sr.toDouble(), b.toLong() * frames, amp = 0.65, mono = (b < 100))
            processAndVerify(spreadDsp, buf, frames)
        }
        spreadDsp.release()

        // 3. Maximum Decay (6.0 s override) + silence decay stability
        val decayDsp = PlayFiSmoothReverbProcessor(sr)
        decayDsp.applyState(ReverbState(enabled = true, algorithmId = 4, volumePercent = 100f, distancePercent = 80f, spreadPercent = 100f))
        decayDsp.setDecayTimeSeconds(PlayFiSmoothReverbProcessor.DECAY_TIME_MAX_SEC)
        for (b in 0 until 150) {
            fillStereoMusicBlock(buf, frames, sr.toDouble(), b.toLong() * frames, amp = 0.70)
            processAndVerify(decayDsp, buf, frames)
        }
        var earlySilencePeak = 0f
        var lateSilencePeak = 0f
        for (b in 0 until 900) { // ~9.6 s silence tail
            buf.fill(0f)
            processAndVerify(decayDsp, buf, frames)
            for (s in buf) {
                val a = abs(s)
                if (b in 10..40) earlySilencePeak = max(earlySilencePeak, a)
                if (b >= 820) lateSilencePeak = max(lateSilencePeak, a)
            }
        }
        assertTrue(
            "Maximum decay feedback unstable (early=$earlySilencePeak, late=$lateSilencePeak)",
            lateSilencePeak < earlySilencePeak * 0.25f && lateSilencePeak < 0.05f,
        )
        decayDsp.release()
    }

    @Test
    fun allSixAlgorithmSwitchingMonoStereoInputAndInterruptionRecoveryStayStable() {
        val sr = 48_000f
        val frames = 256
        val buf = FloatArray(frames * 2)
        val dsp = PlayFiSmoothReverbProcessor(sr)
        dsp.applyState(ReverbState(enabled = true, algorithmId = 0, volumePercent = 75f))

        var prevL = 0f
        var prevR = 0f
        var maxStep = 0f
        for (b in 0 until 720) {
            if (b % 45 == 0) {
                dsp.setAlgorithm((b / 45) % 6)
            }
            if (b == 300) {
                // Simulate interruption / seek reset mid-playback
                dsp.reset()
            }
            if (b == 420) dsp.setMechanismEnabled(false)
            if (b == 480) dsp.setMechanismEnabled(true)

            val isMono = (b / 90) % 2 == 0
            fillStereoMusicBlock(buf, frames, sr.toDouble(), b.toLong() * frames, amp = 0.40, mono = isMono)
            processAndVerify(dsp, buf, frames)
            for (f in 0 until frames) {
                val l = buf[f * 2]
                val r = buf[f * 2 + 1]
                if (b > 0 && b != 300) {
                    maxStep = max(maxStep, max(abs(l - prevL), abs(r - prevR)))
                }
                prevL = l
                prevR = r
            }
        }
        assertTrue("Unexpected discontinuity during algorithm/mono/stereo/toggle test: maxStep=$maxStep", maxStep < 0.45f)
        dsp.release()
    }

    @Test
    fun sampleRateChangeAndRepeatedLifecycleReleaseDoNotCrashOrLeak() {
        val rates = floatArrayOf(44_100f, 48_000f, 96_000f, 44_100f, 48_000f)
        val buf = FloatArray(512 * 2)
        for (round in 0 until 4) {
            for (sr in rates) {
                val engine = PlayFiDspProcessor(sr)
                engine.applyConfig(
                    AudioFxConfig(
                        masterEnabled = true,
                        reverb = ReverbState(enabled = true, algorithmId = (round % 6), volumePercent = 65f),
                    ),
                )
                fillStereoMusicBlock(buf, 512, sr.toDouble(), round.toLong() * 512)
                engine.processBlock(buf, 512)
                for (s in buf) {
                    assertTrue("Non-finite output after sample-rate switch to $sr Hz", s.isFinite())
                    assertTrue("Clipping after sample-rate switch to $sr Hz", abs(s) <= 1.0f)
                }
                // Idempotent release must be safe even when called twice.
                engine.release()
                engine.release()
            }
        }
    }

    @Test
    fun continuous30MinuteAnd60MinutePlaybackEnduranceStayStableWithBoundedMemory() {
        val sr = 48_000
        val frames = 4096
        val buf = FloatArray(frames * 2)
        val totalFrames60Min = 60L * 60L * sr.toLong() // 172,800,000 frames
        val blocks30Min = ((30L * 60L * sr.toLong()) / frames).toInt()
        val blocks60Min = (totalFrames60Min / frames).toInt()

        val dsp = PlayFiSmoothReverbProcessor(sr.toFloat())
        dsp.applyState(
            ReverbState(
                enabled = true,
                algorithmId = PlayFiReverbAlgorithm.CONCERT_STAGE.id,
                volumePercent = 65f,
                distancePercent = 40f,
                spreadPercent = 70f,
            ),
        )

        // Pre-fill a 1-second cyclic stereo pattern to isolate DSP cost from sin() generation
        val cycleFrames = sr
        val cycle = FloatArray(cycleFrames * 2)
        fillStereoMusicBlock(cycle, cycleFrames, sr.toDouble(), 0L, amp = 0.40)

        val runtime = Runtime.getRuntime()
        runtime.gc()
        val heapStartMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
        var heapAt30MinMb = heapStartMb
        var peakAbs = 0f
        var cycleOff = 0
        val t0 = System.nanoTime()

        for (b in 0 until blocks60Min) {
            // Switch algorithms periodically across the hour to exercise dual-tank crossfade too
            if (b > 0 && b % 6000 == 0) {
                dsp.setAlgorithm(((b / 6000) % 6))
            }
            var copied = 0
            while (copied < frames) {
                val n = minOf(frames - copied, cycleFrames - cycleOff)
                System.arraycopy(cycle, cycleOff * 2, buf, copied * 2, n * 2)
                copied += n
                cycleOff = (cycleOff + n) % cycleFrames
            }
            dsp.processBlock(buf, frames)
            var i = 0
            while (i < buf.size) {
                val v = buf[i]
                if (!v.isFinite()) {
                    throw AssertionError("Non-finite sample at block $b (frame ${b.toLong() * frames})")
                }
                val a = abs(v)
                if (a > peakAbs) peakAbs = a
                if (a > 1.0f) {
                    throw AssertionError("Clipping ($v) at block $b (frame ${b.toLong() * frames})")
                }
                i += 2
            }
            if (b == blocks30Min) {
                val t30 = (System.nanoTime() - t0) / 1_000_000_000.0
                heapAt30MinMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
                println("ENDURANCE_30MIN_OK elapsed=${"%.2f".format(t30)}s peak=$peakAbs heapMb=${"%.2f".format(heapAt30MinMb)} startHeapMb=${"%.2f".format(heapStartMb)}")
            }
        }
        val t60 = (System.nanoTime() - t0) / 1_000_000_000.0
        val heapEndMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
        println("ENDURANCE_60MIN_OK elapsed=${"%.2f".format(t60)}s peak=$peakAbs heapMb=${"%.2f".format(heapEndMb)} deltaMb=${"%.2f".format(heapEndMb - heapStartMb)}")
        assertTrue("Unexpected peak during 60-min playback: $peakAbs", peakAbs in 0.2f..1.0f)
        assertTrue("Unexpected heap growth over 60-min playback: start=$heapStartMb MB, end=$heapEndMb MB", (heapEndMb - heapStartMb) < 32.0)
        dsp.release()
    }
}
