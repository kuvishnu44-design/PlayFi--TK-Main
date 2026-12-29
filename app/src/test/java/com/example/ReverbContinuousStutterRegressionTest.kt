package com.example

import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxPreset
import com.example.audio.BuiltInPresets
import com.example.audio.PlayFiDspProcessor
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Regression suite verifying PlayFi's full AudioFX + Reverb DSP chain runs continuously
 * without recurring 4–5 second audio dropouts, freezes, CPU drift, clipping, or heap
 * allocations across presets and live Reverb Volume/Distance/Spread adjustments.
 */
class ReverbContinuousStutterRegressionTest {

    private val threadMxBean: com.sun.management.ThreadMXBean? =
        (ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)
            ?.takeIf { it.isThreadAllocatedMemorySupported }

    private fun threadAllocatedBytes(): Long {
        val bean = threadMxBean ?: return -1L
        return bean.getThreadAllocatedBytes(Thread.currentThread().id)
    }

    private fun configForPreset(preset: AudioFxPreset): AudioFxConfig {
        val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        return base.copy(
            masterEnabled = true,
            selectedPresetId = preset.id,
            equalizer = base.equalizer.copy(
                enabled = true,
                gainDb = preset.gainDb,
                bandsDb = preset.bandsDb,
            ),
            reverb = preset.reverb ?: ReverbState(enabled = true),
            sub = preset.sub ?: base.sub,
            treble = preset.treble ?: base.treble,
        )
    }

    private fun fillSteadyProgram(buf: FloatArray, frames: Int, sr: Double, startFrame: Long) {
        var idx = 0
        for (i in 0 until frames) {
            val t = (startFrame + i).toDouble() / sr
            val sub = 0.24 * sin(2.0 * PI * 42.0 * t)
            val bass = 0.14 * sin(2.0 * PI * 96.0 * t)
            val mid = 0.16 * sin(2.0 * PI * 440.0 * t) + 0.10 * sin(2.0 * PI * 1320.0 * t)
            val high = 0.06 * sin(2.0 * PI * 5200.0 * t) + 0.04 * sin(2.0 * PI * 10400.0 * t)
            val l = (sub + bass + mid * 1.04 + high * 0.96).toFloat()
            val r = (sub + bass * 0.96 + mid * 0.95 + high * 1.05).toFloat()
            buf[idx] = l
            buf[idx + 1] = r
            idx += 2
        }
    }

    @Test
    fun continuousThreeMinuteFullFxPlaybackHasZeroDropoutsOverrunsOrAllocations() {
        val sr = 48_000
        val frames = 1024
        val totalSeconds = 180 // Covers 36+ potential 4–5s stutter cycles
        val totalBlocks = (sr * totalSeconds) / frames
        val deadlineUs = (frames.toDouble() / sr.toDouble()) * 1_000_000.0

        val preset = AudioFxPreset(
            id = "test_std_reverb_sub",
            name = "Test Std Reverb Sub",
            gainDb = -6f,
            bandsDb = listOf(8f, 6f, 2f, 0f, -1f, 0f, 1f, 3f, 5f, 4f),
            reverb = ReverbState(enabled = true, volumePercent = 58f, distancePercent = 30f, spreadPercent = 88f),
            sub = SubState(enabled = true, volumeDb = 10f, gain32HzDb = 8f, gain42HzDb = 10f, gain52HzDb = 6f, monoSubEnabled = true),
            treble = TrebleState(enabled = true, gainDb = 3f),
        )
        val dsp = PlayFiDspProcessor(sr.toFloat())
        dsp.applyConfig(configForPreset(preset))

        val buf = FloatArray(frames * 2)
        // Warm up JIT and fill all delay lines before measuring
        repeat(240) {
            fillSteadyProgram(buf, frames, sr.toDouble(), it.toLong() * frames)
            dsp.processBlock(buf, frames)
        }

        val windowBlocks = 5 // ~106.7 ms RMS windows
        var windowSqSum = 0.0
        var windowSamples = 0L
        var minWindowRms = Double.MAX_VALUE
        var maxWindowRms = 0.0
        var minWindowSec = 0.0

        var totalNs = 0L
        var q1SumNs = 0L
        var q4SumNs = 0L
        var q1Count = 0
        var q4Count = 0
        var maxUs = 0.0
        var overruns = 0
        var peakAbs = 0f
        var anyNonFinite = false

        val allocBefore = threadAllocatedBytes()

        for (b in 0 until totalBlocks) {
            fillSteadyProgram(buf, frames, sr.toDouble(), (240L + b) * frames)
            val t0 = System.nanoTime()
            dsp.processBlock(buf, frames)
            val dt = System.nanoTime() - t0
            totalNs += dt
            val dtUs = dt / 1000.0
            if (dtUs > maxUs) maxUs = dtUs
            if (dtUs > deadlineUs) overruns++

            if (b < totalBlocks / 4) {
                q1SumNs += dt
                q1Count++
            } else if (b >= (totalBlocks * 3) / 4) {
                q4SumNs += dt
                q4Count++
            }

            var i = 0
            while (i < buf.size) {
                val l = buf[i]
                val r = buf[i + 1]
                if (!l.isFinite() || !r.isFinite()) anyNonFinite = true
                val m = max(abs(l), abs(r))
                if (m > peakAbs) peakAbs = m
                windowSqSum += l.toDouble() * l.toDouble() + r.toDouble() * r.toDouble()
                windowSamples += 2
                i += 2
            }

            if ((b + 1) % windowBlocks == 0) {
                val rms = sqrt(windowSqSum / windowSamples)
                if (rms < minWindowRms) {
                    minWindowRms = rms
                    minWindowSec = ((b + 1) * frames).toDouble() / sr.toDouble()
                }
                if (rms > maxWindowRms) maxWindowRms = rms
                windowSqSum = 0.0
                windowSamples = 0L
            }
        }

        val allocAfter = threadAllocatedBytes()
        val allocatedBytes = if (allocBefore >= 0L && allocAfter >= 0L) allocAfter - allocBefore else 0L

        val meanUs = (totalNs.toDouble() / totalBlocks) / 1000.0
        val q1MeanUs = (q1SumNs.toDouble() / q1Count) / 1000.0
        val q4MeanUs = (q4SumNs.toDouble() / q4Count) / 1000.0
        val cpuPct = (meanUs / deadlineUs) * 100.0
        val rmsRatio = if (maxWindowRms > 0.0) minWindowRms / maxWindowRms else 0.0

        println(
            String.format(
                "=== 180s Full-FX Standard+Reverb+Sub (48kHz/1024) === mean=%.1fus q1=%.1fus q4=%.1fus max=%.1fus cpu=%.2f%% overruns=%d alloc=%dB rmsMin=%.4f@%.1fs rmsMax=%.4f ratio=%.3f peak=%.3f",
                meanUs, q1MeanUs, q4MeanUs, maxUs, cpuPct, overruns, allocatedBytes,
                minWindowRms, minWindowSec, maxWindowRms, rmsRatio, peakAbs,
            ),
        )

        assertTrue("Non-finite output during 180s playback", !anyNonFinite)
        assertTrue("Clipping detected: peak=$peakAbs", peakAbs <= 1.0001f)
        assertEquals("Expected zero steady-state heap allocations during 180s playback", 0L, allocatedBytes)
        assertEquals("Expected zero deadline overruns during 180s playback (max=${maxUs}us)", 0, overruns)
        assertTrue("Mean CPU too high: ${cpuPct}%", cpuPct < 15.0)
        assertTrue(
            "CPU drifted upward significantly from Q1 (${q1MeanUs}us) to Q4 (${q4MeanUs}us)",
            q4MeanUs <= max(q1MeanUs * 1.5, q1MeanUs + 250.0),
        )
        assertTrue(
            "Unexpected energy dropout detected at ${minWindowSec}s (minRms=$minWindowRms maxRms=$maxWindowRms ratio=$rmsRatio)",
            rmsRatio >= 0.70,
        )
    }

    @Test
    fun multiPresetFullFxAndLiveReverbSweepsStayContinuousAt44100Hz() {
        val sr = 44_100
        val frames = 512
        val totalSeconds = 60
        val totalBlocks = (sr * totalSeconds) / frames
        val deadlineUs = (frames.toDouble() / sr.toDouble()) * 1_000_000.0

        val presets = listOf(
            AudioFxPreset(
                id = "test_std_reverb_sub",
                name = "Test Std Reverb Sub",
                gainDb = -6f,
                bandsDb = listOf(8f, 6f, 2f, 0f, -1f, 0f, 1f, 3f, 5f, 4f),
                reverb = ReverbState(enabled = true, volumePercent = 58f, distancePercent = 30f, spreadPercent = 88f),
                sub = SubState(enabled = true, volumeDb = 10f, gain32HzDb = 8f, gain42HzDb = 10f, gain52HzDb = 6f, monoSubEnabled = true),
                treble = TrebleState(enabled = true, gainDb = 3f),
            ),
            AudioFxPreset(
                id = "test_normal_reverb",
                name = "Test Normal Reverb",
                gainDb = -3f,
                bandsDb = listOf(2f, 3f, 1f, 0f, -1f, 0f, 2f, 3f, 4f, 3f),
                reverb = ReverbState(enabled = true, volumePercent = 72f, distancePercent = 35f, spreadPercent = 79f),
                sub = SubState(enabled = false),
                treble = TrebleState(enabled = false),
            ),
            AudioFxPreset(
                id = "test_deep_sub_reverb",
                name = "Test Deep Sub Reverb",
                gainDb = -15f,
                bandsDb = listOf(15f, 10f, 4f, 0f, -1f, 0f, 1f, 3f, 5f, 4f),
                reverb = ReverbState(enabled = true, volumePercent = 69f, distancePercent = 10f, spreadPercent = 96f),
                sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 14f, gain42HzDb = 14f, gain52HzDb = 8f, monoSubEnabled = true),
                treble = TrebleState(enabled = true, gainDb = 4f),
            ),
            AudioFxPreset(
                id = "test_extreme_deep_sub_reverb",
                name = "Test Extreme Deep Sub Reverb",
                gainDb = -16f,
                bandsDb = listOf(16f, 12f, 5f, 0f, 0f, 0f, 2f, 4f, 6f, 5f),
                reverb = ReverbState(enabled = true, volumePercent = 69f, distancePercent = 20f, spreadPercent = 96f),
                sub = SubState(enabled = true, volumeDb = 18f, gain32HzDb = 16f, gain42HzDb = 16f, gain52HzDb = 10f, monoSubEnabled = true),
                treble = TrebleState(enabled = true, gainDb = 5f),
            ),
        )

        val dsp = PlayFiDspProcessor(sr.toFloat())
        val buf = FloatArray(frames * 2)
        dsp.applyConfig(configForPreset(presets.first()))

        // Warmup
        repeat(200) {
            fillSteadyProgram(buf, frames, sr.toDouble(), it.toLong() * frames)
            dsp.processBlock(buf, frames)
        }

        val blocksPerPreset = totalBlocks / presets.size
        var overruns = 0
        var maxUs = 0.0
        var totalNs = 0L
        var peakAbs = 0f
        var anyNonFinite = false
        var minBlockRms = Double.MAX_VALUE

        for (b in 0 until totalBlocks) {
            val presetIdx = (b / blocksPerPreset).coerceAtMost(presets.lastIndex)
            val localIdx = b - presetIdx * blocksPerPreset
            if (localIdx == 0 || localIdx % 128 == 0) {
                val basePreset = presets[presetIdx]
                val phase = localIdx.toDouble() / blocksPerPreset.toDouble()
                // Sweep Volume (10..85%), Distance (10..95%), Spread (10..100%) continuously
                val sweptReverb = ReverbState(
                    enabled = true,
                    volumePercent = (10f + 75f * (0.5 + 0.5 * sin(2.0 * PI * phase)).toFloat()).coerceIn(0f, 100f),
                    distancePercent = (10f + 85f * phase.toFloat()).coerceIn(0f, 100f),
                    spreadPercent = (10f + 90f * (0.5 + 0.5 * sin(4.0 * PI * phase)).toFloat()).coerceIn(0f, 100f),
                )
                dsp.applyConfig(configForPreset(basePreset).copy(reverb = sweptReverb))
            }

            fillSteadyProgram(buf, frames, sr.toDouble(), (200L + b) * frames)
            val t0 = System.nanoTime()
            dsp.processBlock(buf, frames)
            val dt = System.nanoTime() - t0
            totalNs += dt
            val dtUs = dt / 1000.0
            if (dtUs > maxUs) maxUs = dtUs
            if (dtUs > deadlineUs) overruns++

            var sqSum = 0.0
            var i = 0
            while (i < buf.size) {
                val l = buf[i]
                val r = buf[i + 1]
                if (!l.isFinite() || !r.isFinite()) anyNonFinite = true
                val m = max(abs(l), abs(r))
                if (m > peakAbs) peakAbs = m
                sqSum += l.toDouble() * l.toDouble() + r.toDouble() * r.toDouble()
                i += 2
            }
            val blockRms = sqrt(sqSum / buf.size)
            if (blockRms < minBlockRms) minBlockRms = blockRms
        }

        val meanUs = (totalNs.toDouble() / totalBlocks) / 1000.0
        val cpuPct = (meanUs / deadlineUs) * 100.0
        println(
            String.format(
                "=== 60s Multi-Preset + Live Reverb Sweeps (44.1kHz/512) === mean=%.1fus max=%.1fus deadline=%.1fus cpu=%.2f%% overruns=%d minBlockRms=%.4f peak=%.3f",
                meanUs, maxUs, deadlineUs, cpuPct, overruns, minBlockRms, peakAbs,
            ),
        )

        assertTrue("Non-finite sample during swept multi-preset playback", !anyNonFinite)
        assertTrue("Clipping detected during swept playback: peak=$peakAbs", peakAbs <= 1.0001f)
        assertEquals("Expected zero deadline overruns during swept playback (max=${maxUs}us)", 0, overruns)
        assertTrue("Audio dropped out during swept playback (minBlockRms=$minBlockRms)", minBlockRms > 0.05)
    }
}
