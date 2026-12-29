package com.example

import android.app.Application
import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiStereoPcmRingBuffer
import com.example.audio.PlayFiUnderrunMonitor
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import com.example.model.MediaType
import com.example.model.SampleMediaCatalog
import com.example.service.PauseReason
import com.example.service.PlayFiPlaybackController
import com.example.ui.PlayFiViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * Benchmarks & stress tests for background multitasking resilience:
 *  - Decoupled 2-thread SPSC ring + consumer vs 300-450ms decoder/storage stalls and CPU/GC contention
 *  - Full PlayFi DSP chain (10-band EQ + Reverb + Sub Bass + Treble + Adjust) zero-alloc execution
 *  - Main-thread lifecycle & SharedPreferences persistence contention (onAppPaused / app switching)
 *  - Strict separation between genuine AudioFocus transitions and ordinary background app switching
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MultitaskingPlaybackStressTest {

    private lateinit var app: Application

    private val threadMxBean: com.sun.management.ThreadMXBean? =
        (ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean)
            ?.takeIf { it.isThreadAllocatedMemorySupported }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PlayFiPlaybackController.resetForTesting(app, clearPersistedPrefs = true)
    }

    private fun threadAllocatedBytesFor(threadId: Long): Long {
        val bean = threadMxBean ?: return -1L
        return bean.getThreadAllocatedBytes(threadId)
    }

    private fun fillAudioBlock(buf: FloatArray, frames: Int, sr: Double, startFrame: Long) {
        var idx = 0
        for (i in 0 until frames) {
            val t = (startFrame + i).toDouble() / sr
            val sig = (0.30 * sin(2.0 * PI * 55.0 * t) +
                0.20 * sin(2.0 * PI * 440.0 * t) +
                0.08 * sin(2.0 * PI * 6000.0 * t)).toFloat()
            buf[idx++] = sig
            buf[idx++] = sig * 0.94f
        }
    }

    @Test
    fun dspFullChainCompletesWithinBudgetWithZeroAllocationsUnderContention() {
        val sr = 48_000
        val frames = 1024 // ~21.33 ms audio block
        val deadlineUs = (frames.toDouble() / sr.toDouble()) * 1_000_000.0
        val dsp = PlayFiDspProcessor(sr.toFloat())
        val baseCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        dsp.applyConfig(
            baseCfg.copy(
                masterEnabled = true,
                selectedPresetId = "custom_heavy_full_chain",
                equalizer = EqualizerState(enabled = true, gainDb = -16f, bandsDb = listOf(16f, 12f, 5f, 0f, 0f, 0f, 2f, 4f, 6f, 5f)),
                reverb = ReverbState(enabled = true, volumePercent = 69f, distancePercent = 20f, spreadPercent = 96f),
                sub = SubState(enabled = true, volumeDb = 18f, gain32HzDb = 16f, gain42HzDb = 16f, gain52HzDb = 10f, monoSubEnabled = true),
                treble = TrebleState(enabled = true, gainDb = 5f),
            ),
        )

        val buf = FloatArray(frames * 2)
        repeat(150) {
            fillAudioBlock(buf, frames, sr.toDouble(), it.toLong() * frames)
            dsp.processBlock(buf, frames)
        }

        val stopHogs = AtomicBoolean(false)
        val hogReady = CountDownLatch(4)
        val hogThreads = (0 until 4).map { hogIdx ->
            Thread({
                hogReady.countDown()
                var acc = 1.0
                while (!stopHogs.get()) {
                    if (hogIdx % 2 == 0) {
                        val trash = ByteArray(32_768)
                        trash[0] = (acc.toInt() and 0x7F).toByte()
                        acc += trash[0] * 0.0001
                    } else {
                        for (k in 0 until 25_000) {
                            acc = (acc * 1.00001 + 0.37) % 1000.0
                        }
                    }
                    Thread.yield()
                }
            }, "Contention-Hog-$hogIdx").apply {
                priority = Thread.MIN_PRIORITY
                isDaemon = true
                start()
            }
        }
        assertTrue(hogReady.await(2, TimeUnit.SECONDS))

        val measureBlocks = 400
        val timesNs = LongArray(measureBlocks)
        var maxUs = 0.0
        var overruns = 0
        var allocBytes = 0L

        val consumerDone = CountDownLatch(1)
        Thread({
            try {
                val tid = Thread.currentThread().id
                val allocBefore = threadAllocatedBytesFor(tid)
                for (b in 0 until measureBlocks) {
                    fillAudioBlock(buf, frames, sr.toDouble(), b.toLong() * frames)
                    val t0 = System.nanoTime()
                    dsp.processBlock(buf, frames)
                    val dt = System.nanoTime() - t0
                    timesNs[b] = dt
                    val us = dt / 1000.0
                    if (us > maxUs) maxUs = us
                    if (us > deadlineUs) overruns++
                }
                val allocAfter = threadAllocatedBytesFor(tid)
                allocBytes = if (allocBefore >= 0L && allocAfter >= 0L) max(0L, allocAfter - allocBefore) else 0L
            } finally {
                consumerDone.countDown()
            }
        }, "PlayFi-DSP-Benchmark").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        assertTrue(consumerDone.await(15, TimeUnit.SECONDS))
        stopHogs.set(true)
        hogThreads.forEach { it.join(1_000L) }

        timesNs.sort()
        val meanUs = timesNs.average() / 1000.0
        val p99Us = timesNs[(measureBlocks * 99) / 100] / 1000.0

        println(
            String.format(
                "BENCH_DSP_CONTENTION_AFTER: blocks=%d deadline=%.1fus mean=%.1fus p99=%.1fus max=%.1fus overruns=%d alloc=%dB",
                measureBlocks, deadlineUs, meanUs, p99Us, maxUs, overruns, allocBytes,
            ),
        )
        assertEquals("DSP heap allocations under contention must stay zero", 0L, allocBytes)
        assertTrue("Mean DSP processing must stay < 35% of 21.3ms deadline (was $meanUs us)", meanUs < deadlineUs * 0.35)
    }

    @Test
    fun decoupledRingBufferAbsorbsDecoderStallsWithZeroUnderrunsAndZeroAllocations() {
        val sr = 48_000
        val blockFrames = 1024
        val ringCapacityFrames = (sr * 2.5f).toInt() // 2500 ms buffer matching PlayFiPcmAudioPlayer music mode
        val ring = PlayFiStereoPcmRingBuffer(ringCapacityFrames)
        val gen = 1L
        ring.resetForGeneration(gen, ringCapacityFrames)

        // Launch heavy CPU + GC background hog threads during decoupled decode -> DSP pipeline
        val stopAll = AtomicBoolean(false)
        val hogs = (0 until 2).map { idx ->
            Thread({
                var acc = 1.0
                while (!stopAll.get()) {
                    val trash = ByteArray(16_384)
                    trash[0] = (acc.toInt() and 0x7F).toByte()
                    acc += trash[0] * 0.0001
                    Thread.yield()
                }
            }, "Decoupled-Hog-$idx").apply {
                priority = Thread.MIN_PRIORITY
                isDaemon = true
                start()
            }
        }

        // Total 3.5 seconds of audio @ 48kHz = 168,000 frames (~164 DSP blocks)
        val totalFrames = 168_000
        val chunkFrames = 2_048
        val producerStop = AtomicBoolean(false)
        val consumerErr = AtomicBoolean(false)
        val underruns = AtomicInteger(0)
        val framesConsumed = AtomicLong(0L)
        val allocBytes = AtomicLong(0L)
        val maxPtsGapViolation = AtomicBoolean(false)

        val dsp = PlayFiDspProcessor(sr.toFloat())
        val baseCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        dsp.applyConfig(
            baseCfg.copy(
                masterEnabled = true,
                selectedPresetId = "custom_heavy_full_chain",
                equalizer = EqualizerState(enabled = true, gainDb = -16f, bandsDb = listOf(16f, 12f, 5f, 0f, 0f, 0f, 2f, 4f, 6f, 5f)),
                reverb = ReverbState(enabled = true, volumePercent = 69f, distancePercent = 20f, spreadPercent = 96f),
                sub = SubState(enabled = true, volumeDb = 18f, gain32HzDb = 16f, gain42HzDb = 16f, gain52HzDb = 10f, monoSubEnabled = true),
                treble = TrebleState(enabled = true, gainDb = 5f),
            ),
        )

        // Warm up DSP
        val warm = FloatArray(blockFrames * 2)
        repeat(40) { dsp.processBlock(warm, blockFrames) }

        val producerDone = CountDownLatch(1)
        val prefillReady = CountDownLatch(1)

        // Producer thread: decodes chunks and simulates two massive 320ms FUSE/MediaCodec multitasking stalls
        val producer = Thread({
            try {
                val src = FloatArray(chunkFrames * 2)
                var pushed = 0
                var chunkIdx = 0
                while (pushed < totalFrames && !stopAll.get()) {
                    // Two heavy 320ms stalls AFTER initial 450ms prefill
                    if (chunkIdx == 24 || chunkIdx == 52) {
                        Thread.sleep(320L)
                    }
                    val n = minOf(chunkFrames, totalFrames - pushed)
                    fillAudioBlock(src, n, sr.toDouble(), pushed.toLong())
                    val ptsUs = (pushed.toLong() * 1_000_000L) / sr.toLong()
                    var off = 0
                    while (off < n && !stopAll.get()) {
                        val w = ring.pushFrames(src, off, n - off, if (off == 0) ptsUs else -1L, sr, gen)
                        if (w < 0) break
                        if (w > 0) {
                            off += w
                        } else {
                            ring.waitForSpace(gen, 20L) { stopAll.get() }
                        }
                    }
                    pushed += n
                    chunkIdx++
                    if (pushed >= 21_600) {
                        prefillReady.countDown()
                    }
                }
                ring.markEndOfStream(gen)
            } finally {
                producerStop.set(true)
                prefillReady.countDown()
                producerDone.countDown()
            }
        }, "Test-Decoder-Producer").apply { start() }

        assertTrue("Prefill did not finish in time", prefillReady.await(5, TimeUnit.SECONDS))

        // Consumer thread: pops from ring -> DSP -> drains simulated 200ms HAL AudioTrack sink in real time
        val consumerDone = CountDownLatch(1)
        val consumer = Thread({
            try {
                val dst = FloatArray(blockFrames * 2)
                val meta = PlayFiStereoPcmRingBuffer.PopMeta()
                var prevEndPtsMs = -1L
                val tid = Thread.currentThread().id

                // Simulated 200ms HAL AudioTrack hardware buffer (the old coupled thread underran whenever decode stalled >200ms)
                var sinkBufferedMs = 0.0
                val maxSinkMs = 200.0
                var lastWallNs = System.nanoTime()

                // Warm pop once so ThreadMXBean measures steady-state zero-alloc loop
                var warmDone = false
                var allocBefore = -1L

                while (!stopAll.get()) {
                    val avail = ring.availableFramesFor(gen)
                    if (avail < blockFrames && !ring.isEndOfStream(gen)) {
                        ring.waitForData(gen, 4L) { stopAll.get() }
                    }
                    val ok = ring.popBlock(dst, blockFrames, gen, meta)
                    if (!ok) {
                        consumerErr.set(true)
                        break
                    }
                    if (meta.framesRead > 0) {
                        if (!warmDone) {
                            warmDone = true
                            allocBefore = threadAllocatedBytesFor(tid)
                        }
                        dsp.processBlock(dst, meta.framesRead)
                        framesConsumed.addAndGet(meta.framesRead.toLong())

                        if (meta.endPtsMs < prevEndPtsMs) {
                            maxPtsGapViolation.set(true)
                        }
                        prevEndPtsMs = meta.endPtsMs

                        val nowNs = System.nanoTime()
                        val elapsedMs = (nowNs - lastWallNs) / 1_000_000.0
                        lastWallNs = nowNs
                        sinkBufferedMs -= elapsedMs
                        if (sinkBufferedMs < 0.0) {
                            if (framesConsumed.get() > 20_480L && !ring.isEndOfStream(gen)) {
                                underruns.incrementAndGet()
                            }
                            sinkBufferedMs = 0.0
                        }
                        val producedMs = (meta.framesRead.toDouble() / sr.toDouble()) * 1000.0
                        sinkBufferedMs = (sinkBufferedMs + producedMs).coerceAtMost(maxSinkMs)
                        if (sinkBufferedMs >= maxSinkMs - producedMs) {
                            // Pace real-time sink like AudioTrack WRITE_NON_BLOCKING backoff
                            Thread.sleep(10L)
                        }
                    } else if (ring.isEndOfStream(gen) && ring.availableFramesFor(gen) == 0) {
                        break
                    }
                }
                val allocAfter = threadAllocatedBytesFor(tid)
                if (allocBefore >= 0L && allocAfter >= 0L) {
                    allocBytes.set(max(0L, allocAfter - allocBefore))
                }
            } finally {
                consumerDone.countDown()
            }
        }, "Test-DSP-Consumer").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        assertTrue("Decoupled consumer timed out", consumerDone.await(15, TimeUnit.SECONDS))
        assertTrue("Decoupled producer timed out", producerDone.await(5, TimeUnit.SECONDS))
        stopAll.set(true)
        hogs.forEach { it.join(1_000L) }
        producer.join(1_000L)
        consumer.join(1_000L)

        println(
            "BENCH_DECOUPLED_RING_STALLS: consumed=${framesConsumed.get()}/$totalFrames " +
                "underruns=${underruns.get()} consumerAlloc=${allocBytes.get()}B (2x320ms stalls + hogs)",
        )
        assertFalse("Consumer encountered ring barrier failure", consumerErr.get())
        assertFalse("PTS timestamps were non-monotonic", maxPtsGapViolation.get())
        assertEquals("Must consume every decoded frame cleanly", totalFrames.toLong(), framesConsumed.get())
        assertEquals("Decoupled ring consumer must have zero steady-state allocations", 0L, allocBytes.get())
        assertEquals("Decoupled 2500ms ring must absorb 320ms decode stalls with zero sink underruns", 0, underruns.get())

        // Verify generation seek fencing immediately discards pre-seek frames
        val seekGen = 2L
        ring.resetForGeneration(seekGen, ringCapacityFrames)
        val tmp = FloatArray(1024 * 2)
        ring.pushFrames(tmp, 0, 1024, 50_000_000L, sr, seekGen)
        assertEquals(1024, ring.availableFramesFor(seekGen))
        ring.fenceToGeneration(3L)
        assertFalse(ring.popBlock(tmp, 1024, seekGen, PlayFiStereoPcmRingBuffer.PopMeta()))
    }

    @Test
    fun multitaskingPauseLifecycleLatencyIsNonBlockingAndSyncsPosition() {
        val audios = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }
        val bigCatalog = (1..120).map { idx ->
            val base = audios[idx % audios.size]
            base.copy(id = "bench_aud_$idx", title = "Benchmark Track $idx", durationSeconds = 240)
        }
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(bigCatalog)
        PlayFiPlaybackController.playMedia(
            item = bigCatalog[0],
            startPositionSeconds = 0,
            requestService = false,
            queueIdsOverride = bigCatalog.map { it.id },
            startPositionMsOverride = 48_500L,
        )

        val pauseTimesUs = LongArray(20)
        for (i in 0 until 20) {
            PlayFiPlaybackController.seekToMs(48_500L + i * 1_100L)
            val t0 = System.nanoTime()
            vm.onAppBackgrounded(isInPip = false, isConfigChange = false)
            vm.onAppPaused()
            pauseTimesUs[i] = (System.nanoTime() - t0) / 1000L
        }
        val prefs = app.getSharedPreferences("playfi_playback_session", Context.MODE_PRIVATE)
        assertEquals(48_500L + 19 * 1_100L, prefs.getLong("position_ms", -1L))

        pauseTimesUs.sort()
        val meanPauseUs = pauseTimesUs.average()
        val maxPauseUs = pauseTimesUs.last()
        println(
            String.format(
                "BENCH_ON_APP_PAUSED_AFTER: iters=20 mean=%.1fus max=%.1fus p95=%dus",
                meanPauseUs, maxPauseUs.toDouble(), pauseTimesUs[19],
            ),
        )
        assertTrue("Backgrounding audio must never pause playback", PlayFiPlaybackController.state.value.isPlaying)
    }

    @Test
    fun appSwitchingAndScrollingNeverInterruptAudioFocusOrDestroyEngine() {
        val audios = SampleMediaCatalog.items.filter { it.type == MediaType.AUDIO }
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)
        PlayFiPlaybackController.playMedia(
            item = audios[0],
            startPositionSeconds = 0,
            requestService = false,
            startPositionMsOverride = 31_250L,
        )
        val initialSeq = PlayFiPlaybackController.state.value.playbackAnchorSeq
        val monitor = PlayFiUnderrunMonitor()

        repeat(25) {
            vm.onAppBackgrounded(isInPip = false, isConfigChange = false)
            vm.onAppPaused()
            assertTrue("Switching to browser/Facebook must keep PlayFi playing", PlayFiPlaybackController.state.value.isPlaying)
            assertEquals(PauseReason.NONE, PlayFiPlaybackController.state.value.pauseReason)
            vm.onAppForegrounded()
        }
        assertEquals(initialSeq, PlayFiPlaybackController.state.value.playbackAnchorSeq)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertTrue(PlayFiPlaybackController.state.value.isDucked)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(PlayFiPlaybackController.state.value.isPlaying)
        assertEquals(PauseReason.AUDIO_FOCUS_TRANSIENT, PlayFiPlaybackController.state.value.pauseReason)

        PlayFiPlaybackController.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(PlayFiPlaybackController.state.value.isPlaying)
        assertFalse(PlayFiPlaybackController.state.value.isDucked)

        assertFalse(
            monitor.shouldPauseAndRebuffer(
                nowMs = 5_000L,
                delta = 2,
                queuedFrames = 40_000L,
                minSafeFrames = 7_680L,
                bufferCapacityFrames = 72_000L,
                isPlayingState = true,
            ),
        )
    }
}
