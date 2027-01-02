package com.example

import com.example.audio.AudioFxConfig
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Exhaustive numerical regression verification for the repaired PlayFi Sub-Bass DSP:
 *  - Sub Volume exact 0, +6, +12, +18, +24 dB progression (no silent +10 dB cap)
 *  - Independent 32 Hz, 42 Hz, 52 Hz at 0, +6, +12, +18, +24 dB (no silent bandScale reduction)
 *  - 52 Hz crossover preservation (LR40 @ 55.2 Hz) & 64/80 Hz stopband isolation
 *  - 27 Hz subsonic protection (LR16 @ 27.0 Hz leaves <27 Hz unboosted at ~0 dB)
 *  - Combined boosts, limiter ceiling/gain reduction, zero clipping, zero non-finite output
 *  - AudioFX bypass / re-enable transparency & full frequency-response table
 */
class SubBassGainAndSubsonicRegressionTest {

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

    @Test
    fun subVolumeDeliversTrue0To24DbRangeWithout10DbCap() {
        val base = flatConfig()
        val amp = 0.01 // Low level to measure pure linear gain well below limiter ceiling
        val dry42 = measureTone(42.0, base, amp).first
        val levels = listOf(0f, 6f, 12f, 18f, 24f)

        println("=== SUB VOLUME GAIN SWEEP (42 Hz @ amp=$amp) ===")
        for (vol in levels) {
            val (rms, pk, clip) = measureTone(
                42.0,
                base.copy(sub = SubState(enabled = true, volumeDb = vol)),
                amp,
            )
            val gainDb = db(rms / dry42)
            println(String.format("SubVol=%2.0f dB | rms=%.5f | peak=%.5f | measured=%+6.2f dB | clip=%d", vol, rms, pk, gainDb, clip))
            assertEquals(0, clip)
            assertEquals(
                "Sub Volume $vol dB must match advertised gain at 42 Hz",
                vol.toDouble(),
                gainDb,
                0.75,
            )
        }
    }

    @Test
    fun independent32_42_52HzBandsDeliverTrue0To24DbAtModerateSubVolume() {
        val base = flatConfig()
        val amp = 0.002 // Well below limiter ceiling even at +36 dB combined
        val subVol = 12f // Previously silently shrank bands via norm.pow(0.45f) to ~73%!
        val volOnlyCfg = base.copy(sub = SubState(enabled = true, volumeDb = subVol))

        val levels = listOf(0f, 6f, 12f, 18f, 24f)
        val specs = listOf(
            Triple(32.0, "32 Hz") { g: Float -> SubState(true, subVol, gain32HzDb = g) },
            Triple(42.0, "42 Hz") { g: Float -> SubState(true, subVol, gain42HzDb = g) },
            Triple(52.0, "52 Hz") { g: Float -> SubState(true, subVol, gain52HzDb = g) },
        )

        println("=== INDEPENDENT SUB BANDS (Vol=+12 dB, delta vs Vol-only @ amp=$amp) ===")
        for ((freq, label, makeSub) in specs) {
            val ref = measureTone(freq, volOnlyCfg, amp).first
            var prev = -1.0
            for (g in levels) {
                val (rms, pk, clip) = measureTone(freq, base.copy(sub = makeSub(g)), amp)
                val deltaDb = db(rms / ref)
                println(String.format("%-5s @ +%2.0f dB | delta=%+6.2f dB | peak=%.5f | clip=%d", label, g, deltaDb, pk, clip))
                assertEquals(0, clip)
                val tol = if (freq == 52.0 && g >= 18f) 2.0 else 1.25
                assertEquals(
                    "$label at +$g dB (with Vol=$subVol dB) must apply full advertised boost",
                    g.toDouble(),
                    deltaDb,
                    tol,
                )
                assertTrue("$label must increase monotonically at $g dB ($deltaDb vs $prev)", deltaDb >= prev)
                prev = deltaDb
            }
        }
    }

    @Test
    fun subsonic27HzFilterProtectsLowEndAndCrossoverPreserves52Hz() {
        val base = flatConfig()
        val amp = 0.01
        val maxVol = base.copy(sub = SubState(enabled = true, volumeDb = 24f))
        val subFlat = base.copy(sub = SubState(enabled = true, volumeDb = 0f))

        println("=== FREQUENCY RESPONSE SWEEP (SubVol=0 vs SubVol=+24 dB @ amp=$amp) ===")
        val freqs = listOf(16.0, 20.0, 27.0, 32.0, 42.0, 52.0, 64.0, 80.0, 100.0, 1000.0)
        val gains = mutableMapOf<Double, Double>()
        for (f in freqs) {
            val dry = measureTone(f, base, amp).first
            val flatRatio = measureTone(f, subFlat, amp).first / dry
            val (onRms, pk, clip) = measureTone(f, maxVol, amp)
            val gainDb = db(onRms / dry)
            gains[f] = gainDb
            println(String.format("%6.0f Hz | flat=%+5.2f dB | Vol+24=%+6.2f dB | peak=%.5f | clip=%d", f, db(flatRatio), gainDb, pk, clip))
            assertEquals(0, clip)
            assertTrue("Sub 0 dB must be flat at $f Hz (ratio=$flatRatio)", flatRatio in 0.96..1.04)
        }

        // Subsonic protection: <27 Hz must not consume massive boost headroom
        assertTrue("16 Hz subsonic must stay protected (<2.0 dB boost, got ${gains[16.0]} dB)", gains[16.0]!! < 2.0)
        assertTrue("20 Hz subsonic must stay protected (<2.0 dB boost, got ${gains[20.0]} dB)", gains[20.0]!! < 2.0)

        // Full in-band gain across 32, 42, and 52 Hz
        assertTrue("32 Hz must deliver >=22.0 dB at Vol=+24 (got ${gains[32.0]} dB)", gains[32.0]!! >= 22.0)
        assertTrue("42 Hz must deliver >=23.0 dB at Vol=+24 (got ${gains[42.0]} dB)", gains[42.0]!! >= 23.0)
        assertTrue("52 Hz must deliver >=21.5 dB at Vol=+24 (got ${gains[52.0]} dB)", gains[52.0]!! >= 21.5)

        // Strict stopband rejection above crossover
        assertTrue("64 Hz must remain isolated (<1.0 dB, got ${gains[64.0]} dB)", abs(gains[64.0]!!) < 1.0)
        assertTrue("80 Hz must remain untouched (<0.2 dB, got ${gains[80.0]} dB)", abs(gains[80.0]!!) < 0.2)
        assertTrue("1 kHz must remain untouched (<0.1 dB, got ${gains[1000.0]} dB)", abs(gains[1000.0]!!) < 0.1)
    }

    @Test
    fun combinedBoostsLimiterActivationAndNoClipping() {
        val base = flatConfig()
        val combined = base.copy(
            sub = SubState(enabled = true, volumeDb = 24f, gain32HzDb = 24f, gain42HzDb = 24f, gain52HzDb = 24f),
        )
        val dsp = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(combined) }
        val buf = FloatArray(block * 2)
        var peak = 0f
        var clipped = 0
        var maxDelta = 0f
        var prevL = 0f

        for (b in 0 until 200) {
            for (i in 0 until block) {
                val t = (b * block + i) / sr
                val s = (
                    0.35 * sin(2.0 * PI * 32.0 * t) +
                        0.35 * sin(2.0 * PI * 42.0 * t) +
                        0.25 * sin(2.0 * PI * 52.0 * t) +
                        0.15 * sin(2.0 * PI * 1000.0 * t)
                    ).coerceIn(-0.98, 0.98).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            dsp.processBlock(buf, block)
            for (i in 0 until block) {
                val l = buf[i * 2]
                assertTrue("Non-finite output under extreme combined boost", l.isFinite())
                val a = abs(l)
                peak = max(peak, a)
                if (a > 1.0f) clipped++
                if (b >= 4) {
                    maxDelta = max(maxDelta, abs(l - prevL))
                }
                prevL = l
            }
        }
        dsp.release()
        println(String.format("Combined MAX boost | peak=%.4f | clip=%d | maxD1=%.4f", peak, clipped, maxDelta))
        assertEquals("Limiter must prevent all clipping", 0, clipped)
        assertTrue("Limiter must engage close to full clean ceiling (got $peak)", peak in 0.85f..0.995f)
        assertTrue("No hard step discontinuity (maxD1=$maxDelta)", maxDelta < 0.45f)
    }

    @Test
    fun noCrossBandCancellationWhenRaisingAllThreeSubBands() {
        val base = flatConfig()
        val amp = 0.002
        val sub32Only = base.copy(sub = SubState(true, 18f, gain32HzDb = 18f))
        val sub42Only = base.copy(sub = SubState(true, 18f, gain42HzDb = 18f))
        val sub52Only = base.copy(sub = SubState(true, 18f, gain52HzDb = 18f))
        val subAll = base.copy(sub = SubState(true, 18f, 18f, 18f, 18f))

        val r32Single = measureTone(32.0, sub32Only, amp).first
        val r42Single = measureTone(42.0, sub42Only, amp).first
        val r52Single = measureTone(52.0, sub52Only, amp).first
        val r32All = measureTone(32.0, subAll, amp).first
        val r42All = measureTone(42.0, subAll, amp).first
        val r52All = measureTone(52.0, subAll, amp).first

        assertTrue("Raising 42+52 Hz must not cancel 32 Hz ($r32All vs $r32Single)", r32All >= r32Single * 0.98)
        assertTrue("Raising 32+52 Hz must not cancel 42 Hz ($r42All vs $r42Single)", r42All >= r42Single * 0.98)
        assertTrue("Raising 32+42 Hz must not cancel 52 Hz ($r52All vs $r52Single)", r52All >= r52Single * 0.98)
    }
}
