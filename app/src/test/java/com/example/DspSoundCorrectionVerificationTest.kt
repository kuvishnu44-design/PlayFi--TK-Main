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
 * Full verification suite for PlayFi Audio DSP Sound Correction:
 *  1. Frequency response at 32, 42, 52, and 64 Hz (EQ & Sub Bass, plus slight overall EQ lift).
 *  2. Left-only, Right-only, Stereo in-phase (0°), 90°-shifted, 180° anti-phase, and phase-drifting bass.
 *  3. Multiple sample rates (44.1 kHz, 48 kHz, 96 kHz).
 *  4. Sustained bass and transient bass (including hot-peak limiter recovery without intermittent dropouts).
 *  5. Cross-track consistency (hot EDM, dynamic acoustic, mid/vocal-heavy) + EQ/Sub independence.
 *  6. Zero clipping, zero crackling, zero pumping, zero playback interruptions.
 */
class DspSoundCorrectionVerificationTest {

    private fun flatConfig(): AudioFxConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
        masterEnabled = true,
        equalizer = EqualizerState(enabled = false, gainDb = 0f, bandsDb = List(EqualizerState.BAND_COUNT) { 0f }),
        reverb = ReverbState(enabled = false),
        sub = SubState(enabled = false),
        treble = TrebleState(enabled = false),
        channel = ChannelState(enabled = true, mode = ChannelMode.STEREO),
        adjust = AdjustState(enabled = true, position = AdjustPosition.CENTER),
    )

    private fun db(ratio: Double): Double = 20.0 * log10(ratio.coerceAtLeast(1e-9))

    private fun measureStereoTone(
        freqHz: Double,
        cfg: AudioFxConfig,
        sampleRate: Double,
        amp: Double = 0.05,
        leftScale: Double = 1.0,
        rightScale: Double = 1.0,
        rightPhaseRad: Double = 0.0,
    ): StereoMetrics {
        val proc = PlayFiDspProcessor(sampleRate.toFloat()).apply { applyConfig(cfg) }
        val block = 512
        val warmupBlocks = ((1.1 * sampleRate) / block).toInt().coerceAtLeast(60)
        val measureFrames = sampleRate.toInt() // exact 1.0s integer cycles for 32/42/52/64 Hz
        val measureBlocks = (measureFrames + block - 1) / block
        val buf = FloatArray(block * 2)

        var sqL = 0.0
        var sqR = 0.0
        var peak = 0f
        var maxD2 = 0f
        var p1L = 0f
        var p2L = 0f
        var n = 0
        var samplePos = 0

        for (b in 0 until warmupBlocks + measureBlocks) {
            val count = if (b < warmupBlocks) block else min(block, measureFrames - n)
            for (i in 0 until count) {
                val w = 2.0 * PI * freqHz * (samplePos + i) / sampleRate
                buf[i * 2] = (amp * leftScale * sin(w)).toFloat()
                buf[i * 2 + 1] = (amp * rightScale * sin(w + rightPhaseRad)).toFloat()
            }
            proc.processBlock(buf, count)
            for (i in 0 until count) {
                val l = buf[i * 2]
                val r = buf[i * 2 + 1]
                assertTrue("Non-finite audio sample detected at $freqHz Hz", l.isFinite() && r.isFinite())
                if (b >= warmupBlocks) {
                    sqL += l.toDouble() * l.toDouble()
                    sqR += r.toDouble() * r.toDouble()
                    peak = max(peak, max(abs(l), abs(r)))
                    if (n >= 2) {
                        maxD2 = max(maxD2, abs(l - 2f * p1L + p2L))
                    }
                    p2L = p1L
                    p1L = l
                    n++
                }
            }
            samplePos += count
        }
        return StereoMetrics(
            rmsL = sqrt(sqL / n),
            rmsR = sqrt(sqR / n),
            peak = peak,
            maxD2 = maxD2,
        )
    }

    private data class StereoMetrics(
        val rmsL: Double,
        val rmsR: Double,
        val peak: Float,
        val maxD2: Float,
    )

    @Test
    fun frequencyResponseAt32_42_52_64HzAcrossSampleRatesIsAccurateAndStrong() {
        val sampleRates = listOf(44_100.0, 48_000.0, 96_000.0)
        val base = flatConfig()
        val targetFreqs = listOf(32.0, 42.0, 52.0, 64.0)

        for (sr in sampleRates) {
            // 1. Equalizer 42 Hz and 64 Hz exact biquad/SVF accuracy + slight multi-band overall level lift
            val eq42Cfg = base.copy(equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = List(10) { if (it == 0) 12f else 0f }))
            val eq64Cfg = base.copy(equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = List(10) { if (it == 1) 12f else 0f }))
            val eqMultiCfg = base.copy(equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = listOf(12f, 12f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)))

            val dry42 = measureStereoTone(42.0, base, sr, amp = 0.08).rmsL
            val dry64 = measureStereoTone(64.0, base, sr, amp = 0.08).rmsL
            val dry1k = measureStereoTone(1000.0, base, sr, amp = 0.08).rmsL

            val gain42 = db(measureStereoTone(42.0, eq42Cfg, sr, amp = 0.08).rmsL / dry42)
            val gain64 = db(measureStereoTone(64.0, eq64Cfg, sr, amp = 0.08).rmsL / dry64)
            val multi42 = db(measureStereoTone(42.0, eqMultiCfg, sr, amp = 0.08).rmsL / dry42)
            val multi64 = db(measureStereoTone(64.0, eqMultiCfg, sr, amp = 0.08).rmsL / dry64)
            val multi1k = db(measureStereoTone(1000.0, eqMultiCfg, sr, amp = 0.08).rmsL / dry1k)

            println(
                String.format(
                    "SR %6.0f Hz | EQ 42+12=%+.2fdB | EQ 64+12=%+.2fdB | Multi(42+64): 42=%+.2fdB 64=%+.2fdB 1k=%+.2fdB",
                    sr,
                    gain42,
                    gain64,
                    multi42,
                    multi64,
                    multi1k,
                ),
            )
            assertEquals("42 Hz EQ accuracy failed at $sr Hz", 12.0, gain42, 0.35)
            assertEquals("64 Hz EQ accuracy failed at $sr Hz", 12.0, gain64, 0.35)
            assertTrue("Multi-band EQ slight overall lift missing at $sr Hz ($multi1k dB)", multi1k in 0.45..1.05)
            assertTrue("Multi-band 42/64 Hz must be stronger than single band at $sr Hz", multi42 > 13.0 && multi64 > 13.0)

            // 2. Sub Bass independent 32, 42, 52 Hz frequency controls + 64 Hz isolation
            val sub32Cfg = base.copy(sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 12f, gain42HzDb = 0f, gain52HzDb = 0f))
            val sub42Cfg = base.copy(sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 0f, gain42HzDb = 12f, gain52HzDb = 0f))
            val sub52Cfg = base.copy(sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 12f))

            for ((label, cfg, centerHz) in listOf(
                Triple("Sub32", sub32Cfg, 32.0),
                Triple("Sub42", sub42Cfg, 42.0),
                Triple("Sub52", sub52Cfg, 52.0),
            )) {
                val gains = targetFreqs.associateWith { f ->
                    val dry = measureStereoTone(f, base, sr, amp = 0.04).rmsL
                    val wet = measureStereoTone(f, cfg, sr, amp = 0.04)
                    assertTrue("Clipped on $label at $f Hz (${wet.peak})", wet.peak <= 1.0f)
                    db(wet.rmsL / dry)
                }
                println(
                    String.format(
                        "SR %6.0f Hz | %-5s | 32:%+6.2f | 42:%+6.2f | 52:%+6.2f | 64:%+6.2f dB",
                        sr,
                        label,
                        gains[32.0],
                        gains[42.0],
                        gains[52.0],
                        gains[64.0],
                    ),
                )
                val centerGain = gains[centerHz]!!
                assertTrue("$label at $sr Hz must strongly boost $centerHz Hz ($centerGain dB)", centerGain > 10.0)
                // Each independent frequency control must peak loudest at its own target band
                for (otherSub in listOf(32.0, 42.0, 52.0).filter { it != centerHz }) {
                    assertTrue(
                        "$label at $sr Hz must control $centerHz Hz independently of $otherSub Hz ($centerGain vs ${gains[otherSub]})",
                        centerGain > gains[otherSub]!! + 2.0,
                    )
                }
                assertTrue("$label at $sr Hz must leave 64 Hz mid-bass clean (${gains[64.0]} dB)", gains[64.0]!! < 1.0)
            }
        }
    }

    @Test
    fun leftRightStereoInPhaseQuadratureAndAntiPhaseBassNeverCancelsOrDropsOut() {
        val sr = 48_000.0
        val base = flatConfig()
        val subMonoOn = base.copy(
            sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 10f, gain42HzDb = 12f, gain52HzDb = 8f, monoSubEnabled = true),
        )
        val eqAndSub = subMonoOn.copy(
            equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = listOf(8f, 8f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
        )

        val cases = listOf(
            "Left-only" to Triple(1.0, 0.0, 0.0),
            "Right-only" to Triple(0.0, 1.0, 0.0),
            "Stereo 0deg" to Triple(1.0, 1.0, 0.0),
            "Stereo 90deg" to Triple(1.0, 1.0, PI * 0.5),
            "Stereo 180deg" to Triple(1.0, 1.0, PI),
        )

        for (freq in listOf(32.0, 42.0, 52.0, 64.0)) {
            val dryStereo = measureStereoTone(freq, base, sr, amp = 0.05).rmsL
            for ((name, params) in cases) {
                val (ls, rs, ph) = params
                val m = measureStereoTone(freq, eqAndSub, sr, amp = 0.05, leftScale = ls, rightScale = rs, rightPhaseRad = ph)
                assertTrue("Clipped on $name at $freq Hz: ${m.peak}", m.peak <= 1.0f)
                val outEnergy = sqrt(0.5 * (m.rmsL * m.rmsL + m.rmsR * m.rmsR))
                val dryInEnergy = sqrt(0.5 * (ls * ls + rs * rs)) * dryStereo
                val boostDb = db(outEnergy / dryInEnergy)
                println(String.format("%4.0f Hz | %-13s | L=%.4f R=%.4f | boost=%+6.2f dB | pk=%.3f", freq, name, m.rmsL, m.rmsR, boostDb, m.peak))
                assertTrue("$name at $freq Hz suffered cancellation/dropout ($boostDb dB)", boostDb > 6.5)
                if (freq < 52.0) {
                    // Strictly inside LP rail: Mono Sub keeps L and R balanced even for L-only / R-only / 180° signals
                    assertTrue("Mono Sub at $freq Hz $name must keep L&R balanced (${m.rmsL} vs ${m.rmsR})", abs(m.rmsL - m.rmsR) < 0.015)
                } else if (freq == 52.0) {
                    // At 52 Hz crossover edge, both channels remain strongly audible without cancellation
                    assertTrue("At 52 Hz $name both L&R must stay boosted (${m.rmsL} vs ${m.rmsR})", m.rmsL > 0.07 && m.rmsR > 0.07)
                }
            }
        }

        // Verify continuous stereo phase drift (0° -> 180° -> 0° over 6s) never produces an intermittent bass dropout
        val proc = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(subMonoOn) }
        val block = 512
        val totalBlocks = (6.0 * sr / block).toInt()
        val buf = FloatArray(block * 2)
        val windowSubEnergy = mutableListOf<Double>()
        var minBlockRms = Double.MAX_VALUE
        var maxBlockRms = 0.0
        var peak = 0f

        for (b in 0 until totalBlocks) {
            for (i in 0 until block) {
                val n = b * block + i
                val t = n / sr
                val driftPhase = PI * (1.0 - cos(2.0 * PI * t / 6.0)) * 0.5 // smoothly sweeps 0 -> pi -> 0
                buf[i * 2] = (0.08 * sin(2.0 * PI * 42.0 * t)).toFloat()
                buf[i * 2 + 1] = (0.08 * sin(2.0 * PI * 42.0 * t + driftPhase)).toFloat()
            }
            proc.processBlock(buf, block)
            var sq = 0.0
            for (i in 0 until block) {
                val l = buf[i * 2]
                val r = buf[i * 2 + 1]
                assertTrue("Non-finite sample during phase drift", l.isFinite() && r.isFinite())
                peak = max(peak, max(abs(l), abs(r)))
                sq += 0.5 * (l * l + r * r)
            }
            if (b >= 30) {
                val rms = sqrt(sq / block)
                windowSubEnergy.add(rms)
                minBlockRms = min(minBlockRms, rms)
                maxBlockRms = max(maxBlockRms, rms)
            }
        }
        val driftSwingDb = db(maxBlockRms / minBlockRms.coerceAtLeast(1e-9))
        println(String.format("PHASE_DRIFT_0_180_0 | minRms=%.4f maxRms=%.4f swing=%.2f dB | pk=%.3f", minBlockRms, maxBlockRms, driftSwingDb, peak))
        assertTrue("Phase-drifting stereo bass dipped intermittently ($driftSwingDb dB)", driftSwingDb < 4.5)
        assertTrue("Phase-drifting bass clipped ($peak)", peak <= 1.0f)
    }

    @Test
    fun sustainedAndTransientBassWithEqAndSubRecoverWithoutDropoutsOrClippingAcrossTracks() {
        val sr = 48_000.0
        val block = 512
        val base = flatConfig()
        val heavyEqAndSub = base.copy(
            equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = listOf(12f, 10f, 3f, 0f, 0f, 0f, 1f, 2f, 3f, 2f)),
            sub = SubState(enabled = true, volumeDb = 18f, gain32HzDb = 14f, gain42HzDb = 14f, gain52HzDb = 10f, monoSubEnabled = true),
            treble = TrebleState(enabled = true, gainDb = 3f),
        )

        data class TrackProfile(
            val name: String,
            val synth: (t: Double) -> Pair<Float, Float>,
        )

        val tracks = listOf(
            TrackProfile("HotMastered_SustainedPlusTransientPeak") { t ->
                // Hot track with periodic 0.98 dBFS snare/clap transient peaks + sustained 42 Hz sub
                val burst = (t % 2.0) < 0.04
                val hi = if (burst) 0.72 * sin(2.0 * PI * 3200.0 * t) else 0.14 * sin(2.0 * PI * 1400.0 * t)
                val bass = 0.22 * sin(2.0 * PI * 42.0 * t) + 0.10 * sin(2.0 * PI * 64.0 * t)
                val l = (bass + hi).coerceIn(-0.98, 0.98).toFloat()
                val r = (bass * 0.96 + hi * 1.03).coerceIn(-0.98, 0.98).toFloat()
                l to r
            },
            TrackProfile("DynamicPunchKick_Acoustic") { t ->
                val beat = t % 0.75
                val kick = if (beat < 0.22) 0.45 * exp(-beat * 12.0) * sin(2.0 * PI * (40.0 + 48.0 * exp(-beat * 35.0)) * beat) else 0.0
                val sust = 0.10 * sin(2.0 * PI * 52.0 * t) + 0.18 * sin(2.0 * PI * 440.0 * t) + 0.10 * sin(2.0 * PI * 6000.0 * t)
                val l = (kick + sust).coerceIn(-0.95, 0.95).toFloat()
                val r = (kick + sust * 0.95).coerceIn(-0.95, 0.95).toFloat()
                l to r
            },
            TrackProfile("VocalHeavy_DenseMidrange") { t ->
                val bass = 0.14 * sin(2.0 * PI * 32.0 * t) + 0.14 * sin(2.0 * PI * 64.0 * t)
                val mids = 0.28 * sin(2.0 * PI * 512.0 * t) + 0.25 * sin(2.0 * PI * 1000.0 * t) + 0.12 * sin(2.0 * PI * 2400.0 * t)
                val s = (bass + mids).coerceIn(-0.95, 0.95).toFloat()
                s to s
            },
        )

        val totalBlocks = (7.0 * sr / block).toInt()
        val bufWet = FloatArray(block * 2)
        val bufDry = FloatArray(block * 2)

        for (track in tracks) {
            val proc = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(heavyEqAndSub) }
            var peak = 0f
            var maxD2 = 0f
            var p1 = 0f
            var p2 = 0f
            var lateSubSumSq = 0.0
            var drySubSumSq = 0.0
            var lateFrames = 0

            val cycleFrames = 2286 // exact 2 cycles of 42 Hz @ 48 kHz -> zero sub-cycle phase ripple
            val subWindow = DoubleArray(cycleFrames)
            var subWinPos = 0
            var min42 = Double.MAX_VALUE
            var max42 = 0.0

            for (b in 0 until totalBlocks) {
                for (i in 0 until block) {
                    val t = (b * block + i) / sr
                    val (l, r) = track.synth(t)
                    bufWet[i * 2] = l
                    bufWet[i * 2 + 1] = r
                    bufDry[i * 2] = l
                    bufDry[i * 2 + 1] = r
                }
                proc.processBlock(bufWet, block)
                for (i in 0 until block) {
                    val y = bufWet[i * 2]
                    val yR = bufWet[i * 2 + 1]
                    assertTrue("Non-finite output on ${track.name}", y.isFinite() && yR.isFinite())
                    peak = max(peak, max(abs(y), abs(yR)))
                    if (b > 5 || i >= 2) {
                        maxD2 = max(maxD2, abs(y - 2f * p1 + p2))
                    }
                    p2 = p1
                    p1 = y
                }
                if (b >= (3.0 * sr / block).toInt()) {
                    for (i in 0 until block) {
                        lateSubSumSq += bufWet[i * 2].toDouble() * bufWet[i * 2]
                        drySubSumSq += bufDry[i * 2].toDouble() * bufDry[i * 2]
                    }
                    lateFrames += block
                    if (track.name.startsWith("HotMastered")) {
                        // Measure sustained 42 Hz stability outside the 40 ms burst window (beat in 0.30..1.90s)
                        for (i in 0 until block) {
                            val beatT = ((b * block + i) / sr) % 2.0
                            if (beatT in 0.30..1.90) {
                                subWindow[subWinPos++] = bufWet[i * 2].toDouble()
                                if (subWinPos == cycleFrames) {
                                    var c = 0.0; var s = 0.0
                                    val w = 2.0 * PI * 42.0 / sr
                                    for (k in 0 until cycleFrames) {
                                        c += subWindow[k] * cos(w * k)
                                        s += subWindow[k] * sin(w * k)
                                    }
                                    val mag42 = 2.0 * sqrt(c * c + s * s) / cycleFrames
                                    min42 = min(min42, mag42)
                                    max42 = max(max42, mag42)
                                    subWinPos = 0
                                }
                            } else {
                                subWinPos = 0
                            }
                        }
                    }
                }
            }

            val totalGainDb = db(sqrt(lateSubSumSq / lateFrames) / sqrt(drySubSumSq / lateFrames))
            println(String.format("TRACK %-40s | peak=%.4f | maxD2=%.4f | overallGain=%+.2f dB", track.name, peak, maxD2, totalGainDb))
            assertTrue("${track.name} clipped ($peak)", peak <= 1.0f)
            assertTrue("${track.name} crackled (maxD2=$maxD2)", maxD2 < 0.45f)
            assertTrue("${track.name} lost boost consistency ($totalGainDb dB)", totalGainDb > 0.5)
            if (track.name.startsWith("HotMastered")) {
                val swing42Db = db(max42 / min42.coerceAtLeast(1e-9))
                println(String.format("HOT_TRACK 42Hz recovery swing=%.2f dB (min=%.4f max=%.4f)", swing42Db, min42, max42))
                assertTrue("Sub bass suffered intermittent dropout after transient peak (min42=$min42 vs dry 0.22)", min42 > 0.28)
                assertTrue("Sub bass recovery swung excessively after transient ($swing42Db dB)", swing42Db < 5.5)
            }
        }
    }

    @Test
    fun eqAndSubOperateIndependentlyWithoutReducingEachOther() {
        val sr = 48_000.0
        val base = flatConfig()
        val eqOnly = base.copy(equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = listOf(10f, 10f, 0f, 0f, 0f, 4f, 0f, 0f, 6f, 0f)))
        val subOnly = base.copy(sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 12f, gain42HzDb = 12f, gain52HzDb = 10f))
        val both = eqOnly.copy(sub = subOnly.sub)

        val dry42 = measureStereoTone(42.0, base, sr, amp = 0.04).rmsL
        val dry1k = measureStereoTone(1000.0, base, sr, amp = 0.08).rmsL
        val dry8k = measureStereoTone(8000.0, base, sr, amp = 0.08).rmsL

        val subOnly42 = db(measureStereoTone(42.0, subOnly, sr, amp = 0.04).rmsL / dry42)
        val eqOnly42 = db(measureStereoTone(42.0, eqOnly, sr, amp = 0.04).rmsL / dry42)
        val both42 = db(measureStereoTone(42.0, both, sr, amp = 0.04).rmsL / dry42)

        val eqOnly1k = db(measureStereoTone(1000.0, eqOnly, sr, amp = 0.08).rmsL / dry1k)
        val both1k = db(measureStereoTone(1000.0, both, sr, amp = 0.08).rmsL / dry1k)

        val eqOnly8k = db(measureStereoTone(8000.0, eqOnly, sr, amp = 0.08).rmsL / dry8k)
        val both8k = db(measureStereoTone(8000.0, both, sr, amp = 0.08).rmsL / dry8k)

        println(
            String.format(
                "INDEPENDENCE | 42Hz Sub=%.2f EQ=%.2f Both=%.2f | 1kHz EQ=%.2f Both=%.2f | 8kHz EQ=%.2f Both=%.2f",
                subOnly42,
                eqOnly42,
                both42,
                eqOnly1k,
                both1k,
                eqOnly8k,
                both8k,
            ),
        )
        assertTrue("Combining EQ + Sub must keep >= Sub-only bass ($both42 vs $subOnly42)", both42 >= subOnly42 - 0.1)
        assertTrue("Combining Sub must not reduce EQ 1 kHz ($both1k vs $eqOnly1k)", abs(both1k - eqOnly1k) < 0.05)
        assertTrue("Combining Sub must not reduce EQ 8 kHz ($both8k vs $eqOnly8k)", abs(both8k - eqOnly8k) < 0.05)
    }
}
