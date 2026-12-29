package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxRepository
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiReverbAlgorithm
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import kotlin.math.abs
import kotlin.math.sqrt
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OriginalPlayFi7ReverbRestoreTest {

    @Test
    fun sixOriginalAlgorithmsMatchExactSpec() {
        val algos = PlayFiReverbAlgorithm.entries
        assertEquals(6, algos.size)

        assertEquals(0, algos[0].id)
        assertEquals("Intimate Studio", algos[0].displayName)
        assertEquals(36f, algos[0].roomSizePercent, 0.001f)
        assertEquals(0.85f, algos[0].decaySeconds, 0.001f)
        assertEquals(50f, algos[0].dampingPercent, 0.001f)
        assertEquals(76f, algos[0].spreadPercent, 0.001f)
        assertEquals(20f, algos[0].distancePercent, 0.001f)
        assertEquals(38f, algos[0].depthPercent, 0.001f)
        assertEquals(66f, algos[0].diffusionPercent, 0.001f)

        assertEquals(1, algos[1].id)
        assertEquals("Acoustic Wood", algos[1].displayName)
        assertEquals(54f, algos[1].roomSizePercent, 0.001f)
        assertEquals(1.40f, algos[1].decaySeconds, 0.001f)
        assertEquals(54f, algos[1].dampingPercent, 0.001f)
        assertEquals(86f, algos[1].spreadPercent, 0.001f)
        assertEquals(34f, algos[1].distancePercent, 0.001f)
        assertEquals(50f, algos[1].depthPercent, 0.001f)
        assertEquals(74f, algos[1].diffusionPercent, 0.001f)

        assertEquals(2, algos[2].id)
        assertEquals("Concert Stage", algos[2].displayName)
        assertEquals(72f, algos[2].roomSizePercent, 0.001f)
        assertEquals(2.10f, algos[2].decaySeconds, 0.001f)
        assertEquals(40f, algos[2].dampingPercent, 0.001f)
        assertEquals(94f, algos[2].spreadPercent, 0.001f)
        assertEquals(48f, algos[2].distancePercent, 0.001f)
        assertEquals(64f, algos[2].depthPercent, 0.001f)
        assertEquals(80f, algos[2].diffusionPercent, 0.001f)

        assertEquals(3, algos[3].id)
        assertEquals("Cathedral Air", algos[3].displayName)
        assertEquals(88f, algos[3].roomSizePercent, 0.001f)
        assertEquals(3.10f, algos[3].decaySeconds, 0.001f)
        assertEquals(28f, algos[3].dampingPercent, 0.001f)
        assertEquals(98f, algos[3].spreadPercent, 0.001f)
        assertEquals(68f, algos[3].distancePercent, 0.001f)
        assertEquals(76f, algos[3].depthPercent, 0.001f)
        assertEquals(86f, algos[3].diffusionPercent, 0.001f)

        assertEquals(4, algos[4].id)
        assertEquals("Cinematic Horizon", algos[4].displayName)
        assertEquals(92f, algos[4].roomSizePercent, 0.001f)
        assertEquals(3.85f, algos[4].decaySeconds, 0.001f)
        assertEquals(32f, algos[4].dampingPercent, 0.001f)
        assertEquals(100f, algos[4].spreadPercent, 0.001f)
        assertEquals(76f, algos[4].distancePercent, 0.001f)
        assertEquals(84f, algos[4].depthPercent, 0.001f)
        assertEquals(90f, algos[4].diffusionPercent, 0.001f)

        assertEquals(5, algos[5].id)
        assertEquals("Velvet Bloom", algos[5].displayName)
        assertEquals(76f, algos[5].roomSizePercent, 0.001f)
        assertEquals(2.75f, algos[5].decaySeconds, 0.001f)
        assertEquals(34f, algos[5].dampingPercent, 0.001f)
        assertEquals(100f, algos[5].spreadPercent, 0.001f)
        assertEquals(58f, algos[5].distancePercent, 0.001f)
        assertEquals(90f, algos[5].depthPercent, 0.001f)
        assertEquals(94f, algos[5].diffusionPercent, 0.001f)

        assertEquals(2, ReverbState.DEFAULT_ALGORITHM_ID)
    }

    @Test
    fun cleanReverbConstantsAndSixProfilesMatchExactSpec() {
        val profiles = PlayFiSmoothReverbProcessor.K_ALGORITHM_PROFILES
        assertEquals(6, profiles.size)
        assertEquals(8, PlayFiSmoothReverbProcessor.FDN_ORDER)
        assertEquals(8, PlayFiSmoothReverbProcessor.CLEAN_COMB_COUNT)
        assertEquals(4, PlayFiSmoothReverbProcessor.CLEAN_ALLPASS_COUNT)
        assertEquals(1000.0f, PlayFiSmoothReverbProcessor.CLEAN_REVERB_BANDPASS_HZ, 0f)
        assertEquals(0.2f, PlayFiSmoothReverbProcessor.CLEAN_REVERB_DAMP, 0f)
        assertEquals(0.015f, PlayFiSmoothReverbProcessor.CLEAN_REVERB_INPUT_SCALE, 0f)

        assertArrayEquals(intArrayOf(1674, 1782, 1915, 2034, 2133, 2236, 2335, 2425), PlayFiSmoothReverbProcessor.CLEAN_CL)
        assertArrayEquals(intArrayOf(1708, 1816, 1950, 2068, 2167, 2271, 2370, 2460), PlayFiSmoothReverbProcessor.CLEAN_CR)
        assertArrayEquals(intArrayOf(834, 661, 511, 337), PlayFiSmoothReverbProcessor.CLEAN_AL)
        assertArrayEquals(intArrayOf(868, 696, 546, 372), PlayFiSmoothReverbProcessor.CLEAN_AR)

        assertEquals(5.5f, profiles[0].preDelayBaseMs, 0f)
        assertEquals(18.0f, profiles[0].preDelaySpanMs, 0f)
        assertEquals(0.38f, profiles[0].defaultDepth, 0f)
        assertEquals(0.66f, profiles[0].defaultDiffusion, 0f)
        assertEquals(0.74f, profiles[1].defaultDiffusion, 0f)
        assertEquals(0.64f, profiles[2].defaultDepth, 0f)
        assertEquals(0.80f, profiles[2].defaultDiffusion, 0f)
        assertEquals(0.76f, profiles[3].defaultDepth, 0f)
        assertEquals(0.86f, profiles[3].defaultDiffusion, 0f)
        assertEquals(0.84f, profiles[4].defaultDepth, 0f)
        assertEquals(0.90f, profiles[4].defaultDiffusion, 0f)
        assertEquals(0.90f, profiles[5].defaultDepth, 0f)
        assertEquals(0.94f, profiles[5].defaultDiffusion, 0f)
    }

    @Test
    fun algorithmIdPersistsAcrossRepositoryRestartAndDefaultsLegacyJson() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("playfi_audiofx_store", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val repo = AudioFxRepository(context)
        val saved = AudioFxConfig(
            selectedPresetId = BuiltInPresets.NORMAL_REVERB_ID,
            reverb = ReverbState(
                enabled = true,
                volumePercent = 42f,
                distancePercent = 68f,
                spreadPercent = 85f,
                algorithmId = PlayFiReverbAlgorithm.VELVET_BLOOM.id,
            ),
        )
        repo.saveConfig(AudioFxDestination.AUDIO, saved)

        val reloaded = AudioFxRepository(context).loadConfig(AudioFxDestination.AUDIO)
        assertEquals(PlayFiReverbAlgorithm.VELVET_BLOOM.id, reloaded.reverb.algorithmId)
        assertEquals(42f, reloaded.reverb.volumePercent, 0.001f)
        assertEquals(68f, reloaded.reverb.distancePercent, 0.001f)
        assertEquals(85f, reloaded.reverb.spreadPercent, 0.001f)
        assertTrue(reloaded.reverb.enabled)

        // Video destination persists independently
        val videoSaved = AudioFxConfig(
            selectedPresetId = BuiltInPresets.MOVIE_MINIMAL_REVERB_ID,
            reverb = ReverbState(
                enabled = true,
                volumePercent = 18f,
                distancePercent = 30f,
                spreadPercent = 55f,
                algorithmId = PlayFiReverbAlgorithm.INTIMATE_STUDIO.id,
            ),
        )
        repo.saveConfig(AudioFxDestination.VIDEO, videoSaved)
        assertEquals(
            PlayFiReverbAlgorithm.INTIMATE_STUDIO.id,
            AudioFxRepository(context).loadConfig(AudioFxDestination.VIDEO).reverb.algorithmId,
        )

        // Legacy saved config JSON without algorithmId loads cleanly and defaults to 2 (Concert Stage)
        val legacyJson = JSONObject().apply {
            put("masterEnabled", true)
            put("selectedPresetId", BuiltInPresets.FLAT_ID)
            put(
                "reverb",
                JSONObject().apply {
                    put("enabled", true)
                    put("volumePercent", 33.0)
                    put("distancePercent", 44.0)
                    put("spreadPercent", 77.0)
                },
            )
        }
        prefs.edit().putString("config_dest_audio", legacyJson.toString()).commit()
        val legacyLoaded = AudioFxRepository(context).loadConfig(AudioFxDestination.AUDIO)
        assertEquals(PlayFiReverbAlgorithm.CONCERT_STAGE.id, legacyLoaded.reverb.algorithmId)
        assertEquals(33f, legacyLoaded.reverb.volumePercent, 0.001f)
        assertEquals(44f, legacyLoaded.reverb.distancePercent, 0.001f)
        assertEquals(77f, legacyLoaded.reverb.spreadPercent, 0.001f)
    }

    @Test
    fun allSixAlgorithmsProduceDistinctFiniteImpulseResponses() {
        val sr = 48_000f
        val tailEnergy = DoubleArray(6)
        val snapshots = Array(6) { FloatArray(4096) }

        for (algo in PlayFiReverbAlgorithm.entries) {
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.applyState(
                ReverbState(
                    enabled = true,
                    volumePercent = 80f,
                    distancePercent = algo.distancePercent,
                    spreadPercent = algo.spreadPercent,
                    algorithmId = algo.id,
                ),
            )
            // Warm smoothing envelope
            val warm = FloatArray(4096 * 2)
            dsp.processBlock(warm, 4096)

            // Feed stereo impulse (1024-frame blocks, 1.5s total)
            val totalFrames = 72_000
            val block = FloatArray(256 * 2)
            var frame = 0
            var lateSumSq = 0.0
            while (frame < totalFrames) {
                block.fill(0f)
                if (frame == 0) {
                    block[0] = 0.7f
                    block[1] = 0.7f
                }
                dsp.processBlock(block, 256)
                for (i in 0 until 256) {
                    val l = block[i * 2]
                    val r = block[i * 2 + 1]
                    assertTrue("Non-finite L in ${algo.displayName}", l.isFinite())
                    assertTrue("Non-finite R in ${algo.displayName}", r.isFinite())
                    val gIdx = frame + i
                    if (gIdx in 4_000 until 24_000) {
                        lateSumSq += (l * l + r * r).toDouble()
                    }
                    if (gIdx in 4096 until 4096 + 2048) {
                        val sOff = (gIdx - 4096) * 2
                        snapshots[algo.id][sOff] = l
                        snapshots[algo.id][sOff + 1] = r
                    }
                }
                frame += 256
            }
            tailEnergy[algo.id] = sqrt(lateSumSq / (20_000.0 * 2.0))
            assertTrue("Expected audible tail for ${algo.displayName}, got ${tailEnergy[algo.id]}", tailEnergy[algo.id] > 1e-4)
        }

        // Larger distance presets carry more late tail energy than tight studio chamber
        assertTrue(
            "Concert Stage tail (${tailEnergy[2]}) should exceed Intimate Studio (${tailEnergy[0]})",
            tailEnergy[2] > tailEnergy[0] * 1.25,
        )
        assertTrue(
            "Cathedral Air tail (${tailEnergy[3]}) should exceed Acoustic Wood (${tailEnergy[1]})",
            tailEnergy[3] > tailEnergy[1] * 1.25,
        )

        // Every pair of algorithms produces a distinct impulse response
        for (a in 0 until 6) {
            for (b in a + 1 until 6) {
                var diffSq = 0.0
                for (i in snapshots[a].indices) {
                    val d = (snapshots[a][i] - snapshots[b][i]).toDouble()
                    diffSq += d * d
                }
                val rmsDiff = sqrt(diffSq / snapshots[a].size)
                assertTrue("Algorithms $a and $b produced too similar impulse responses ($rmsDiff)", rmsDiff > 1e-4)
            }
        }
    }

    @Test
    fun volumeDrySpreadAndBypassFollowOriginalPlayFi7Contract() {
        val sr = 48_000f

        // Volume = 0% preserves dry signal at 100%
        val dryOnly = PlayFiSmoothReverbProcessor(sr)
        dryOnly.applyState(
            ReverbState(enabled = true, volumePercent = 0f, distancePercent = 50f, spreadPercent = 100f, algorithmId = 2),
        )
        val warm = FloatArray(4096 * 2)
        dryOnly.processBlock(warm, 4096)

        val testBuf = FloatArray(512 * 2)
        val expected = FloatArray(512 * 2)
        for (i in 0 until 512) {
            val v = if (i == 0) 0.5f else 0.1f * ((i % 7) - 3)
            testBuf[i * 2] = v
            testBuf[i * 2 + 1] = -v * 0.5f
            expected[i * 2] = v
            expected[i * 2 + 1] = -v * 0.5f
        }
        dryOnly.processBlock(testBuf, 512)
        for (i in testBuf.indices) {
            assertEquals("Dry signal must stay at 100% when Volume=0%", expected[i], testBuf[i], 1e-4f)
        }

        // Spread = 0% narrows bandpass Q (0.70) while Spread = 100% widens bandpass Q (0.05) and preserves L/R decorrelation
        fun measureBandAndSide(spreadPct: Float): Pair<Double, Double> {
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.applyState(
                ReverbState(enabled = true, volumePercent = 70f, distancePercent = 70f, spreadPercent = spreadPct, algorithmId = 2),
            )
            dsp.processBlock(FloatArray(4096 * 2), 4096)
            val b = FloatArray(4096 * 2)
            for (i in 0 until 256) {
                val s = (0.5 * kotlin.math.sin(2.0 * Math.PI * 350.0 * i / sr)).toFloat()
                b[i * 2] = s
                b[i * 2 + 1] = s
            }
            dsp.processBlock(b, 4096)
            var sumSq = 0.0
            var sideSq = 0.0
            for (i in 2000 until 4096) {
                val l = b[i * 2].toDouble()
                val r = b[i * 2 + 1].toDouble()
                sumSq += 0.5 * (l * l + r * r)
                val side = 0.5 * (l - r)
                sideSq += side * side
            }
            return sqrt(sumSq / 2096.0) to sqrt(sideSq / 2096.0)
        }

        val (rmsNarrow, sideNarrow) = measureBandAndSide(0f)
        val (rmsWide, sideWide) = measureBandAndSide(100f)
        assertTrue("CleanReverb should preserve stereo decorrelation even at Spread=0% ($sideNarrow)", sideNarrow > 1e-4)
        assertTrue("Spread=100% must widen 350 Hz wet tail relative to 0% ($rmsWide vs $rmsNarrow)", rmsWide > rmsNarrow * 1.6)
        assertTrue("Spread=100% must produce rich stereo wet tail ($sideWide)", sideWide > 5e-4)
    }

    @Test
    fun liveAlgorithmSwitchingRemainsSmoothAndFiniteInDspEngine() {
        val engine = PlayFiDspProcessor(48_000f)
        val baseCfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
            masterEnabled = true,
            reverb = ReverbState(
                enabled = true,
                volumePercent = 45f,
                distancePercent = 55f,
                spreadPercent = 80f,
                algorithmId = 0,
            ),
        )
        engine.applyConfig(baseCfg)
        val buf = FloatArray(256 * 2)
        var maxSample = 0f

        for (step in 0 until 120) {
            if (step % 20 == 0) {
                val nextAlgo = (step / 20) % 6
                engine.applyConfig(baseCfg.copy(reverb = baseCfg.reverb.copy(algorithmId = nextAlgo)))
            }
            for (i in 0 until 256) {
                val x = 0.35f * kotlin.math.sin((step * 256 + i) * 0.05)
                buf[i * 2] = x.toFloat()
                buf[i * 2 + 1] = (x * 0.8).toFloat()
            }
            engine.processBlock(buf, 256)
            for (s in buf) {
                assertTrue("Non-finite sample emitted during algorithm switch", s.isFinite())
                val a = abs(s)
                if (a > maxSample) maxSample = a
            }
        }
        assertTrue("Engine output must remain bounded ($maxSample)", maxSample <= 1.01f)
    }

    @Test
    fun existingBuiltInPresetsRemainPreservedUnchanged() {
        val all = BuiltInPresets.list
        assertEquals(19, all.size)

        val deepSubRev = all.first { it.id == BuiltInPresets.DEEP_SUB_REVERB_ID }
        assertEquals(-15f, deepSubRev.gainDb, 0.001f)
        assertEquals(69f, deepSubRev.reverb!!.volumePercent, 0.001f)
        assertEquals(10f, deepSubRev.reverb!!.distancePercent, 0.001f)
        assertEquals(96f, deepSubRev.reverb!!.spreadPercent, 0.001f)
        assertTrue(deepSubRev.reverb!!.enabled)

        val monoSpeaker = all.first { it.id == BuiltInPresets.MONO_SPEAKER_ID }
        assertTrue(monoSpeaker.speakerOnly)
        assertFalse(monoSpeaker.reverb!!.enabled)
        assertEquals(ChannelMode.MONO, monoSpeaker.channel!!.mode)
    }

    @Test
    fun revertingAlgorithmMidFadeCancelsPendingSwapAndKeepsActiveRoom() {
        val sr = 48_000f

        fun measureLateTail(dsp: PlayFiSmoothReverbProcessor): Double {
            val block = FloatArray(256 * 2)
            var sumSq = 0.0
            var frame = 0
            while (frame < 32_000) {
                block.fill(0f)
                if (frame == 0) {
                    block[0] = 0.7f
                    block[1] = 0.7f
                }
                dsp.processBlock(block, 256)
                if (frame >= 16_000) {
                    for (s in block) sumSq += (s * s).toDouble()
                }
                frame += 256
            }
            return sqrt(sumSq / (16_000.0 * 2.0))
        }

        // Reference tail for algorithm 0 (Intimate Studio, distance=20%)
        val ref0 = PlayFiSmoothReverbProcessor(sr)
        ref0.setAlgorithm(0)
        ref0.setMechanismEnabled(true)
        ref0.setVolumePercent(80f)
        ref0.processBlock(FloatArray(4096 * 2), 4096)
        val tailRef0 = measureLateTail(ref0)

        // Reference tail for algorithm 3 (Cathedral Air, distance=68%)
        val ref3 = PlayFiSmoothReverbProcessor(sr)
        ref3.setAlgorithm(3)
        ref3.setMechanismEnabled(true)
        ref3.setVolumePercent(80f)
        ref3.processBlock(FloatArray(4096 * 2), 4096)
        val tailRef3 = measureLateTail(ref3)
        assertTrue("Expected Cathedral Air tail ($tailRef3) to significantly exceed Intimate Studio ($tailRef0)", tailRef3 > tailRef0 * 1.5)

        // Start active on 0, switch 0 -> 3, then revert 3 -> 0
        val dut = PlayFiSmoothReverbProcessor(sr)
        dut.setAlgorithm(0)
        dut.setMechanismEnabled(true)
        dut.setVolumePercent(80f)
        dut.processBlock(FloatArray(4096 * 2), 4096)

        dut.setAlgorithm(3)
        dut.processBlock(FloatArray(128 * 2), 128)
        dut.setAlgorithm(0)
        dut.processBlock(FloatArray(4096 * 2), 4096)
        val tailAfterRevert = measureLateTail(dut)

        assertEquals(0, dut.getAlgorithmId())
        assertTrue(
            "Mid-fade revert 0->3->0 must stay on Intimate Studio (tail=$tailAfterRevert, ref0=$tailRef0, ref3=$tailRef3)",
            abs(tailAfterRevert - tailRef0) < abs(tailAfterRevert - tailRef3) && tailAfterRevert < tailRef0 * 1.35,
        )
    }
}
