package com.example

import com.example.audio.AdjustPosition
import com.example.audio.AdjustState
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.ChannelState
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
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Comprehensive EQ verification suite:
 *  1. Every EQ band (42 Hz .. 16 kHz) across -20, -15, -10, -5, 0, +5, +10, +15, +20 dB.
 *  2. Independence between bands (adjusting one band must not distort/pump other bands).
 *  3. Real music stability: vocals + bass + drums + highs under +5..+20 dB EQ boosts ->
 *     no master-volume pumping, no wave-like loudness fluctuations, zero hard clipping/crackling.
 *  4. Continuous smooth slider sweep from -20 dB to +20 dB with zero discontinuities or NaN.
 */
class EqualizerAccuracyAndStabilityTest {

    private val sr = 48_000.0
    private val block = 1024

    private fun db(ratio: Double): Double = 20.0 * log10(ratio.coerceAtLeast(1e-9))

    private fun flatEqConfig(): AudioFxConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
        masterEnabled = true,
        equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = List(EqualizerState.BAND_COUNT) { 0f }),
        reverb = ReverbState(enabled = false),
        sub = SubState(enabled = false),
        treble = TrebleState(enabled = false),
        channel = ChannelState(enabled = true, mode = ChannelMode.STEREO),
        adjust = AdjustState(enabled = true, position = AdjustPosition.CENTER),
    )

    private fun measureToneRmsAndPeak(freqHz: Double, cfg: AudioFxConfig, amp: Double): Pair<Double, Float> {
        val proc = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(cfg) }
        val frames = 512
        val buf = FloatArray(frames * 2)
        val warmupBlocks = 50
        val measureBlocks = 60
        var sumSq = 0.0
        var count = 0
        var peak = 0f
        for (b in 0 until warmupBlocks + measureBlocks) {
            for (i in 0 until frames) {
                val n = b * frames + i
                val s = (amp * sin(2.0 * PI * freqHz * n / sr)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, frames)
            if (b >= warmupBlocks) {
                for (i in 0 until frames) {
                    val y = buf[i * 2]
                    assertTrue("Non-finite sample at $freqHz Hz", y.isFinite())
                    peak = max(peak, abs(y))
                    sumSq += y.toDouble() * y.toDouble()
                    count++
                }
            }
        }
        return sqrt(sumSq / count) to peak
    }

    private fun dftMag(signal: DoubleArray, freqHz: Double): Double {
        var c = 0.0
        var s = 0.0
        var wSum = 0.0
        val w = 2.0 * PI * freqHz / sr
        val denom = (signal.size - 1).coerceAtLeast(1).toDouble()
        for (i in signal.indices) {
            val hann = 0.5 * (1.0 - cos(2.0 * PI * i / denom))
            val y = signal[i] * hann
            c += y * cos(w * i)
            s += y * sin(w * i)
            wSum += hann
        }
        return 2.0 * sqrt(c * c + s * s) / wSum.coerceAtLeast(1e-9)
    }

    private fun readMasterHeldGain(proc: PlayFiDspProcessor): Float {
        val mlField = PlayFiDspProcessor::class.java.getDeclaredField("masterLimiter").apply { isAccessible = true }
        val ml = mlField.get(proc)
        val hgField = ml.javaClass.getDeclaredField("heldGain").apply { isAccessible = true }
        return hgField.getFloat(ml)
    }

    @Test
    fun allTenEqBandsRespondAccuratelyFromMinus20ToPlus20Db() {
        val levelsDb = listOf(-20f, -15f, -10f, -5f, 0f, 5f, 10f, 15f, 20f)
        val freqs = EqualizerState.BAND_FREQUENCIES_HZ
        val base = flatEqConfig()
        val testAmp = 0.09 // +20 dB = 0.90 peak (fits cleanly below 0.96 headroom ceiling)

        println("=== EQ BAND FREQUENCY RESPONSE VERIFICATION (amp=$testAmp) ===")
        for (bandIdx in freqs.indices) {
            val f = freqs[bandIdx].toDouble()
            val (dryRms, _) = measureToneRmsAndPeak(f, base, testAmp)
            val measured = mutableListOf<String>()
            var prevGain = Double.NEGATIVE_INFINITY
            for (targetDb in levelsDb) {
                val bands = MutableList(EqualizerState.BAND_COUNT) { 0f }.apply {
                    this[bandIdx] = targetDb
                }
                val cfg = base.copy(equalizer = base.equalizer.copy(bandsDb = bands))
                val (rms, pk) = measureToneRmsAndPeak(f, cfg, testAmp)
                val actualDb = db(rms / dryRms)
                measured.add(String.format("%+3.0f:%+6.2f", targetDb, actualDb))
                assertTrue("Output clipped at $f Hz ($targetDb dB): peak=$pk", pk <= 1.0f)
                assertEquals(
                    "Band ${f.toInt()} Hz at $targetDb dB deviated (actual=$actualDb dB)",
                    targetDb.toDouble(),
                    actualDb,
                    0.35,
                )
                assertTrue(
                    "Band ${f.toInt()} Hz non-monotonic at $targetDb dB ($actualDb <= $prevGain)",
                    actualDb > prevGain + 3.5 || targetDb == levelsDb.first(),
                )
                prevGain = actualDb
            }
            println(String.format("%6.0f Hz | %s", f, measured.joinToString(" | ")))
        }
    }

    @Test
    fun boostingOneOrMoreBandsDoesNotPumpOrAttenuateVocalsAndOtherBandsInRealMusic() {
        val base = flatEqConfig()
        // Realistic music signal: kick/bass (64 Hz) + warm low-mid (256 Hz) + vocal (1000 Hz) + air (8000 Hz)
        val totalSec = 8
        val totalFrames = (sr * totalSec).toInt()
        val inputSignal = FloatArray(totalFrames * 2)
        for (i in 0 until totalFrames) {
            val t = i / sr
            val beatPhase = t % 0.5 // 120 BPM kick/bass pulse
            val bassPulse = if (beatPhase < 0.22) exp(-beatPhase * 9.0) else 0.05
            val vocalPhrase = 0.55 + 0.45 * sin(2.0 * PI * 0.75 * t)
            val s = (
                0.28 * bassPulse * sin(2.0 * PI * 64.0 * t) +
                    0.18 * sin(2.0 * PI * 256.0 * t) +
                    0.22 * vocalPhrase * sin(2.0 * PI * 1000.0 * t) +
                    0.12 * sin(2.0 * PI * 8000.0 * t)
                ).toFloat()
            inputSignal[i * 2] = s
            inputSignal[i * 2 + 1] = s
        }

        val cases = listOf(
            "Flat 0dB" to base,
            "64Hz +20dB" to base.copy(equalizer = base.equalizer.copy(bandsDb = listOf(0f, 20f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f))),
            "1kHz +20dB" to base.copy(equalizer = base.equalizer.copy(bandsDb = listOf(0f, 0f, 0f, 0f, 0f, 20f, 0f, 0f, 0f, 0f))),
            "8kHz +20dB" to base.copy(equalizer = base.equalizer.copy(bandsDb = listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 20f, 0f))),
            "V-Shape +15" to base.copy(equalizer = base.equalizer.copy(bandsDb = listOf(15f, 15f, 0f, 0f, 0f, 0f, 0f, 0f, 15f, 15f))),
        )

        val buf = FloatArray(block * 2)
        val win = DoubleArray(block)
        val results256 = mutableMapOf<String, Double>()
        val results8k = mutableMapOf<String, Double>()
        val totalBlocks = totalFrames / block
        val settleBlock = (2.0 * sr / block).toInt()

        for ((label, cfg) in cases) {
            val proc = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(cfg) }
            var min256 = Double.MAX_VALUE
            var max256 = 0.0
            var sum256 = 0.0
            var sum8k = 0.0
            var nWin = 0
            var peak = 0f
            var minMasterHeld = 1f

            for (b in 0 until totalBlocks) {
                System.arraycopy(inputSignal, b * block * 2, buf, 0, block * 2)
                proc.processBlock(buf, block)
                if (b >= settleBlock) {
                    minMasterHeld = min(minMasterHeld, readMasterHeldGain(proc))
                    for (i in 0 until block) {
                        val y = buf[i * 2]
                        assertTrue("$label emitted non-finite", y.isFinite())
                        peak = max(peak, abs(y))
                        win[i] = y.toDouble()
                    }
                    val m256 = dftMag(win, 256.0)
                    val m8k = dftMag(win, 8000.0)
                    min256 = min(min256, m256)
                    max256 = max(max256, m256)
                    sum256 += m256
                    sum8k += m8k
                    nWin++
                }
            }
            val swingDb = db(max256 / min256.coerceAtLeast(1e-9))
            val avg256 = sum256 / nWin
            val avg8k = sum8k / nWin
            results256[label] = avg256
            results8k[label] = avg8k
            println(
                String.format(
                    "MUSIC_PUMP_CHECK %-12s | 256Hz_avg=%.4f | 256Hz_swing=%5.2f dB | 8kHz_avg=%.4f | masterHeld=%.3f | peak=%.4f",
                    label,
                    avg256,
                    swingDb,
                    avg8k,
                    minMasterHeld,
                    peak,
                ),
            )
            assertTrue("$label output clipped (peak=$peak)", peak <= 1.0f)
            assertTrue("$label masterLimiter engaged (minMasterHeld=$minMasterHeld)", minMasterHeld >= 0.99f)
            assertTrue("$label pumped steady 256Hz instrument excessively (${swingDb} dB)", swingDb < 0.75)
        }

        val dry256 = results256["Flat 0dB"]!!
        val drop64 = db(results256["64Hz +20dB"]!! / dry256)
        val drop1k = db(results256["1kHz +20dB"]!! / dry256)
        val drop8k = db(results256["8kHz +20dB"]!! / dry256)
        val dropV = db(results256["V-Shape +15"]!! / dry256)
        val boost8kInV = db(results8k["V-Shape +15"]!! / results8k["Flat 0dB"]!!)
        println(
            String.format(
                "CROSS_BAND_DROP | 64+20->256: %+.2f dB | 1k+20->256: %+.2f dB | 8k+20->256: %+.2f dB | V+15->256: %+.2f dB | V+15_8kHz_gain: %+.2f dB",
                drop64,
                drop1k,
                drop8k,
                dropV,
                boost8kInV,
            ),
        )
        assertTrue("Boosting 64Hz +20dB must not crush unboosted 256Hz ($drop64 dB)", drop64 > -0.75)
        assertTrue("Boosting 1kHz +20dB must not crush unboosted 256Hz ($drop1k dB)", drop1k > -0.75)
        assertTrue("Boosting 8kHz +20dB must not crush unboosted 256Hz ($drop8k dB)", drop8k > -0.75)
        assertTrue("V-Shape +15dB must not crush unboosted 256Hz ($dropV dB)", dropV > -0.75)
        assertTrue("V-Shape +15dB must still boost 8kHz alongside 64Hz ($boost8kInV dB)", boost8kInV > 2.0)
    }

    @Test
    fun liveSliderSweepFromMinus20ToPlus20ProducesSmoothContinuousAudio() {
        val base = flatEqConfig()
        val proc = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(base) }
        val buf = FloatArray(block * 2)
        var prevSample = 0f
        var maxJump = 0f
        var peak = 0f

        for (step in 0 until 80) {
            val dbVal = when {
                step < 20 -> -20f + step * 2f
                step < 40 -> 20f - (step - 20) * 2f
                step < 60 -> -20f + (step - 40) * 2f
                else -> 20f - (step - 60) * 2f
            }
            val cfg = base.copy(
                equalizer = base.equalizer.copy(
                    bandsDb = listOf(0f, dbVal, 0f, 0f, 0f, -dbVal * 0.5f, 0f, 0f, 0f, 0f),
                ),
            )
            proc.applyConfig(cfg)
            for (i in 0 until block) {
                val n = step * block + i
                val s = (0.08 * sin(2.0 * PI * 64.0 * n / sr) + 0.08 * sin(2.0 * PI * 1000.0 * n / sr)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, block)
            for (i in 0 until block) {
                val y = buf[i * 2]
                assertTrue("Non-finite output during live sweep", y.isFinite())
                peak = max(peak, abs(y))
                if (step > 0 || i > 0) {
                    maxJump = max(maxJump, abs(y - prevSample))
                }
                prevSample = y
            }
        }
        println(String.format("LIVE_SLIDER_SWEEP | maxJump=%.4f | peak=%.4f", maxJump, peak))
        assertTrue("Clipped during live sweep: peak=$peak", peak <= 1.0f)
        assertTrue("Discontinuity during live sweep: maxJump=$maxJump", maxJump < 0.25f)
    }

    private fun measureToneGainDb(
        freqHz: Double,
        cfg: AudioFxConfig,
        dryCfg: AudioFxConfig,
        amp: Double = 0.08,
        sampleRate: Double = sr,
    ): Double {
        fun settledRms(c: AudioFxConfig): Double {
            val proc = PlayFiDspProcessor(sampleRate.toFloat()).apply { applyConfig(c) }
            val frames = 512
            val buf = FloatArray(frames * 2)
            // Longer warmup at low frequencies so IIR tails settle to steady-state
            val warmupBlocks = if (freqHz < 150.0) 55 else 18
            val measureBlocks = if (freqHz < 150.0) 30 else 12
            var sumSq = 0.0
            var count = 0
            for (b in 0 until warmupBlocks + measureBlocks) {
                for (i in 0 until frames) {
                    val n = b * frames + i
                    val s = (amp * sin(2.0 * PI * freqHz * n / sampleRate)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
                if (b >= warmupBlocks) {
                    for (i in 0 until frames) {
                        val y = buf[i * 2].toDouble()
                        sumSq += y * y
                        count++
                    }
                }
            }
            return sqrt(sumSq / count)
        }
        return db(settledRms(cfg) / settledRms(dryCfg))
    }

    @Test
    fun allTenBandsMatchUiFrequenciesWithExactPeaksNotchesQAndLowMidBassLeakage() {
        val base = flatEqConfig()
        val expectedLabels = listOf("GAIN", "42Hz", "64Hz", "128Hz", "256Hz", "512Hz", "1KHz", "2KHz", "4KHz", "8KHz", "16KHz")
        val expectedFreqs = floatArrayOf(42f, 64f, 128f, 256f, 512f, 1000f, 2000f, 4000f, 8000f, 16000f)
        assertEquals(expectedLabels, EqualizerState.COLUMN_LABELS)
        assertEquals(expectedFreqs.toList(), EqualizerState.BAND_FREQUENCIES_HZ.toList())

        println("=== FULL 10-BAND FREQUENCY SWEEP & Q / BANDWIDTH REPORT (48 kHz) ===")
        val levels = listOf(-20f, -10f, 0f, 10f, 20f)

        for (b in expectedFreqs.indices) {
            val f0 = expectedFreqs[b].toDouble()
            // Build fine logarithmic + exact-center sweep around [0.45*f0 .. 2.2*f0] clamped to [20..20000]
            val sweepFreqs = sortedSetOf<Double>().apply {
                for (k in -18..18) {
                    val f = (f0 * Math.pow(2.0, k / 18.0)).coerceIn(20.0, 20_000.0)
                    add(f)
                }
                add(f0)
                if (b > 0) add(expectedFreqs[b - 1].toDouble())
                if (b < expectedFreqs.lastIndex) add(expectedFreqs[b + 1].toDouble())
            }.toList()

            val bands20 = MutableList(10) { 0f }.apply { this[b] = 20f }
            val bandsM20 = MutableList(10) { 0f }.apply { this[b] = -20f }
            val cfg20 = base.copy(equalizer = base.equalizer.copy(bandsDb = bands20))
            val cfgM20 = base.copy(equalizer = base.equalizer.copy(bandsDb = bandsM20))

            var peakFreq = f0
            var peakDb = Double.NEGATIVE_INFINITY
            var notchFreq = f0
            var notchDb = Double.POSITIVE_INFINITY

            val curve20 = sweepFreqs.map { f ->
                val g = measureToneGainDb(f, cfg20, base, amp = 0.08)
                if (g > peakDb) {
                    peakDb = g
                    peakFreq = f
                }
                f to g
            }
            for (f in sweepFreqs) {
                val g = measureToneGainDb(f, cfgM20, base, amp = 0.08)
                if (g < notchDb) {
                    notchDb = g
                    notchFreq = f
                }
            }

            // Estimate half-gain (+10 dB on +20 dB) bandwidth and effective Q via linear interpolation on log(f)
            val halfTarget = peakDb * 0.5
            var fLowHalf = Double.NaN
            var fHighHalf = Double.NaN
            for (idx in 0 until curve20.lastIndex) {
                val (f1, g1) = curve20[idx]
                val (f2, g2) = curve20[idx + 1]
                if (f1 <= f0 && f2 <= f0 && g1 <= halfTarget && g2 >= halfTarget) {
                    val t = (halfTarget - g1) / (g2 - g1).coerceAtLeast(1e-9)
                    fLowHalf = f1 + (f2 - f1) * t
                }
                if (f1 >= f0 && f2 >= f0 && g1 >= halfTarget && g2 <= halfTarget) {
                    val t = (g1 - halfTarget) / (g1 - g2).coerceAtLeast(1e-9)
                    fHighHalf = f1 + (f2 - f1) * t
                }
            }
            val bwHz = if (fLowHalf.isFinite() && fHighHalf.isFinite()) fHighHalf - fLowHalf else Double.NaN
            val measuredQ = if (bwHz.isFinite() && bwHz > 0.0) f0 / bwHz else Double.NaN

            // Check -20, -10, 0, +10, +20 dB accuracy at exact center frequency
            val levelResults = levels.map { lvl ->
                val bandsL = MutableList(10) { 0f }.apply { this[b] = lvl }
                val g = measureToneGainDb(f0, base.copy(equalizer = base.equalizer.copy(bandsDb = bandsL)), base, amp = 0.08)
                assertEquals("Band $f0 Hz gain mismatch at $lvl dB", lvl.toDouble(), g, 0.35)
                String.format("%+.0f:%+.2f", lvl, g)
            }

            // Check adjacent band bleed at +20 dB
            val bleedPrev = if (b > 0) {
                measureToneGainDb(expectedFreqs[b - 1].toDouble(), cfg20, base, amp = 0.08)
            } else 0.0
            val bleedNext = if (b < expectedFreqs.lastIndex) {
                measureToneGainDb(expectedFreqs[b + 1].toDouble(), cfg20, base, amp = 0.08)
            } else 0.0

            println(
                String.format(
                    "Band %2d (%5.0f Hz) | peak@%7.1f Hz (%+6.2fdB) | notch@%7.1f Hz (%+6.2fdB) | BW=%7.1f Hz (Q=%.2f) | adj=[%+.2f, %+.2f] | %s",
                    b,
                    f0,
                    peakFreq,
                    peakDb,
                    notchFreq,
                    notchDb,
                    bwHz,
                    measuredQ,
                    bleedPrev,
                    bleedNext,
                    levelResults.joinToString(" "),
                ),
            )

            assertTrue("Peak frequency for $f0 Hz shifted ($peakFreq Hz)", abs(peakFreq - f0) / f0 < 0.025)
            assertTrue("Notch frequency for $f0 Hz shifted ($notchFreq Hz)", abs(notchFreq - f0) / f0 < 0.025)
            if (b == 0 || b == 1) {
                assertTrue("Band $f0 Hz adjacent bleed too high (prev=$bleedPrev, next=$bleedNext)", bleedPrev < 2.5 && bleedNext < 2.5)
                assertTrue("Band $f0 Hz Q must be tightly controlled (Q=$measuredQ)", measuredQ in 4.0..5.6)
            } else {
                assertTrue("Band $f0 Hz adjacent octave bleed too high (prev=$bleedPrev, next=$bleedNext)", bleedPrev < 3.6 && bleedNext < 3.6)
            }
        }
    }

    @Test
    fun bands42HzAnd64HzEliminateMidBassLeakageAndKeepExactPeakEvenAtHighLevelAnd44k1() {
        val base = flatEqConfig()
        val cfg42 = base.copy(equalizer = base.equalizer.copy(bandsDb = List(10) { if (it == 0) 20f else 0f }))
        val cfg64 = base.copy(equalizer = base.equalizer.copy(bandsDb = List(10) { if (it == 1) 20f else 0f }))
        val cfgBoth = base.copy(equalizer = base.equalizer.copy(bandsDb = List(10) { if (it <= 1) 20f else 0f }))

        println("=== 42 Hz & 64 Hz MID-BASS ISOLATION AT +20 dB (amp=0.08) ===")
        val testFreqs = listOf(28.0, 32.0, 42.0, 52.0, 64.0, 80.0, 100.0, 128.0, 160.0, 256.0, 1000.0)
        val map42 = mutableMapOf<Double, Double>()
        val map64 = mutableMapOf<Double, Double>()
        val mapBoth = mutableMapOf<Double, Double>()
        for (f in testFreqs) {
            val g42 = measureToneGainDb(f, cfg42, base, amp = 0.08)
            val g64 = measureToneGainDb(f, cfg64, base, amp = 0.08)
            val gBoth = measureToneGainDb(f, cfgBoth, base, amp = 0.08)
            map42[f] = g42
            map64[f] = g64
            mapBoth[f] = gBoth
            println(String.format("%5.0f Hz | 42Hz+20:%+6.2f | 64Hz+20:%+6.2f | Both+20:%+6.2f dB", f, g42, g64, gBoth))
        }

        // Strict mid-bass isolation (80-160 Hz) even at maximum +20 dB boost
        assertTrue("42Hz +20dB must center at 42Hz (+20dB), got ${map42[42.0]}", map42[42.0]!! > 19.7)
        assertTrue("42Hz +20dB must not bleed into 64Hz (${map42[64.0]} dB)", map42[64.0]!! < 2.0)
        assertTrue("42Hz +20dB must stay <0.95 dB at 80Hz (${map42[80.0]} dB)", map42[80.0]!! < 0.95)
        assertTrue("42Hz +20dB must stay <0.55 dB at 100Hz (${map42[100.0]} dB)", map42[100.0]!! < 0.55)
        assertTrue("42Hz +20dB must stay <0.30 dB at 128-160Hz (${map42[128.0]} / ${map42[160.0]} dB)", map42[128.0]!! < 0.30 && map42[160.0]!! < 0.25)

        assertTrue("64Hz +20dB must center at 64Hz (+20dB), got ${map64[64.0]}", map64[64.0]!! > 19.7)
        assertTrue("64Hz +20dB must not interfere with 42Hz (${map64[42.0]} dB)", map64[42.0]!! < 1.7)
        assertTrue("64Hz +20dB must drop sharply by 80Hz (${map64[80.0]} dB)", map64[80.0]!! < 4.3)
        assertTrue("64Hz +20dB must stay <1.5 dB at 100Hz (${map64[100.0]} dB)", map64[100.0]!! < 1.5)
        assertTrue("64Hz +20dB must stay <0.7 dB at 128Hz (${map64[128.0]} dB)", map64[128.0]!! < 0.7)
        assertTrue("64Hz +20dB must stay <0.4 dB at 160Hz (${map64[160.0]} dB)", map64[160.0]!! < 0.4)

        // Check louder playback sweep (amp=0.25) -> 42/64 Hz peaks remain strictly below 80-160 Hz mid-bass
        val loud42At42 = measureToneGainDb(42.0, cfg42, base, amp = 0.25)
        val loud42At100 = measureToneGainDb(100.0, cfg42, base, amp = 0.25)
        val loud64At64 = measureToneGainDb(64.0, cfg64, base, amp = 0.25)
        val loud64At100 = measureToneGainDb(100.0, cfg64, base, amp = 0.25)
        assertTrue("Loud 42Hz +20dB must peak at 42Hz ($loud42At42) far above 100Hz ($loud42At100)", loud42At42 > loud42At100 + 10.0)
        assertTrue("Loud 64Hz +20dB must peak at 64Hz ($loud64At64) far above 100Hz ($loud64At100)", loud64At64 > loud64At100 + 9.0)

        // Check 44.1 kHz sample rate accuracy across 42 Hz, 64 Hz, 1 kHz, 16 kHz
        for ((idx, freq) in listOf(0 to 42.0, 1 to 64.0, 5 to 1000.0, 9 to 16000.0)) {
            val bands = MutableList(10) { 0f }.apply { this[idx] = 15f }
            val g441 = measureToneGainDb(freq, base.copy(equalizer = base.equalizer.copy(bandsDb = bands)), base, amp = 0.08, sampleRate = 44_100.0)
            assertEquals("44.1 kHz accuracy mismatch at $freq Hz", 15.0, g441, 0.35)
        }
    }
}
