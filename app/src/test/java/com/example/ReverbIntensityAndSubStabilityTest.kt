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
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Automated JVM DSP verification for Reverb intensity/controls (Volume, Distance, Spread)
 * and Sub Bass overall loudness stability / independence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReverbIntensityAndSubStabilityTest {

    private val sr = 48_000f

    private fun db(v: Double): Double = 20.0 * log10(v.coerceAtLeast(1e-12))

    private fun hannDftMag(buf: FloatArray, frames: Int, freqHz: Double): Double {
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
        return 2.0 * sqrt(c * c + s * s) / wSum
    }

    private fun measureReverbTail(
        volumePct: Float,
        distancePct: Float,
        spreadPct: Float,
        burstAmp: Float = 0.30f,
    ): Triple<Double, Double, Double> {
        val rev = PlayFiSmoothReverbProcessor(sr)
        rev.applyState(
            ReverbState(
                enabled = true,
                algorithmId = PlayFiReverbAlgorithm.CONCERT_STAGE.id,
                volumePercent = volumePct,
                distancePercent = distancePct,
                spreadPercent = spreadPct,
            ),
        )
        val warm = FloatArray(256 * 2)
        repeat(32) { rev.processBlock(warm, 256) }

        val burstFrames = (sr * 0.5f).toInt()
        val tailFrames = (sr * 0.6f).toInt()
        val buf = FloatArray(256 * 2)
        var frame = 0
        var midSq = 0.0
        var sideSq = 0.0
        var totalSq = 0.0
        var count = 0
        var lateSq = 0.0
        var lateCount = 0

        val tailStart = burstFrames + 2048
        val lateStart = burstFrames + (sr * 0.35f).toInt()
        while (frame < burstFrames + tailFrames) {
            val chunk = min(256, burstFrames + tailFrames - frame)
            for (i in 0 until chunk) {
                val f = frame + i
                if (f < burstFrames) {
                    val t = f / sr.toDouble()
                    val s = (
                        burstAmp * (
                            0.45 * sin(2.0 * PI * 440.0 * t) +
                                0.35 * sin(2.0 * PI * 1000.0 * t) +
                                0.20 * sin(2.0 * PI * 2400.0 * t)
                            )
                        ).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                } else {
                    buf[i * 2] = 0f
                    buf[i * 2 + 1] = 0f
                }
            }
            rev.processBlockRange(buf, 0, chunk, applyOutputCeiling = false)
            for (i in 0 until chunk) {
                val f = frame + i
                val l = buf[i * 2].toDouble()
                val r = buf[i * 2 + 1].toDouble()
                if (f >= tailStart) {
                    val mid = 0.5 * (l + r)
                    val side = 0.5 * (l - r)
                    midSq += mid * mid
                    sideSq += side * side
                    totalSq += 0.5 * (l * l + r * r)
                    count++
                }
                if (f >= lateStart) {
                    lateSq += 0.5 * (l * l + r * r)
                    lateCount++
                }
            }
            frame += chunk
        }
        rev.release()
        val rms = sqrt(totalSq / count.coerceAtLeast(1))
        val sideToMid = sqrt(sideSq / (midSq + 1e-18))
        val lateRms = sqrt(lateSq / lateCount.coerceAtLeast(1))
        return Triple(rms, sideToMid, lateRms)
    }

    @Test
    fun reverbVolumeSteps0_25_50_75_100ScaleClearlyAndAudibly() {
        val levels = floatArrayOf(0f, 25f, 50f, 75f, 100f)
        val rmsList = levels.map { measureReverbTail(it, distancePct = 65f, spreadPct = 80f).first }
        println("REVERB_VOL_RMS | 0=${rmsList[0]} 25=${rmsList[1]} 50=${rmsList[2]} 75=${rmsList[3]} 100=${rmsList[4]}")
        assertEquals("Volume=0% must emit zero wet tail", 0.0, rmsList[0], 1e-7)
        for (i in 2 until rmsList.size) {
            assertTrue(
                "Expected Volume=${levels[i]}% (${rmsList[i]}) > ${levels[i - 1]}% (${rmsList[i - 1]})",
                rmsList[i] > rmsList[i - 1] * 1.15,
            )
        }
        assertTrue("Expected clearly audible rich ambience at 100% Volume, got ${rmsList.last()}", rmsList.last() > 0.075)
    }

    @Test
    fun reverbDistanceMinVsMaxProducesClearDepthAndDecayIncrease() {
        val (rmsMin, _, lateMin) = measureReverbTail(volumePct = 80f, distancePct = 0f, spreadPct = 70f)
        val (rmsMax, _, lateMax) = measureReverbTail(volumePct = 80f, distancePct = 100f, spreadPct = 70f)
        println("REVERB_DIST | minRms=$rmsMin minLate=$lateMin | maxRms=$rmsMax maxLate=$lateMax")
        assertTrue("Max Distance tail ($rmsMax) must exceed Min ($rmsMin) by >= 2.9x", rmsMax > rmsMin * 2.9)
        assertTrue("Max Distance late decay ($lateMax) must vastly exceed Min ($lateMin)", lateMax > lateMin * 10.0)
    }

    @Test
    fun reverbSpreadMinVsMaxProducesClearStereoWidthExpansion() {
        val (rmsMin, sideRatioMin, _) = measureReverbTail(volumePct = 80f, distancePct = 70f, spreadPct = 0f)
        val (rmsMax, sideRatioMax, _) = measureReverbTail(volumePct = 80f, distancePct = 70f, spreadPct = 100f)
        println("REVERB_SPREAD | minRms=$rmsMin minSide/Mid=$sideRatioMin | maxRms=$rmsMax maxSide/Mid=$sideRatioMax")
        assertTrue(
            "Spread=100% Side/Mid ratio ($sideRatioMax) must be clearly wider than 0% ($sideRatioMin)",
            sideRatioMax > sideRatioMin * 3.0,
        )
        assertTrue("Spread=100% should also carry richer broadband ambience ($rmsMax vs $rmsMin)", rmsMax > rmsMin * 1.15)
    }

    @Test
    fun allThreeReverbControlsAt100ProduceRichContinuousFiniteOutput() {
        val (rms, sideRatio, lateRms) = measureReverbTail(volumePct = 100f, distancePct = 100f, spreadPct = 100f)
        assertTrue("Expected non-zero rich wet output at 100/100/100, got $rms", rms > 0.12 && rms.isFinite())
        assertTrue("Expected strong late tail at 100/100/100, got $lateRms", lateRms > 0.05 && lateRms.isFinite())
        assertTrue("Expected wide stereo image at 100/100/100, got side/mid=$sideRatio", sideRatio > 0.45 && sideRatio.isFinite())
    }

    @Test
    fun subBassOnOffAndContinuousSweepsDoNotModulateOverallMidrangeVolumeOrDc() {
        val dsp = PlayFiDspProcessor(sr)
        val block = 1024
        val buf = FloatArray(block * 2)
        var frame = 0
        var dcSum = 0.0
        var dcCount = 0
        var minMid = Double.MAX_VALUE
        var maxMid = 0.0
        var maxPeak = 0f

        val baseEq = EqualizerState(enabled = true, gainDb = 0f, bandsDb = listOf(4f, 2f, 0f, 0f, 0f, 0f, 0f, 2f, 4f, 2f))
        val baseTreble = TrebleState(enabled = true, gainDb = 2f)

        // Compare Sub OFF -> ON -> continuous Volume 0..24..0 -> continuous 32/42/52 sweeps
        for (b in 0 until 200) {
            val subEnabled = b >= 30
            val subVol = when {
                b < 30 -> 0f
                b < 80 -> ((b - 30) * 0.48f).coerceIn(0f, 24f)
                b < 130 -> 24f
                b < 180 -> (24f - (b - 130) * 0.48f).coerceIn(0f, 24f)
                else -> 0f
            }
            val g32 = if (b in 80..129) ((b - 80) * 0.48f).coerceIn(0f, 24f) else 12f
            val g42 = if (b in 80..129) (24f - (b - 80) * 0.48f).coerceIn(0f, 24f) else 12f
            val g52 = if (b in 80..129) (12f + 12f * sin(b * 0.3)).toFloat().coerceIn(0f, 24f) else 12f

            dsp.applyConfig(
                AudioFxConfig(
                    masterEnabled = true,
                    equalizer = baseEq,
                    sub = SubState(enabled = subEnabled, volumeDb = subVol, gain32HzDb = g32, gain42HzDb = g42, gain52HzDb = g52),
                    treble = baseTreble,
                    reverb = ReverbState(enabled = false),
                ),
            )
            for (i in 0 until block) {
                val t = frame++ / sr.toDouble()
                val s = (0.34 * sin(2.0 * PI * 42.0 * t) + 0.24 * sin(2.0 * PI * 1000.0 * t) + 0.10 * sin(2.0 * PI * 3500.0 * t)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            dsp.processBlock(buf, block)
            for (s in buf) {
                assertTrue("Non-finite output during Sub stability sweep", s.isFinite())
                maxPeak = max(maxPeak, abs(s))
                dcSum += s
                dcCount++
            }
            if (b >= 15) {
                val mid = hannDftMag(buf, block, 1000.0)
                minMid = min(minMid, mid)
                maxMid = max(maxMid, mid)
            }
        }
        val midSwingDb = db(maxMid / minMid.coerceAtLeast(1e-9))
        val dcOffset = dcSum / dcCount
        println("SUB_STABILITY | midSwingDb=$midSwingDb dcOffset=$dcOffset peak=$maxPeak")
        assertTrue("Clipping during Sub sweep: peak=$maxPeak", maxPeak <= 1.0f)
        assertTrue("Sub Bass caused overall 1 kHz midrange volume swing of ${"%.2f".format(midSwingDb)} dB", midSwingDb < 1.2)
        assertTrue("Unexpected DC offset under Sub Bass modulation: $dcOffset", abs(dcOffset) < 0.002)
    }

    @Test
    fun subBassAndReverbWorkIndependentlyAndStayStableLongDuration() {
        val dspNoSub = PlayFiDspProcessor(sr)
        val dspWithSub = PlayFiDspProcessor(sr)
        val revCfg = ReverbState(
            enabled = true,
            algorithmId = PlayFiReverbAlgorithm.CONCERT_STAGE.id,
            volumePercent = 85f,
            distancePercent = 75f,
            spreadPercent = 90f,
        )
        dspNoSub.applyConfig(AudioFxConfig(masterEnabled = true, sub = SubState(enabled = false), reverb = revCfg))
        dspWithSub.applyConfig(
            AudioFxConfig(
                masterEnabled = true,
                sub = SubState(enabled = true, volumeDb = 24f, gain32HzDb = 24f, gain42HzDb = 24f, gain52HzDb = 24f),
                reverb = revCfg,
            ),
        )

        val block = 1024
        val bufA = FloatArray(block * 2)
        val bufB = FloatArray(block * 2)
        var frame = 0
        for (b in 0 until 60) {
            for (i in 0 until block) {
                val t = frame++ / sr.toDouble()
                val s = (0.10 * sin(2.0 * PI * 42.0 * t) + 0.14 * sin(2.0 * PI * 1000.0 * t)).toFloat()
                bufA[i * 2] = s; bufA[i * 2 + 1] = s
                bufB[i * 2] = s; bufB[i * 2 + 1] = s
            }
            dspNoSub.processBlock(bufA, block)
            dspWithSub.processBlock(bufB, block)
        }
        // Feed silence and compare the 1 kHz reverb tails — Sub Bass must NOT change Reverb intensity!
        var tailA = 0.0
        var tailB = 0.0
        repeat(8) {
            bufA.fill(0f); bufB.fill(0f)
            dspNoSub.processBlock(bufA, block)
            dspWithSub.processBlock(bufB, block)
            tailA += hannDftMag(bufA, block, 1000.0)
            tailB += hannDftMag(bufB, block, 1000.0)
        }
        val revDiffDb = abs(db((tailB + 1e-12) / (tailA + 1e-12)))
        println("SUB_REV_INDEP | revTailNoSub=$tailA revTailWithSub=$tailB diffDb=$revDiffDb")
        assertTrue("Sub Bass altered 1 kHz Reverb intensity by $revDiffDb dB", revDiffDb < 0.25)

        // 60-second continuous soak with both enabled
        var minRms = Double.MAX_VALUE
        var maxRms = 0.0
        var soakPeak = 0f
        val totalBlocks = ((sr * 60f) / block).toInt()
        for (b in 0 until totalBlocks) {
            for (i in 0 until block) {
                val t = frame++ / sr.toDouble()
                val s = (0.24 * sin(2.0 * PI * 42.0 * t) + 0.20 * sin(2.0 * PI * 440.0 * t) + 0.14 * sin(2.0 * PI * 1000.0 * t)).toFloat()
                bufB[i * 2] = s; bufB[i * 2 + 1] = s
            }
            dspWithSub.processBlock(bufB, block)
            var sq = 0.0
            for (s in bufB) {
                assertTrue("Non-finite sample in 60s soak", s.isFinite())
                soakPeak = max(soakPeak, abs(s))
                sq += s * s
            }
            if (b >= 30) {
                val rms = sqrt(sq / bufB.size)
                minRms = min(minRms, rms)
                maxRms = max(maxRms, rms)
            }
        }
        val rmsSwingDb = db(maxRms / minRms.coerceAtLeast(1e-9))
        println("SOAK_60S | minRms=$minRms maxRms=$maxRms swingDb=$rmsSwingDb peak=$soakPeak")
        assertTrue("60s soak clipped: peak=$soakPeak", soakPeak <= 1.0f)
        assertTrue("60s soak loudness unstable: swing=$rmsSwingDb dB", rmsSwingDb < 1.5)
    }
}
