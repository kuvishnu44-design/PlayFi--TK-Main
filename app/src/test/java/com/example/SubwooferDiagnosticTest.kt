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
import com.example.audio.SubState
import com.example.audio.TrebleState
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class SubwooferDiagnosticTest {
    private val sr = 48_000.0
    private val frames = 512

    private fun flat() = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
        masterEnabled = true,
        equalizer = EqualizerState(enabled = false, gainDb = 0f, bandsDb = List(10) { 0f }),
        reverb = com.example.audio.ReverbState(enabled = false),
        sub = SubState(enabled = false),
        treble = TrebleState(enabled = false),
        channel = ChannelState(enabled = true, mode = ChannelMode.STEREO),
        adjust = AdjustState(enabled = true, position = AdjustPosition.CENTER),
    )

    private fun db(r: Double) = 20.0 * log10(r.coerceAtLeast(1e-9))

    private fun measureTone(freq: Double, cfg: AudioFxConfig, amp: Double): Double {
        val p = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(cfg) }
        val buf = FloatArray(frames * 2)
        val warmupFrames = 96 * frames
        val measureFrames = (sr.toInt())
        val totalFrames = warmupFrames + measureFrames
        var sq = 0.0
        var n = 0
        var pos = 0
        while (pos < totalFrames) {
            val chunk = minOf(frames, totalFrames - pos)
            for (i in 0 until chunk) {
                val s = (amp * sin(2.0 * PI * freq * (pos + i) / sr)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            p.processBlock(buf, chunk)
            if (pos >= warmupFrames) {
                for (i in 0 until chunk) {
                    val y = buf[i * 2].toDouble()
                    sq += y * y
                    n++
                }
            }
            pos += chunk
        }
        return sqrt(sq / n)
    }

    @Test
    fun verifySubwooferVolumeZeroBypassIndependentBandsAndTightKick() {
        val base = flat()
        println("=== 1. VERIFY: VOLUME = 0 dB WITH 32/42/52 AT +20/+24 dB (MUST BE 0.00 dB OFF) ===")
        val subVol0Bands20 = base.copy(sub = SubState(enabled = true, volumeDb = 0f, gain32HzDb = 20f, gain42HzDb = 20f, gain52HzDb = 20f))
        val subVol0Bands24 = base.copy(sub = SubState(enabled = true, volumeDb = 0f, gain32HzDb = 24f, gain42HzDb = 24f, gain52HzDb = 24f))
        for (f in listOf(32.0, 42.0, 52.0, 64.0)) {
            val dry = measureTone(f, base, 0.05)
            val v0b20 = db(measureTone(f, subVol0Bands20, 0.05) / dry)
            val v0b24 = db(measureTone(f, subVol0Bands24, 0.05) / dry)
            println(String.format("Freq %4.0f Hz | Vol=0, Bands=+20: %+6.3f dB | Vol=0, Bands=+24: %+6.3f dB", f, v0b20, v0b24))
            assertTrue("Volume=0 (+20) must be exact 0 dB at ${f}Hz ($v0b20)", abs(v0b20) < 0.01)
            assertTrue("Volume=0 (+24) must be exact 0 dB at ${f}Hz ($v0b24)", abs(v0b24) < 0.01)
        }

        println("=== 2. VERIFY: PROGRESSIVE VOLUME RAMP (42 Hz, amp=0.05) ===")
        val dry42 = measureTone(42.0, base, 0.05)
        var prevDb = -1.0
        for (v in listOf(0f, 6f, 12f, 18f, 24f)) {
            val d = db(measureTone(42.0, base.copy(sub = SubState(enabled = true, volumeDb = v)), 0.05) / dry42)
            println(String.format("Vol=%4.0f dB -> %+6.2f dB", v, d))
            assertTrue("Volume ramp must strictly increase at Vol=$v ($d vs $prevDb)", d > prevDb + 0.5)
            prevDb = d
        }

        println("=== 3. VERIFY: REAL MUSIC LEVEL (amp=0.25) — 32/42/52 SLIDERS CLEARLY MOVE OUTPUT ===")
        for (f in listOf(32.0, 42.0, 52.0)) {
            val dry = measureTone(f, base, 0.25)
            val v12b0 = db(measureTone(f, base.copy(sub = SubState(enabled = true, volumeDb = 12f)), 0.25) / dry)
            val v12b10 = db(measureTone(f, base.copy(sub = SubState(enabled = true, volumeDb = 12f, gain32HzDb = if (f == 32.0) 10f else 0f, gain42HzDb = if (f == 42.0) 10f else 0f, gain52HzDb = if (f == 52.0) 10f else 0f)), 0.25) / dry)
            val v12b20 = db(measureTone(f, base.copy(sub = SubState(enabled = true, volumeDb = 12f, gain32HzDb = if (f == 32.0) 20f else 0f, gain42HzDb = if (f == 42.0) 20f else 0f, gain52HzDb = if (f == 52.0) 20f else 0f)), 0.25) / dry)
            println(String.format("Freq %4.0f Hz @0.25 | V12+0dB:%+5.2f | V12+10dB:%+5.2f | V12+20dB:%+5.2f dB (delta +10=%+.2f dB)", f, v12b0, v12b10, v12b20, v12b10 - v12b0))
            assertTrue("At normal music level (amp=0.25), ${f}Hz +10dB slider must noticeably boost output (${v12b10 - v12b0} dB)", v12b10 - v12b0 > 2.5)
        }

        println("=== 4. VERIFY: KICK DRUM RINGING / BOOMING / PLUCKING ===")
        val kickCfgs = listOf(
            "Dry" to base,
            "Sub ON Vol=0 Bands=24" to subVol0Bands24,
            "Sub ON Vol=12 Bands=0" to base.copy(sub = SubState(enabled = true, volumeDb = 12f)),
            "Sub ON Vol=12 Bands=20" to base.copy(sub = SubState(enabled = true, volumeDb = 12f, gain32HzDb = 20f, gain42HzDb = 20f, gain52HzDb = 20f)),
            "Sub ON Vol=20 Bands=20" to base.copy(sub = SubState(enabled = true, volumeDb = 20f, gain32HzDb = 20f, gain42HzDb = 20f, gain52HzDb = 20f)),
        )
        var dryTail = 0.0
        for ((name, cfg) in kickCfgs) {
            val p = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(cfg) }
            val buf = FloatArray(frames * 2)
            var peak = 0f
            var earlyRms = 0.0
            var lateRms = 0.0
            var lateN = 0
            var earlyN = 0
            for (b in 0 until 60) {
                for (i in 0 until frames) {
                    val n = b * frames + i
                    val t = (n - 4800) / sr
                    val s = if (t >= 0.0 && t < 0.14) {
                        (0.45 * exp(-t * 28.0) * sin(2.0 * PI * (46.0 + 70.0 * exp(-t * 45.0)) * t)).toFloat()
                    } else 0f
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                p.processBlock(buf, frames)
                for (i in 0 until frames) {
                    val n = b * frames + i
                    val y = buf[i * 2].toDouble()
                    peak = maxOf(peak, abs(buf[i * 2]))
                    if (n in 4800 until 11520) {
                        earlyRms += y * y
                        earlyN++
                    }
                    if (n in 11520 until 24000) {
                        lateRms += y * y
                        lateN++
                    }
                }
            }
            val tail = sqrt(lateRms / lateN)
            println(String.format("%-24s | peak=%.4f | bodyRMS=%.4f | ringTail(>140ms)=%.4f", name, peak, sqrt(earlyRms / earlyN), tail))
            if (name == "Dry") dryTail = tail
            if (name == "Sub ON Vol=0 Bands=24") {
                assertTrue("Volume=0 kick tail must remain controlled ($tail vs $dryTail)", tail < 0.012)
            }
        }
    }

    @Test
    fun verifyMonoSubToggleSumsSubBassOnlyBelow52HzAndPreservesStereoAbove() {
        val base = flat()

        fun measureStereoChannels(
            freqHz: Double,
            cfg: AudioFxConfig,
            leftGain: Double,
            rightGain: Double,
        ): Pair<Double, Double> {
            val p = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(cfg) }
            val buf = FloatArray(frames * 2)
            var sqL = 0.0
            var sqR = 0.0
            var n = 0
            for (b in 0 until 120) {
                for (i in 0 until frames) {
                    val s = 0.25 * sin(2.0 * PI * freqHz * (b * frames + i) / sr)
                    buf[i * 2] = (s * leftGain).toFloat()
                    buf[i * 2 + 1] = (s * rightGain).toFloat()
                }
                p.processBlock(buf, frames)
                if (b >= 70) {
                    for (i in 0 until frames) {
                        val l = buf[i * 2].toDouble()
                        val r = buf[i * 2 + 1].toDouble()
                        sqL += l * l
                        sqR += r * r
                        n++
                    }
                }
            }
            return sqrt(sqL / n) to sqrt(sqR / n)
        }

        val monoSubZeroVol = base.copy(
            sub = SubState(enabled = true, volumeDb = 0f, monoSubEnabled = true),
        )
        val stereoSubZeroVol = base.copy(
            sub = SubState(enabled = true, volumeDb = 0f, monoSubEnabled = false),
        )

        // 1. Opposite-phase stereo 40 Hz MUST NOT cancel to silence when Mono Sub is ON (phase-cancellation immunity)
        val (offL40, offR40) = measureStereoChannels(40.0, stereoSubZeroVol, 1.0, -1.0)
        val (onL40, onR40) = measureStereoChannels(40.0, monoSubZeroVol, 1.0, -1.0)
        assertTrue("Stereo 40 Hz anti-phase must stay audible when Mono Sub OFF ($offL40 / $offR40)", offL40 > 0.14 && offR40 > 0.14)
        assertTrue("Mono Sub ON must preserve anti-phase 40 Hz without phase cancellation ($onL40 / $onR40)", onL40 > 0.14 && onR40 > 0.14 && abs(onL40 - onR40) < 0.005)

        // 2. Opposite-phase stereo 120 Hz and 440 Hz stay full stereo when Mono Sub is ON
        val (onL120, onR120) = measureStereoChannels(120.0, monoSubZeroVol, 1.0, -1.0)
        val (onL440, onR440) = measureStereoChannels(440.0, monoSubZeroVol, 1.0, -1.0)
        assertTrue("Mono Sub ON must preserve 120 Hz stereo separation ($onL120 / $onR120)", onL120 > 0.14 && onR120 > 0.14)
        assertTrue("Mono Sub ON must preserve 440 Hz stereo separation ($onL440 / $onR440)", onL440 > 0.14 && onR440 > 0.14)

        // 3. Left-only 40 Hz splits equally to both L & R when Mono Sub is ON
        val (panOffL, panOffR) = measureStereoChannels(40.0, stereoSubZeroVol, 1.0, 0.0)
        val (panOnL, panOnR) = measureStereoChannels(40.0, monoSubZeroVol, 1.0, 0.0)
        assertTrue("Mono Sub OFF keeps L-only 40 Hz isolated ($panOffL vs $panOffR)", panOffL > 0.14 && panOffR < 0.002)
        assertTrue("Mono Sub ON centers L-only 40 Hz to both L & R ($panOnL vs $panOnR)", abs(panOnL - panOnR) < 0.002 && panOnR > 0.07)
    }
}
