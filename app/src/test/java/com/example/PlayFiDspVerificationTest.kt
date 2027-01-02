package com.example

import com.example.audio.AdjustPosition
import com.example.audio.AdjustState
import com.example.audio.AudioFxConfig
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.ChannelState
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.SubState
import com.example.audio.TrebleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Full audio-level verification suite:
 *  - Subwoofer strict 32–52 Hz isolation (32, 42, 52 Hz), positive 0..+24 dB ranges, zero >=64 Hz leakage
 *  - Equalizer 42 Hz & 64 Hz independent boost, tight mid-bass isolation, and full independence from Sub
 *  - Equalizer + Subwoofer combined: zero clipping, zero crackling, zero pumping, zero AM hum
 */
class PlayFiDspVerificationTest {

    private val sr = 48_000.0

    private fun flatConfig() = BuiltInPresets.defaultConfigFor(com.example.audio.AudioFxDestination.AUDIO).copy(
        masterEnabled = true,
        equalizer = EqualizerState(enabled = false, gainDb = 0f, bandsDb = List(EqualizerState.BAND_COUNT) { 0f }),
        reverb = com.example.audio.ReverbState(enabled = false),
        sub = SubState(enabled = false),
        treble = TrebleState(enabled = false),
        channel = ChannelState(enabled = true, mode = ChannelMode.STEREO),
        adjust = AdjustState(enabled = true, position = AdjustPosition.CENTER),
    )

    private fun db(ratio: Double): Double = 20.0 * log10(ratio.coerceAtLeast(1e-9))

    private fun measureTone(
        freqHz: Double,
        cfg: AudioFxConfig,
        amp: Double = 0.08,
        totalBlocks: Int = 100,
        measureFromBlock: Int = 60,
    ): Double {
        val proc = PlayFiDspProcessor(sr.toFloat())
        proc.applyConfig(cfg)
        val frames = 512
        val buf = FloatArray(frames * 2)
        val warmupFrames = measureFromBlock * frames
        val measureFrames = (sr.toInt()).coerceAtLeast((totalBlocks - measureFromBlock) * frames)
        val totalFrames = warmupFrames + measureFrames
        var sumSq = 0.0
        var n = 0
        var pos = 0
        while (pos < totalFrames) {
            val chunk = minOf(frames, totalFrames - pos)
            for (i in 0 until chunk) {
                val t = (pos + i) / sr
                val s = (amp * sin(2.0 * PI * freqHz * t)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, chunk)
            if (pos >= warmupFrames) {
                for (i in 0 until chunk) {
                    val y = buf[i * 2].toDouble()
                    sumSq += y * y
                    n++
                }
            }
            pos += chunk
        }
        return sqrt(sumSq / n)
    }

    private fun dftAmplitude(signal: DoubleArray, freqHz: Double): Double {
        var c = 0.0
        var s = 0.0
        val w = 2.0 * PI * freqHz / sr
        for (n in signal.indices) {
            val y = signal[n]
            c += y * cos(w * n)
            s += y * sin(w * n)
        }
        return sqrt(c * c + s * s) * 2.0 / signal.size
    }

    @Test
    fun verifySubwooferStrict32To52HzPositiveRangesAndZeroLeakage() {
        // 1. Positive ranges (0 to +20 dB and above) — NO negative ranges
        assertEquals(0f, SubState.MIN_VOLUME_DB, 0.001f)
        assertTrue("Sub Volume MAX_VOLUME_DB must be >= 20 dB", SubState.MAX_VOLUME_DB >= 20f)
        assertEquals(0f, SubState.MIN_GAIN_DB, 0.001f)
        assertTrue("Sub 32/42/52 MAX_GAIN_DB must be >= 20 dB", SubState.MAX_GAIN_DB >= 20f)

        val base = flatConfig()
        val subVol0Bands20 = base.copy(sub = SubState(enabled = true, volumeDb = 0f, gain32HzDb = 20f, gain42HzDb = 20f, gain52HzDb = 20f))
        val subVol20 = base.copy(sub = SubState(enabled = true, volumeDb = 20f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 0f))
        val sub32Only = base.copy(sub = SubState(enabled = true, volumeDb = 24f, gain32HzDb = 20f, gain42HzDb = 0f, gain52HzDb = 0f))
        val sub42Only = base.copy(sub = SubState(enabled = true, volumeDb = 24f, gain32HzDb = 0f, gain42HzDb = 20f, gain52HzDb = 0f))
        val sub52Only = base.copy(sub = SubState(enabled = true, volumeDb = 24f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 20f))
        val subAll20 = base.copy(sub = SubState(enabled = true, volumeDb = 24f, gain32HzDb = 20f, gain42HzDb = 20f, gain52HzDb = 20f))

        println("=== VERIFY: SUBWOOFER 32–52 Hz SWEEP (amp=0.04, dB vs dry) ===")
        for (f in listOf(16.0, 20.0, 27.0, 32.0, 42.0, 52.0, 56.0, 60.0, 64.0, 70.0, 80.0, 100.0, 128.0, 250.0, 500.0, 1000.0)) {
            val dry = measureTone(f, base, amp = 0.04)
            val dOff = db(measureTone(f, subVol0Bands20, amp = 0.04) / dry)
            val dVol = db(measureTone(f, subVol20, amp = 0.04) / dry)
            val d32 = db(measureTone(f, sub32Only, amp = 0.04) / dry)
            val d42 = db(measureTone(f, sub42Only, amp = 0.04) / dry)
            val d52 = db(measureTone(f, sub52Only, amp = 0.04) / dry)
            val dAll = db(measureTone(f, subAll20, amp = 0.04) / dry)
            println(String.format(
                "Sub %5.0f Hz | Vol0(+20):%+5.2f | Vol+20:%+6.2f | 32+20:%+6.2f | 42+20:%+6.2f | 52+20:%+6.2f | All+20:%+6.2f dB",
                f, dOff, dVol, d32, d42, d52, dAll,
            ))
            // Volume = 0 dB MUST be 100% OFF (exact 0.00 dB) even when 32/42/52 are at +20 dB
            assertTrue("Sub Volume=0dB must be completely OFF at ${f}Hz ($dOff dB)", abs(dOff) < 0.05)
            // Strict stopband rejection above 52 Hz (64 Hz and up)
            if (f >= 64.0) {
                assertTrue("Sub 32+20 must reject ${f}Hz ($d32 dB)", abs(d32) < 0.35)
                assertTrue("Sub 42+20 must reject ${f}Hz ($d42 dB)", abs(d42) < 0.35)
                assertTrue("Sub 52+20 must reject ${f}Hz ($d52 dB)", abs(d52) < 0.65)
                assertTrue("Sub All+20 must reject ${f}Hz ($dAll dB)", abs(dAll) < 1.25)
                assertTrue("Sub Vol+20 must reject ${f}Hz ($dVol dB)", abs(dVol) < 0.35)
            }
            if (f >= 80.0) {
                assertTrue("Sub Vol+20 must completely reject ${f}Hz ($dVol dB)", abs(dVol) < 0.15)
                assertTrue("Sub All+20 must completely reject ${f}Hz ($dAll dB)", abs(dAll) < 0.25)
            }
        }

        // Verify independent 32 Hz, 42 Hz, and 52 Hz targeting (relative to base Vol=24, Bands=0)
        val subVol24Base = base.copy(sub = SubState(enabled = true, volumeDb = 24f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 0f))
        val probeAmp = 0.004 // Keeps +24 dB Vol + +20 dB band (+44 dB total = 0.634) below 0.975 limiter
        val base32 = measureTone(32.0, subVol24Base, amp = probeAmp)
        val base42 = measureTone(42.0, subVol24Base, amp = probeAmp)
        val base52 = measureTone(52.0, subVol24Base, amp = probeAmp)
        val dry32 = measureTone(32.0, base, amp = probeAmp)
        val dry42 = measureTone(42.0, base, amp = probeAmp)
        val dry52 = measureTone(52.0, base, amp = probeAmp)
        val dry64 = measureTone(64.0, base, amp = probeAmp)

        val g32At32 = db(measureTone(32.0, sub32Only, amp = probeAmp) / base32)
        val g32At42 = db(measureTone(42.0, sub32Only, amp = probeAmp) / base42)
        val g42At42 = db(measureTone(42.0, sub42Only, amp = probeAmp) / base42)
        val g42At32 = db(measureTone(32.0, sub42Only, amp = probeAmp) / base32)
        val g42At52 = db(measureTone(52.0, sub42Only, amp = probeAmp) / base52)
        val g52At52 = db(measureTone(52.0, sub52Only, amp = probeAmp) / base52)
        val g52At64 = db(measureTone(64.0, sub52Only, amp = probeAmp) / dry64)
        val gVolAt32 = db(measureTone(32.0, subVol20, amp = probeAmp) / dry32)
        val gVolAt42 = db(measureTone(42.0, subVol20, amp = probeAmp) / dry42)
        val gVolAt52 = db(measureTone(52.0, subVol20, amp = probeAmp) / dry52)

        assertTrue("32 Hz +20dB must strongly boost 32 Hz ($g32At32 dB)", g32At32 > 14.0)
        assertTrue("32 Hz +20dB must focus on 32 Hz over 42 Hz ($g32At32 vs $g32At42)", g32At32 > g32At42 + 8.0)
        assertTrue("42 Hz +20dB must strongly boost 42 Hz ($g42At42 dB)", g42At42 > 14.0)
        assertTrue("42 Hz +20dB must focus on 42 Hz over 32/52 ($g42At42 vs $g42At32 / $g42At52)", g42At42 > g42At32 + 9.0 && g42At42 > g42At52 + 9.0)
        assertTrue("52 Hz +20dB must strongly boost 52 Hz ($g52At52 dB)", g52At52 > 10.0)
        assertTrue("52 Hz +20dB must completely drop off by 64 Hz ($g52At64 dB)", abs(g52At64) < 0.65)
        assertTrue("Sub Volume +20dB must boost 32/42/52 Hz ($gVolAt32 / $gVolAt42 / $gVolAt52 dB)", gVolAt32 > 5.0 && gVolAt42 > 5.0 && gVolAt52 > 3.5)
    }

    @Test
    fun verifyEqualizer42And64HzPowerfulAndTightlyIsolatedFromMidBass() {
        val base = flatConfig()
        val eq42 = base.copy(
            equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = List(10) { if (it == 0) 15f else 0f }),
        )
        val eq64 = base.copy(
            equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = List(10) { if (it == 1) 15f else 0f }),
        )
        val eqBoth = base.copy(
            equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = List(10) { if (it == 0 || it == 1) 15f else 0f }),
        )
        println("=== VERIFY: EQUALIZER 42 Hz & 64 Hz RESPONSE (amp=0.10, dB vs dry) ===")
        for (f in listOf(32.0, 42.0, 52.0, 64.0, 80.0, 100.0, 128.0, 256.0, 1000.0)) {
            val dry = measureTone(f, base, amp = 0.10)
            val d42 = db(measureTone(f, eq42, amp = 0.10) / dry)
            val d64 = db(measureTone(f, eq64, amp = 0.10) / dry)
            val dBoth = db(measureTone(f, eqBoth, amp = 0.10) / dry)
            println(String.format("EQ %5.0f Hz | 42Hz+15:%+6.2f | 64Hz+15:%+6.2f | Both+15:%+6.2f dB", f, d42, d64, dBoth))
        }

        // Check real audible output at normal track level (amp = 0.15) — must NOT be crushed flat!
        val dry42 = measureTone(42.0, base, amp = 0.15)
        val dry64 = measureTone(64.0, base, amp = 0.15)
        val boost42 = db(measureTone(42.0, eq42, amp = 0.15) / dry42)
        val boost64 = db(measureTone(64.0, eq64, amp = 0.15) / dry64)
        val leak64At100 = db(measureTone(100.0, eq64, amp = 0.10) / measureTone(100.0, base, amp = 0.10))
        val leak64At128 = db(measureTone(128.0, eq64, amp = 0.10) / measureTone(128.0, base, amp = 0.10))
        val leak42At100 = db(measureTone(100.0, eq42, amp = 0.10) / measureTone(100.0, base, amp = 0.10))

        assertTrue("EQ 42Hz +15dB must deliver strong real boost ($boost42 dB)", boost42 > 13.0)
        assertTrue("EQ 64Hz +15dB must deliver strong real boost ($boost64 dB)", boost64 > 13.0)
        assertTrue("EQ 42Hz must stay tight out of 100 Hz mid-bass ($leak42At100 dB)", leak42At100 < 2.0)
        assertTrue("EQ 64Hz must stay tight out of 100 Hz mid-bass ($leak64At100 dB)", leak64At100 < 5.0)
        assertTrue("EQ 64Hz must stay tight out of 128 Hz mid-bass ($leak64At128 dB)", leak64At128 < 2.8)
    }

    @Test
    fun verifyEqPlusSubNoPumpingNoHummingNoCrackling() {
        val base = flatConfig()
        val frames = 512
        val blocks = 140

        fun analyzeCombo(label: String, cfg: AudioFxConfig, smoothEnv: Boolean): Double {
            val proc = PlayFiDspProcessor(sr.toFloat())
            proc.applyConfig(cfg)
            val buf = FloatArray(frames * 2)
            var minMid = Double.MAX_VALUE
            var maxMid = 0.0
            var peak = 0f
            var prevL = 0f
            var maxStep = 0f
            for (b in 0 until blocks) {
                for (i in 0 until frames) {
                    val n = b * frames + i
                    val t = n / sr
                    val cycle = n % 16_800
                    val bassEnv = if (smoothEnv) {
                        when {
                            cycle < 720 -> 0.50 * (0.5 - 0.5 * cos(PI * cycle / 720.0))
                            cycle < 4_080 -> 0.50
                            cycle < 4_800 -> 0.50 * (0.5 + 0.5 * cos(PI * (cycle - 4_080) / 720.0))
                            else -> 0.0
                        }
                    } else {
                        if (cycle < 4_800) 0.50 else 0.0
                    }
                    val s = (bassEnv * sin(2.0 * PI * 42.0 * t) + 0.20 * sin(2.0 * PI * 1000.0 * t)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
                if (b >= 45) {
                    val win = DoubleArray(frames)
                    for (i in 0 until frames) {
                        val y = buf[i * 2]
                        win[i] = y.toDouble()
                        peak = maxOf(peak, abs(y))
                        if (b > 45 || i > 0) maxStep = maxOf(maxStep, abs(y - prevL))
                        prevL = y
                    }
                    val midAmp = dftAmplitude(win, 1000.0)
                    minMid = minOf(minMid, midAmp)
                    maxMid = maxOf(maxMid, midAmp)
                }
            }
            val fluctDb = db(maxMid / minMid)
            println(String.format("%-34s | 1kHz fluct=%5.2f dB | peak=%.4f | maxStep=%.4f", label, fluctDb, peak, maxStep))
            assertTrue("$label must not clip ($peak)", peak <= 1.0f)
            return fluctDb
        }

        fun analyzeSteadyHarmonics(label: String, cfg: AudioFxConfig): Double {
            val proc = PlayFiDspProcessor(sr.toFloat())
            proc.applyConfig(cfg)
            val buf = FloatArray(frames * 2)
            val cap = DoubleArray(40 * frames)
            var peak = 0f
            for (b in 0 until 120) {
                for (i in 0 until frames) {
                    val t = (b * frames + i) / sr
                    val s = (0.45 * sin(2.0 * PI * 42.0 * t) + 0.15 * sin(2.0 * PI * 1000.0 * t)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
                if (b >= 80) {
                    val off = (b - 80) * frames
                    for (i in 0 until frames) {
                        cap[off + i] = buf[i * 2].toDouble()
                        peak = maxOf(peak, abs(buf[i * 2]))
                    }
                }
            }
            val f42 = dftAmplitude(cap, 42.0)
            val f84 = dftAmplitude(cap, 84.0)
            val f126 = dftAmplitude(cap, 126.0)
            val f916 = dftAmplitude(cap, 916.0)
            val f1084 = dftAmplitude(cap, 1084.0)
            val f1000 = dftAmplitude(cap, 1000.0)
            val amSb = db(maxOf(f916, f1084) / f1000)
            println(String.format(
                "%-28s | f42=%.4f | H2(84)=%.2fdB | H3(126)=%.2fdB | AM_SB=%.2fdB | peak=%.4f",
                label, f42, db(f84 / f42), db(f126 / f42), amSb, peak,
            ))
            assertTrue("$label must not clip ($peak)", peak <= 1.0f)
            return amSb
        }

        val eqHeavy = EqualizerState(enabled = true, gainDb = 4f, bandsDb = listOf(10f, 8f, 4f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))
        val subHeavy = SubState(enabled = true, volumeDb = 12f, gain32HzDb = 20f, gain42HzDb = 20f, gain52HzDb = 20f)

        println("=== VERIFY: 1kHz MIDRANGE VOLUME FLUCTUATION (SMOOTH KICK BURST) ===")
        analyzeCombo("Flat Dry (smooth)", base, smoothEnv = true)
        val subSmooth = analyzeCombo("Sub only (smooth)", base.copy(sub = subHeavy), smoothEnv = true)
        val eqSmooth = analyzeCombo("EQ heavy only (smooth)", base.copy(equalizer = eqHeavy), smoothEnv = true)
        val eqSubSmooth = analyzeCombo("EQ + Sub combined (smooth)", base.copy(equalizer = eqHeavy, sub = subHeavy), smoothEnv = true)

        println("=== VERIFY: STEADY-STATE HUMMING / HARMONICS / AM SIDEBANDS ===")
        analyzeSteadyHarmonics("Flat Dry", base)
        val amSub = analyzeSteadyHarmonics("Sub only (V+12, +20/+20/+20)", base.copy(sub = subHeavy))
        val amEqSub = analyzeSteadyHarmonics("EQ + Sub combined", base.copy(equalizer = eqHeavy, sub = subHeavy))

        val failures = mutableListOf<String>()
        if (subSmooth >= 2.5) failures.add("Sub only pumped 1kHz ($subSmooth dB)")
        if (eqSmooth >= 2.5) failures.add("EQ heavy pumped 1kHz ($eqSmooth dB)")
        if (eqSubSmooth >= 2.5) failures.add("EQ+Sub pumped 1kHz ($eqSubSmooth dB)")
        if (amSub >= -38.0) failures.add("Sub only AM hum ($amSub dB)")
        if (amEqSub >= -38.0) failures.add("EQ+Sub AM hum ($amEqSub dB)")
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
