package com.example

import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiGainRamp
import com.example.audio.PlayFiVolumeRampScheduler
import com.example.audio.TransportFadeEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

class PlayFiVolumeSpikeFixTest {

    private fun extremeBoostConfig(): AudioFxConfig {
        val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        return base.copy(
            masterEnabled = true,
            equalizer = base.equalizer.copy(
                enabled = true,
                gainDb = 6f,
                bandsDb = listOf(12f, 12f, 8f, 4f, 0f, 0f, 2f, 4f, 6f, 6f),
            ),
            sub = base.sub.copy(
                enabled = true,
                volumeDb = 18f,
                gain32HzDb = 18f,
                gain42HzDb = 18f,
                gain52HzDb = 18f,
            ),
            treble = base.treble.copy(
                enabled = true,
                gainDb = 10f,
            ),
        )
    }

    @Test
    fun transportFadeEnvelope_isStrictlyBoundedMonotonicAndClickFree() {
        val env = TransportFadeEnvelope(sampleRate = 48_000f, fadeInMs = 20f, fadeOutMs = 12f)
        assertEquals(0f, env.currentGain, 0f)

        var prev = 0f
        var maxStep = 0f
        for (i in 0 until 1200) {
            val g = env.nextGain()
            assertTrue("Gain out of [0,1]: $g", g in 0f..1f)
            assertTrue("Fade-in must be non-decreasing: prev=$prev cur=$g", g >= prev - 1e-6f)
            maxStep = max(maxStep, abs(g - prev))
            prev = g
        }
        assertTrue("Expected envelope to settle at unity 1f, got $prev", env.isFullyOpen)
        assertTrue("Step too large for click-free fade-in: $maxStep", maxStep < 0.002f)

        // Reverse smoothly mid-ramp to simulate rapid Pause -> Play tap
        env.beginFadeOut()
        for (i in 0 until 200) {
            val g = env.nextGain()
            assertTrue("Fade-out out of [0,1]: $g", g in 0f..1f)
            prev = g
        }
        val midFadeOut = prev
        assertTrue("Expected mid-fade value strictly between 0 and 1, got $midFadeOut", midFadeOut in 0.05f..0.95f)

        env.beginFadeIn()
        val firstAfterReverse = env.nextGain()
        assertTrue(
            "Mid-fade reversal must not jump downward or spike: mid=$midFadeOut next=$firstAfterReverse",
            abs(firstAfterReverse - midFadeOut) < 0.005f,
        )
        for (i in 0 until 1200) {
            val g = env.nextGain()
            assertTrue("Post-reversal gain out of [0,1]: $g", g in 0f..1f)
        }
        assertTrue(env.isFullyOpen)

        // resetSilent re-arms exact 0f start (seek / next / previous / track start)
        env.resetSilent()
        assertEquals(0f, env.currentGain, 0f)
        val first = env.nextGain()
        assertTrue("First sample after resetSilent should be near silence, got $first", first < 0.001f)
    }

    @Test
    fun gainRampMath_clampsAndIsMonotonicWithoutOvershoot() {
        assertEquals(0f, PlayFiGainRamp.smoothstep(-0.5f), 0f)
        assertEquals(0f, PlayFiGainRamp.smoothstep(0f), 0f)
        assertEquals(0.5f, PlayFiGainRamp.smoothstep(0.5f), 1e-5f)
        assertEquals(1f, PlayFiGainRamp.smoothstep(1f), 0f)
        assertEquals(1f, PlayFiGainRamp.smoothstep(1.5f), 0f)

        val up = PlayFiGainRamp.buildRampLevels(startGain = 0f, targetGain = 1f, steps = 12)
        assertEquals(12, up.size)
        assertEquals(1f, up.last(), 0f)
        var prev = 0f
        for (v in up) {
            assertTrue("Up ramp out of bounds: $v", v in 0f..1f)
            assertTrue("Up ramp not monotonic: prev=$prev cur=$v", v >= prev - 1e-6f)
            prev = v
        }

        val down = PlayFiGainRamp.buildRampLevels(startGain = 1f, targetGain = 0f, steps = 7)
        assertEquals(7, down.size)
        assertEquals(0f, down.last(), 0f)
        prev = 1f
        for (v in down) {
            assertTrue("Down ramp out of bounds: $v", v in 0f..1f)
            assertTrue("Down ramp not monotonic: prev=$prev cur=$v", v <= prev + 1e-6f)
            prev = v
        }
    }

    @Test
    fun dspProcessor_freshStartAndSeekResetWithEnvelope_neverSpikeOrOvershoot() {
        val sr = 48_000f
        val blockFrames = 512
        val cfg = extremeBoostConfig()
        val dsp = PlayFiDspProcessor(sr).apply { applyConfig(cfg) }
        val env = TransportFadeEnvelope(sr, fadeInMs = 18f, fadeOutMs = 12f)
        val buf = FloatArray(blockFrames * 2)

        var phase = 0.0
        val dPhase = 2.0 * PI * 55.0 / sr.toDouble()
        var overallPeak = 0f

        // 1. Fresh start under extreme positive EQ + Sub + Treble
        var firstBlockPeak = 0f
        for (blk in 0 until 20) {
            for (f in 0 until blockFrames) {
                // Deliberately start mid-waveform (cosine=1) to stress-test filter step ringing
                val sample = (kotlin.math.cos(phase).toFloat() * 0.65f) * env.nextGain()
                buf[f * 2] = sample
                buf[f * 2 + 1] = sample
                phase += dPhase
            }
            dsp.processBlock(buf, blockFrames)
            var blkPeak = 0f
            for (s in buf) {
                val a = abs(s)
                assertTrue("Non-finite sample emitted!", s.isFinite())
                assertTrue("Sample exceeded full scale: $a", a <= 1.0f)
                blkPeak = max(blkPeak, a)
            }
            if (blk == 0) firstBlockPeak = blkPeak
            overallPeak = max(overallPeak, blkPeak)
        }
        assertTrue("First block should start gently, got peak=$firstBlockPeak", firstBlockPeak < 0.70f)
        assertTrue("Overall peak exceeded 1.0f: $overallPeak", overallPeak <= 1.0f)

        // 2. Simulate Seek reset mid-track with envelope reset
        dsp.resetStates()
        env.resetSilent()
        var seekFirstBlockPeak = 0f
        var seekOverallPeak = 0f
        for (blk in 0 until 16) {
            for (f in 0 until blockFrames) {
                val sample = (kotlin.math.cos(phase).toFloat() * 0.65f) * env.nextGain()
                buf[f * 2] = sample
                buf[f * 2 + 1] = sample
                phase += dPhase
            }
            dsp.processBlock(buf, blockFrames)
            var blkPeak = 0f
            for (s in buf) {
                val a = abs(s)
                assertTrue("Post-seek non-finite sample!", s.isFinite())
                assertTrue("Post-seek sample exceeded full scale: $a", a <= 1.0f)
                blkPeak = max(blkPeak, a)
            }
            if (blk == 0) seekFirstBlockPeak = blkPeak
            seekOverallPeak = max(seekOverallPeak, blkPeak)
        }
        assertTrue("Post-seek first block should fade in gently, got $seekFirstBlockPeak", seekFirstBlockPeak < 0.70f)
        assertTrue("Post-seek overall peak exceeded 1.0f: $seekOverallPeak", seekOverallPeak <= 1.0f)
    }

    @Test
    fun dspProcessor_reapplyingIdenticalConfig_producesZeroGainSpike() {
        val sr = 48_000f
        val blockFrames = 512
        val cfg = extremeBoostConfig()
        val control = PlayFiDspProcessor(sr).apply { applyConfig(cfg) }
        val dsp = PlayFiDspProcessor(sr).apply { applyConfig(cfg) }
        val controlBuf = FloatArray(blockFrames * 2)
        val buf = FloatArray(blockFrames * 2)

        var phase = 0.0
        val dPhase = 2.0 * PI * 440.0 / sr.toDouble()

        // Warm up both DSP instances identically
        repeat(24) {
            for (f in 0 until blockFrames) {
                val s = sin(phase).toFloat() * 0.35f
                controlBuf[f * 2] = s
                controlBuf[f * 2 + 1] = s
                buf[f * 2] = s
                buf[f * 2 + 1] = s
                phase += dPhase
            }
            control.processBlock(controlBuf, blockFrames)
            dsp.processBlock(buf, blockFrames)
        }

        // Simulate repeated Play/Next/Resume re-applying identical AudioFX config
        dsp.applyConfig(cfg.copy())
        for (f in 0 until blockFrames) {
            val s = sin(phase).toFloat() * 0.35f
            controlBuf[f * 2] = s
            controlBuf[f * 2 + 1] = s
            buf[f * 2] = s
            buf[f * 2 + 1] = s
            phase += dPhase
        }
        control.processBlock(controlBuf, blockFrames)
        dsp.processBlock(buf, blockFrames)

        var maxDelta = 0f
        for (i in buf.indices) {
            maxDelta = max(maxDelta, abs(buf[i] - controlBuf[i]))
        }
        assertTrue(
            "Re-applying identical AudioFX config changed output/spiked gain: maxDelta=$maxDelta",
            maxDelta < 1e-6f,
        )
    }

    @Test
    fun volumeRampScheduler_cancelsSupersededRampOnRapidToggle() {
        val generation = AtomicLong(1L)
        val oldSteps = CopyOnWriteArrayList<Float>()
        val newSteps = CopyOnWriteArrayList<Float>()
        val doneLatch = CountDownLatch(1)

        // Start a fade-out (gen 1)
        val gen1 = generation.get()
        PlayFiVolumeRampScheduler.scheduleRamp(
            startGain = 1f,
            targetGain = 0f,
            durationMs = 20,
            stepIntervalMs = 2L,
            isStillValid = { generation.get() == gen1 },
            onStep = { oldSteps.add(it) },
        )

        // Immediately supersede with a fade-in (gen 2) simulating rapid Pause -> Play
        Thread.sleep(3L)
        val gen2 = generation.incrementAndGet()
        PlayFiVolumeRampScheduler.scheduleRamp(
            startGain = 0f,
            targetGain = 1f,
            durationMs = 16,
            stepIntervalMs = 2L,
            isStillValid = { generation.get() == gen2 },
            onStep = { newSteps.add(it) },
            onComplete = { doneLatch.countDown() },
        )

        assertTrue("Expected replacement ramp to complete promptly", doneLatch.await(500L, TimeUnit.MILLISECONDS))
        assertTrue("Old ramp should have been aborted early, got ${oldSteps.size} steps", oldSteps.size < 10)
        assertTrue("New ramp should have reached unity 1f", newSteps.isNotEmpty() && newSteps.last() == 1f)
    }
}
