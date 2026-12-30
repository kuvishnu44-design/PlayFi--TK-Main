package com.example

import com.example.audio.AudioFxConfig
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiReverbAlgorithm
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mandatory measured DSP verification covering all 8 requested test cases:
 *  1. Sub Bass OFF vs ON
 *  2. Sub Bass volume from minimum (0 dB) to maximum (24 dB)
 *  3. 32 Hz, 42 Hz, and 52 Hz independently (plus 64 Hz isolation)
 *  4. Live frequency adjustments while music is playing
 *  5. Reverb ON independently (including send sub-bass rejection)
 *  6. Sub Bass ON + Reverb ON simultaneously
 *  7. Continuous adjustments to both effects simultaneously
 *  8. Long-duration playback at maximum settings (RMS, peak, clipping, discontinuities, callback timing)
 */
class SubBassReverbMeasuredVerificationTest {

    private val sr = 48_000.0
    private val block = 512

    private fun db(ratio: Double): Double = 20.0 * log10(ratio.coerceAtLeast(1e-12))

    private fun flatConfig(): AudioFxConfig = AudioFxConfig(
        masterEnabled = true,
        equalizer = EqualizerState(enabled = false, gainDb = 0f, bandsDb = List(10) { 0f }),
        reverb = ReverbState(enabled = false),
        sub = SubState(enabled = false),
        treble = TrebleState(enabled = false),
    )

    private fun measureTone(freqHz: Double, cfg: AudioFxConfig, amp: Double): Triple<Double, Float, Int> {
        val dsp = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(cfg) }
        val buf = FloatArray(block * 2)
        val warmup = 48_000
        val measure = 48_000
        var sq = 0.0
        var peak = 0f
        var clipped = 0
        var n = 0
        var pos = 0
        while (pos < warmup + measure) {
            val chunk = min(block, warmup + measure - pos)
            for (i in 0 until chunk) {
                val s = (amp * sin(2.0 * PI * freqHz * (pos + i) / sr)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            dsp.processBlock(buf, chunk)
            if (pos >= warmup) {
                for (i in 0 until chunk) {
                    val l = buf[i * 2]
                    assertTrue("Non-finite sample at $freqHz Hz", l.isFinite())
                    val a = abs(l)
                    if (a > peak) peak = a
                    if (a > 1.0f) clipped++
                    sq += l.toDouble() * l.toDouble()
                    n++
                }
            }
            pos += chunk
        }
        dsp.release()
        return Triple(sqrt(sq / n), peak, clipped)
    }

    private fun musicSample(frame: Int, scale: Double = 0.50): Pair<Float, Float> {
        val t = frame / sr
        val beat = t % 0.5
        val kickEnv = if (beat < 0.01) beat / 0.01 else kotlin.math.exp(-(beat - 0.01) * 9.0)
        val sub = 0.36 * kickEnv * sin(2.0 * PI * 42.0 * t)
        val sub52 = 0.14 * sin(2.0 * PI * 52.0 * t)
        val bass80 = 0.16 * sin(2.0 * PI * 80.0 * t)
        val mid = 0.22 * sin(2.0 * PI * 440.0 * t)
        val vocal = 0.20 * sin(2.0 * PI * 1200.0 * t)
        val air = 0.08 * sin(2.0 * PI * 4200.0 * t)
        val l = (scale * (sub + sub52 + bass80 + mid + vocal + air)).coerceIn(-0.98, 0.98).toFloat()
        val r = (scale * (sub + sub52 + 0.95 * bass80 + 1.04 * mid + 0.96 * vocal + air)).coerceIn(-0.98, 0.98).toFloat()
        return l to r
    }

    private fun dftMag(samples: DoubleArray, start: Int, count: Int, freqHz: Double): Double {
        var re = 0.0
        var im = 0.0
        val w = 2.0 * PI * freqHz / sr
        var wSum = 0.0
        for (i in 0 until count) {
            val hw = 0.5 * (1.0 - kotlin.math.cos(2.0 * PI * i / (count - 1).coerceAtLeast(1)))
            val x = samples[start + i] * hw
            re += x * kotlin.math.cos(w * i)
            im += x * sin(w * i)
            wSum += hw
        }
        return 2.0 * sqrt(re * re + im * im) / wSum
    }

    @Test
    fun runAll8MandatoryDspMeasurements() {
        val base = flatConfig()

        // --- TEST 1: Sub Bass OFF vs ON ---
        println("=== TEST 1: Sub Bass OFF vs ON (42 Hz @ amp=0.05 & 0.25) ===")
        for (amp in listOf(0.05, 0.25)) {
            val (dryRms, dryPk, _) = measureTone(42.0, base, amp)
            val (onRms, onPk, onClip) = measureTone(42.0, base.copy(sub = SubState(true, 18f, 12f, 12f, 12f)), amp)
            val gainDb = db(onRms / dryRms)
            println(String.format("amp=%.2f | OFF rms=%.4f pk=%.4f | ON rms=%.4f pk=%.4f | gain=%+.2f dB | clip=%d", amp, dryRms, dryPk, onRms, onPk, gainDb, onClip))
            assertEquals(0, onClip)
            assertTrue("Sub ON must strongly boost 42 Hz at amp=$amp ($gainDb dB)", gainDb > 10.0)
        }

        // --- TEST 2: Sub Bass volume min (0 dB) to max (24 dB) ---
        println("=== TEST 2: Sub Bass Volume Progression (42 Hz @ amp=0.05) ===")
        val dry42 = measureTone(42.0, base, 0.05).first
        var prevDb = Double.NEGATIVE_INFINITY
        for (vol in listOf(0f, 6f, 12f, 18f, 24f)) {
            val (rms, pk, clip) = measureTone(42.0, base.copy(sub = SubState(true, vol, 0f, 0f, 0f)), 0.05)
            val g = db(rms / dry42)
            println(String.format("Vol=%2.0f dB | rms=%.4f | peak=%.4f | gain=%+6.2f dB | clip=%d", vol, rms, pk, g, clip))
            assertEquals(0, clip)
            if (vol == 0f) {
                assertTrue("Vol=0 dB must be bypassed ($g dB)", abs(g) < 0.05)
            } else {
                assertTrue("Volume progression must strictly increase at $vol dB ($g vs $prevDb)", g > prevDb + 1.5)
            }
            prevDb = g
        }
        assertTrue("Max Vol=24 dB must deliver >= 9.5 dB base boost (got $prevDb dB)", prevDb >= 9.5)

        // --- TEST 3: 32 Hz, 42 Hz, 52 Hz independently (+ 64 Hz isolation) ---
        println("=== TEST 3: Independent 32 / 42 / 52 Hz Controls (Vol=16 dB, Band=+12 dB @ amp=0.04) ===")
        val freqs = listOf(32.0, 42.0, 52.0, 64.0)
        val dryByFreq = freqs.associateWith { measureTone(it, base, 0.04).first }
        for ((name, sub, center) in listOf(
            Triple("32Hz+12", SubState(true, 16f, 12f, 0f, 0f), 32.0),
            Triple("42Hz+12", SubState(true, 16f, 0f, 12f, 0f), 42.0),
            Triple("52Hz+12", SubState(true, 16f, 0f, 0f, 12f), 52.0),
        )) {
            val gains = freqs.associateWith { f -> db(measureTone(f, base.copy(sub = sub), 0.04).first / dryByFreq[f]!!) }
            println(String.format("%-8s | 32:%+6.2f | 42:%+6.2f | 52:%+6.2f | 64:%+6.2f dB", name, gains[32.0], gains[42.0], gains[52.0], gains[64.0]))
            assertTrue("$name center must be > 12.5 dB (got ${gains[center]})", gains[center]!! > 12.5)
            assertTrue("$name 64 Hz isolation must be < 1.0 dB (got ${gains[64.0]})", gains[64.0]!! < 1.0)
        }

        // --- TEST 4: Live frequency adjustments while music is playing ---
        println("=== TEST 4: Live 32/42/52 Hz Adjustments During Music ===")
        run {
            val dsp = PlayFiDspProcessor(sr.toFloat())
            val buf = FloatArray(block * 2)
            var frame = 0
            var prevL = 0f; var prev2L = 0f
            var maxD1 = 0f; var maxD2 = 0f; var peak = 0f; var clip = 0
            val steps = 120
            for (b in 0 until steps) {
                val g32 = ((b % 25) * 1.0f).coerceIn(0f, 24f)
                val g42 = (((b + 8) % 25) * 1.0f).coerceIn(0f, 24f)
                val g52 = (((b + 16) % 25) * 1.0f).coerceIn(0f, 24f)
                dsp.applyConfig(base.copy(sub = SubState(true, 20f, g32, g42, g52)))
                for (i in 0 until block) {
                    val (l, r) = musicSample(frame++, scale = 0.55)
                    buf[i * 2] = l; buf[i * 2 + 1] = r
                }
                dsp.processBlock(buf, block)
                for (i in 0 until block) {
                    val l = buf[i * 2]
                    assertTrue(l.isFinite())
                    peak = max(peak, abs(l))
                    if (abs(l) > 1.0f) clip++
                    if (frame > 2048) {
                        maxD1 = max(maxD1, abs(l - prevL))
                        maxD2 = max(maxD2, abs(l - 2f * prevL + prev2L))
                    }
                    prev2L = prevL; prevL = l
                }
            }
            println(String.format("Live freq sweep | peak=%.4f | clip=%d | maxD1=%.4f | maxD2=%.4f", peak, clip, maxD1, maxD2))
            assertEquals(0, clip)
            assertTrue("Live freq sweep maxD1=$maxD1", maxD1 < 0.35f)
            assertTrue("Live freq sweep maxD2=$maxD2", maxD2 < 0.25f)
            dsp.release()
        }

        // --- TEST 5: Reverb ON independently (+ 42/52 Hz send rejection) ---
        println("=== TEST 5: Reverb ON Independently (4th-order Butterworth Send HPF @ 160 Hz) ===")
        run {
            fun measureReverbTail(freqHz: Double): Double {
                val rev = PlayFiSmoothReverbProcessor(sr.toFloat())
                rev.applyState(ReverbState(true, 100f, 100f, 100f, PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id))
                val buf = FloatArray(256 * 2)
                repeat(30) { rev.processBlock(buf, 256) }
                val burst = (sr * 0.6).toInt()
                val fadeLen = (sr * 0.025).toInt()
                val tail = (sr * 0.4).toInt()
                var sq = 0.0; var n = 0; var pos = 0
                while (pos < burst + tail) {
                    val chunk = min(256, burst + tail - pos)
                    for (i in 0 until chunk) {
                        val idx = pos + i
                        val env = when {
                            idx < fadeLen -> 0.5 * (1.0 - kotlin.math.cos(PI * idx / fadeLen))
                            idx < burst - fadeLen -> 1.0
                            idx < burst -> 0.5 * (1.0 + kotlin.math.cos(PI * (idx - (burst - fadeLen)) / fadeLen))
                            else -> 0.0
                        }
                        val s = (0.35 * env * sin(2.0 * PI * freqHz * idx / sr)).toFloat()
                        buf[i * 2] = s; buf[i * 2 + 1] = s
                    }
                    rev.processBlockRange(buf, 0, chunk, applyOutputCeiling = false)
                    for (i in 0 until chunk) {
                        val idx = pos + i
                        if (idx in (burst + 2048) until (burst + (sr * 0.3).toInt())) {
                            val l = buf[i * 2].toDouble()
                            sq += l * l; n++
                        }
                    }
                    pos += chunk
                }
                rev.release()
                return sqrt(sq / n.coerceAtLeast(1))
            }
            val t32 = measureReverbTail(32.0)
            val t42 = measureReverbTail(42.0)
            val t52 = measureReverbTail(52.0)
            val t1k = measureReverbTail(1000.0)
            val rej42 = db(t42 / t1k)
            val rej52 = db(t52 / t1k)
            println(String.format("Tail RMS | 32Hz=%.6f (%+.1fdB) | 42Hz=%.6f (%+.1fdB) | 52Hz=%.6f (%+.1fdB) | 1kHz=%.6f", t32, db(t32 / t1k), t42, rej42, t52, rej52, t1k))
            assertTrue("Expected >= 40 dB rejection at 42 Hz, got $rej42 dB", rej42 <= -40.0)
            assertTrue("Expected >= 34 dB rejection at 52 Hz, got $rej52 dB", rej52 <= -34.0)
            assertTrue("Expected healthy 1 kHz reverb tail ($t1k)", t1k > 0.05)
        }

        // --- TEST 6: Sub Bass ON + Reverb ON simultaneously on real music ---
        println("=== TEST 6: Sub Bass ON + Reverb ON Simultaneously (Realistic Music, scale=0.55) ===")
        run {
            val totalFrames = (sr * 3.0).toInt()
            val dryOut = DoubleArray(totalFrames)
            val revOnlyOut = DoubleArray(totalFrames)
            val subRevOut = DoubleArray(totalFrames)
            val revCfg = ReverbState(true, 75f, 75f, 85f, PlayFiReverbAlgorithm.CONCERT_STAGE.id)
            val maxSub = SubState(true, 24f, 24f, 24f, 24f)

            fun runMusic(cfg: AudioFxConfig, dest: DoubleArray): Triple<Float, Int, Float> {
                val dsp = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(cfg) }
                val buf = FloatArray(block * 2)
                var pos = 0; var pk = 0f; var clip = 0; var maxD1 = 0f; var prev = 0f
                while (pos < totalFrames) {
                    val chunk = min(block, totalFrames - pos)
                    for (i in 0 until chunk) {
                        val (l, r) = musicSample(pos + i, scale = 0.55)
                        buf[i * 2] = l; buf[i * 2 + 1] = r
                    }
                    dsp.processBlock(buf, chunk)
                    for (i in 0 until chunk) {
                        val l = buf[i * 2]
                        assertTrue(l.isFinite())
                        dest[pos + i] = l.toDouble()
                        pk = max(pk, abs(l))
                        if (abs(l) > 1.0f) clip++
                        if (pos + i > 1024) maxD1 = max(maxD1, abs(l - prev))
                        prev = l
                    }
                    pos += chunk
                }
                dsp.release()
                return Triple(pk, clip, maxD1)
            }
            val (_, _, _) = runMusic(base, dryOut)
            val (revPk, revClip, _) = runMusic(base.copy(reverb = revCfg), revOnlyOut)
            val (bothPk, bothClip, bothD1) = runMusic(base.copy(sub = maxSub, reverb = revCfg), subRevOut)
            val winStart = (sr * 1.5).toInt()
            val winLen = (sr * 1.0).toInt()
            val d42Dry = dftMag(dryOut, winStart, winLen, 42.0)
            val d42Rev = dftMag(revOnlyOut, winStart, winLen, 42.0)
            val d42Both = dftMag(subRevOut, winStart, winLen, 42.0)
            val d1kRev = dftMag(revOnlyOut, winStart, winLen, 1200.0)
            val d1kBoth = dftMag(subRevOut, winStart, winLen, 1200.0)
            val subBoostDb = db(d42Both / d42Rev)
            val vocalShiftDb = db(d1kBoth / d1kRev)
            println(String.format("42Hz DFT | Dry=%.4f | RevOnly=%.4f | Sub+Rev=%.4f (Sub boost=%+.2f dB)", d42Dry, d42Rev, d42Both, subBoostDb))
            println(String.format("1.2kHz DFT | RevOnly=%.4f | Sub+Rev=%.4f (shift=%+.2f dB) | revPk=%.4f bothPk=%.4f maxD1=%.4f clip=%d/%d", d1kRev, d1kBoth, vocalShiftDb, revPk, bothPk, bothD1, revClip, bothClip))
            assertEquals(0, revClip)
            assertEquals(0, bothClip)
            assertTrue("Sub+Rev must visibly boost 42 Hz on real music (got $subBoostDb dB)", subBoostDb > 4.5)
            assertTrue("Sub+Rev must not crush 1.2 kHz vocals (shift=$vocalShiftDb dB)", abs(vocalShiftDb) < 1.2)
            assertTrue("Sub+Rev maxD1 too high: $bothD1", bothD1 < 0.45f)
        }

        // --- TEST 7: Continuous simultaneous adjustments to both effects ---
        println("=== TEST 7: Continuous Simultaneous Sub + Reverb Sweeps ===")
        run {
            val dsp = PlayFiDspProcessor(sr.toFloat())
            val buf = FloatArray(block * 2)
            var frame = 0; var pk = 0f; var clip = 0; var maxD1 = 0f; var prev = 0f
            for (b in 0 until 200) {
                val vol = ((b * 1.1f) % 25f).coerceIn(0f, 24f)
                val g32 = ((b * 1.7f) % 25f).coerceIn(0f, 24f)
                val g42 = ((b * 2.3f) % 25f).coerceIn(0f, 24f)
                val g52 = ((b * 2.9f) % 25f).coerceIn(0f, 24f)
                val rVol = ((b * 3.1f) % 101f).coerceIn(0f, 100f)
                val rDist = ((b * 4.3f) % 101f).coerceIn(0f, 100f)
                val rSpread = ((b * 5.1f) % 101f).coerceIn(0f, 100f)
                dsp.applyConfig(
                    base.copy(
                        sub = SubState(true, vol, g32, g42, g52),
                        reverb = ReverbState(true, rVol, rDist, rSpread, b % 6),
                    ),
                )
                for (i in 0 until block) {
                    val (l, r) = musicSample(frame++, scale = 0.55)
                    buf[i * 2] = l; buf[i * 2 + 1] = r
                }
                dsp.processBlock(buf, block)
                for (i in 0 until block) {
                    val l = buf[i * 2]
                    assertTrue(l.isFinite())
                    pk = max(pk, abs(l))
                    if (abs(l) > 1.0f) clip++
                    if (frame > 2048) maxD1 = max(maxD1, abs(l - prev))
                    prev = l
                }
            }
            println(String.format("Simultaneous sweep | peak=%.4f | clip=%d | maxD1=%.4f", pk, clip, maxD1))
            assertEquals(0, clip)
            assertTrue("Simultaneous sweep maxD1=$maxD1", maxD1 < 0.45f)
            dsp.release()
        }

        // --- TEST 8: Long-duration playback at MAX settings + callback timing ---
        println("=== TEST 8: 20s Long-Duration Soak @ MAX Sub + MAX Reverb (512 frames = 10.67 ms RT budget) ===")
        run {
            val dsp = PlayFiDspProcessor(sr.toFloat())
            dsp.applyConfig(
                base.copy(
                    sub = SubState(true, 24f, 24f, 24f, 24f, monoSubEnabled = true),
                    reverb = ReverbState(true, 100f, 100f, 100f, PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id),
                ),
            )
            val buf = FloatArray(block * 2)
            val blocks = ((sr * 20.0) / block).toInt()
            val timesUs = LongArray(blocks)
            var frame = 0; var pk = 0f; var clip = 0; var maxD1 = 0f; var maxD2 = 0f
            var prev = 0f; var prev2 = 0f; var sq = 0.0; var n = 0
            // Warm up JIT for 20 blocks
            repeat(20) {
                for (i in 0 until block) {
                    val (l, r) = musicSample(frame++, scale = 0.60)
                    buf[i * 2] = l; buf[i * 2 + 1] = r
                }
                dsp.processBlock(buf, block)
            }
            for (b in 0 until blocks) {
                for (i in 0 until block) {
                    val (l, r) = musicSample(frame++, scale = 0.60)
                    buf[i * 2] = l; buf[i * 2 + 1] = r
                }
                val t0 = System.nanoTime()
                dsp.processBlock(buf, block)
                timesUs[b] = (System.nanoTime() - t0) / 1000L
                for (i in 0 until block) {
                    val l = buf[i * 2]
                    assertTrue(l.isFinite())
                    pk = max(pk, abs(l))
                    if (abs(l) > 1.0f) clip++
                    if (b >= 2) {
                        maxD1 = max(maxD1, abs(l - prev))
                        maxD2 = max(maxD2, abs(l - 2f * prev + prev2))
                    }
                    prev2 = prev; prev = l
                    sq += l.toDouble() * l.toDouble()
                    n++
                }
            }
            timesUs.sort()
            val avgMs = timesUs.average() / 1000.0
            val p95Ms = timesUs[(blocks * 95) / 100] / 1000.0
            val maxMs = timesUs.last() / 1000.0
            val budgetMs = (block / sr) * 1000.0
            val rms = sqrt(sq / n)
            println(
                String.format(
                    "20s Soak | RMS=%.4f | peak=%.4f | clip=%d | maxD1=%.4f | maxD2=%.4f | CPU avg=%.3fms p95=%.3fms max=%.3fms (budget=%.2fms)",
                    rms, pk, clip, maxD1, maxD2, avgMs, p95Ms, maxMs, budgetMs,
                ),
            )
            assertEquals(0, clip)
            assertTrue("20s soak peak=$pk", pk <= 1.0f)
            assertTrue("20s soak maxD1=$maxD1", maxD1 < 0.45f)
            assertTrue("20s soak avg callback time exceeded budget: $avgMs ms", avgMs < budgetMs)
            dsp.release()
        }
    }
}
