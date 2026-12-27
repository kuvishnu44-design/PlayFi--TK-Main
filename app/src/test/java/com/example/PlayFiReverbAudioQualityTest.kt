package com.example

import com.example.audio.PlayFiReverbAlgorithm
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlayFiReverbAudioQualityTest {

    private fun measureWetOnlySine(
        freqHz: Double,
        sampleRate: Float = 48_000f,
        algorithmId: Int = PlayFiReverbAlgorithm.CONCERT_STAGE.id,
        volumePercent: Float = 100f,
        distancePercent: Float = 40f,
        spreadPercent: Float = 70f,
        burstSeconds: Double = 0.6,
        tailSeconds: Double = 0.6,
        amp: Double = 0.35,
    ): Pair<Double, Double> {
        val dsp = PlayFiSmoothReverbProcessor(sampleRate)
        dsp.applyState(
            ReverbState(
                enabled = true,
                algorithmId = algorithmId,
                volumePercent = volumePercent,
                distancePercent = distancePercent,
                spreadPercent = spreadPercent,
            ),
        )
        val settle = FloatArray(256 * 2)
        repeat(40) { dsp.processBlock(settle, 256) }

        val blockFrames = 256
        val burstFrames = (sampleRate * burstSeconds).toInt()
        val tailFrames = (sampleRate * tailSeconds).toInt()
        val totalFrames = burstFrames + tailFrames
        val buf = FloatArray(blockFrames * 2)
        var phase = 0.0
        var earlyWetSq = 0.0
        var earlyWetN = 0
        var lateWetSq = 0.0
        var lateWetN = 0

        val lateStart = burstFrames + (0.08f * sampleRate).toInt()
        val lateEnd = burstFrames + (0.45f * sampleRate).toInt()
        val earlyStart = burstFrames + (0.005f * sampleRate).toInt()
        val earlyEnd = burstFrames + (0.08f * sampleRate).toInt()

        var frame = 0
        while (frame < totalFrames) {
            val chunk = minOf(blockFrames, totalFrames - frame)
            for (i in 0 until chunk) {
                val f = frame + i
                val s = if (f < burstFrames) (amp * sin(phase)).toFloat() else 0f
                buf[i * 2] = s
                buf[i * 2 + 1] = s
                phase += 2.0 * PI * freqHz / sampleRate
            }
            dsp.processBlock(buf, chunk)
            for (i in 0 until chunk) {
                val f = frame + i
                val l = buf[i * 2].toDouble()
                val r = buf[i * 2 + 1].toDouble()
                if (f in earlyStart until earlyEnd) {
                    earlyWetSq += l * l + r * r
                    earlyWetN += 2
                } else if (f in lateStart until lateEnd) {
                    lateWetSq += l * l + r * r
                    lateWetN += 2
                }
            }
            frame += chunk
        }
        dsp.release()
        val earlyRms = if (earlyWetN > 0) sqrt(earlyWetSq / earlyWetN) else 0.0
        val lateRms = if (lateWetN > 0) sqrt(lateWetSq / lateWetN) else 0.0
        return earlyRms to lateRms
    }

    private fun runStereoImpulse(
        sampleRate: Float = 48_000f,
        algorithmId: Int = PlayFiReverbAlgorithm.CONCERT_STAGE.id,
        durationSeconds: Float = 1.0f,
    ): FloatArray {
        val dsp = PlayFiSmoothReverbProcessor(sampleRate)
        dsp.applyState(
            ReverbState(
                enabled = true,
                algorithmId = algorithmId,
                volumePercent = 80f,
                distancePercent = 48f,
                spreadPercent = 94f,
            ),
        )
        val settle = FloatArray(256 * 2)
        repeat(40) { dsp.processBlock(settle, 256) }

        val totalFrames = (sampleRate * durationSeconds).toInt()
        val buf = FloatArray(totalFrames * 2)
        buf[0] = 0.65f
        buf[1] = 0.65f
        var off = 0
        while (off < totalFrames) {
            val chunk = minOf(256, totalFrames - off)
            dsp.processBlockRange(buf, off, chunk)
            off += chunk
        }
        dsp.release()
        return buf
    }

    @Test
    fun filterFrequenciesAndEightLfoRatesMatchPart4Spec() {
        assertEquals(220.0f, PlayFiSmoothReverbProcessor.K_REVERB_SEND_HPF_HZ, 0.001f)
        assertEquals(2050.0f, PlayFiSmoothReverbProcessor.K_VOCAL_POCKET_HZ, 0.001f)
        assertEquals(3600.0f, PlayFiSmoothReverbProcessor.K_TANK_DAMP_FILTER_HZ, 0.001f)

        val expectedLfo = floatArrayOf(0.31f, 0.41f, 0.53f, 0.67f, 0.79f, 0.94f, 1.09f, 1.27f)
        val actualLfo = PlayFiSmoothReverbProcessor.K_LFO_RATES_HZ
        assertEquals(8, actualLfo.size)
        for (i in expectedLfo.indices) {
            assertEquals("LFO rate mismatch at channel $i", expectedLfo[i], actualLfo[i], 0.0001f)
        }
        // All 8 rates must be strictly increasing and distinct (no duplicate modulation patterns).
        for (i in 1 until actualLfo.size) {
            assertTrue(actualLfo[i] > actualLfo[i - 1] + 0.05f)
        }
    }

    @Test
    fun drySignalIsCompletelyProtectedFromWetFilteringAcrossBassVocalsAndTreble() {
        val sr = 48_000f
        val freqs = doubleArrayOf(60.0, 220.0, 1000.0, 2050.0, 3600.0, 10_000.0)
        for (freq in freqs) {
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.applyState(
                ReverbState(
                    enabled = true,
                    algorithmId = PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id,
                    volumePercent = 0f,
                    distancePercent = 100f,
                    spreadPercent = 100f,
                ),
            )
            val input = FloatArray(1024 * 2)
            for (f in 0 until 1024) {
                input[f * 2] = (0.42 * sin(2.0 * PI * freq * f / sr)).toFloat()
                input[f * 2 + 1] = (0.28 * cos(2.0 * PI * freq * f / sr)).toFloat()
            }
            val expected = input.copyOf()
            dsp.processBlock(input, 1024)
            dsp.release()
            for (i in input.indices) {
                assertEquals(
                    "Dry signal altered at ${freq} Hz (sample $i)",
                    expected[i],
                    input[i],
                    1e-5f,
                )
            }
        }
    }

    @Test
    fun wetInputHpfSuppressesBassRumbleWhilePreservingMidrange() {
        val (early60, late60) = measureWetOnlySine(freqHz = 60.0, volumePercent = 100f)
        val (early100, late100) = measureWetOnlySine(freqHz = 100.0, volumePercent = 100f)
        val (early600, late600) = measureWetOnlySine(freqHz = 600.0, volumePercent = 100f)

        val bass60AttenDb = 20.0 * log10((early60 + 1e-12) / (early600 + 1e-12))
        val bass100AttenDb = 20.0 * log10((early100 + 1e-12) / (early600 + 1e-12))
        assertTrue(
            "Expected strong 60 Hz wet-send HPF attenuation (<= -16 dB), got $bass60AttenDb dB (e60=$early60, e600=$early600)",
            bass60AttenDb <= -16.0,
        )
        assertTrue(
            "Expected clear 100 Hz wet-send HPF attenuation (<= -9 dB), got $bass100AttenDb dB (e100=$early100, e600=$early600)",
            bass100AttenDb <= -9.0,
        )
        assertTrue(
            "Expected low late bass buildup vs midband: late60=$late60, late600=$late600",
            late60 < late600 * 0.25,
        )
    }

    @Test
    fun vocalPresenceFilterCreatesGentlePocketAt2050HzAndTankDampingControlsHighFrequencies() {
        val (early800, late800) = measureWetOnlySine(freqHz = 800.0, algorithmId = 2)
        val (early2050, late2050) = measureWetOnlySine(freqHz = 2050.0, algorithmId = 2)
        val (early8000, late8000) = measureWetOnlySine(freqHz = 8000.0, algorithmId = 2)

        // Vocal pocket (2050 Hz) should sit slightly calmer than pure midband without vanishing.
        assertTrue(
            "Expected gentle vocal pocket at 2050 Hz: early2050=$early2050, early800=$early800",
            early2050 < early800 * 0.98 && early2050 > early800 * 0.35,
        )

        // Tank damping filter (3600 Hz) must decay 8 kHz significantly faster than 800 Hz.
        val midRatio = late800 / (early800 + 1e-12)
        val hiRatio = late8000 / (early8000 + 1e-12)
        assertTrue(
            "Expected 8 kHz HF tail to decay faster than 800 Hz: hiRatio=$hiRatio, midRatio=$midRatio (l800=$late800, l8k=$late8000, e8k=$early8000)",
            hiRatio < midRatio * 0.65,
        )
    }

    @Test
    fun fullRangeFrequencyResponseHasNoRunawayResonancesOrSuddenColoration() {
        val freqs = doubleArrayOf(80.0, 180.0, 400.0, 800.0, 1500.0, 2050.0, 3600.0, 6000.0, 10_000.0)
        val responses = freqs.map { f ->
            val (early, late) = measureWetOnlySine(freqHz = f, algorithmId = 2, volumePercent = 100f)
            assertTrue("Non-finite response at $f Hz", early.isFinite() && late.isFinite())
            early
        }
        val peak = responses.maxOrNull() ?: 0.0
        val mid = responses[3] // 800 Hz reference
        assertTrue("Unexpected resonant peak in wet response: peak=$peak, mid800=$mid", peak <= mid * 1.8)
    }

    @Test
    fun allSixAlgorithmsProduceDenseEchoFreeContinuousStereoDiffusion() {
        val sr = 48_000f
        for (algo in PlayFiReverbAlgorithm.entries) {
            val ir = runStereoImpulse(sampleRate = sr, algorithmId = algo.id, durationSeconds = 1.0f)
            // Examine late diffused tail [120ms .. 480ms] using 40ms local windows
            // so natural exponential decay across a short room does not inflate crest factor.
            val start = (0.12f * sr).toInt()
            val end = (0.48f * sr).toInt()
            val windowFrames = (0.04f * sr).toInt()
            var totalNonZero = 0
            var totalSamples = 0
            var maxLocalCrest = 0.0
            var wStart = start
            while (wStart + windowFrames <= end) {
                var sumSq = 0.0
                var peak = 0.0
                for (i in wStart until wStart + windowFrames) {
                    val l = abs(ir[i * 2].toDouble())
                    val r = abs(ir[i * 2 + 1].toDouble())
                    sumSq += l * l + r * r
                    if (l > peak) peak = l
                    if (r > peak) peak = r
                    if (l > 1e-6) totalNonZero++
                    if (r > 1e-6) totalNonZero++
                }
                val n = windowFrames * 2
                totalSamples += n
                val rms = sqrt(sumSq / n)
                if (rms > 1e-5) {
                    val crest = peak / rms
                    if (crest > maxLocalCrest) maxLocalCrest = crest
                }
                wStart += windowFrames
            }
            val density = totalNonZero.toDouble() / totalSamples.toDouble()
            assertTrue("${algo.displayName}: low diffusion density $density", density > 0.90)
            assertTrue(
                "${algo.displayName}: discrete echo / high local crest factor $maxLocalCrest",
                maxLocalCrest in 1.2..6.5,
            )
        }
    }

    @Test
    fun modulationIsSmoothWithoutPitchWobbleOrChorusPulsingSpikes() {
        val sr = 48_000f
        val dsp = PlayFiSmoothReverbProcessor(sr)
        dsp.applyState(
            ReverbState(
                enabled = true,
                algorithmId = PlayFiReverbAlgorithm.VELVET_BLOOM.id,
                volumePercent = 90f,
                distancePercent = 58f,
                spreadPercent = 100f,
            ),
        )
        val blockFrames = 256
        val buf = FloatArray(blockFrames * 2)
        val totalBlocks = 480 // ~2.56 s continuous deterministic broadband audio
        var seed = 0x123456789ABCDEFuL
        val windowRms = mutableListOf<Double>()
        var winSq = 0.0
        var winSamples = 0
        var maxSampleStep = 0f
        var prevL = 0f
        var prevR = 0f

        for (b in 0 until totalBlocks) {
            for (f in 0 until blockFrames) {
                seed = seed * 6364136223846793005uL + 1442695040888963407uL
                val l = (((seed shr 33).toInt() and 0xFFFF) / 32768.0f - 1.0f) * 0.25f
                seed = seed * 6364136223846793005uL + 1442695040888963407uL
                val r = (((seed shr 33).toInt() and 0xFFFF) / 32768.0f - 1.0f) * 0.25f
                buf[f * 2] = l
                buf[f * 2 + 1] = r
            }
            dsp.processBlock(buf, blockFrames)
            for (f in 0 until blockFrames) {
                val l = buf[f * 2]
                val r = buf[f * 2 + 1]
                assertTrue("Non-finite sample during modulation test", l.isFinite() && r.isFinite())
                if (b >= 60) {
                    maxSampleStep = maxOf(maxSampleStep, abs(l - prevL), abs(r - prevR))
                }
                prevL = l
                prevR = r
                if (b >= 180) {
                    winSq += l.toDouble() * l + r.toDouble() * r
                    winSamples += 2
                    if (winSamples >= 2048 * 2) {
                        windowRms.add(sqrt(winSq / winSamples))
                        winSq = 0.0
                        winSamples = 0
                    }
                }
            }
        }
        dsp.release()

        val minRms = windowRms.minOrNull() ?: 0.0
        val maxRms = windowRms.maxOrNull() ?: 0.0
        val meanRms = windowRms.average()
        val rippleRatio = if (meanRms > 1e-9) (maxRms - minRms) / meanRms else 0.0
        var maxAdjJump = 0.0
        for (i in 1 until windowRms.size) {
            val jump = abs(windowRms[i] - windowRms[i - 1]) / (meanRms + 1e-9)
            if (jump > maxAdjJump) maxAdjJump = jump
        }
        assertTrue(
            "Expected stable modulation without chorus pulsing: ripple=$rippleRatio (min=$minRms, max=$maxRms)",
            rippleRatio < 0.35,
        )
        assertTrue(
            "Expected smooth window-to-window modulation envelope: maxAdjJump=$maxAdjJump",
            maxAdjJump < 0.20,
        )
        assertTrue(
            "Expected smooth finite waveform without wobble spikes: maxStep=$maxSampleStep",
            maxSampleStep < 1.25f,
        )
    }

    @Test
    fun monoCompatibilityIsPreservedWithoutDestructivePhaseCancellation() {
        val sr = 48_000f
        val freqs = doubleArrayOf(120.0, 500.0, 1200.0, 2500.0, 6000.0)
        for (freq in freqs) {
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.applyState(
                ReverbState(
                    enabled = true,
                    algorithmId = PlayFiReverbAlgorithm.CONCERT_STAGE.id,
                    volumePercent = 85f,
                    distancePercent = 50f,
                    spreadPercent = 100f,
                ),
            )
            val blockFrames = 256
            val buf = FloatArray(blockFrames * 2)
            var phase = 0.0
            var stereoSq = 0.0
            var monoSq = 0.0
            for (b in 0 until 100) {
                for (f in 0 until blockFrames) {
                    val s = (0.35 * sin(phase)).toFloat()
                    buf[f * 2] = s
                    buf[f * 2 + 1] = s
                    phase += 2.0 * PI * freq / sr
                }
                dsp.processBlock(buf, blockFrames)
                if (b >= 40) {
                    for (f in 0 until blockFrames) {
                        val l = buf[f * 2].toDouble()
                        val r = buf[f * 2 + 1].toDouble()
                        val m = 0.5 * (l + r)
                        stereoSq += 0.5 * (l * l + r * r)
                        monoSq += m * m
                    }
                }
            }
            dsp.release()
            val retention = sqrt(monoSq / (stereoSq + 1e-12))
            assertTrue(
                "Poor mono compatibility at $freq Hz: retention=$retention",
                retention > 0.72,
            )
        }
    }

    @Test
    fun filterBehaviorRemainsConsistentAcross44100_48000_And_96000Hz() {
        val rates = floatArrayOf(44_100f, 48_000f, 96_000f)
        val bassAttenuations = mutableListOf<Double>()
        val hfRatios = mutableListOf<Double>()

        for (sr in rates) {
            val (e60, _) = measureWetOnlySine(freqHz = 60.0, sampleRate = sr, algorithmId = 2)
            val (e600, l600) = measureWetOnlySine(freqHz = 600.0, sampleRate = sr, algorithmId = 2)
            val (e8k, l8k) = measureWetOnlySine(freqHz = 8000.0, sampleRate = sr, algorithmId = 2)

            val bassAttenDb = 20.0 * log10((e60 + 1e-12) / (e600 + 1e-12))
            val hfLateRatio = l8k / (l600 + 1e-12)
            bassAttenuations.add(bassAttenDb)
            hfRatios.add(hfLateRatio)

            assertTrue("Sample rate $sr Hz: expected 60 Hz HPF attenuation <= -16 dB, got $bassAttenDb dB", bassAttenDb <= -16.0)
            assertTrue("Sample rate $sr Hz: expected controlled 8 kHz late tail, got ratio=$hfLateRatio (e8k=$e8k, l8k=$l8k, l600=$l600)", hfLateRatio < 0.75)
        }

        val bassSpreadDb = (bassAttenuations.maxOrNull() ?: 0.0) - (bassAttenuations.minOrNull() ?: 0.0)
        val hfSpread = (hfRatios.maxOrNull() ?: 0.0) - (hfRatios.minOrNull() ?: 0.0)
        assertTrue("Inconsistent HPF bass attenuation across sample rates: $bassAttenuations (spread=$bassSpreadDb dB)", bassSpreadDb < 3.5)
        assertTrue("Inconsistent HF damping across sample rates: $hfRatios (spread=$hfSpread)", hfSpread < 0.25)
    }
}
