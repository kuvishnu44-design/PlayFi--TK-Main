package com.example

import com.example.audio.PlayFiReverbAlgorithm
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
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
class PlayFiReverbAlgorithmsTest {

    private data class ExpectedSpec(
        val id: Int,
        val name: String,
        val roomSize: Float,
        val decaySec: Float,
        val damping: Float,
        val spread: Float,
        val distance: Float,
        val depth: Float,
        val diffusion: Float,
    )

    private val specs = listOf(
        ExpectedSpec(0, "Intimate Studio", 36f, 0.85f, 50f, 76f, 20f, 38f, 66f),
        ExpectedSpec(1, "Acoustic Wood", 54f, 1.40f, 54f, 86f, 34f, 50f, 74f),
        ExpectedSpec(2, "Concert Stage", 72f, 2.10f, 40f, 94f, 48f, 64f, 80f),
        ExpectedSpec(3, "Cathedral Air", 88f, 3.10f, 28f, 98f, 68f, 76f, 86f),
        ExpectedSpec(4, "Cinematic Horizon", 92f, 3.85f, 32f, 100f, 76f, 84f, 90f),
        ExpectedSpec(5, "Velvet Bloom", 76f, 2.75f, 34f, 100f, 58f, 90f, 94f),
    )

    @Test
    fun allSixProfilesMatchExactPart2NamesAndStartingParameters() {
        val enumEntries = PlayFiReverbAlgorithm.entries
        val profiles = PlayFiSmoothReverbProcessor.K_ALGORITHM_PROFILES
        assertEquals(6, enumEntries.size)
        assertEquals(6, profiles.size)

        for (s in specs) {
            val e = enumEntries[s.id]
            val p = profiles[s.id]
            assertEquals(s.id, e.id)
            assertEquals(s.name, e.displayName)
            assertEquals(s.roomSize, e.roomSizePercent, 0.001f)
            assertEquals(s.decaySec, e.decaySeconds, 0.001f)
            assertEquals(s.damping, e.dampingPercent, 0.001f)
            assertEquals(s.spread, e.spreadPercent, 0.001f)
            assertEquals(s.distance, e.distancePercent, 0.001f)
            assertEquals(s.depth, e.depthPercent, 0.001f)
            assertEquals(s.diffusion, e.diffusionPercent, 0.001f)

            assertEquals(s.id, p.id)
            assertEquals(s.name, p.name)
            assertEquals(s.roomSize, p.roomSizePercent, 0.001f)
            assertEquals(s.decaySec, p.decaySeconds, 0.001f)
            assertEquals(s.damping, p.dampingPercent, 0.001f)
            assertEquals(s.spread, p.spreadPercent, 0.001f)
            assertEquals(s.distance, p.distancePercent, 0.001f)
            assertEquals(s.depth, p.defaultDepth * 100f, 0.001f)
            assertEquals(s.diffusion, p.defaultDiffusion * 100f, 0.001f)
        }
    }

    @Test
    fun setAlgorithmAppliesProfileDefaultsWhilePreservingVolumeAndEnabled() {
        val dsp = PlayFiSmoothReverbProcessor(48_000f)
        dsp.setMechanismEnabled(true)
        dsp.setVolumePercent(57f)

        for (s in specs) {
            dsp.setAlgorithm(s.id)
            val user = dsp.getUserState()
            val internal = dsp.getInternalParams()
            assertEquals(true, user.enabled)
            assertEquals(57f, user.volumePercent, 0.001f)
            assertEquals(s.id, user.algorithmId)
            assertEquals(s.spread, user.spreadPercent, 0.001f)
            assertEquals(s.distance, user.distancePercent, 0.001f)
            assertEquals(s.roomSize, internal.sizePercent, 0.001f)
            assertEquals(s.decaySec, internal.decayTimeSeconds, 0.001f)
            assertEquals(s.damping, internal.dampingPercent, 0.001f)
            assertEquals(s.depth, internal.depthPercent, 0.001f)
            assertEquals(s.diffusion, internal.diffusionPercent, 0.001f)
            assertEquals((s.spread * 2f).coerceIn(0f, 200f), internal.stereoWidthPercent, 0.001f)
        }

        // applyState must also load exact Depth and Diffusion with zero room-size drift
        for (s in specs) {
            dsp.applyState(
                ReverbState(
                    enabled = true,
                    volumePercent = 65f,
                    distancePercent = s.distance,
                    spreadPercent = s.spread,
                    algorithmId = s.id,
                ),
            )
            val appliedInternal = dsp.getInternalParams()
            assertEquals(s.depth, appliedInternal.depthPercent, 0.001f)
            assertEquals(s.diffusion, appliedInternal.diffusionPercent, 0.001f)
        }
    }

    @Test
    fun parametersAreStrictlyIndependent() {
        val dsp = PlayFiSmoothReverbProcessor(48_000f)
        dsp.setMechanismEnabled(true)
        dsp.setVolumePercent(64f)
        dsp.setAlgorithm(2) // Concert Stage

        dsp.setSizePercent(42f)
        assertEquals(42f, dsp.getInternalParams().sizePercent, 0.001f)
        assertEquals(2.10f, dsp.getInternalParams().decayTimeSeconds, 0.001f)
        assertEquals(40f, dsp.getInternalParams().dampingPercent, 0.001f)
        assertEquals(94f, dsp.getUserState().spreadPercent, 0.001f)
        assertEquals(48f, dsp.getUserState().distancePercent, 0.001f)
        assertEquals(64f, dsp.getInternalParams().depthPercent, 0.001f)
        assertEquals(80f, dsp.getInternalParams().diffusionPercent, 0.001f)
        assertEquals(64f, dsp.getUserState().volumePercent, 0.001f)

        dsp.setDecayTimeSeconds(3.25f)
        assertEquals(42f, dsp.getInternalParams().sizePercent, 0.001f)
        assertEquals(3.25f, dsp.getInternalParams().decayTimeSeconds, 0.001f)
        assertEquals(40f, dsp.getInternalParams().dampingPercent, 0.001f)
        assertEquals(94f, dsp.getUserState().spreadPercent, 0.001f)
        assertEquals(48f, dsp.getUserState().distancePercent, 0.001f)
        assertEquals(64f, dsp.getInternalParams().depthPercent, 0.001f)
        assertEquals(80f, dsp.getInternalParams().diffusionPercent, 0.001f)

        dsp.setDampingPercent(67f)
        assertEquals(42f, dsp.getInternalParams().sizePercent, 0.001f)
        assertEquals(3.25f, dsp.getInternalParams().decayTimeSeconds, 0.001f)
        assertEquals(67f, dsp.getInternalParams().dampingPercent, 0.001f)
        assertEquals(94f, dsp.getUserState().spreadPercent, 0.001f)
        assertEquals(48f, dsp.getUserState().distancePercent, 0.001f)
        assertEquals(64f, dsp.getInternalParams().depthPercent, 0.001f)
        assertEquals(80f, dsp.getInternalParams().diffusionPercent, 0.001f)

        dsp.setSpreadPercent(33f)
        assertEquals(42f, dsp.getInternalParams().sizePercent, 0.001f)
        assertEquals(3.25f, dsp.getInternalParams().decayTimeSeconds, 0.001f)
        assertEquals(67f, dsp.getInternalParams().dampingPercent, 0.001f)
        assertEquals(33f, dsp.getUserState().spreadPercent, 0.001f)
        assertEquals(48f, dsp.getUserState().distancePercent, 0.001f)
        assertEquals(64f, dsp.getInternalParams().depthPercent, 0.001f)
        assertEquals(80f, dsp.getInternalParams().diffusionPercent, 0.001f)

        dsp.setDistancePercent(82f)
        assertEquals(42f, dsp.getInternalParams().sizePercent, 0.001f)
        assertEquals(3.25f, dsp.getInternalParams().decayTimeSeconds, 0.001f)
        assertEquals(67f, dsp.getInternalParams().dampingPercent, 0.001f)
        assertEquals(33f, dsp.getUserState().spreadPercent, 0.001f)
        assertEquals(82f, dsp.getUserState().distancePercent, 0.001f)
        assertEquals(64f, dsp.getInternalParams().depthPercent, 0.001f)
        assertEquals(80f, dsp.getInternalParams().diffusionPercent, 0.001f)
        assertEquals(64f, dsp.getUserState().volumePercent, 0.001f)

        dsp.setDepthPercent(29f)
        assertEquals(33f, dsp.getUserState().spreadPercent, 0.001f)
        assertEquals(82f, dsp.getUserState().distancePercent, 0.001f)
        assertEquals(29f, dsp.getInternalParams().depthPercent, 0.001f)
        assertEquals(80f, dsp.getInternalParams().diffusionPercent, 0.001f)

        dsp.setDiffusionPercent(91f)
        assertEquals(33f, dsp.getUserState().spreadPercent, 0.001f)
        assertEquals(82f, dsp.getUserState().distancePercent, 0.001f)
        assertEquals(29f, dsp.getInternalParams().depthPercent, 0.001f)
        assertEquals(91f, dsp.getInternalParams().diffusionPercent, 0.001f)
        assertEquals(64f, dsp.getUserState().volumePercent, 0.001f)
    }

    @Test
    fun allSixAlgorithmsHaveSmoothDenseTailsMonotonicDecayAndNoRingingOrClipping() {
        val sr = 48_000.0
        val lateTailRms = DoubleArray(6)

        for (s in specs) {
            val totalFrames = (sr * 1.8).toInt()
            val clean = FloatArray(totalFrames * 2)
            // Smooth 0.5 ms raised-cosine impulse burst (avoids artificial Dirac Nyquist bias)
            for (i in 0 until 24) {
                val w = 0.5f * (1.0f - cos(2.0 * PI * i / 23.0)).toFloat()
                clean[i * 2] = 0.80f * w
                clean[i * 2 + 1] = 0.80f * w
            }
            val dsp2 = PlayFiSmoothReverbProcessor(sr.toFloat())
            dsp2.setMechanismEnabled(true)
            dsp2.setVolumePercent(72f)
            dsp2.setAlgorithm(s.id)
            dsp2.processBlock(FloatArray(4096 * 2), 4096)
            dsp2.processBlock(clean, totalFrames)

            var maxAbs = 0f
            for (v in clean) {
                assertTrue("Non-finite output in ${s.name}", v.isFinite())
                val a = abs(v)
                if (a > maxAbs) maxAbs = a
            }
            assertTrue("Clipping in ${s.name}: peak=$maxAbs", maxAbs <= 1.0f)

            // Smooth comb-allpass onset (first comb arrives ~38 ms)
            val eStart = (sr * 0.045).toInt()
            val eEnd = (sr * 0.250).toInt()
            var eSq = 0.0
            var ePeak = 0.0
            for (f in eStart until eEnd) {
                val l = clean[f * 2].toDouble()
                val r = clean[f * 2 + 1].toDouble()
                eSq += 0.5 * (l * l + r * r)
                ePeak = max(ePeak, max(abs(l), abs(r)))
            }
            val eRms = sqrt(eSq / (eEnd - eStart))
            assertTrue("Expected audible early ambience in ${s.name}, got $eRms", eRms > 0.001)
            assertTrue("High crest factor (slapback/spiky ER) in ${s.name}: ${ePeak / eRms}", (ePeak / eRms) < 6.0)

            // Low autocorrelation across [12 ms .. 150 ms] (no metallic ringing or repetitive echoes)
            val acStart = (sr * 0.080).toInt()
            val acLen = (sr * 0.500).toInt()
            var acE0 = 0.0
            for (i in 0 until acLen) {
                val v = clean[(acStart + i) * 2].toDouble()
                acE0 += v * v
            }
            if (acE0 > 1e-6) {
                var maxAc = 0.0
                val minLag = (sr * 0.012).toInt()
                val maxLag = (sr * 0.150).toInt()
                var lag = minLag
                while (lag < maxLag) {
                    var dot = 0.0
                    for (i in 0 until acLen - lag) {
                        dot += clean[(acStart + i) * 2].toDouble() * clean[(acStart + i + lag) * 2].toDouble()
                    }
                    maxAc = max(maxAc, abs(dot) / acE0)
                    lag += 4
                }
                assertTrue("Metallic/echo periodicity detected in ${s.name}: maxAc=$maxAc", maxAc < 0.28)
            }

            // Late tail energy [0.15 s .. 0.65 s] (within Intimate Studio's 0.70 s effective RT60)
            val lStart = (sr * 0.15).toInt()
            val lEnd = (sr * 0.65).toInt()
            var lSq = 0.0
            for (f in lStart until lEnd) {
                val l = clean[f * 2].toDouble()
                val r = clean[f * 2 + 1].toDouble()
                lSq += 0.5 * (l * l + r * r)
            }
            lateTailRms[s.id] = sqrt(lSq / (lEnd - lStart))
            assertTrue(
                "Expected audible tail in ${s.name}, got ${lateTailRms[s.id]}",
                lateTailRms[s.id] > 1e-4,
            )
        }

        // Strict monotonic decay ordering across algorithms (0 < 1 < 2 < 3 < 4)
        assertTrue(
            "Acoustic Wood tail (${lateTailRms[1]}) should exceed Intimate Studio (${lateTailRms[0]})",
            lateTailRms[1] > lateTailRms[0],
        )
        assertTrue(
            "Concert Stage tail (${lateTailRms[2]}) should exceed Acoustic Wood (${lateTailRms[1]})",
            lateTailRms[2] > lateTailRms[1],
        )
        assertTrue(
            "Cathedral Air tail (${lateTailRms[3]}) should exceed Concert Stage (${lateTailRms[2]})",
            lateTailRms[3] > lateTailRms[2],
        )
        assertTrue(
            "Cinematic Horizon tail (${lateTailRms[4]}) should exceed Cathedral Air (${lateTailRms[3]})",
            lateTailRms[4] > lateTailRms[3],
        )
    }

    @Test
    fun algorithmSwitchingPreservesActiveTailWithoutZeroHoleOrClicks() {
        val sr = 48_000f
        val dsp = PlayFiSmoothReverbProcessor(sr)
        dsp.setMechanismEnabled(true)
        dsp.setVolumePercent(75f)
        dsp.setAlgorithm(4) // Cinematic Horizon (long tail)

        // Excite tank with short musical burst then let late tail sustain
        val excite = FloatArray(16_384 * 2)
        for (i in 0 until 256) {
            val env = 0.5f * (1f - cos(2.0 * PI * i / 255.0)).toFloat()
            val s = 0.55f * env * sin(2.0 * PI * 660.0 * i / sr).toFloat()
            excite[i * 2] = s
            excite[i * 2 + 1] = s * 0.9f
        }
        dsp.processBlock(excite, 16_384)
        val preSwitchRms = computeRms(excite, 15_360, 16_384)
        val lastSampleL = excite[16_384 * 2 - 2]
        val lastSampleR = excite[16_384 * 2 - 1]
        assertTrue("Expected strong active tail before switch, got $preSwitchRms", preSwitchRms > 0.005)

        // Switch long -> short (Cinematic Horizon -> Intimate Studio) mid-tail with silent input
        dsp.setAlgorithm(0)
        val crossfadeFrames = 4096 // ~85 ms > 65 ms crossfade
        val post = FloatArray(crossfadeFrames * 2)
        dsp.processBlock(post, crossfadeFrames)

        // Verify tail is preserved immediately at switch instant (no mute hole!)
        val earlyCrossRms = computeRms(post, 0, 1024)
        val midCrossRms = computeRms(post, 1024, 2048)
        assertTrue(
            "Tail dropped abruptly right after switch! pre=$preSwitchRms early=$earlyCrossRms",
            earlyCrossRms > preSwitchRms * 0.35,
        )
        assertTrue(
            "Tail vanished mid-crossfade! pre=$preSwitchRms mid=$midCrossRms",
            midCrossRms > preSwitchRms * 0.15,
        )

        // Verify click-free sample-to-sample transition across the boundary and entire crossfade
        var maxStep = max(abs(post[0] - lastSampleL), abs(post[1] - lastSampleR))
        for (f in 1 until crossfadeFrames) {
            val dL = abs(post[f * 2] - post[(f - 1) * 2])
            val dR = abs(post[f * 2 + 1] - post[(f - 1) * 2 + 1])
            maxStep = max(maxStep, max(dL, dR))
        }
        for (v in post) {
            assertTrue("Non-finite sample during crossfade", v.isFinite())
            assertTrue("Clipped sample during crossfade: $v", abs(v) <= 1.0f)
        }
        assertTrue("Click/pop discontinuity across algorithm switch: maxStep=$maxStep", maxStep < 0.12f)

        // Rapid switching across all 6 algorithms during continuous playback
        val rapid = PlayFiSmoothReverbProcessor(sr)
        rapid.setMechanismEnabled(true)
        rapid.setVolumePercent(65f)
        rapid.setAlgorithm(0)
        val blockFrames = 256
        val buf = FloatArray(blockFrames * 2)
        var maxRapidAbs = 0f
        for (step in 0 until 120) {
            if (step % 15 == 0) {
                rapid.setAlgorithm((step / 15) % 6)
            }
            for (i in 0 until blockFrames) {
                val t = (step * blockFrames + i).toDouble() / sr
                val x = (0.30 * sin(2.0 * PI * 440.0 * t) + 0.15 * sin(2.0 * PI * 1320.0 * t)).toFloat()
                buf[i * 2] = x
                buf[i * 2 + 1] = x * 0.85f
            }
            rapid.processBlock(buf, blockFrames)
            for (v in buf) {
                assertTrue("Non-finite sample during rapid switching", v.isFinite())
                val a = abs(v)
                if (a > maxRapidAbs) maxRapidAbs = a
            }
        }
        assertTrue("Rapid switching output exceeded ceiling: $maxRapidAbs", maxRapidAbs <= 1.0f)
    }

    @Test
    fun stereoSeparationAndDistanceBalanceBehaveIndependently() {
        val sr = 48_000f

        fun runBurst(spreadPct: Float, distancePct: Float, freqHz: Double): FloatArray {
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.setMechanismEnabled(true)
            dsp.setVolumePercent(75f)
            dsp.setAlgorithm(2) // Concert Stage
            dsp.setSpreadPercent(spreadPct)
            dsp.setDistancePercent(distancePct)
            dsp.processBlock(FloatArray(4096 * 2), 4096)
            val buf = FloatArray(24_000 * 2)
            for (i in 0 until 256) {
                val w = 0.5f * (1.0f - cos(2.0 * PI * i / 255.0)).toFloat()
                val s = 0.65f * w * sin(2.0 * PI * freqHz * i / sr).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            dsp.processBlock(buf, 24_000)
            return buf
        }

        // Spread controls 1 kHz bandpass Q (0% focused vs 100% broadband) while comb/allpass offsets keep L/R stereo decorrelation
        val narrowBuf = runBurst(spreadPct = 0f, distancePct = 48f, freqHz = 350.0)
        val wideBuf = runBurst(spreadPct = 100f, distancePct = 48f, freqHz = 350.0)
        val narrowRms = computeRms(narrowBuf, 2000, 24_000)
        val wideRms = computeRms(wideBuf, 2000, 24_000)
        var wideSideSq = 0.0
        for (f in 2000 until 24_000) {
            val wSide = 0.5 * (wideBuf[f * 2] - wideBuf[f * 2 + 1])
            wideSideSq += wSide * wSide
        }
        val wideSide = sqrt(wideSideSq / 22_000.0)
        assertTrue("Spread=100% must widen off-center wet tail ($wideRms vs $narrowRms)", wideRms > narrowRms * 1.6)
        assertTrue("Spread=100% must preserve L/R stereo decorrelation ($wideSide)", wideSide > 5e-4)

        // Distance: higher distance increases comb feedback (0.70..0.90) and extends late tail
        val nearBuf = runBurst(spreadPct = 94f, distancePct = 10f, freqHz = 1000.0)
        val farBuf = runBurst(spreadPct = 94f, distancePct = 90f, freqHz = 1000.0)
        val nearLate = computeRms(nearBuf, 10_000, 24_000)
        val farLate = computeRms(farBuf, 10_000, 24_000)
        assertTrue("Higher Distance should increase late spatial tail (near=$nearLate, far=$farLate)", farLate > nearLate * 1.15)
    }

    private fun computeRms(interleaved: FloatArray, startFrame: Int, endFrame: Int): Double {
        var sumSq = 0.0
        for (f in startFrame until endFrame) {
            val l = interleaved[f * 2].toDouble()
            val r = interleaved[f * 2 + 1].toDouble()
            sumSq += 0.5 * (l * l + r * r)
        }
        return sqrt(sumSq / max(1, endFrame - startFrame))
    }
}
