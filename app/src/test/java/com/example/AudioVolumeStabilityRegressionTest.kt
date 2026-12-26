package com.example

import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Regression suite verifying PlayFi's audio volume stability during Equalizer and Sub Bass
 * adjustments (individual bands, EQ Gain, Sub Volume 0->1->24 dB, 32/42/52 Hz, zero-crossings,
 * rapid concurrent slider movements, and combined EQ + Sub + Treble + Reverb playback).
 */
class AudioVolumeStabilityRegressionTest {

    private val sr = 48_000.0
    private fun db(x: Double): Double = 20.0 * log10(x.coerceAtLeast(1e-9))

    private fun baseConfig(): AudioFxConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
        masterEnabled = true,
        equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = List(EqualizerState.BAND_COUNT) { 0f }),
        reverb = ReverbState(enabled = false),
        sub = SubState(enabled = true, volumeDb = 0f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 0f),
        treble = TrebleState(enabled = false, gainDb = 0f),
    )

    private fun hannDftAmp(buf: FloatArray, frames: Int, freqHz: Double): Double {
        var c = 0.0
        var s = 0.0
        var wSum = 0.0
        val w = 2.0 * PI * freqHz / sr
        for (i in 0 until frames) {
            val win = 0.5 * (1.0 - cos(2.0 * PI * i / (frames - 1)))
            val y = buf[i * 2].toDouble() * win
            c += y * cos(w * i)
            s += y * sin(w * i)
            wSum += win
        }
        return sqrt(c * c + s * s) * 2.0 / wSum
    }

    @Test
    fun subVolumeFromZeroToOneDbHasZeroCombFilterDipAtMidOrBass() {
        val base = baseConfig()
        val proc = PlayFiDspProcessor(sr.toFloat())
        proc.applyConfig(base)

        val frames = 512
        val warmBlocks = 40
        // Warm up with Sub enabled at 0 dB
        repeat(warmBlocks) { b ->
            val buf = FloatArray(frames * 2)
            for (i in 0 until frames) {
                val t = (b * frames + i) / sr
                val s = (0.25 * sin(2.0 * PI * 52.0 * t) + 0.18 * sin(2.0 * PI * 1000.0 * t)).toFloat()
                buf[i * 2] = s; buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, frames)
        }

        // Toggle Sub Volume 0 -> 1 dB -> 0 dB while measuring 1000 Hz midrange stability and step continuity
        var maxMidDipDb = 0.0
        var maxD2 = 0f
        var p1 = 0f
        var p2 = 0f
        for (b in 0 until 80) {
            val vol = if (b in 10..49) 1f else 0f
            proc.applyConfig(base.copy(sub = base.sub.copy(volumeDb = vol)))
            val dry = FloatArray(frames * 2)
            for (i in 0 until frames) {
                val t = ((warmBlocks + b) * frames + i) / sr
                val s = (0.25 * sin(2.0 * PI * 52.0 * t) + 0.18 * sin(2.0 * PI * 1000.0 * t)).toFloat()
                dry[i * 2] = s; dry[i * 2 + 1] = s
            }
            val out = dry.clone()
            proc.processBlock(out, frames)
            val midDb = db(hannDftAmp(out, frames, 1000.0) / hannDftAmp(dry, frames, 1000.0))
            if (abs(midDb) > maxMidDipDb) maxMidDipDb = abs(midDb)
            for (i in 0 until frames) {
                val y = out[i * 2]
                assertTrue("Non-finite output", y.isFinite())
                if (b > 0 || i >= 2) maxD2 = max(maxD2, abs(y - 2f * p1 + p2))
                p2 = p1
                p1 = y
            }
        }
        assertTrue("1 kHz midrange dipped during 0->1 dB Sub change: ${maxMidDipDb} dB", maxMidDipDb < 0.08)
        assertTrue("Discontinuity detected during 0->1 dB Sub change: maxD2=$maxD2", maxD2 < 0.03f)
    }

    @Test
    fun allTenEqBandsAndZeroCrossingsTransitionSmoothlyWithoutPops() {
        val base = baseConfig()
        val frames = 256
        val proc = PlayFiDspProcessor(sr.toFloat())
        proc.applyConfig(base)

        // Warmup with multi-tone audio
        repeat(40) { b ->
            val buf = FloatArray(frames * 2)
            for (i in 0 until frames) {
                val t = (b * frames + i) / sr
                val s = (0.14 * sin(2.0 * PI * 42.0 * t) +
                    0.14 * sin(2.0 * PI * 256.0 * t) +
                    0.14 * sin(2.0 * PI * 1000.0 * t) +
                    0.08 * sin(2.0 * PI * 6000.0 * t)).toFloat()
                buf[i * 2] = s; buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, frames)
        }

        var maxPeak = 0f
        var maxD2 = 0f
        var p1 = 0f
        var p2 = 0f
        var frameIdx = 40L * frames

        // Sweep every single EQ band from -12 dB -> 0 dB -> +12 dB -> 0 dB live
        for (band in 0 until EqualizerState.BAND_COUNT) {
            for (step in 0 until 24) {
                val dbVal = when {
                    step < 6 -> -12f + step * 2f
                    step < 12 -> (step - 6) * 2f
                    step < 18 -> 12f - (step - 12) * 2f
                    else -> 0f
                }
                val bands = MutableList(EqualizerState.BAND_COUNT) { 0f }.apply { this[band] = dbVal }
                proc.applyConfig(base.copy(equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = bands)))
                val buf = FloatArray(frames * 2)
                for (i in 0 until frames) {
                    val t = (frameIdx + i) / sr
                    val s = (0.14 * sin(2.0 * PI * 42.0 * t) +
                        0.14 * sin(2.0 * PI * 256.0 * t) +
                        0.14 * sin(2.0 * PI * 1000.0 * t) +
                        0.08 * sin(2.0 * PI * 6000.0 * t)).toFloat()
                    buf[i * 2] = s; buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
                for (i in 0 until frames) {
                    val l = buf[i * 2]
                    val r = buf[i * 2 + 1]
                    assertTrue("Non-finite sample on EQ band $band step $step", l.isFinite() && r.isFinite())
                    maxPeak = max(maxPeak, max(abs(l), abs(r)))
                    if (band > 0 || step > 0 || i >= 2) {
                        maxD2 = max(maxD2, abs(l - 2f * p1 + p2))
                    }
                    p2 = p1
                    p1 = l
                }
                frameIdx += frames
            }
        }
        assertTrue("Clipping during EQ band sweep: peak=$maxPeak", maxPeak <= 1.0f)
        // High-frequency 6 kHz signal naturally has d2 ~ 0.05; ensure no pop/zipper spikes above smooth envelope
        assertTrue("Audible pop/zipper spike during EQ sweep: maxD2=$maxD2", maxD2 < 0.12f)
    }

    @Test
    fun subBassAdjustmentsAndToggleOffWithEqReverbTrebleStayBoundedAndStable() {
        val base = baseConfig().copy(
            equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = listOf(8f, 5f, 0f, 0f, 0f, 0f, 0f, 2f, 4f, 5f)),
            reverb = ReverbState(enabled = true, volumePercent = 22f, distancePercent = 49f, spreadPercent = 78f),
            treble = TrebleState(enabled = true, gainDb = 4f),
        )
        val proc = PlayFiDspProcessor(sr.toFloat())
        proc.applyConfig(base)

        val frames = 512
        var maxPeak = 0f
        var maxD1 = 0f
        var p1 = 0f
        for (b in 0 until 180) {
            val subEnabled = b !in 110..139
            val subVol = when {
                b < 20 -> 0f
                b < 60 -> ((b - 20) * 0.6f).coerceIn(0f, 24f)
                b < 110 -> 24f
                b < 140 -> 0f
                else -> 18f
            }
            val g32 = (12f + 12f * sin(b * 0.25)).toFloat().coerceIn(0f, 24f)
            val g42 = (12f + 12f * cos(b * 0.20)).toFloat().coerceIn(0f, 24f)
            val g52 = (10f + 10f * sin(b * 0.30)).toFloat().coerceIn(0f, 24f)
            proc.applyConfig(
                base.copy(
                    sub = SubState(
                        enabled = subEnabled,
                        volumeDb = subVol,
                        gain32HzDb = g32,
                        gain42HzDb = g42,
                        gain52HzDb = g52,
                        monoSubEnabled = (b % 40) < 20,
                    ),
                ),
            )
            val buf = FloatArray(frames * 2)
            for (i in 0 until frames) {
                val t = (b * frames + i) / sr
                val s = (0.28 * sin(2.0 * PI * 42.0 * t) +
                    0.16 * sin(2.0 * PI * 96.0 * t) +
                    0.14 * sin(2.0 * PI * 440.0 * t) +
                    0.06 * sin(2.0 * PI * 5000.0 * t)).toFloat()
                buf[i * 2] = s; buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, frames)
            for (i in 0 until frames) {
                val l = buf[i * 2]
                val r = buf[i * 2 + 1]
                assertTrue("Non-finite sample at block $b:$i", l.isFinite() && r.isFinite())
                maxPeak = max(maxPeak, max(abs(l), abs(r)))
                if (b >= 2) maxD1 = max(maxD1, abs(l - p1))
                p1 = l
            }
        }
        assertTrue("Clipping during Sub+EQ+Reverb+Treble sweep: peak=$maxPeak", maxPeak <= 1.0f)
        assertTrue("Step click during Sub sweep/toggle: maxD1=$maxD1", maxD1 < 0.25f)
    }

    @Test
    fun concurrentRapidEqAndSubUpdatesProduceZeroNansOrClipping() {
        val base = baseConfig()
        val proc = PlayFiDspProcessor(sr.toFloat())
        val stop = AtomicBoolean(false)
        val writer = Thread {
            var k = 0
            while (!stop.get()) {
                val v = ((k % 41) - 20).toFloat()
                val sv = (k % 25).toFloat()
                proc.applyConfig(
                    base.copy(
                        equalizer = EqualizerState(enabled = true, gainDb = (v * 0.4f).coerceIn(-20f, 20f), bandsDb = List(10) { v }),
                        sub = SubState(enabled = (k % 5) != 0, volumeDb = sv, gain32HzDb = sv, gain42HzDb = sv, gain52HzDb = sv),
                        treble = TrebleState(enabled = true, gainDb = (sv * 0.5f).coerceIn(0f, 24f)),
                        reverb = ReverbState(enabled = true, volumePercent = 22f, distancePercent = 49f, spreadPercent = 78f),
                    ),
                )
                k++
            }
        }
        writer.start()
        val frames = 512
        var maxPeak = 0f
        for (b in 0 until 200) {
            val buf = FloatArray(frames * 2)
            for (i in 0 until frames) {
                val t = (b * frames + i) / sr
                val s = (0.30 * sin(2.0 * PI * 42.0 * t) + 0.20 * sin(2.0 * PI * 1000.0 * t)).toFloat()
                buf[i * 2] = s; buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, frames)
            for (s in buf) {
                assertTrue("Non-finite sample under concurrent slider updates", s.isFinite())
                val a = abs(s)
                if (a > maxPeak) maxPeak = a
                assertTrue("Output exceeded [-1, 1]: $a", a <= 1.0f)
            }
        }
        stop.set(true)
        writer.join(1000L)
        assertTrue("Expected audible output", maxPeak > 0.1f)
    }

    @Test
    fun beatKickWithHotEqAndSubMaintainsStableMidrangeWithoutPumping() {
        val base = baseConfig().copy(
            equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = listOf(12f, 8f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
            sub = SubState(enabled = true, volumeDb = 20f, gain32HzDb = 12f, gain42HzDb = 16f, gain52HzDb = 10f),
            reverb = ReverbState(enabled = false),
            treble = TrebleState(enabled = false),
        )
        val proc = PlayFiDspProcessor(sr.toFloat())
        proc.applyConfig(base)
        val frames = 240 // exact 5 ms window (5 cycles of 1000 Hz)
        var minMid = Double.MAX_VALUE
        var maxMid = 0.0
        for (b in 0 until 240) {
            val buf = FloatArray(frames * 2)
            for (i in 0 until frames) {
                val n = b * frames + i
                val t = n / sr
                val cycle = n % 24_000
                // Smooth raised-cosine kick pulse every 0.5 s + steady 1 kHz vocal tone
                val kickEnv = when {
                    cycle < 480 -> 0.55 * (0.5 - 0.5 * cos(PI * cycle / 480.0))
                    cycle < 5760 -> 0.55
                    cycle < 6240 -> 0.55 * (0.5 + 0.5 * cos(PI * (cycle - 5760) / 480.0))
                    else -> 0.0
                }
                val s = (kickEnv * sin(2.0 * PI * 42.0 * t) + 0.18 * sin(2.0 * PI * 1000.0 * t)).toFloat()
                buf[i * 2] = s; buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, frames)
            if (b >= 60) {
                val m = hannDftAmp(buf, frames, 1000.0)
                if (m < minMid) minMid = m
                if (m > maxMid) maxMid = m
            }
        }
        val midPumpDb = db(maxMid / minMid)
        assertEquals("Midrange pumped excessively during hot EQ+Sub kick hits: ${midPumpDb} dB", true, midPumpDb < 2.2)
    }
}
