package com.example

import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.SubState
import com.example.audio.TrebleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

class SignalChainCrackRegressionTest {

    private fun genMusic(start: Long, frames: Int, sr: Float = 48_000f, amp: Float = 0.85f): FloatArray {
        val out = FloatArray(frames * 2)
        val freqs = doubleArrayOf(36.7, 55.0, 110.0, 220.0, 329.63, 440.0, 880.0, 1760.0)
        val weights = doubleArrayOf(0.28, 0.22, 0.16, 0.12, 0.09, 0.07, 0.04, 0.02)
        for (i in 0 until frames) {
            val t = (start + i).toDouble() / sr
            var l = 0.0
            var r = 0.0
            for (k in freqs.indices) {
                val s = sin(2.0 * PI * freqs[k] * t)
                val pan = if (k < 2) 0.0 else if (k % 2 == 0) -0.35 else 0.35
                l += s * weights[k] * (1.0 - pan * 0.4)
                r += s * weights[k] * (1.0 + pan * 0.4)
            }
            out[i * 2] = (l * amp).toFloat()
            out[i * 2 + 1] = (r * amp).toFloat()
        }
        return out
    }

    @Test
    fun subToggleAndZeroCrossingHaveNoPhaseSnapCliffDuringEq() {
        val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
            equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = List(10) { 0f }),
            reverb = com.example.audio.ReverbState(enabled = false),
            sub = SubState(enabled = true, volumeDb = 0f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 0f),
            treble = TrebleState(enabled = false, gainDb = 0f),
        )
        val proc = PlayFiDspProcessor(48_000f)
        proc.applyConfig(base)

        var maxD1 = 0f
        var maxD2 = 0f
        var p1 = 0f
        var p2 = 0f
        for (b in 0 until 200) {
            val subVol = when {
                b in 20..59 -> 1.0f // tiny 0 -> 1 -> 0 toggle with all sub bands at 0 dB
                b in 100..139 -> 24.0f // full +24 step ON/OFF
                else -> 0.0f
            }
            val eqOn = (b / 25) % 2 == 0
            proc.applyConfig(
                base.copy(
                    equalizer = EqualizerState(eqOn, if (eqOn) 6f else 0f, List(10) { if (eqOn) 6f else 0f }),
                    sub = SubState(subVol > 0f, subVol, if (subVol > 1f) 24f else 0f, if (subVol > 1f) 24f else 0f, if (subVol > 1f) 24f else 0f),
                ),
            )
            val buf = genMusic(b * 512L, 512)
            proc.processBlock(buf, 512)
            if (b >= 2) {
                for (i in 0 until 512) {
                    val s = buf[i * 2]
                    assertTrue("Non-finite output at b$b:$i", s.isFinite() && buf[i * 2 + 1].isFinite())
                    if (b >= 3) {
                        maxD1 = max(maxD1, abs(s - p1))
                        maxD2 = max(maxD2, abs(s - 2f * p1 + p2))
                    }
                    p2 = p1
                    p1 = s
                }
            }
        }
        assertTrue("Expected zero Sub LR20 phase-snap cliff (maxD1=$maxD1, maxD2=$maxD2)", maxD1 < 0.08f)
        assertTrue("Expected zero Sub LR20 second-diff spike (maxD2=$maxD2, maxD1=$maxD1)", maxD2 < 0.03f)
    }

    @Test
    fun eqBandZeroCrossingEmitsZeroStaleResidualInSilence() {
        val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
            reverb = com.example.audio.ReverbState(enabled = false),
            sub = SubState(enabled = false),
            treble = TrebleState(enabled = false),
        )
        val proc = PlayFiDspProcessor(48_000f)
        proc.applyConfig(base.copy(equalizer = EqualizerState(true, 0f, List(10) { 20f })))
        repeat(20) { b -> proc.processBlock(genMusic(b * 512L, 512), 512) }

        proc.applyConfig(base.copy(equalizer = EqualizerState(true, 0f, List(10) { 0f })))
        repeat(60) { b -> proc.processBlock(genMusic((20 + b) * 512L, 512), 512) }
        repeat(20) { proc.processBlock(FloatArray(512 * 2), 512) }

        proc.applyConfig(base.copy(equalizer = EqualizerState(true, 0f, List(10) { 0.5f })))
        var maxResidual = 0f
        repeat(5) {
            val sb = FloatArray(512 * 2)
            proc.processBlock(sb, 512)
            for (s in sb) maxResidual = max(maxResidual, abs(s))
        }
        assertEquals(0f, maxResidual, 1e-6f)
    }

    @Test
    fun concurrentEqSubUpdatesRemainFiniteAndBounded() {
        val proc = PlayFiDspProcessor(48_000f)
        val presets = BuiltInPresets.list
        val stop = AtomicBoolean(false)
        val writer = Thread {
            var k = 0
            while (!stop.get()) {
                val p = presets[k % presets.size]
                proc.applyConfig(
                    AudioFxConfig(
                        masterEnabled = true,
                        selectedPresetId = p.id,
                        equalizer = EqualizerState((k % 3) != 0, (k % 21 - 10).toFloat(), p.bandsDb.map { (it + (k % 7 - 3)).coerceIn(-20f, 20f) }),
                        sub = SubState((k % 2) == 0, (k % 25).toFloat(), (k % 25).toFloat(), ((k * 3) % 25).toFloat(), ((k * 5) % 25).toFloat(), monoSubEnabled = (k % 4) < 2),
                        treble = TrebleState((k % 2) == 0, (k % 25).toFloat()),
                    ),
                )
                k++
            }
        }
        writer.start()
        var maxPeak = 0f
        for (b in 0 until 240) {
            val buf = genMusic(b * 512L, 512, amp = 0.90f)
            proc.processBlock(buf, 512)
            for (s in buf) {
                assertTrue("Non-finite sample during concurrent updates", s.isFinite())
                val a = abs(s)
                if (a > maxPeak) maxPeak = a
                assertTrue("Unbounded output sample: $a", a <= 1.0f)
            }
        }
        stop.set(true)
        writer.join(1000L)
        assertTrue("Expected audible non-silent output", maxPeak > 0.05f)
    }

    @Test
    fun dynamicSliderDragCpuAndCrackleBudget1024Frames() {
        val sr = 48_000f
        val frames = 1024
        val budgetMs = frames * 1000.0 / sr // 21.33 ms RT budget
        val proc = PlayFiDspProcessor(sr)
        val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        val timesMs = DoubleArray(240)
        var maxD1 = 0f
        var maxD2 = 0f
        var p1 = 0f
        var p2 = 0f
        val buf = FloatArray(frames * 2)

        // Warmup with all modules active
        proc.applyConfig(
            base.copy(
                equalizer = EqualizerState(true, 2f, List(10) { 6f }),
                sub = SubState(true, 12f, 10f, 8f, 6f),
                treble = TrebleState(true, 4f),
            ),
        )
        repeat(40) { b ->
            val g = genMusic(b * frames.toLong(), frames, sr, amp = 0.75f)
            System.arraycopy(g, 0, buf, 0, buf.size)
            proc.processBlock(buf, frames)
        }

        // Simulate aggressive simultaneous EQ + Sub + Treble slider drags and Mono Sub toggles on every block
        for (b in timesMs.indices) {
            val wave = sin(b * 0.35).toFloat()
            val eqDb = (wave * 14f).coerceIn(-20f, 20f)
            val subVol = ((wave * 0.5f + 0.5f) * 24f).coerceIn(0f, 24f)
            proc.applyConfig(
                base.copy(
                    equalizer = EqualizerState(true, eqDb * 0.3f, List(10) { idx -> (eqDb * (1f - idx * 0.08f)).coerceIn(-20f, 20f) }),
                    sub = SubState(true, subVol, subVol * 0.8f, subVol * 0.7f, subVol * 0.6f, monoSubEnabled = (b % 16) >= 8),
                    treble = TrebleState(true, (subVol * 0.5f).coerceIn(0f, 24f)),
                ),
            )
            val g = genMusic((40 + b) * frames.toLong(), frames, sr, amp = 0.75f)
            System.arraycopy(g, 0, buf, 0, buf.size)
            val t0 = System.nanoTime()
            proc.processBlock(buf, frames)
            timesMs[b] = (System.nanoTime() - t0) / 1_000_000.0

            for (i in 0 until frames) {
                val s = buf[i * 2]
                val r = buf[i * 2 + 1]
                assertTrue("Non-finite output during drag at b$b:$i", s.isFinite() && r.isFinite())
                assertTrue("Unbounded output during drag: $s/$r", abs(s) <= 1.0f && abs(r) <= 1.0f)
                if (b >= 4) {
                    maxD1 = max(maxD1, abs(s - p1))
                    maxD2 = max(maxD2, abs(s - 2f * p1 + p2))
                }
                p2 = p1
                p1 = s
            }
        }
        timesMs.sort()
        val avgMs = timesMs.average()
        val p95Ms = timesMs[(timesMs.size * 0.95).toInt()]
        println(String.format(
            "DYNAMIC DRAG (1024f, ALL ON): avg=%.3fms (%.1f%% RT) | p95=%.3fms (%.1f%% RT) | max=%.3fms | maxD1=%.4f | maxD2=%.4f",
            avgMs, avgMs / budgetMs * 100.0, p95Ms, p95Ms / budgetMs * 100.0, timesMs.last(), maxD1, maxD2,
        ))
        assertTrue("Dynamic drag avg CPU ($avgMs ms) exceeded 15% of 1024-frame RT budget", avgMs < budgetMs * 0.15)
        assertTrue("Dynamic drag crackle spike (maxD1=$maxD1, maxD2=$maxD2)", maxD1 < 0.12f && maxD2 < 0.05f)
    }
}

