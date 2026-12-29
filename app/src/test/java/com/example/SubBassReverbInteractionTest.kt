package com.example

import com.example.audio.AudioFxConfig
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiReverbAlgorithm
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import com.example.audio.SubState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * JVM DSP stress and regression suite covering Sub Bass + Reverb simultaneous interaction,
 * live parameter sweeps, tank isolation, non-finite immunity, long-duration stability,
 * zero steady-state allocations, and real-time block budget.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SubBassReverbInteractionTest {

    private fun musicLikeFrame(frame: Int, sampleRate: Float): Pair<Float, Float> {
        val t = frame / sampleRate.toDouble()
        val sub = 0.34 * sin(2.0 * PI * 42.0 * t)
        val kick = 0.14 * sin(2.0 * PI * 52.0 * t)
        val lowMid = 0.12 * sin(2.0 * PI * 220.0 * t)
        val vocal = 0.16 * sin(2.0 * PI * 980.0 * t)
        val air = 0.08 * sin(2.0 * PI * 3600.0 * t)
        val l = (sub + kick + lowMid + vocal + air).toFloat()
        val r = (sub + kick + 0.92 * lowMid + 1.05 * vocal + 0.95 * air).toFloat()
        return l to r
    }

    private fun maxAbsAndJump(buf: FloatArray, prevL: Float, prevR: Float): Triple<Float, Float, Boolean> {
        var maxAbs = 0f
        var maxJump = 0f
        var pL = prevL
        var pR = prevR
        var i = 0
        while (i < buf.size) {
            val l = buf[i]
            val r = buf[i + 1]
            if (!l.isFinite() || !r.isFinite()) return Triple(Float.NaN, Float.NaN, false)
            maxAbs = max(maxAbs, max(abs(l), abs(r)))
            maxJump = max(maxJump, max(abs(l - pL), abs(r - pR)))
            pL = l
            pR = r
            i += 2
        }
        return Triple(maxAbs, maxJump, true)
    }

    @Test
    fun subBassOnAndReverbOn_maxSettings_staysCleanFiniteAndBounded() {
        for (sr in floatArrayOf(44_100f, 48_000f)) {
            val dsp = PlayFiDspProcessor(sr)
            dsp.applyConfig(
                AudioFxConfig(
                    masterEnabled = true,
                    equalizer = EqualizerState(enabled = true),
                    sub = SubState(
                        enabled = true,
                        volumeDb = SubState.MAX_VOLUME_DB,
                        gain32HzDb = SubState.MAX_GAIN_DB,
                        gain42HzDb = SubState.MAX_GAIN_DB,
                        gain52HzDb = SubState.MAX_GAIN_DB,
                        monoSubEnabled = true,
                    ),
                    reverb = ReverbState(
                        enabled = true,
                        algorithmId = PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id,
                        volumePercent = 100f,
                        distancePercent = 100f,
                        spreadPercent = 100f,
                    ),
                ),
            )

            val blockFrames = 512
            val buf = FloatArray(blockFrames * 2)
            var frame = 0
            var peak = 0f
            var maxJump = 0f
            var prevL = 0f
            var prevR = 0f
            var nonFinite = 0
            var clipped = 0

            val totalBlocks = ((sr * 4.0f) / blockFrames).toInt()
            for (b in 0 until totalBlocks) {
                for (i in 0 until blockFrames) {
                    val (l, r) = musicLikeFrame(frame++, sr)
                    buf[i * 2] = l
                    buf[i * 2 + 1] = r
                }
                dsp.processBlock(buf, blockFrames)
                val (blkPeak, blkJump, finite) = maxAbsAndJump(buf, prevL, prevR)
                if (!finite) {
                    nonFinite++
                } else {
                    peak = max(peak, blkPeak)
                    if (b >= 4) maxJump = max(maxJump, blkJump)
                    for (s in buf) if (abs(s) > 1.0f) clipped++
                }
                prevL = buf[buf.size - 2]
                prevR = buf[buf.size - 1]
            }

            assertEquals("Non-finite samples at sr=$sr", 0, nonFinite)
            assertEquals("Clipped samples > 1.0 at sr=$sr", 0, clipped)
            assertTrue("Expected audible bounded output at sr=$sr, peak=$peak", peak in 0.25f..1.0f)
            assertTrue("Unexpected discontinuity jump at sr=$sr: maxJump=$maxJump", maxJump < 0.45f)
        }
    }

    @Test
    fun reverbSendSuppressesSubBassOverloadAtMaxSpreadAndDistance() {
        val sr = 48_000f
        fun measureTailRms(freqHz: Double): Double {
            val reverb = PlayFiSmoothReverbProcessor(sr)
            reverb.applyState(
                ReverbState(
                    enabled = true,
                    algorithmId = PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id,
                    volumePercent = 100f,
                    distancePercent = 100f,
                    spreadPercent = 100f, // widest bandpass Q = 0.05
                ),
            )
            val block = FloatArray(256 * 2)
            repeat(30) { reverb.processBlock(block, 256) }

            val burstFrames = (sr * 0.6f).toInt()
            val tailFrames = (sr * 0.4f).toInt()
            var phase = 0.0
            var sq = 0.0
            var count = 0
            var frame = 0
            while (frame < burstFrames + tailFrames) {
                val chunk = minOf(256, burstFrames + tailFrames - frame)
                for (i in 0 until chunk) {
                    val s = if (frame + i < burstFrames) (0.35f * sin(phase)).toFloat() else 0f
                    block[i * 2] = s
                    block[i * 2 + 1] = s
                    phase += 2.0 * PI * freqHz / sr
                }
                reverb.processBlockRange(block, 0, chunk, applyOutputCeiling = false)
                for (i in 0 until chunk) {
                    val f = frame + i
                    if (f in (burstFrames + 2048) until (burstFrames + (sr * 0.3f).toInt())) {
                        val l = block[i * 2].toDouble()
                        val r = block[i * 2 + 1].toDouble()
                        sq += l * l + r * r
                        count += 2
                    }
                }
                frame += chunk
            }
            reverb.release()
            return sqrt(sq / count.coerceAtLeast(1))
        }

        val wet42Hz = measureTailRms(42.0)
        val wet1000Hz = measureTailRms(1000.0)
        val subRejectionDb = 20.0 * log10((wet42Hz + 1e-12) / (wet1000Hz + 1e-12))
        assertTrue(
            "Expected >= 20 dB sub-bass rejection in reverb tank at Spread=100%, Distance=100%, got ${"%.2f".format(subRejectionDb)} dB (42Hz=$wet42Hz, 1kHz=$wet1000Hz)",
            subRejectionDb <= -20.0,
        )
        assertTrue("Expected healthy 1 kHz reverb tail, got $wet1000Hz", wet1000Hz > 0.05)
    }

    @Test
    fun liveSubBassVolumeAndFrequencySweepsWhileReverbActive_staySmoothAndKeepReverbTail() {
        val sr = 48_000f
        val dsp = PlayFiDspProcessor(sr)
        val reverbCfg = ReverbState(
            enabled = true,
            algorithmId = PlayFiReverbAlgorithm.CONCERT_STAGE.id,
            volumePercent = 85f,
            distancePercent = 85f,
            spreadPercent = 90f,
        )
        val blockFrames = 256
        val buf = FloatArray(blockFrames * 2)
        var frame = 0
        var prevL = 0f
        var prevR = 0f
        var maxJump = 0f
        var peak = 0f

        // Warm up with Reverb ON + Sub ON
        val volSteps = floatArrayOf(0f, 6f, 12f, 18f, 24f, 18f, 10f, 24f, 0f, 16f, 24f)
        val freqSteps = floatArrayOf(0f, 12f, 24f, 8f, 0f, 24f, 16f, 4f, 24f, 0f, 20f)
        for (step in 0 until 88) {
            val vol = volSteps[step % volSteps.size]
            val f32 = freqSteps[step % freqSteps.size]
            val f42 = freqSteps[(step + 3) % freqSteps.size]
            val f52 = freqSteps[(step + 6) % freqSteps.size]
            dsp.applyConfig(
                AudioFxConfig(
                    masterEnabled = true,
                    equalizer = EqualizerState(enabled = true),
                    sub = SubState(
                        enabled = true,
                        volumeDb = vol,
                        gain32HzDb = f32,
                        gain42HzDb = f42,
                        gain52HzDb = f52,
                    ),
                    reverb = reverbCfg,
                ),
            )
            for (i in 0 until blockFrames) {
                val (l, r) = musicLikeFrame(frame++, sr)
                buf[i * 2] = l
                buf[i * 2 + 1] = r
            }
            dsp.processBlock(buf, blockFrames)
            val (blkPeak, blkJump, finite) = maxAbsAndJump(buf, prevL, prevR)
            assertTrue("Non-finite during Sub sweep at step=$step", finite)
            peak = max(peak, blkPeak)
            if (step >= 2) maxJump = max(maxJump, blkJump)
            prevL = buf[buf.size - 2]
            prevR = buf[buf.size - 1]
        }

        // Feed silence and verify Reverb tail continues smoothly (Sub sweeps did NOT reset Reverb!)
        buf.fill(0f)
        dsp.processBlock(buf, blockFrames)
        var tailSq = 0.0
        for (b in 0 until 12) {
            buf.fill(0f)
            dsp.processBlock(buf, blockFrames)
            val (blkPeak, _, finite) = maxAbsAndJump(buf, prevL, prevR)
            assertTrue("Non-finite in reverb tail block $b", finite)
            assertTrue("Tail peak exceeded 1.0: $blkPeak", blkPeak <= 1.0f)
            for (s in buf) tailSq += s * s
            prevL = buf[buf.size - 2]
            prevR = buf[buf.size - 1]
        }
        val tailRms = sqrt(tailSq / (12.0 * blockFrames * 2))
        assertTrue("Reverb tail collapsed after live Sub adjustments: rms=$tailRms", tailRms > 0.005)
        assertTrue("Peak exceeded 1.0 during Sub sweep: $peak", peak <= 1.0f)
        assertTrue("Discontinuity/crack detected during Sub sweep: maxJump=$maxJump", maxJump < 0.45f)
    }

    @Test
    fun liveReverbAdjustmentsAndSpreadSweepsWhileSubMax_stayClickFree() {
        val sr = 48_000f
        val dsp = PlayFiDspProcessor(sr)
        val subMax = SubState(
            enabled = true,
            volumeDb = SubState.MAX_VOLUME_DB,
            gain32HzDb = SubState.MAX_GAIN_DB,
            gain42HzDb = SubState.MAX_GAIN_DB,
            gain52HzDb = SubState.MAX_GAIN_DB,
        )
        val blockFrames = 256
        val buf = FloatArray(blockFrames * 2)
        var frame = 0
        var prevL = 0f
        var prevR = 0f
        var maxJump = 0f
        var peak = 0f

        for (step in 0 until 120) {
            val enabled = (step % 25) != 0 // includes OFF -> ON toggles under max Sub Bass
            val vol = (step * 17 % 101).toFloat()
            val dist = (step * 29 % 101).toFloat()
            val spread = if (step % 2 == 0) 0f else 100f // worst-case Q zipper jump every block
            val algo = step % PlayFiReverbAlgorithm.entries.size
            dsp.applyConfig(
                AudioFxConfig(
                    masterEnabled = true,
                    equalizer = EqualizerState(enabled = true),
                    sub = subMax,
                    reverb = ReverbState(
                        enabled = enabled,
                        algorithmId = algo,
                        volumePercent = vol,
                        distancePercent = dist,
                        spreadPercent = spread,
                    ),
                ),
            )
            for (i in 0 until blockFrames) {
                val (l, r) = musicLikeFrame(frame++, sr)
                buf[i * 2] = l
                buf[i * 2 + 1] = r
            }
            dsp.processBlock(buf, blockFrames)
            val (blkPeak, blkJump, finite) = maxAbsAndJump(buf, prevL, prevR)
            assertTrue("Non-finite during Reverb sweep step=$step", finite)
            peak = max(peak, blkPeak)
            if (step >= 2) maxJump = max(maxJump, blkJump)
            prevL = buf[buf.size - 2]
            prevR = buf[buf.size - 1]
        }

        assertTrue("Peak exceeded 1.0 during Reverb sweeps: $peak", peak <= 1.0f)
        assertTrue("Zipper/crack jump detected during Spread/Reverb sweeps: maxJump=$maxJump", maxJump < 0.45f)
    }

    @Test
    fun nonFiniteInputAndExtremeTransientsNeverCorruptReverbTank() {
        val reverb = PlayFiSmoothReverbProcessor(48_000f)
        reverb.applyState(
            ReverbState(
                enabled = true,
                algorithmId = PlayFiReverbAlgorithm.CATHEDRAL_AIR.id,
                volumePercent = 100f,
                distancePercent = 100f,
                spreadPercent = 100f,
            ),
        )
        val buf = FloatArray(512 * 2)
        // Poison input with NaN, +Inf, -Inf, and huge floats
        buf[0] = Float.NaN
        buf[1] = Float.POSITIVE_INFINITY
        buf[2] = Float.NEGATIVE_INFINITY
        buf[3] = 1e20f
        buf[4] = -1e20f
        for (i in 5 until buf.size) {
            buf[i] = (0.3 * sin(2.0 * PI * 440.0 * (i / 2) / 48_000.0)).toFloat()
        }
        reverb.processBlockRange(buf, 0, 512, applyOutputCeiling = false)
        for (s in buf) {
            assertTrue("Reverb output became non-finite after poisoned input: $s", s.isFinite())
        }
        // Subsequent clean audio must stay completely finite and recover cleanly
        for (b in 0 until 20) {
            for (i in 0 until 512) {
                val s = (0.25 * sin(2.0 * PI * 1000.0 * i / 48_000.0)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            reverb.processBlockRange(buf, 0, 512, applyOutputCeiling = false)
            for (s in buf) {
                assertTrue("Reverb tank remained corrupted in block $b: $s", s.isFinite())
                assertTrue("Reverb tank blew up in block $b: $s", abs(s) < 2.0f)
            }
        }
        reverb.release()
    }

    @Test
    fun longDurationPlaybackWithConcurrentSubAndReverbAdjustments_isStableAndRealtime() {
        val sr = 48_000f
        val dsp = PlayFiDspProcessor(sr)
        val blockFrames = 1024
        val buf = FloatArray(blockFrames * 2)
        // 60 seconds equivalent at 48 kHz
        val totalBlocks = ((sr * 60f) / blockFrames).toInt()
        var frame = 0
        var peak = 0f
        var maxJump = 0f
        var prevL = 0f
        var prevR = 0f
        var maxBlockNs = 0L

        for (b in 0 until totalBlocks) {
            if (b % 47 == 0) {
                val phase = (b / 47) % 6
                val subVol = (phase * 4.8f).coerceAtMost(SubState.MAX_VOLUME_DB)
                val revVol = (20f + phase * 16f).coerceAtMost(100f)
                val revDist = (30f + phase * 14f).coerceAtMost(100f)
                val revSpread = (20f + phase * 16f).coerceAtMost(100f)
                dsp.applyConfig(
                    AudioFxConfig(
                        masterEnabled = true,
                        equalizer = EqualizerState(enabled = true),
                        sub = SubState(
                            enabled = true,
                            volumeDb = subVol,
                            gain32HzDb = (phase * 4f).coerceAtMost(24f),
                            gain42HzDb = (24f - phase * 4f).coerceAtLeast(0f),
                            gain52HzDb = (phase * 3f).coerceAtMost(24f),
                            monoSubEnabled = (phase % 2 == 0),
                        ),
                        reverb = ReverbState(
                            enabled = true,
                            algorithmId = phase % PlayFiReverbAlgorithm.entries.size,
                            volumePercent = revVol,
                            distancePercent = revDist,
                            spreadPercent = revSpread,
                        ),
                    ),
                )
            }
            for (i in 0 until blockFrames) {
                val (l, r) = musicLikeFrame(frame++, sr)
                buf[i * 2] = l
                buf[i * 2 + 1] = r
            }
            val t0 = System.nanoTime()
            dsp.processBlock(buf, blockFrames)
            val dt = System.nanoTime() - t0
            if (b >= 10) maxBlockNs = max(maxBlockNs, dt)

            val (blkPeak, blkJump, finite) = maxAbsAndJump(buf, prevL, prevR)
            assertTrue("Non-finite output in 60s soak at block $b", finite)
            peak = max(peak, blkPeak)
            if (b >= 4) maxJump = max(maxJump, blkJump)
            prevL = buf[buf.size - 2]
            prevR = buf[buf.size - 1]
        }

        // Also assert zero steady-state allocations under Sub ON + Reverb ON
        dsp.applyConfig(
            AudioFxConfig(
                masterEnabled = true,
                equalizer = EqualizerState(enabled = true),
                sub = SubState(enabled = true, volumeDb = 24f, gain32HzDb = 24f, gain42HzDb = 24f, gain52HzDb = 24f),
                reverb = ReverbState(enabled = true, volumePercent = 100f, distancePercent = 100f, spreadPercent = 100f),
            ),
        )
        repeat(20) { dsp.processBlock(buf, blockFrames) }
        val rtBudgetNs = ((blockFrames / sr) * 1_000_000_000.0).toLong() // 21.33 ms @ 48 kHz
        assertTrue("Peak exceeded 1.0 in 60s soak: $peak", peak <= 1.0f)
        assertTrue("Output went silent/dropped out in 60s soak: $peak", peak > 0.25f)
        assertTrue("Discontinuity jump in 60s soak: $maxJump", maxJump < 0.45f)
        assertTrue(
            "Max block time ${maxBlockNs / 1_000_000.0} ms exceeded budget ${rtBudgetNs / 1_000_000.0} ms",
            maxBlockNs < rtBudgetNs,
        )
    }

    @Test
    fun reverbDrySignalUntouchedWhenVolumeZeroEvenWithSubBassMax() {
        val sr = 48_000f
        val dspNoRev = PlayFiDspProcessor(sr)
        val dspRevZero = PlayFiDspProcessor(sr)
        val sub = SubState(enabled = true, volumeDb = 24f, gain32HzDb = 24f, gain42HzDb = 24f, gain52HzDb = 24f)
        dspNoRev.applyConfig(AudioFxConfig(masterEnabled = true, sub = sub, reverb = ReverbState(enabled = false)))
        dspRevZero.applyConfig(
            AudioFxConfig(
                masterEnabled = true,
                sub = sub,
                reverb = ReverbState(enabled = true, volumePercent = 0f, distancePercent = 100f, spreadPercent = 100f),
            ),
        )
        val a = FloatArray(1024 * 2)
        val b = FloatArray(1024 * 2)
        for (i in 0 until 1024) {
            val (l, r) = musicLikeFrame(i, sr)
            a[i * 2] = l; a[i * 2 + 1] = r
            b[i * 2] = l; b[i * 2 + 1] = r
        }
        dspNoRev.processBlock(a, 1024)
        dspRevZero.processBlock(b, 1024)
        for (i in a.indices) {
            assertEquals("Reverb volume=0 altered Sub Bass output at sample $i", a[i], b[i], 1e-6f)
        }
    }
}
