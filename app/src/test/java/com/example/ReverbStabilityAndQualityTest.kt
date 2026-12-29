package com.example

import android.media.MediaPlayer
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxPreset
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.ChannelState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiSessionAudioFx
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReverbStabilityAndQualityTest {

    @Test
    fun rapidPresetSwitchingAndReverbTogglesProduceZeroStallsClicksOrNonFiniteSamples() {
        val sr = 48_000f
        val frames = 512
        val processor = PlayFiDspProcessor(sr)
        val presets = listOf(
            BuiltInPresets.flatPreset,
            AudioFxPreset(
                id = "test_reverb",
                name = "Test Reverb",
                gainDb = -3f,
                bandsDb = listOf(2f, 3f, 1f, 0f, -1f, 0f, 2f, 3f, 4f, 3f),
                reverb = ReverbState(enabled = true, volumePercent = 72f, distancePercent = 35f, spreadPercent = 79f),
            ),
            AudioFxPreset(
                id = "test_flat_sub",
                name = "Test Flat Sub",
                gainDb = -4f,
                bandsDb = List(10) { 0f },
                reverb = ReverbState(enabled = false),
                sub = SubState(enabled = true, volumeDb = 10f, gain32HzDb = 6f, gain42HzDb = 8f, gain52HzDb = 4f),
            ),
            AudioFxPreset(
                id = "test_std_reverb_sub",
                name = "Test Std Reverb Sub",
                gainDb = -6f,
                bandsDb = listOf(8f, 6f, 2f, 0f, -1f, 0f, 1f, 3f, 5f, 4f),
                reverb = ReverbState(enabled = true, volumePercent = 58f, distancePercent = 30f, spreadPercent = 88f),
                sub = SubState(enabled = true, volumeDb = 10f, gain32HzDb = 8f, gain42HzDb = 10f, gain52HzDb = 6f),
                treble = TrebleState(enabled = true, gainDb = 3f),
            ),
            AudioFxPreset(
                id = "test_deep_sub",
                name = "Test Deep Sub",
                gainDb = -15f,
                bandsDb = listOf(15f, 10f, 4f, 0f, -1f, 0f, 1f, 3f, 5f, 4f),
                reverb = ReverbState(enabled = false),
                sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 14f, gain42HzDb = 14f, gain52HzDb = 8f),
            ),
            AudioFxPreset(
                id = "test_deep_sub_reverb",
                name = "Test Deep Sub Reverb",
                gainDb = -15f,
                bandsDb = listOf(15f, 10f, 4f, 0f, -1f, 0f, 1f, 3f, 5f, 4f),
                reverb = ReverbState(enabled = true, volumePercent = 69f, distancePercent = 10f, spreadPercent = 96f),
                sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 14f, gain42HzDb = 14f, gain52HzDb = 8f),
            ),
        )

        val buf = FloatArray(frames * 2)
        var prevL = 0f
        var prevR = 0f
        var maxSampleDelta = 0f

        for (step in 0 until 240) {
            val preset = presets[step % presets.size]
            val toggleReverb = (step % 3 != 0)
            val baseCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
            val cfg = baseCfg.copy(
                masterEnabled = true,
                selectedPresetId = preset.id,
                equalizer = baseCfg.equalizer.copy(enabled = true, gainDb = preset.gainDb, bandsDb = preset.bandsDb),
                reverb = (preset.reverb ?: ReverbState()).copy(
                    enabled = toggleReverb,
                    volumePercent = (20 + (step * 17) % 81).toFloat(),
                    distancePercent = (15 + (step * 23) % 86).toFloat(),
                    spreadPercent = (10 + (step * 29) % 91).toFloat(),
                ),
                sub = preset.sub ?: baseCfg.sub,
                treble = preset.treble ?: baseCfg.treble,
            )
            processor.applyConfig(cfg)

            for (i in 0 until frames) {
                val g = step * frames + i
                val t = g.toDouble() / sr
                val sig = (0.30 * sin(2.0 * PI * 110.0 * t) +
                    0.22 * sin(2.0 * PI * 440.0 * t) +
                    0.12 * sin(2.0 * PI * 3200.0 * t)).toFloat()
                buf[i * 2] = sig
                buf[i * 2 + 1] = sig * 0.9f
            }

            processor.processBlock(buf, frames)

            for (i in 0 until frames) {
                val l = buf[i * 2]
                val r = buf[i * 2 + 1]
                assertTrue("Non-finite output at step=$step i=$i", l.isFinite() && r.isFinite())
                assertTrue("Clipped output at step=$step i=$i: ($l, $r)", abs(l) <= 1.0f && abs(r) <= 1.0f)
                if (step > 0 || i > 128) {
                    maxSampleDelta = maxOf(maxSampleDelta, abs(l - prevL), abs(r - prevR))
                }
                prevL = l
                prevR = r
            }
        }
        assertTrue("Rapid preset/reverb switching caused click discontinuity (maxDelta=$maxSampleDelta)", maxSampleDelta < 0.85f)
    }

    @Test
    fun arbitraryBufferSizesSampleRatesAndBoundaryInputsAllocateZeroHeapAndStaySafe() {
        val sampleRates = listOf(44_100f, 48_000f, 96_000f)
        val bufferSizes = listOf(1, 7, 63, 64, 128, 256, 512, 1024, 2048, 4096, 10_000)

        for (sr in sampleRates) {
            val dsp = PlayFiDspProcessor(sr)
            dsp.applyConfig(
                BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
                    masterEnabled = true,
                    reverb = ReverbState(enabled = true, volumePercent = 55f, distancePercent = 65f, spreadPercent = 85f),
                ),
            )
            // Edge-case invalid calls must safely no-op
            dsp.processBlock(FloatArray(0), 0)
            dsp.processBlock(FloatArray(1), 1)
            dsp.processBlock(FloatArray(16), 200) // frameCount > array capacity must clamp safely

            for (frames in bufferSizes) {
                val buf = FloatArray(frames * 2) { idx ->
                    val t = (idx / 2).toDouble() / sr
                    (0.32 * sin(2.0 * PI * 330.0 * t)).toFloat()
                }
                dsp.processBlock(buf, frames)
                for (v in buf) {
                    assertTrue("Sample must be finite at sr=$sr frames=$frames", v.isFinite() && abs(v) <= 1.0f)
                }
            }
        }

        // Strict zero-heap check even on oversized 12,000-frame buffers
        val bigFrames = 12_000
        val bigDsp = PlayFiDspProcessor(48_000f)
        bigDsp.applyConfig(
            BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
                masterEnabled = true,
                reverb = ReverbState(enabled = true, volumePercent = 50f, distancePercent = 50f, spreadPercent = 90f),
            ),
        )
        val bigSrc = FloatArray(bigFrames * 2) { idx ->
            (0.25 * sin(2.0 * PI * 440.0 * (idx / 2) / 48_000.0)).toFloat()
        }
        val bigWork = FloatArray(bigFrames * 2)
        repeat(15) {
            System.arraycopy(bigSrc, 0, bigWork, 0, bigSrc.size)
            bigDsp.processBlock(bigWork, bigFrames)
        }
        val mxBean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        @Suppress("DEPRECATION")
        val tid = Thread.currentThread().id
        mxBean.getThreadAllocatedBytes(tid)
        val allocBefore = mxBean.getThreadAllocatedBytes(tid)
        repeat(10) {
            System.arraycopy(bigSrc, 0, bigWork, 0, bigSrc.size)
            bigDsp.processBlock(bigWork, bigFrames)
        }
        val allocAfter = mxBean.getThreadAllocatedBytes(tid)
        assertEquals("Oversized 12,000-frame blocks must still allocate 0 heap bytes", 0L, allocAfter - allocBefore)
    }

    @Test
    fun nonFiniteInputRecoversAutomaticallyWithoutPermanentlyStallingAudio() {
        val sr = 48_000f
        val frames = 512
        val reverb = PlayFiSmoothReverbProcessor(sr)
        reverb.applyState(ReverbState(enabled = true, volumePercent = 60f, distancePercent = 70f, spreadPercent = 85f))

        // Corrupt block with NaN / Infinity
        val bad = FloatArray(frames * 2) { idx ->
            when (idx % 5) {
                0 -> Float.NaN
                1 -> Float.POSITIVE_INFINITY
                2 -> Float.NEGATIVE_INFINITY
                else -> 0.3f
            }
        }
        reverb.processBlock(bad, frames)
        for (v in bad) {
            assertTrue("Corrupted block output must stay finite", v.isFinite())
        }

        // Subsequent clean musical block must remain audible, finite, and unmuted
        val clean = FloatArray(frames * 2) { idx ->
            (0.4 * sin(2.0 * PI * 440.0 * (idx / 2) / sr)).toFloat()
        }
        reverb.processBlock(clean, frames)
        var sumSq = 0.0
        for (v in clean) {
            assertTrue(v.isFinite() && abs(v) <= 1.0f)
            sumSq += v.toDouble() * v
        }
        val rms = sqrt(sumSq / clean.size)
        assertTrue("Reverb must stay audible after non-finite input recovery (rms=$rms)", rms > 0.15)
    }

    @Test
    fun concurrentControlMutationsAndAudioProcessingNeverBlockOrDeadlock() {
        val sr = 48_000f
        val frames = 512
        val processor = PlayFiDspProcessor(sr)
        val stop = AtomicBoolean(false)
        val errorRef = AtomicReference<Throwable?>(null)
        val startedLatch = CountDownLatch(1)

        val audioThread = Thread {
            try {
                val buf = FloatArray(frames * 2)
                var block = 0
                startedLatch.countDown()
                while (!stop.get() && block < 1500) {
                    for (i in 0 until frames) {
                        val t = (block * frames + i).toDouble() / sr
                        val s = (0.3 * sin(2.0 * PI * 440.0 * t)).toFloat()
                        buf[i * 2] = s
                        buf[i * 2 + 1] = s
                    }
                    processor.processBlock(buf, frames)
                    for (v in buf) {
                        if (!v.isFinite() || abs(v) > 1.0f) {
                            throw AssertionError("Invalid audio value $v at block $block")
                        }
                    }
                    block++
                }
            } catch (t: Throwable) {
                errorRef.set(t)
            }
        }

        val controlThread = Thread {
            try {
                startedLatch.await(2, TimeUnit.SECONDS)
                val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
                var iter = 0
                while (!stop.get() && iter < 4000) {
                    processor.applyConfig(
                        base.copy(
                            masterEnabled = true,
                            reverb = ReverbState(
                                enabled = (iter % 5 != 0),
                                volumePercent = (iter * 7 % 101).toFloat(),
                                distancePercent = (iter * 11 % 101).toFloat(),
                                spreadPercent = (iter * 13 % 101).toFloat(),
                            ),
                            channel = ChannelState(
                                enabled = true,
                                mode = if (iter % 9 == 0) ChannelMode.MONO else ChannelMode.STEREO,
                            ),
                        ),
                    )
                    iter++
                }
            } catch (t: Throwable) {
                errorRef.set(t)
            }
        }

        audioThread.start()
        controlThread.start()
        audioThread.join(10_000)
        stop.set(true)
        controlThread.join(5_000)

        assertTrue("Audio thread failed to finish cleanly (deadlock/stall)", !audioThread.isAlive)
        assertEquals(null, errorRef.get())
    }

    @Test
    fun musicalGenresBassHeavyTracksAndTrackTransitionsMaintainCleanTailWithoutClipping() {
        val sr = 48_000f
        val frames = 512
        val processor = PlayFiDspProcessor(sr)
        val presets = listOf(
            AudioFxPreset(
                id = "test_reverb",
                name = "Test Reverb",
                gainDb = -3f,
                bandsDb = listOf(2f, 3f, 1f, 0f, -1f, 0f, 2f, 3f, 4f, 3f),
                reverb = ReverbState(enabled = true, volumePercent = 72f, distancePercent = 35f, spreadPercent = 79f),
            ),
            AudioFxPreset(
                id = "test_std_reverb_sub",
                name = "Test Std Reverb Sub",
                gainDb = -6f,
                bandsDb = listOf(8f, 6f, 2f, 0f, -1f, 0f, 1f, 3f, 5f, 4f),
                reverb = ReverbState(enabled = true, volumePercent = 58f, distancePercent = 30f, spreadPercent = 88f),
                sub = SubState(enabled = true, volumeDb = 10f, gain32HzDb = 8f, gain42HzDb = 10f, gain52HzDb = 6f),
                treble = TrebleState(enabled = true, gainDb = 3f),
            ),
            AudioFxPreset(
                id = "test_deep_sub_reverb",
                name = "Test Deep Sub Reverb",
                gainDb = -15f,
                bandsDb = listOf(15f, 10f, 4f, 0f, -1f, 0f, 1f, 3f, 5f, 4f),
                reverb = ReverbState(enabled = true, volumePercent = 69f, distancePercent = 10f, spreadPercent = 96f),
                sub = SubState(enabled = true, volumeDb = 16f, gain32HzDb = 14f, gain42HzDb = 14f, gain52HzDb = 8f),
            ),
        )

        for (preset in presets) {
            val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
            processor.applyConfig(
                base.copy(
                    masterEnabled = true,
                    selectedPresetId = preset.id,
                    equalizer = base.equalizer.copy(enabled = true, gainDb = preset.gainDb, bandsDb = preset.bandsDb),
                    reverb = preset.reverb!!,
                    sub = preset.sub ?: base.sub,
                    treble = preset.treble ?: base.treble,
                ),
            )
            // Simulate track transition reset before playback
            processor.resetStates()

            // Feed bass-heavy + vocal + bright acoustic mix
            val buf = FloatArray(frames * 2)
            var tailSumSq = 0.0
            var peak = 0f
            for (b in 0 until 60) {
                for (i in 0 until frames) {
                    val t = (b * frames + i).toDouble() / sr
                    val active = if (b < 24) 1f else 0f
                    val sig = active * (
                        0.38 * sin(2.0 * PI * 42.0 * t) +
                            0.25 * sin(2.0 * PI * 260.0 * t) +
                            0.18 * sin(2.0 * PI * 1450.0 * t) +
                            0.10 * sin(2.0 * PI * 8500.0 * t)
                        ).toFloat()
                    buf[i * 2] = sig
                    buf[i * 2 + 1] = sig * 0.92f
                }
                processor.processBlock(buf, frames)
                for (v in buf) {
                    assertTrue(v.isFinite())
                    val a = abs(v)
                    if (a > peak) peak = a
                    assertTrue("Output clipped under bass-heavy reverb (${preset.name}): $a", a <= 1.0f)
                    if (b in 28..45) {
                        tailSumSq += v.toDouble() * v
                    }
                }
            }
            val tailRms = sqrt(tailSumSq / (18 * frames * 2))
            assertTrue("${preset.name} must emit smooth ambient tail after mix burst (tailRms=$tailRms)", tailRms > 0.0025)
        }
    }

    @Test
    fun sessionAudioFxRapidReverbToggleAndReleaseNeverDeadlocks() {
        val fx = PlayFiSessionAudioFx()
        val mp = MediaPlayer()
        val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        fx.attach(mp, base, ducked = false, initialTransportScale = 1f)

        val startNs = System.nanoTime()
        for (i in 0 until 40) {
            fx.applyConfig(
                base.copy(
                    masterEnabled = true,
                    reverb = ReverbState(
                        enabled = (i % 2 == 0),
                        volumePercent = (20 + i) .toFloat().coerceAtMost(100f),
                        distancePercent = (15 + i * 2).toFloat().coerceAtMost(100f),
                        spreadPercent = 90f,
                    ),
                ),
            )
        }
        fx.release()
        mp.release()
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("PlayFiSessionAudioFx reverb toggles + release stalled (${elapsedMs}ms)", elapsedMs < 2_000L)
    }
}
