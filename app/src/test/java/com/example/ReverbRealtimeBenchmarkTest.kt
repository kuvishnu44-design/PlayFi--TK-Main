package com.example

import com.example.audio.AdjustPosition
import com.example.audio.AdjustState
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.ChannelState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.Arrays
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Comprehensive real-time performance, stability, and audio-integrity test suite
 * for PlayFi's reverb DSP engine across sample rates, buffer sizes, program material,
 * continuous playback, rapid preset switching, denormals, and output routing modes.
 */
class ReverbRealtimeBenchmarkTest {

    private val threadMxBean: com.sun.management.ThreadMXBean? =
        (ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)
            ?.takeIf { it.isThreadAllocatedMemorySupported }

    private fun threadAllocatedBytes(): Long {
        val bean = threadMxBean ?: return -1L
        return bean.getThreadAllocatedBytes(Thread.currentThread().id)
    }

    private fun fillMusicalTestSignal(buf: FloatArray, frames: Int, sr: Double, startFrame: Long) {
        var idx = 0
        for (i in 0 until frames) {
            val t = (startFrame + i).toDouble() / sr
            // Bass-heavy 42 Hz sub + 84 Hz kick harmonic + vocal-band formants + airy 6 kHz/12 kHz content
            val sub = 0.28 * sin(2.0 * PI * 42.0 * t)
            val kick = 0.16 * sin(2.0 * PI * 84.0 * t) * (0.5 + 0.5 * sin(2.0 * PI * 2.0 * t))
            val vocal = 0.14 * sin(2.0 * PI * 320.0 * t) + 0.10 * sin(2.0 * PI * 1150.0 * t)
            val air = 0.06 * sin(2.0 * PI * 6200.0 * t) + 0.03 * sin(2.0 * PI * 12400.0 * t)
            val env = 0.65 + 0.35 * sin(2.0 * PI * 1.1 * t)
            val l = ((sub + kick + vocal * 1.05 + air) * env).toFloat()
            val r = ((sub + kick * 0.96 + vocal * 0.92 + air * 1.08) * env).toFloat()
            buf[idx] = l
            buf[idx + 1] = r
            idx += 2
        }
    }

    @Test
    fun benchmarkReverbOffVsOnAcrossSampleRatesAndBufferSizes() {
        val sampleRates = intArrayOf(44_100, 48_000)
        val bufferSizes = intArrayOf(64, 128, 256, 512, 1024, 2048)
        val failures = mutableListOf<String>()

        // One-time global JVM JIT pre-warmup across small and large callback sizes
        // so early matrix rows reflect compiled steady-state DSP (not C1/C2 compilation)
        run {
            val preReverb = PlayFiSmoothReverbProcessor(44_100f)
            val preBuf = FloatArray(1024 * 2)
            preReverb.applyState(ReverbState(enabled = true, volumePercent = 42f, distancePercent = 31f, spreadPercent = 90f))
            for (warmSize in intArrayOf(64, 128, 1024)) {
                val iters = if (warmSize <= 128) 600 else 300
                repeat(iters) {
                    fillMusicalTestSignal(preBuf, warmSize, 44_100.0, it.toLong() * warmSize)
                    preReverb.processBlock(preBuf, warmSize)
                }
            }
            preReverb.applyState(ReverbState(enabled = false))
            repeat(100) { preReverb.processBlock(preBuf, 64) }
        }

        println("=== PlayFi Reverb DSP Callback Timing Matrix (OFF vs ON) ===")
        for (sr in sampleRates) {
            for (frames in bufferSizes) {
                val deadlineUs = (frames.toDouble() / sr.toDouble()) * 1_000_000.0
                val warmupBlocks = max(120, (sr * 0.6 / frames).toInt())
                val measureBlocks = max(120, (sr * 2.0 / frames).toInt())

                for (reverbOn in booleanArrayOf(false, true)) {
                    val reverb = PlayFiSmoothReverbProcessor(sr.toFloat())
                    reverb.applyState(
                        ReverbState(
                            enabled = reverbOn,
                            volumePercent = 42f,
                            distancePercent = 31f,
                            spreadPercent = 90f,
                        ),
                        masterEnabled = true,
                    )

                    val buf = FloatArray(frames * 2)
                    var frameCursor = 0L

                    // Warmup JIT and delay lines thoroughly
                    repeat(warmupBlocks) {
                        fillMusicalTestSignal(buf, frames, sr.toDouble(), frameCursor)
                        frameCursor += frames
                        reverb.processBlock(buf, frames)
                    }

                    // Measure steady-state execution time & peak/finiteness
                    val timesNs = LongArray(measureBlocks)
                    var overruns = 0
                    var peakAbs = 0f
                    var anyNonFinite = false

                    for (b in 0 until measureBlocks) {
                        fillMusicalTestSignal(buf, frames, sr.toDouble(), frameCursor)
                        frameCursor += frames
                        val t0 = System.nanoTime()
                        reverb.processBlock(buf, frames)
                        val dt = System.nanoTime() - t0
                        timesNs[b] = dt
                        if (dt / 1000.0 > deadlineUs) overruns++

                        var k = 0
                        while (k < buf.size) {
                            val vl = buf[k]
                            val vr = buf[k + 1]
                            if (!vl.isFinite() || !vr.isFinite()) anyNonFinite = true
                            val m = max(abs(vl), abs(vr))
                            if (m > peakAbs) peakAbs = m
                            k += 2
                        }
                    }

                    // Dedicated zero-allocation check tightly wrapping processBlock() calls only
                    fillMusicalTestSignal(buf, frames, sr.toDouble(), frameCursor)
                    reverb.processBlock(buf, frames)
                    val baseline0 = threadAllocatedBytes()
                    val baseline1 = threadAllocatedBytes()
                    val baselineOverhead = if (baseline0 >= 0L && baseline1 >= 0L) baseline1 - baseline0 else 0L
                    val allocBefore = threadAllocatedBytes()
                    repeat(64) {
                        reverb.processBlock(buf, frames)
                    }
                    val allocAfter = threadAllocatedBytes()
                    val allocBytes = if (allocBefore >= 0L && allocAfter >= 0L) {
                        max(0L, (allocAfter - allocBefore) - baselineOverhead)
                    } else {
                        0L
                    }

                    Arrays.sort(timesNs)
                    val meanUs = timesNs.average() / 1000.0
                    val p95Us = timesNs[(measureBlocks * 95) / 100] / 1000.0
                    val p99Us = timesNs[(measureBlocks * 99) / 100] / 1000.0
                    val maxUs = timesNs[measureBlocks - 1] / 1000.0
                    val cpuPct = (meanUs / deadlineUs) * 100.0

                    println(
                        String.format(
                            "sr=%d buf=%4d rev=%-3s | deadline=%7.1fus mean=%6.1fus p95=%6.1fus p99=%6.1fus max=%6.1fus | cpu=%4.2f%% overruns=%d alloc=%dB peak=%.3f",
                            sr, frames, if (reverbOn) "ON" else "OFF",
                            deadlineUs, meanUs, p95Us, p99Us, maxUs, cpuPct, overruns, allocBytes, peakAbs,
                        ),
                    )

                    if (anyNonFinite) failures += "Non-finite output at sr=$sr frames=$frames on=$reverbOn"
                    if (allocBytes != 0L) failures += "Heap allocation (${allocBytes}B) at sr=$sr frames=$frames on=$reverbOn"
                    if (p99Us > deadlineUs || overruns > 1) {
                        failures += "Deadline overruns ($overruns, p99=${p99Us}us) at sr=$sr frames=$frames on=$reverbOn (max=${maxUs}us vs ${deadlineUs}us)"
                    }
                    if (peakAbs > 1.0001f) failures += "Peak clipped ($peakAbs) at sr=$sr frames=$frames on=$reverbOn"
                    if (cpuPct >= 20.0) failures += "Mean CPU too high (${cpuPct}%) at sr=$sr frames=$frames on=$reverbOn"
                }
            }
        }
        assertTrue("Reverb timing matrix failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    @Test
    fun continuousSixtySecondPlaybackRemainsStableWithinRealTimeBudget() {
        val sr = 48_000
        val frames = 1024
        val totalFramesTarget = sr * 60 // 60 full seconds = 2,880,000 frames
        val totalBlocks = totalFramesTarget / frames
        val deadlineUs = (frames.toDouble() / sr.toDouble()) * 1_000_000.0

        val dsp = PlayFiDspProcessor(sr.toFloat())
        val preset = BuiltInPresets.extremeDeepSubReverbPreset
        val baseCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        dsp.applyConfig(
            baseCfg.copy(
                masterEnabled = true,
                selectedPresetId = preset.id,
                equalizer = baseCfg.equalizer.copy(enabled = true, gainDb = preset.gainDb, bandsDb = preset.bandsDb),
                reverb = preset.reverb ?: ReverbState(),
                sub = preset.sub ?: baseCfg.sub,
                treble = preset.treble ?: baseCfg.treble,
            ),
        )

        val buf = FloatArray(frames * 2)
        // Thorough JIT warmup so timing measures steady-state real-time DSP (not C1/C2 compilation)
        repeat(200) {
            fillMusicalTestSignal(buf, frames, sr.toDouble(), it.toLong() * frames)
            dsp.processBlock(buf, frames)
        }

        val firstQuarterSumNs = LongArray(1)
        val lastQuarterSumNs = LongArray(1)
        var firstCount = 0
        var lastCount = 0
        var overruns = 0
        var maxUs = 0.0
        var totalNs = 0L
        var peakAbs = 0f
        var anyNonFinite = false

        for (b in 0 until totalBlocks) {
            fillMusicalTestSignal(buf, frames, sr.toDouble(), b.toLong() * frames)
            val t0 = System.nanoTime()
            dsp.processBlock(buf, frames)
            val dt = System.nanoTime() - t0
            totalNs += dt
            val dtUs = dt / 1000.0
            if (dtUs > maxUs) maxUs = dtUs
            if (dtUs > deadlineUs) overruns++
            if (b < totalBlocks / 4) {
                firstQuarterSumNs[0] += dt
                firstCount++
            } else if (b >= (totalBlocks * 3) / 4) {
                lastQuarterSumNs[0] += dt
                lastCount++
            }
            var k = 0
            while (k < buf.size) {
                val vl = buf[k]
                val vr = buf[k + 1]
                if (!vl.isFinite() || !vr.isFinite()) anyNonFinite = true
                val m = max(abs(vl), abs(vr))
                if (m > peakAbs) peakAbs = m
                k += 2
            }
        }

        val meanUs = (totalNs.toDouble() / totalBlocks) / 1000.0
        val q1MeanUs = (firstQuarterSumNs[0].toDouble() / firstCount) / 1000.0
        val q4MeanUs = (lastQuarterSumNs[0].toDouble() / lastCount) / 1000.0
        val cpuPct = (meanUs / deadlineUs) * 100.0

        println(
            String.format(
                "=== 60s Continuous Playback (Extreme Deep Sub + Reverb @ 48kHz/1024) === mean=%.1fus q1=%.1fus q4=%.1fus max=%.1fus deadline=%.1fus cpu=%.2f%% overruns=%d peak=%.3f",
                meanUs, q1MeanUs, q4MeanUs, maxUs, deadlineUs, cpuPct, overruns, peakAbs,
            ),
        )

        assertTrue("Non-finite sample detected during 60s continuous playback", !anyNonFinite)
        assertEquals("Deadline overruns during 60s continuous playback", 0, overruns)
        assertTrue("Output clipped during 60s continuous playback: $peakAbs", peakAbs <= 1.0001f)
        assertTrue("CPU regressed over time (q1=$q1MeanUs us, q4=$q4MeanUs us)", q4MeanUs < q1MeanUs * 2.5 + 150.0)
        assertTrue("Overall CPU too high: $cpuPct%", cpuPct < 25.0)
    }

    @Test
    fun denormalBombDecayDoesNotCauseCpuSpike() {
        val sr = 48_000
        val frames = 1024
        val reverb = PlayFiSmoothReverbProcessor(sr.toFloat())
        reverb.applyState(ReverbState(enabled = true, volumePercent = 45f, distancePercent = 50f, spreadPercent = 90f))
        val buf = FloatArray(frames * 2)

        // Warmup with normal audio
        repeat(20) {
            fillMusicalTestSignal(buf, frames, sr.toDouble(), it.toLong() * frames)
            reverb.processBlock(buf, frames)
        }
        val activeTimes = LongArray(40)
        for (i in activeTimes.indices) {
            fillMusicalTestSignal(buf, frames, sr.toDouble(), i.toLong() * frames)
            val t0 = System.nanoTime()
            reverb.processBlock(buf, frames)
            activeTimes[i] = System.nanoTime() - t0
        }
        val activeMeanUs = activeTimes.average() / 1000.0

        // Inject extreme subnormal inputs (1e-35f..1e-42f) followed by long silence decay
        val subnormalTimes = LongArray(60)
        for (i in subnormalTimes.indices) {
            val valTiny = if (i < 10) 1e-35f else if (i < 20) 1e-42f else 0f
            for (k in buf.indices) {
                buf[k] = if ((k and 1) == 0) valTiny else -valTiny
            }
            val t0 = System.nanoTime()
            reverb.processBlock(buf, frames)
            subnormalTimes[i] = System.nanoTime() - t0
            for (k in buf.indices) {
                assertTrue("Non-finite sample during denormal test", buf[k].isFinite())
            }
        }
        val subnormalMeanUs = subnormalTimes.average() / 1000.0
        println(
            String.format(
                "=== Denormal Bomb Test === activeMean=%.1fus subnormalMean=%.1fus ratio=%.2fx",
                activeMeanUs, subnormalMeanUs, subnormalMeanUs / max(activeMeanUs, 1.0),
            ),
        )
        assertTrue(
            "Subnormal CPU spike detected: activeMean=${activeMeanUs}us subnormalMean=${subnormalMeanUs}us",
            subnormalMeanUs <= activeMeanUs * 2.5 + 100.0,
        )
    }

    @Test
    fun rapidPresetSwitchingConcurrentControlAndResetsStayGlitchFree() {
        val sr = 48_000f
        val frames = 512
        val dsp = PlayFiDspProcessor(sr)
        val presets = BuiltInPresets.presetsFor(AudioFxDestination.AUDIO)
        val baseCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        val failure = AtomicReference<Throwable?>(null)
        val stopControl = AtomicBoolean(false)
        val controlReady = CountDownLatch(1)

        val buf = FloatArray(frames * 2)
        // Pre-build realistic preset configs (all branches: EQ, Sub, Treble, Reverb ON/OFF)
        val presetConfigs = presets.mapIndexed { idx, preset ->
            baseCfg.copy(
                masterEnabled = true,
                selectedPresetId = preset.id,
                equalizer = baseCfg.equalizer.copy(enabled = true, gainDb = preset.gainDb, bandsDb = preset.bandsDb),
                reverb = (preset.reverb ?: ReverbState()).copy(
                    enabled = (idx % 2 == 0) || (preset.reverb?.enabled == true),
                    volumePercent = ((idx * 17 + 20) % 101).toFloat(),
                    distancePercent = ((idx * 23 + 15) % 101).toFloat(),
                    spreadPercent = ((idx * 31 + 25) % 101).toFloat(),
                ),
                sub = preset.sub ?: baseCfg.sub,
                treble = preset.treble ?: baseCfg.treble,
            )
        }
        // Warm up ALL DSP branches thoroughly (Sub, EQ, Treble, Split Limiter, Reverb, Master Limiter)
        val warmCfg = BuiltInPresets.extremeDeepSubReverbPreset
        dsp.applyConfig(
            baseCfg.copy(
                masterEnabled = true,
                selectedPresetId = warmCfg.id,
                equalizer = baseCfg.equalizer.copy(enabled = true, gainDb = warmCfg.gainDb, bandsDb = warmCfg.bandsDb),
                reverb = warmCfg.reverb ?: ReverbState(enabled = true),
                sub = warmCfg.sub ?: baseCfg.sub,
                treble = warmCfg.treble ?: baseCfg.treble,
            ),
        )
        repeat(200) {
            fillMusicalTestSignal(buf, frames, sr.toDouble(), it.toLong() * frames)
            dsp.processBlock(buf, frames)
        }
        // Also warm up reset path once before timing
        dsp.resetStates()
        dsp.processBlock(buf, frames)

        val controlThread = Thread {
            try {
                var step = 0
                controlReady.countDown()
                while (!stopControl.get()) {
                    dsp.applyConfig(presetConfigs[step % presetConfigs.size])
                    // Simulate seeks / track changes every 25 mutations
                    if (step > 0 && step % 25 == 0) {
                        dsp.resetStates()
                    }
                    step++
                    Thread.sleep(2L)
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        controlThread.start()
        assertTrue(controlReady.await(2, TimeUnit.SECONDS))

        var maxSample = 0f
        var overruns = 0
        val timesNs = LongArray(400)
        var anyNonFinite = false
        val deadlineUs = (frames.toDouble() / sr.toDouble()) * 1_000_000.0
        for (b in 0 until 400) {
            // Include periodic pause/resume silence gaps
            if (b % 80 in 0..4) {
                buf.fill(0f)
            } else {
                fillMusicalTestSignal(buf, frames, sr.toDouble(), b.toLong() * frames)
            }
            val t0 = System.nanoTime()
            dsp.processBlock(buf, frames)
            val dt = System.nanoTime() - t0
            timesNs[b] = dt
            if (dt / 1000.0 > deadlineUs) overruns++
            for (k in buf.indices) {
                val v = buf[k]
                if (!v.isFinite()) anyNonFinite = true
                val a = abs(v)
                if (a > maxSample) maxSample = a
            }
        }

        stopControl.set(true)
        controlThread.join(3000L)
        Arrays.sort(timesNs)
        val meanUs = timesNs.average() / 1000.0
        val p95Us = timesNs[(timesNs.size * 95) / 100] / 1000.0
        val p99Us = timesNs[(timesNs.size * 99) / 100] / 1000.0
        val maxUs = timesNs.last() / 1000.0
        assertTrue("Control thread error: ${failure.get()}", failure.get() == null)
        assertTrue("Non-finite output during concurrent preset switching", !anyNonFinite)
        assertTrue("Output clipped during concurrent preset switching: $maxSample", maxSample <= 1.0001f)
        println(
            String.format(
                "=== Concurrent Rapid Preset + Reset Stress === blocks=400 mean=%.1fus p95=%.1fus p99=%.1fus max=%.1fus deadline=%.1fus overruns=%d peak=%.3f presets=%d",
                meanUs, p95Us, p99Us, maxUs, deadlineUs, overruns, maxSample, presets.size,
            ),
        )
        assertTrue(
            "p99 latency exceeded deadline during rapid preset switching ($p99Us vs $deadlineUs us)",
            p99Us < deadlineUs,
        )
        assertTrue(
            "Too many deadline overruns during rapid preset switching: $overruns",
            overruns <= 2,
        )
    }

    @Test
    fun routingModesAndOddBufferBoundariesWorkSafely() {
        val sampleRates = floatArrayOf(44_100f, 48_000f)
        val channels = listOf(
            ChannelState(enabled = true, mode = ChannelMode.STEREO),
            ChannelState(enabled = true, mode = ChannelMode.MONO),
        )
        val adjusts = listOf(
            AdjustState(enabled = true, position = AdjustPosition.LEFT),
            AdjustState(enabled = true, position = AdjustPosition.CENTER),
            AdjustState(enabled = true, position = AdjustPosition.RIGHT),
        )

        val baseCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        for (sr in sampleRates) {
            for (ch in channels) {
                for (adj in adjusts) {
                    val dsp = PlayFiDspProcessor(sr)
                    dsp.applyConfig(
                        baseCfg.copy(
                            masterEnabled = true,
                            reverb = ReverbState(enabled = true, volumePercent = 40f, distancePercent = 30f, spreadPercent = 90f),
                            channel = ch,
                            adjust = adj,
                        ),
                    )
                    val frames = 1024
                    val buf = FloatArray(frames * 2)
                    var energyL = 0.0
                    var energyR = 0.0
                    repeat(6) {
                        fillMusicalTestSignal(buf, frames, sr.toDouble(), it.toLong() * frames)
                        dsp.processBlock(buf, frames)
                    }
                    fillMusicalTestSignal(buf, frames, sr.toDouble(), 6L * frames)
                    dsp.processBlock(buf, frames)
                    for (i in 0 until frames) {
                        val l = buf[i * 2]
                        val r = buf[i * 2 + 1]
                        assertTrue("Non-finite sample sr=$sr ch=$ch adj=$adj", l.isFinite() && r.isFinite())
                        assertTrue("Clipped sample sr=$sr ch=$ch adj=$adj", abs(l) <= 1.0001f && abs(r) <= 1.0001f)
                        energyL += l * l
                        energyR += r * r
                    }
                    val rmsL = sqrt(energyL / frames)
                    val rmsR = sqrt(energyR / frames)
                    when (adj.position) {
                        AdjustPosition.LEFT -> {
                            assertTrue("LEFT routing should mute right channel (rmsR=$rmsR)", rmsR < 0.02)
                            assertTrue("LEFT routing should carry audio on left (rmsL=$rmsL)", rmsL > 0.05)
                        }
                        AdjustPosition.RIGHT -> {
                            assertTrue("RIGHT routing should mute left channel (rmsL=$rmsL)", rmsL < 0.02)
                            assertTrue("RIGHT routing should carry audio on right (rmsR=$rmsR)", rmsR > 0.05)
                        }
                        AdjustPosition.CENTER -> {
                            assertTrue("CENTER routing should carry audio on both channels (L=$rmsL R=$rmsR)", rmsL > 0.05 && rmsR > 0.05)
                        }
                    }
                }
            }
        }

        // Arbitrary odd frame sizes & defensive boundary guards
        val rev = PlayFiSmoothReverbProcessor(48_000f)
        rev.applyState(ReverbState(enabled = true, volumePercent = 50f, distancePercent = 40f, spreadPercent = 80f))
        val oddSizes = intArrayOf(0, -1, 1, 7, 13, 37, 127, 513, 1025, 4097)
        for (sz in oddSizes) {
            val buf = FloatArray(max(0, sz) * 2)
            if (sz > 0) fillMusicalTestSignal(buf, sz, 48_000.0, 0L)
            rev.processBlock(buf, sz)
            for (v in buf) assertTrue("Non-finite output for odd buffer size=$sz", v.isFinite())
        }
        // Overflow-safe offsetFrames >= buffer frames
        val small = FloatArray(20)
        rev.processBlockRange(small, offsetFrames = 10, frameCount = 100)
        rev.processBlockRange(small, offsetFrames = Int.MAX_VALUE, frameCount = 10)
        rev.processBlockRange(small, offsetFrames = -5, frameCount = 10)
    }
}
