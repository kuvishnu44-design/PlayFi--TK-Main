package com.example

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxElement
import com.example.audio.AudioFxRepository
import com.example.audio.BuiltInPresets
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import com.example.ui.PlayFiViewModel
import com.example.ui.screens.AudioFxScreen
import com.example.ui.theme.PlayFiTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.management.ManagementFactory
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReverbDspValidationTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun reverbTabIsPlacedBeforeSubAndDefaultsMatchSpec() {
        val elements = AudioFxElement.entries
        val reverbIdx = elements.indexOf(AudioFxElement.REVERB)
        val subIdx = elements.indexOf(AudioFxElement.SUB)
        assertTrue("Reverb tab must exist and precede Sub", reverbIdx >= 0 && reverbIdx == subIdx - 1)
        assertEquals("Reverb", AudioFxElement.REVERB.label)

        val def = ReverbState()
        assertTrue(def.enabled)
        assertEquals(65f, def.volumePercent, 0.001f)
        assertEquals(40f, def.distancePercent, 0.001f)
        assertEquals(70f, def.spreadPercent, 0.001f)

        val dsp = PlayFiSmoothReverbProcessor(48_000f)
        val internal = dsp.getInternalParams()
        assertEquals(2.10f, internal.decayTimeSeconds, 0.05f)
        assertEquals(29.23f, internal.preDelayMs, 0.5f)
        assertEquals(80.0f, internal.diffusionPercent, 0.5f)
        assertEquals(72.0f, internal.sizePercent, 0.5f)
        assertEquals(40.0f, internal.dampingPercent, 0.5f)
        assertEquals(140.0f, internal.stereoWidthPercent, 0.5f)
        assertEquals(40.0f, internal.modulationDepthPercent, 0.001f)
        assertEquals(0.67f, internal.modulationRateHz, 0.001f)
        assertEquals(65.0f, internal.wetDryMixPercent, 0.01f)
    }

    @Test
    fun settersClampAllUserAndInternalParametersStrictly() {
        val dsp = PlayFiSmoothReverbProcessor(48_000f)
        dsp.setVolumePercent(200f)
        assertEquals(100f, dsp.getUserState().volumePercent, 0.001f)
        dsp.setVolumePercent(-40f)
        assertEquals(0f, dsp.getUserState().volumePercent, 0.001f)
        dsp.setVolumePercent(Float.NaN)
        assertEquals(0f, dsp.getUserState().volumePercent, 0.001f)

        dsp.setDistancePercent(150f)
        assertEquals(100f, dsp.getUserState().distancePercent, 0.001f)
        dsp.setSpreadPercent(-10f)
        assertEquals(0f, dsp.getUserState().spreadPercent, 0.001f)
        assertEquals(0f, dsp.getInternalParams().stereoWidthPercent, 0.001f)

        dsp.setStereoWidthPercent(300f)
        assertEquals(200f, dsp.getInternalParams().stereoWidthPercent, 0.001f)
        dsp.setStereoWidthPercent(-20f)
        assertEquals(0f, dsp.getInternalParams().stereoWidthPercent, 0.001f)

        dsp.setDecayTimeSeconds(50f)
        assertEquals(6.0f, dsp.getInternalParams().decayTimeSeconds, 0.001f)
        dsp.setDecayTimeSeconds(0.01f)
        assertEquals(0.1f, dsp.getInternalParams().decayTimeSeconds, 0.001f)

        dsp.setPreDelayMs(300f)
        assertEquals(100f, dsp.getInternalParams().preDelayMs, 0.001f)
        dsp.setPreDelayMs(-5f)
        assertEquals(0f, dsp.getInternalParams().preDelayMs, 0.001f)

        dsp.setDiffusionPercent(-10f)
        assertEquals(0f, dsp.getInternalParams().diffusionPercent, 0.001f)
        dsp.setDiffusionPercent(150f)
        assertEquals(100f, dsp.getInternalParams().diffusionPercent, 0.001f)

        dsp.setSizePercent(-10f)
        assertEquals(0f, dsp.getInternalParams().sizePercent, 0.001f)
        dsp.setSizePercent(150f)
        assertEquals(100f, dsp.getInternalParams().sizePercent, 0.001f)

        dsp.setDampingPercent(200f)
        assertEquals(100f, dsp.getInternalParams().dampingPercent, 0.001f)
        dsp.setModulationDepthPercent(150f)
        assertEquals(100.0f, dsp.getInternalParams().modulationDepthPercent, 0.001f)
        dsp.setModulationDepthPercent(-5f)
        assertEquals(0.0f, dsp.getInternalParams().modulationDepthPercent, 0.001f)
        dsp.setModulationRateHz(5f)
        assertEquals(2.0f, dsp.getInternalParams().modulationRateHz, 0.001f)
        dsp.setModulationRateHz(0.001f)
        assertEquals(0.1f, dsp.getInternalParams().modulationRateHz, 0.001f)
    }

    @Test
    fun mechanismBypassAndZeroVolumeAreBitCleanDry() {
        val sr = 48_000f
        val frames = 512
        val input = FloatArray(frames * 2) { idx ->
            (0.4 * sin(2.0 * PI * 440.0 * (idx / 2) / sr)).toFloat()
        }

        // Mechanism OFF settled bypass
        val offDsp = PlayFiSmoothReverbProcessor(sr)
        offDsp.applyState(ReverbState(enabled = false, volumePercent = 75f, distancePercent = 80f, spreadPercent = 90f))
        val offBuf = input.copyOf()
        offDsp.processBlock(offBuf, frames)
        for (i in offBuf.indices) {
            assertEquals(input[i], offBuf[i], 1e-6f)
        }

        // Volume = 0% settled bypass
        val zeroVolDsp = PlayFiSmoothReverbProcessor(sr)
        zeroVolDsp.applyState(ReverbState(enabled = true, volumePercent = 0f, distancePercent = 80f, spreadPercent = 90f))
        val zeroBuf = input.copyOf()
        zeroVolDsp.processBlock(zeroBuf, frames)
        for (i in zeroBuf.indices) {
            assertEquals(input[i], zeroBuf[i], 1e-6f)
        }
    }

    @Test
    fun volumeDistanceAndSpreadActIndependentlyOnTail() {
        fun renderTailStats(volume: Float, distance: Float, spread: Float): Triple<Double, Double, Double> {
            val sr = 48_000f
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.applyState(ReverbState(enabled = true, volumePercent = volume, distancePercent = distance, spreadPercent = spread))

            val frames = 512
            val burst = FloatArray(frames * 2)
            for (b in 0 until 4) {
                for (i in 0 until frames) {
                    val t = (b * frames + i).toDouble() / sr
                    val env = if (b == 0 && i < 200) 0.5f else 0f
                    val sig = (env * (0.6 * sin(2.0 * PI * 520.0 * t) + 0.4 * sin(2.0 * PI * 1450.0 * t))).toFloat()
                    burst[i * 2] = sig
                    burst[i * 2 + 1] = sig
                }
                dsp.processBlock(burst, frames)
            }

            var earlySumSq = 0.0
            var lateSumSq = 0.0
            var diffSumSq = 0.0
            var lateCount = 0
            val silent = FloatArray(frames * 2)
            for (b in 0 until 90) {
                silent.fill(0f)
                dsp.processBlock(silent, frames)
                for (i in 0 until frames) {
                    val l = silent[i * 2].toDouble()
                    val r = silent[i * 2 + 1].toDouble()
                    assertTrue(l.isFinite() && r.isFinite())
                    assertTrue(abs(l) <= 1.0 && abs(r) <= 1.0)
                    val e = 0.5 * (l * l + r * r)
                    if (b < 8) {
                        earlySumSq += e
                    } else if (b >= 30) {
                        lateSumSq += e
                        lateCount++
                    }
                    diffSumSq += (l - r) * (l - r)
                }
            }
            val earlyRms = sqrt(earlySumSq / (8 * frames))
            val lateRms = sqrt(lateSumSq / lateCount.coerceAtLeast(1))
            val stereoDiffRms = sqrt(diffSumSq / (90 * frames))
            return Triple(earlyRms, lateRms, stereoDiffRms)
        }

        // Volume monotonicity (30% < 80%) with Distance and Spread fixed
        val (vol30Early, _, _) = renderTailStats(volume = 30f, distance = 50f, spread = 65f)
        val (vol80Early, _, _) = renderTailStats(volume = 80f, distance = 50f, spread = 65f)
        assertTrue("Higher Volume must increase wet tail: 30%=$vol30Early vs 80%=$vol80Early", vol80Early > vol30Early * 2.0)

        // Distance independence (Distance=15% short vs Distance=90% long decay) with Volume=50%
        val (_, dist15Late, _) = renderTailStats(volume = 50f, distance = 15f, spread = 65f)
        val (_, dist90Late, _) = renderTailStats(volume = 50f, distance = 90f, spread = 65f)
        assertTrue("Higher Distance must extend late tail: 15%=$dist15Late vs 90%=$dist90Late", dist90Late > dist15Late * 1.4)

        // Spread independence (0% mono wet L==R vs 100% wide stereo decorrelated wet)
        val (monoEarly, _, monoStereoDiff) = renderTailStats(volume = 60f, distance = 50f, spread = 0f)
        val (wideEarly, _, wideStereoDiff) = renderTailStats(volume = 60f, distance = 50f, spread = 100f)
        assertTrue("Spread=0% must keep wet tail mono (diff=$monoStereoDiff)", monoStereoDiff < 1e-5)
        assertTrue(
            "Spread=100% must produce rich stereo decorrelation (diff=$wideStereoDiff, mono=$monoStereoDiff)",
            wideStereoDiff > 0.0025 && wideStereoDiff > monoStereoDiff * 200.0,
        )
        assertTrue("Spread adjustment must preserve reverb energy ($monoEarly vs $wideEarly)", wideEarly > monoEarly * 0.4)
    }

    @Test
    fun decayTailIsSmoothAndStableAtBoth44100And48000Hz() {
        for (sr in listOf(44_100f, 48_000f)) {
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.applyState(ReverbState(enabled = true, volumePercent = 45f, distancePercent = 55f, spreadPercent = 70f))

            val frames = 512
            val excite = FloatArray(frames * 2)
            for (i in 0 until frames) {
                val t = i.toDouble() / sr
                val env = if (i < 256) 0.6f else 0f
                val sig = (env * (0.5 * sin(2.0 * PI * 370.0 * t) + 0.5 * sin(2.0 * PI * 1180.0 * t))).toFloat()
                excite[i * 2] = sig
                excite[i * 2 + 1] = sig * 0.85f
            }
            dsp.processBlock(excite, frames)

            val tailWindowRms = DoubleArray(16)
            val tail = FloatArray(frames * 2)
            var peakAll = 0f
            for (w in 0 until 16) {
                var sumSq = 0.0
                repeat(8) {
                    tail.fill(0f)
                    dsp.processBlock(tail, frames)
                    for (s in tail) {
                        assertTrue("Sample must be finite at $sr Hz", s.isFinite())
                        val a = abs(s)
                        if (a > peakAll) peakAll = a
                        assertTrue("Peak must never clip ($a) at $sr Hz", a <= 1.0f)
                        sumSq += s.toDouble() * s
                    }
                }
                tailWindowRms[w] = sqrt(sumSq / (8 * frames * 2))
            }

            assertTrue("Reverb tail must be audible at $sr Hz: w0=${tailWindowRms[0]}", tailWindowRms[0] > 0.002)
            assertTrue(
                "Reverb tail must decay smoothly without runaway at $sr Hz: w0=${tailWindowRms[0]} w15=${tailWindowRms[15]}",
                tailWindowRms[15] < tailWindowRms[0] * 0.70,
            )

            // Reset must zero out the remaining tail immediately
            dsp.reset()
            val afterReset = FloatArray(frames * 2)
            dsp.processBlock(afterReset, frames)
            val postResetMax = afterReset.maxOf { abs(it) }
            assertEquals(0f, postResetMax, 1e-6f)
        }
    }

    @Test
    fun reverbSteadyStateAllocatesZeroHeapAndRunsWithinRealTimeBudget() {
        val sr = 48_000f
        val frames = 1024
        val rtBudgetMs = frames * 1000.0 / sr
        val processor = PlayFiDspProcessor(sr)
        val cfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
            masterEnabled = true,
            reverb = ReverbState(enabled = true, volumePercent = 40f, distancePercent = 60f, spreadPercent = 75f),
        )
        processor.applyConfig(cfg)

        val srcBuf = FloatArray(frames * 2) { idx ->
            val t = (idx / 2).toDouble() / sr
            (0.35 * sin(2.0 * PI * 440.0 * t)).toFloat()
        }
        val buf = FloatArray(frames * 2)
        // Warmup (allow JVM JIT to optimize hot loops before measuring)
        repeat(300) {
            System.arraycopy(srcBuf, 0, buf, 0, buf.size)
            processor.processBlock(buf, frames)
        }

        val mxBean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        @Suppress("DEPRECATION")
        val tid = Thread.currentThread().id
        val measuredBlocks = 400
        // Prime MXBean calls so first-call JMX lookups do not pollute the measured delta
        mxBean.getThreadAllocatedBytes(tid)
        mxBean.currentThreadCpuTime
        val cpuBeforeNs = mxBean.currentThreadCpuTime
        val allocBefore = mxBean.getThreadAllocatedBytes(tid)
        repeat(measuredBlocks) {
            System.arraycopy(srcBuf, 0, buf, 0, buf.size)
            processor.processBlock(buf, frames)
        }
        val allocAfter = mxBean.getThreadAllocatedBytes(tid)
        val cpuAfterNs = mxBean.currentThreadCpuTime

        assertEquals(
            "Reverb + DSP steady-state must allocate 0 heap bytes",
            0L,
            allocAfter - allocBefore,
        )
        val totalProcessNs = (cpuAfterNs - cpuBeforeNs).coerceAtLeast(0L)
        val avgBlockMs = (totalProcessNs / 1_000_000.0) / measuredBlocks
        val cpuPct = (avgBlockMs / rtBudgetMs) * 100.0
        assertTrue(
            "Combined DSP + Reverb CPU budget must stay < 15% (was ${"%.2f".format(cpuPct)}% / ${"%.3f".format(avgBlockMs)} ms)",
            cpuPct < 15.0,
        )
    }

    @Test
    fun repositoryAndViewModelPersistAndMutateReverbIndependently() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE).edit().clear().commit()

        val vm = PlayFiViewModel(app)
        vm.selectPreset(BuiltInPresets.normalReverbPreset)
        val initial = vm.uiState.value.audioFxConfig
        assertEquals(AudioFxElement.REVERB, vm.uiState.value.activeAudioFxElement)
        assertTrue(initial.reverb.enabled)
        assertEquals(com.example.audio.PlayFiReverbAlgorithm.CATHEDRAL_AIR.id, initial.reverb.algorithmId)
        assertEquals(72f, initial.reverb.volumePercent, 0.01f)
        assertEquals(35f, initial.reverb.distancePercent, 0.01f)
        assertEquals(79f, initial.reverb.spreadPercent, 0.01f)

        vm.updateReverbVolume(64f)
        vm.updateReverbDistance(84f)
        vm.updateReverbSpread(92f)
        vm.toggleReverbEnabled()

        val updated = vm.uiState.value.audioFxConfig
        assertFalse(updated.reverb.enabled)
        assertEquals(64f, updated.reverb.volumePercent, 0.01f)
        assertEquals(84f, updated.reverb.distancePercent, 0.01f)
        assertEquals(92f, updated.reverb.spreadPercent, 0.01f)

        // Independent modules must be untouched
        assertEquals(initial.equalizer, updated.equalizer)
        assertEquals(initial.sub, updated.sub)
        assertEquals(initial.treble, updated.treble)
        assertEquals(initial.channel, updated.channel)
        assertEquals(initial.adjust, updated.adjust)

        vm.flushPendingAudioFxSave()
        val reloaded = AudioFxRepository(app).loadConfig(AudioFxDestination.AUDIO)
        assertEquals(updated.reverb, reloaded.reverb)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun audioFxScreenDisplaysReverbTabBeforeSubAndFourIndependentControls() {
        val baseCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
            reverb = BuiltInPresets.defaultNormalReverbReverb(),
        )
        var currentCfg = baseCfg
        var selectedElement = AudioFxElement.REVERB

        composeRule.setContent {
            PlayFiTheme {
                AudioFxScreen(
                    config = currentCfg,
                    presets = BuiltInPresets.list,
                    activeElement = selectedElement,
                    activeDestination = AudioFxDestination.AUDIO,
                    onBack = {},
                    onToggleMaster = {},
                    onSelectPreset = {},
                    onUpdateCustomPreset = {},
                    onRenameCustomPreset = { _, _ -> true },
                    onUpdateEqGain = {},
                    onUpdateEqBand = { _, _ -> },
                    onSelectElement = { selectedElement = it },
                    onToggleReverb = {
                        currentCfg = currentCfg.copy(reverb = currentCfg.reverb.copy(enabled = !currentCfg.reverb.enabled))
                    },
                    onUpdateReverbVolume = { v ->
                        currentCfg = currentCfg.copy(reverb = currentCfg.reverb.copy(volumePercent = v))
                    },
                    onUpdateReverbDistance = { d ->
                        currentCfg = currentCfg.copy(reverb = currentCfg.reverb.copy(distancePercent = d))
                    },
                    onUpdateReverbSpread = { s ->
                        currentCfg = currentCfg.copy(reverb = currentCfg.reverb.copy(spreadPercent = s))
                    },
                    onToggleSub = {},
                    onUpdateSubVolume = {},
                    onUpdateSub32Hz = {},
                    onUpdateSub42Hz = {},
                    onUpdateSub52Hz = {},
                    onToggleTreble = {},
                    onUpdateTrebleGain = {},
                    onToggleChannel = {},
                    onSelectChannelMode = {},
                    onToggleAdjust = {},
                    onSelectAdjustPosition = {},
                    onOpenSaveDialog = {},
                    onResetAudioFx = {},
                    onOpenAbout = {},
                )
            }
        }

        composeRule.waitForIdle()

        val reverbBounds = composeRule.onNodeWithTag("element_reverb").fetchSemanticsNode().boundsInRoot
        val subBounds = composeRule.onNodeWithTag("element_sub").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Reverb tab (${reverbBounds.left}) must appear visually before Sub (${subBounds.left})",
            reverbBounds.left < subBounds.left,
        )

        composeRule.onNodeWithText("Reverb Mechanism").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("reverb_toggle_switch").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("reverb_volume_slider").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("reverb_distance_slider").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("reverb_spread_slider").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("reverb_toggle_switch").performClick()
        composeRule.waitForIdle()
        assertFalse(currentCfg.reverb.enabled)
    }

    @Test
    fun fullRange150HzTo20kHzReverbWithFrequencyDependentDampingAndDryPreservation() {
        fun renderBurstStats(
            freqHz: Double,
            volumePct: Float,
            distancePct: Float = 65f,
            spreadPct: Float = 65f,
            leftOnly: Boolean = false,
            peakAmp: Double = 0.45,
        ): DoubleArray {
            val sr = 48_000f
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.applyState(
                ReverbState(
                    enabled = true,
                    volumePercent = volumePct,
                    distancePercent = distancePct,
                    spreadPercent = spreadPct,
                ),
            )

            val frames = 512
            val burstFrames = 2048 // ~42.7 ms smooth-windowed tone burst
            val buf = FloatArray(frames * 2)
            var dryInSq = 0.0
            var dryOutSq = 0.0
            var maxAbsAll = 0.0
            var globalIdx = 0

            val burstBlocks = burstFrames / frames
            for (b in 0 until burstBlocks) {
                for (i in 0 until frames) {
                    val hann = 0.5 * (1.0 - kotlin.math.cos(2.0 * PI * globalIdx / (burstFrames - 1)))
                    val s = (peakAmp * hann * sin(2.0 * PI * freqHz * globalIdx / sr)).toFloat()
                    val r = if (leftOnly) 0f else s
                    buf[i * 2] = s
                    buf[i * 2 + 1] = r
                    dryInSq += s.toDouble() * s + r.toDouble() * r
                    globalIdx++
                }
                dsp.processBlock(buf, frames)
                for (s in buf) {
                    val a = abs(s.toDouble())
                    if (a > maxAbsAll) maxAbsAll = a
                    dryOutSq += s.toDouble() * s
                }
            }

            var tailSumSq = 0.0
            var tailLeftSq = 0.0
            var tailRightSq = 0.0
            var tailCount = 0
            for (b in 0 until 28) {
                buf.fill(0f)
                dsp.processBlock(buf, frames)
                for (i in 0 until frames) {
                    val l = buf[i * 2].toDouble()
                    val r = buf[i * 2 + 1].toDouble()
                    assertTrue("Sample must be finite", l.isFinite() && r.isFinite())
                    val a = maxOf(abs(l), abs(r))
                    if (a > maxAbsAll) maxAbsAll = a
                    if (b >= 3) {
                        tailLeftSq += l * l
                        tailRightSq += r * r
                        tailSumSq += 0.5 * (l * l + r * r)
                        tailCount++
                    }
                }
            }
            val inRms = sqrt(dryInSq / (burstFrames * 2))
            val outRms = sqrt(dryOutSq / (burstFrames * 2))
            val tailRms = sqrt(tailSumSq / tailCount)
            val tailLeftRms = sqrt(tailLeftSq / tailCount)
            val tailRightRms = sqrt(tailRightSq / tailCount)
            return doubleArrayOf(inRms, outRms, tailRms, tailLeftRms, tailRightRms, maxAbsAll)
        }

        // 1. Full-range reverb from 150 Hz to 18 kHz (NO 250 Hz crossover blocking)
        val low150 = renderBurstStats(freqHz = 150.0, volumePct = 75f, distancePct = 60f)
        val mid1k = renderBurstStats(freqHz = 1000.0, volumePct = 75f, distancePct = 60f)
        val high16k = renderBurstStats(freqHz = 16_000.0, volumePct = 75f, distancePct = 35f)
        assertTrue("150 Hz must produce a clear audible full-range reverb tail (was ${low150[2]})", low150[2] > 0.015)
        assertTrue("1 kHz must produce a rich reverb tail (was ${mid1k[2]})", mid1k[2] > 0.020)
        assertTrue("16 kHz must remain active in the full-range reverb tail (was ${high16k[2]})", high16k[2] > 0.0012)

        // 2. Frequency-dependent damping controls both sub-bass buildup (40 Hz < 150 Hz) and harsh treble (10 kHz < 1 kHz)
        val sub40 = renderBurstStats(freqHz = 40.0, volumePct = 75f, distancePct = 60f)
        val treble10kDamped = renderBurstStats(freqHz = 10_000.0, volumePct = 75f, distancePct = 85f)
        val mid1kDamped = renderBurstStats(freqHz = 1000.0, volumePct = 75f, distancePct = 85f)
        assertTrue("40 Hz sub-bass must be attenuated relative to 150 Hz (${sub40[2]} vs ${low150[2]})", low150[2] > sub40[2] * 1.4)
        assertTrue("10 kHz treble must decay faster than 1 kHz at Distance=85% (${treble10kDamped[2]} vs ${mid1kDamped[2]})", mid1kDamped[2] > treble10kDamped[2] * 1.5)

        // 3. Dry signal stays uncolored & unity across full spectrum (150 Hz, 250 Hz, 1 kHz, 15 kHz) with zero crossover notch
        val sr = 48_000f
        val frames = 512
        for (testFreq in listOf(150.0, 250.0, 1000.0, 15_000.0)) {
            val dryDsp = PlayFiSmoothReverbProcessor(sr)
            dryDsp.applyState(ReverbState(enabled = true, volumePercent = 0.01f, distancePercent = 50f, spreadPercent = 65f))
            val dryBuf = FloatArray(frames * 2)
            var inSq = 0.0
            var outSq = 0.0
            for (b in 0 until 8) {
                for (i in 0 until frames) {
                    val sampleIdx = b * frames + i
                    val s = (0.4 * sin(2.0 * PI * testFreq * sampleIdx / sr)).toFloat()
                    dryBuf[i * 2] = s
                    dryBuf[i * 2 + 1] = s
                    if (b >= 4) inSq += 2.0 * s * s
                }
                dryDsp.processBlock(dryBuf, frames)
                if (b >= 4) {
                    for (v in dryBuf) outSq += v.toDouble() * v
                }
            }
            val gainRatio = sqrt(outSq) / sqrt(inSq)
            assertEquals("Dry signal at $testFreq Hz must preserve flat unity gain", 1.0, gainRatio, 0.01)
        }

        // 4. Stereo separation preserved on asymmetric full-range input
        val stereoLeft = renderBurstStats(freqHz = 1800.0, volumePct = 70f, distancePct = 55f, spreadPct = 80f, leftOnly = true)
        assertTrue(
            "Stereo separation must keep left channel stronger than cross-fed right (${stereoLeft[3]} vs ${stereoLeft[4]})",
            stereoLeft[3] > stereoLeft[4] * 1.05 && stereoLeft[4] > 0.005,
        )
    }

    @Test
    fun volumeControlsProgressiveWetLevelFromDryToRichWithoutClipping() {
        val sr = 48_000f
        val frames = 512

        fun measureVolumeStep(volPct: Float, inputAmp: Double = 0.45): Pair<Double, Double> {
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.applyState(ReverbState(enabled = true, volumePercent = volPct, distancePercent = 50f, spreadPercent = 65f))
            val buf = FloatArray(frames * 2)
            var peak = 0.0
            for (b in 0 until 4) {
                for (i in 0 until frames) {
                    val globalIdx = b * frames + i
                    val env = if (globalIdx < 1536) 0.5 * (1.0 - kotlin.math.cos(2.0 * PI * globalIdx / 1535.0)) else 0.0
                    val s = (inputAmp * env * (0.65 * sin(2.0 * PI * 480.0 * globalIdx / sr) + 0.35 * sin(2.0 * PI * 1420.0 * globalIdx / sr))).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                dsp.processBlock(buf, frames)
                for (v in buf) peak = maxOf(peak, abs(v.toDouble()))
            }

            var tailSq = 0.0
            var count = 0
            for (b in 0 until 32) {
                buf.fill(0f)
                dsp.processBlock(buf, frames)
                for (v in buf) {
                    val a = abs(v.toDouble())
                    peak = maxOf(peak, a)
                    tailSq += v.toDouble() * v
                    count++
                }
            }
            return sqrt(tailSq / count) to peak
        }

        val steps = listOf(0f, 25f, 50f, 75f, 100f).map { measureVolumeStep(it) }
        assertEquals("0% Volume must produce zero wet tail", 0.0, steps[0].first, 1e-6)
        assertTrue("25% Volume must be subtly audible (${steps[1].first})", steps[1].first > 0.004)
        assertTrue("50% Volume must be clearly stronger than 25% (${steps[2].first} vs ${steps[1].first})", steps[2].first > steps[1].first * 1.55)
        assertTrue("75% Volume must be rich and stronger than 50% (${steps[3].first} vs ${steps[2].first})", steps[3].first > steps[2].first * 1.30)
        assertTrue("100% Volume must reach max controlled wet output (${steps[4].first} vs ${steps[3].first})", steps[4].first > steps[3].first * 1.20)

        // Hot input at 100% Volume must remain strictly <= 1.0 (zero clipping)
        val (_, hotPeak) = measureVolumeStep(100f, inputAmp = 0.92)
        assertTrue("100% Volume hot input must never clip (peak=$hotPeak)", hotPeak <= 1.0)
    }

    @Test
    fun distanceCreatesGenuineSpatialDepthPreDelayAndDirectToReverbShift() {
        val sr = 48_000f
        val frames = 512

        data class DistStats(val directRms: Double, val earlyRms: Double, val lateRms: Double)

        fun measureDistanceStep(distPct: Float): DistStats {
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.applyState(ReverbState(enabled = true, volumePercent = 60f, distancePercent = distPct, spreadPercent = 65f))

            val totalFrames = 48_000
            val buf = FloatArray(totalFrames * 2)
            val burstFrames = 512
            for (i in 0 until burstFrames) {
                val win = 0.5 * (1.0 - kotlin.math.cos(2.0 * PI * i / (burstFrames - 1)))
                val s = (0.45 * win * (0.6 * sin(2.0 * PI * 600.0 * i / sr) + 0.4 * sin(2.0 * PI * 2400.0 * i / sr))).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s * 0.95f
            }
            val block = FloatArray(frames * 2)
            var off = 0
            while (off < totalFrames) {
                val n = minOf(frames, totalFrames - off)
                System.arraycopy(buf, off * 2, block, 0, n * 2)
                dsp.processBlock(block, n)
                System.arraycopy(block, 0, buf, off * 2, n * 2)
                off += n
            }

            fun rmsMs(startMs: Int, endMs: Int): Double {
                val s = (sr * startMs / 1000f).toInt()
                val e = (sr * endMs / 1000f).toInt()
                var sum = 0.0
                for (f in s until e) {
                    val l = buf[f * 2].toDouble()
                    val r = buf[f * 2 + 1].toDouble()
                    sum += 0.5 * (l * l + r * r)
                }
                return sqrt(sum / (e - s).coerceAtLeast(1))
            }

            return DistStats(
                directRms = rmsMs(0, 11),
                earlyRms = rmsMs(15, 75),
                lateRms = rmsMs(220, 900),
            )
        }

        val d0 = measureDistanceStep(0f)
        val d25 = measureDistanceStep(25f)
        val d50 = measureDistanceStep(50f)
        val d75 = measureDistanceStep(75f)
        val d100 = measureDistanceStep(100f)

        assertTrue("Distance must progressively deepen late spatial tail: d0=${d0.lateRms} d25=${d25.lateRms} d50=${d50.lateRms} d75=${d75.lateRms} d100=${d100.lateRms}",
            d0.lateRms < d25.lateRms && d25.lateRms < d50.lateRms && d50.lateRms < d75.lateRms && d75.lateRms < d100.lateRms)
        assertTrue("Far Distance (100%) must deliver deeper late tail than intimate (0%)", d100.lateRms > d0.lateRms * 1.6)
        assertTrue("Direct-to-reverberant ratio must shift from intimate (0%) to far (100%)",
            (d0.directRms / d0.lateRms.coerceAtLeast(1e-9)) > (d100.directRms / d100.lateRms.coerceAtLeast(1e-9)) * 1.6)
        assertTrue("Close Distance (0%) must emphasize immediate intimacy via early reflections", d0.earlyRms > d0.lateRms * 2.0)
    }

    @Test
    fun spreadControlsStereoWidthWithMonoCompatibility() {
        val sr = 48_000f
        val frames = 512

        fun measureSpreadStep(spreadPct: Float): Pair<Double, Double> {
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.applyState(ReverbState(enabled = true, volumePercent = 65f, distancePercent = 50f, spreadPercent = spreadPct))
            val buf = FloatArray(frames * 2)
            for (b in 0 until 4) {
                for (i in 0 until frames) {
                    val g = b * frames + i
                    val env = if (g < 1024) 0.5 * (1.0 - kotlin.math.cos(2.0 * PI * g / 1023.0)) else 0.0
                    val s = (0.45 * env * (0.6 * sin(2.0 * PI * 520.0 * g / sr) + 0.4 * sin(2.0 * PI * 1850.0 * g / sr))).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                dsp.processBlock(buf, frames)
            }

            var midSq = 0.0
            var sideSq = 0.0
            var count = 0
            for (b in 0 until 32) {
                buf.fill(0f)
                dsp.processBlock(buf, frames)
                for (i in 0 until frames) {
                    val l = buf[i * 2].toDouble()
                    val r = buf[i * 2 + 1].toDouble()
                    val mid = 0.5 * (l + r)
                    val side = 0.5 * (l - r)
                    midSq += mid * mid
                    sideSq += side * side
                    count++
                }
            }
            return sqrt(midSq / count) to sqrt(sideSq / count)
        }

        val s0 = measureSpreadStep(0f)
        val s25 = measureSpreadStep(25f)
        val s50 = measureSpreadStep(50f)
        val s75 = measureSpreadStep(75f)
        val s100 = measureSpreadStep(100f)

        assertTrue("Spread=0% must be narrow centered mono (side=${s0.second})", s0.second < 1e-5)
        assertTrue(
            "Spread stereo side width must increase progressively: s0=${s0.second} s25=${s25.second} s50=${s50.second} s75=${s75.second} s100=${s100.second}",
            s0.second < s25.second && s25.second < s50.second && s50.second < s75.second && s75.second < s100.second,
        )
        assertTrue("Spread=100% must remain mono-compatible without phase cancellation (${s100.first} vs ${s0.first})", s100.first >= s0.first * 0.60)
    }

    @Test
    fun naturalDistanceReverbHasSmoothEarlyReflectionsAirDampingAndWidth200() {
        val sr = 48_000f
        val frames = 512

        fun renderCustom(
            freqHz: Double,
            preDelayMs: Float,
            sizePct: Float,
            dampingPct: Float,
            widthPct: Float,
            diffusionPct: Float,
            decaySec: Float,
        ): FloatArray {
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.setMechanismEnabled(true)
            dsp.setWetDryMixPercent(80f)
            dsp.setPreDelayMs(preDelayMs)
            dsp.setSizePercent(sizePct)
            dsp.setDampingPercent(dampingPct)
            dsp.setStereoWidthPercent(widthPct)
            dsp.setDiffusionPercent(diffusionPct)
            dsp.setDecayTimeSeconds(decaySec)

            val totalFrames = 48_000 // 1.0 s
            val out = FloatArray(totalFrames * 2)
            val burstFrames = 384 // 8 ms smooth burst above 250 Hz
            for (i in 0 until burstFrames) {
                val win = 0.5 * (1.0 - kotlin.math.cos(2.0 * PI * i / (burstFrames - 1)))
                val s = (0.45 * win * sin(2.0 * PI * freqHz * i / sr)).toFloat()
                out[i * 2] = s
                out[i * 2 + 1] = s * 0.9f
            }
            val blockBuf = FloatArray(frames * 2)
            var off = 0
            while (off < totalFrames) {
                val n = minOf(frames, totalFrames - off)
                System.arraycopy(out, off * 2, blockBuf, 0, n * 2)
                dsp.processBlock(blockBuf, n)
                System.arraycopy(blockBuf, 0, out, off * 2, n * 2)
                off += n
            }
            return out
        }

        fun windowRms(buf: FloatArray, startMs: Int, endMs: Int): Double {
            val s = (sr * startMs / 1000f).toInt()
            val e = (sr * endMs / 1000f).toInt()
            var sum = 0.0
            for (f in s until e) {
                val l = buf[f * 2].toDouble()
                val r = buf[f * 2 + 1].toDouble()
                sum += 0.5 * (l * l + r * r)
            }
            return sqrt(sum / (e - s).coerceAtLeast(1))
        }

        // 1. Long pre-delay (95 ms) blends early reflections smoothly without abrupt slapback spikes or dead gaps
        val longPre = renderCustom(
            freqHz = 2200.0,
            preDelayMs = 95f,
            sizePct = 80f,
            dampingPct = 45f,
            widthPct = 150f,
            diffusionPct = 90f,
            decaySec = 3.5f,
        )
        val erBridgeRms = windowRms(longPre, startMs = 45, endMs = 90)
        val lateBloomRms = windowRms(longPre, startMs = 135, endMs = 380)
        assertTrue("Early reflection bridge must be audible before 95 ms pre-delay bloom ($erBridgeRms)", erBridgeRms > 1e-4)
        assertTrue("Late tail must bloom smoothly beyond ER ($lateBloomRms vs $erBridgeRms)", lateBloomRms > erBridgeRms * 0.35)

        // 2. Frequency-dependent damping attenuates high frequencies (> 5 kHz) faster than low-mid reverb (> 1.4 kHz)
        val dampedLowMid = renderCustom(1500.0, 15f, 65f, 85f, 130f, 85f, 4.0f)
        val dampedHighAir = renderCustom(6500.0, 15f, 65f, 85f, 130f, 85f, 4.0f)
        val midTail = windowRms(dampedLowMid, startMs = 250, endMs = 700)
        val highTail = windowRms(dampedHighAir, startMs = 250, endMs = 700)
        assertTrue("Frequency-dependent damping must decay 6.5 kHz faster than 1.5 kHz ($highTail vs $midTail)", midTail > highTail * 1.6)

        // 3. Stereo width 0% is mono; 200% provides expansive stereo depth without clipping
        val monoW = renderCustom(2200.0, 15f, 60f, 45f, 0f, 85f, 3.0f)
        val wideW = renderCustom(2200.0, 15f, 60f, 45f, 200f, 85f, 3.0f)
        var monoDiffSq = 0.0
        var wideDiffSq = 0.0
        val startF = (sr * 0.05).toInt()
        for (f in startF until 48_000) {
            val dm = monoW[f * 2].toDouble() - monoW[f * 2 + 1].toDouble()
            val dw = wideW[f * 2].toDouble() - wideW[f * 2 + 1].toDouble()
            monoDiffSq += dm * dm
            wideDiffSq += dw * dw
        }
        assertTrue("0% stereo width must produce mono wet tail", sqrt(monoDiffSq / (48_000 - startF)) < 1e-4)
        assertTrue("200% stereo width must produce wide stereo separation", sqrt(wideDiffSq / (48_000 - startF)) > 0.002)
    }

    @Test
    fun lushAmbientImpulseHasZeroClapTapsEchoesOrMetallicRinging() {
        val sr = 48_000f
        val dsp = PlayFiSmoothReverbProcessor(sr)
        dsp.applyState(ReverbState(enabled = true, volumePercent = 70f, distancePercent = 65f, spreadPercent = 75f))

        val totalFrames = 96_000 // 2.0 s
        val impulseBuf = FloatArray(totalFrames * 2)
        // Smooth 0.5 ms transient click impulse (mimics percussive transient / vocal consonant attack)
        for (i in 0 until 24) {
            val w = 0.5 * (1.0 - kotlin.math.cos(2.0 * PI * i / 23.0))
            val s = (0.85 * w).toFloat()
            impulseBuf[i * 2] = s
            impulseBuf[i * 2 + 1] = s
        }

        val block = FloatArray(512 * 2)
        var off = 0
        while (off < totalFrames) {
            val n = minOf(512, totalFrames - off)
            System.arraycopy(impulseBuf, off * 2, block, 0, n * 2)
            dsp.processBlock(block, n)
            System.arraycopy(block, 0, impulseBuf, off * 2, n * 2)
            off += n
        }

        // 1. Zero clap-clap reflections / discrete early taps: check wet crest factor across [18 ms .. 220 ms]
        val earlyStart = (sr * 0.018).toInt()
        val earlyEnd = (sr * 0.220).toInt()
        var earlySq = 0.0
        var earlyPeak = 0.0
        for (f in earlyStart until earlyEnd) {
            val l = impulseBuf[f * 2].toDouble()
            val r = impulseBuf[f * 2 + 1].toDouble()
            earlySq += 0.5 * (l * l + r * r)
            earlyPeak = maxOf(earlyPeak, abs(l), abs(r))
        }
        val earlyRms = sqrt(earlySq / (earlyEnd - earlyStart))
        val earlyCrest = earlyPeak / earlyRms.coerceAtLeast(1e-9)
        assertTrue(
            "Early reverb cloud must smear transients smoothly without clap-clap spikes (crest=$earlyCrest, peak=$earlyPeak, rms=$earlyRms)",
            earlyRms > 0.004 && earlyCrest < 5.2,
        )

        // Check local sliding 20 ms RMS windows in [25 ms .. 250 ms]: no isolated spike > 4.2x its surrounding window RMS
        val winHalf = (sr * 0.010).toInt()
        var maxLocalSpikeRatio = 0.0
        for (f in (sr * 0.030).toInt() until (sr * 0.250).toInt() step 24) {
            var localSq = 0.0
            var localPeak = 0.0
            for (k in (f - winHalf) until (f + winHalf)) {
                val l = impulseBuf[k * 2].toDouble()
                localSq += l * l
                localPeak = maxOf(localPeak, abs(l))
            }
            val localRms = sqrt(localSq / (2 * winHalf)).coerceAtLeast(1e-7)
            maxLocalSpikeRatio = maxOf(maxLocalSpikeRatio, localPeak / localRms)
        }
        assertTrue(
            "No discrete ER/slapback spike may exceed 6.0x local cloud RMS (was $maxLocalSpikeRatio)",
            maxLocalSpikeRatio < 6.0,
        )

        // 2. Zero repetitive echo / spring-like bouncing: autocorrelation in [80 ms .. 700 ms] across lags [12 ms .. 150 ms]
        val acStart = (sr * 0.080).toInt()
        val acLen = (sr * 0.620).toInt()
        var acE0 = 0.0
        for (i in 0 until acLen) {
            val v = impulseBuf[(acStart + i) * 2].toDouble()
            acE0 += v * v
        }
        var maxNormAc = 0.0
        var maxLagMs = 0.0
        val minLag = (sr * 0.012).toInt()
        val maxLag = (sr * 0.150).toInt()
        for (lag in minLag until maxLag step 2) {
            var dot = 0.0
            for (i in 0 until acLen - lag) {
                dot += impulseBuf[(acStart + i) * 2].toDouble() * impulseBuf[(acStart + i + lag) * 2].toDouble()
            }
            val ac = abs(dot) / acE0.coerceAtLeast(1e-12)
            if (ac > maxNormAc) {
                maxNormAc = ac
                maxLagMs = lag * 1000.0 / sr
            }
        }
        assertTrue(
            "Reverb tail must have zero repetitive echo or spring periodicity (max ACF=$maxNormAc at ${maxLagMs}ms)",
            maxNormAc < 0.22,
        )

        // 3. Zero boxy room resonance / metallic ringing: local-band DFT modal smoothness across 200 Hz .. 4000 Hz in [60 ms .. 600 ms]
        val fftN = 8192
        val specStart = (sr * 0.060).toInt()
        val binLow = (200.0 * fftN / sr).toInt()
        val binHigh = (4000.0 * fftN / sr).toInt()
        val mags = DoubleArray(binHigh - binLow)
        for (b in binLow until binHigh) {
            val w = 2.0 * PI * b / fftN
            var re = 0.0
            var im = 0.0
            for (n in 0 until fftN) {
                val x = impulseBuf[(specStart + n) * 2].toDouble() * (0.5 - 0.5 * kotlin.math.cos(2.0 * PI * n / (fftN - 1)))
                re += x * kotlin.math.cos(w * n)
                im -= x * kotlin.math.sin(w * n)
            }
            mags[b - binLow] = (re * re + im * im).coerceAtLeast(1e-18)
        }
        // Compute spectral flatness within overlapping ~300 Hz sub-bands so gentle HF damping roll-off doesn't skew modal density
        val bandBins = (300.0 * fftN / sr).toInt().coerceAtLeast(16)
        var minBandFlatness = 1.0
        var maxPeakOverBandMeanDb = 0.0
        var bOff = 0
        while (bOff + bandBins <= mags.size) {
            var logSum = 0.0
            var linSum = 0.0
            var peakMag = 0.0
            for (k in bOff until bOff + bandBins) {
                val p = mags[k]
                logSum += kotlin.math.ln(p)
                linSum += p
                if (p > peakMag) peakMag = p
            }
            val meanMag = (linSum / bandBins).coerceAtLeast(1e-18)
            val bandFlatness = kotlin.math.exp(logSum / bandBins) / meanMag
            val peakDb = 10.0 * kotlin.math.log10(peakMag / meanMag)
            minBandFlatness = minOf(minBandFlatness, bandFlatness)
            maxPeakOverBandMeanDb = maxOf(maxPeakOverBandMeanDb, peakDb)
            bOff += bandBins / 2
        }
        assertTrue(
            "Vocal/midrange tail spectrum must be dense without metallic/boxy resonances (minBandFlatness=$minBandFlatness, maxPeakDb=$maxPeakOverBandMeanDb)",
            minBandFlatness > 0.35 && maxPeakOverBandMeanDb < 10.5,
        )

        // 4. Continuous silky decay tail without abrupt cutoffs or bursts (40 ms windows from 80 ms to 1800 ms)
        val winFrames = (sr * 0.040).toInt()
        var prevWinDb = 0.0
        for (wIdx in 0 until 40) {
            val s = (sr * 0.080).toInt() + wIdx * winFrames
            var sq = 0.0
            for (f in s until s + winFrames) {
                val l = impulseBuf[f * 2].toDouble()
                val r = impulseBuf[f * 2 + 1].toDouble()
                sq += 0.5 * (l * l + r * r)
            }
            val db = 10.0 * kotlin.math.log10((sq / winFrames).coerceAtLeast(1e-14))
            if (wIdx > 0) {
                assertTrue("Tail must not drop abruptly at w=$wIdx ($prevWinDb -> $db dB)", prevWinDb - db < 3.5)
                assertTrue("Tail must not burst upward during decay at w=$wIdx ($prevWinDb -> $db dB)", db - prevWinDb < 2.2)
            }
            prevWinDb = db
        }
    }

    @Test
    fun vocalPhraseTailMatchesReferenceCrestAndSubBassBalance() {
        val sr = 44_100f
        val dsp = PlayFiSmoothReverbProcessor(sr)
        dsp.applyState(ReverbState(enabled = true, volumePercent = 48f, distancePercent = 65f, spreadPercent = 75f))

        // 1.5s expressive vocal + pad melodic excitation followed by 2.0s pure reverb decay tail
        val exciteFrames = (sr * 1.5).toInt()
        val tailFrames = (sr * 2.0).toInt()
        val totalFrames = exciteFrames + tailFrames
        val buf = FloatArray(totalFrames * 2)
        for (i in 0 until exciteFrames) {
            val t = i.toDouble() / sr
            val env = kotlin.math.sin(PI * i / exciteFrames).pow(0.6)
            val s = (0.35 * env * (0.55 * sin(2.0 * PI * 220.0 * t) + 0.30 * sin(2.0 * PI * 440.0 * t) + 0.15 * sin(2.0 * PI * 1320.0 * t))).toFloat()
            buf[i * 2] = s
            buf[i * 2 + 1] = s
        }

        val block = FloatArray(512 * 2)
        var off = 0
        while (off < totalFrames) {
            val n = minOf(512, totalFrames - off)
            System.arraycopy(buf, off * 2, block, 0, n * 2)
            dsp.processBlock(block, n)
            System.arraycopy(block, 0, buf, off * 2, n * 2)
            off += n
        }

        // Measure tail RMS, Side/Mid stereo width, and local 100ms-window crest factor in [0.1s .. 1.5s]
        // (short windows measure tail smoothness without conflating exponential RT60 decay slope with spikes)
        val tStart = exciteFrames + (sr * 0.10).toInt()
        val tEnd = exciteFrames + (sr * 1.50).toInt()
        var sumSq = 0.0
        var midSq = 0.0
        var sideSq = 0.0
        for (f in tStart until tEnd) {
            val l = buf[f * 2].toDouble()
            val r = buf[f * 2 + 1].toDouble()
            val m = 0.5 * (l + r)
            val s = 0.5 * (l - r)
            sumSq += 0.5 * (l * l + r * r)
            midSq += m * m
            sideSq += s * s
        }
        val winFrames = (sr * 0.10).toInt()
        val hopFrames = (sr * 0.025).toInt()
        var crestSum = 0.0
        var maxWinCrest = 0.0
        var winCount = 0
        var wStart = tStart
        while (wStart + winFrames <= tEnd) {
            var wSq = 0.0
            var wPeak = 0.0
            for (f in wStart until wStart + winFrames) {
                val l = buf[f * 2].toDouble()
                val r = buf[f * 2 + 1].toDouble()
                wSq += 0.5 * (l * l + r * r)
                wPeak = maxOf(wPeak, abs(l), abs(r))
            }
            val wRms = sqrt(wSq / winFrames)
            val wCrest = wPeak / wRms.coerceAtLeast(1e-9)
            crestSum += wCrest
            maxWinCrest = maxOf(maxWinCrest, wCrest)
            winCount++
            wStart += hopFrames
        }
        val tailRms = sqrt(sumSq / (tEnd - tStart))
        val avgWinCrest = crestSum / winCount.coerceAtLeast(1)
        val sideToMid = sqrt(sideSq) / sqrt(midSq).coerceAtLeast(1e-9)
        assertTrue("Vocal tail must be lush and audible (rms=$tailRms)", tailRms > 0.005)
        assertTrue("Vocal tail mean window crest must be silky-smooth like reference ($avgWinCrest)", avgWinCrest in 2.0..4.2)
        assertTrue("Vocal tail max window crest must have zero clap/echo spikes ($maxWinCrest)", maxWinCrest < 4.5)
        assertTrue("Vocal tail must preserve wide spacious stereo enveloping field (side/mid=$sideToMid)", sideToMid in 0.35..1.80)
    }
}
