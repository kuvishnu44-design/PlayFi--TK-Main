package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxRepository
import com.example.audio.PlayFiReverbAlgorithm
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import com.example.ui.PlayFiViewModel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PlayFiReverbControlsTest {

    private fun runStereoImpulse(
        sampleRate: Float = 48_000f,
        durationSeconds: Float = 1.2f,
        algorithmId: Int = PlayFiReverbAlgorithm.DEFAULT_ID,
        volumePercent: Float = ReverbState.DEFAULT_VOLUME_PERCENT,
        distancePercent: Float = ReverbState.DEFAULT_DISTANCE_PERCENT,
        spreadPercent: Float = ReverbState.DEFAULT_SPREAD_PERCENT,
        leftAmp: Float = 0.7f,
        rightAmp: Float = 0.7f,
    ): FloatArray {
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
        // Settle smoothing without injecting signal.
        val settle = FloatArray(512 * 2)
        repeat(60) { dsp.processBlock(settle, 512) }

        val totalFrames = (sampleRate * durationSeconds).toInt()
        val buf = FloatArray(totalFrames * 2)
        buf[0] = leftAmp
        buf[1] = rightAmp
        val blockFrames = 256
        var offset = 0
        while (offset < totalFrames) {
            val chunk = minOf(blockFrames, totalFrames - offset)
            dsp.processBlockRange(buf, offsetFrames = offset, frameCount = chunk)
            offset += chunk
        }
        dsp.release()
        return buf
    }

    private fun rmsRange(buf: FloatArray, startFrame: Int, endFrame: Int): Double {
        var sumSq = 0.0
        var count = 0
        for (i in startFrame until endFrame) {
            val l = buf[i * 2].toDouble()
            val r = buf[i * 2 + 1].toDouble()
            sumSq += l * l + r * r
            count += 2
        }
        return if (count > 0) sqrt(sumSq / count) else 0.0
    }

    private fun sideRmsRange(buf: FloatArray, startFrame: Int, endFrame: Int): Double {
        var sumSq = 0.0
        var count = 0
        for (i in startFrame until endFrame) {
            val side = 0.5 * (buf[i * 2].toDouble() - buf[i * 2 + 1].toDouble())
            sumSq += side * side
            count++
        }
        return if (count > 0) sqrt(sumSq / count) else 0.0
    }

    private fun midRmsRange(buf: FloatArray, startFrame: Int, endFrame: Int): Double {
        var sumSq = 0.0
        var count = 0
        for (i in startFrame until endFrame) {
            val mid = 0.5 * (buf[i * 2].toDouble() + buf[i * 2 + 1].toDouble())
            sumSq += mid * mid
            count++
        }
        return if (count > 0) sqrt(sumSq / count) else 0.0
    }

    @Test
    fun defaultsAndBoundsMatchPart3Spec() {
        assertEquals(0f, ReverbState.MIN_PERCENT, 0.0001f)
        assertEquals(100f, ReverbState.MAX_PERCENT, 0.0001f)
        assertEquals(44f, ReverbState.DEFAULT_VOLUME_PERCENT, 0.0001f)
        assertEquals(70f, ReverbState.DEFAULT_DISTANCE_PERCENT, 0.0001f)
        assertEquals(69f, ReverbState.DEFAULT_SPREAD_PERCENT, 0.0001f)

        val state = ReverbState()
        assertEquals(44f, state.volumePercent, 0.0001f)
        assertEquals(70f, state.distancePercent, 0.0001f)
        assertEquals(69f, state.spreadPercent, 0.0001f)

        val dsp = PlayFiSmoothReverbProcessor(48_000f)
        val internal = dsp.getInternalParams()
        assertEquals(44f, internal.wetDryMixPercent, 0.001f)
        assertEquals(138f, internal.stereoWidthPercent, 0.001f)
        assertEquals(PlayFiSmoothReverbProcessor.STEREO_WIDTH_DEFAULT_PCT, internal.stereoWidthPercent, 0.001f)

        // Verify min/max clamping
        dsp.setVolumePercent(-25f)
        dsp.setDistancePercent(-10f)
        dsp.setSpreadPercent(-5f)
        assertEquals(0f, dsp.getUserState().volumePercent, 0.0001f)
        assertEquals(0f, dsp.getUserState().distancePercent, 0.0001f)
        assertEquals(0f, dsp.getUserState().spreadPercent, 0.0001f)

        dsp.setVolumePercent(145f)
        dsp.setDistancePercent(200f)
        dsp.setSpreadPercent(180f)
        assertEquals(100f, dsp.getUserState().volumePercent, 0.0001f)
        assertEquals(100f, dsp.getUserState().distancePercent, 0.0001f)
        assertEquals(100f, dsp.getUserState().spreadPercent, 0.0001f)

        // Non-finite inputs must never produce NaN/Inf.
        dsp.setVolumePercent(Float.NaN)
        dsp.setDistancePercent(Float.POSITIVE_INFINITY)
        dsp.setSpreadPercent(Float.NEGATIVE_INFINITY)
        val safe = dsp.getUserState()
        assertTrue(safe.volumePercent.isFinite() && safe.volumePercent in 0f..100f)
        assertTrue(safe.distancePercent.isFinite() && safe.distancePercent in 0f..100f)
        assertTrue(safe.spreadPercent.isFinite() && safe.spreadPercent in 0f..100f)
        dsp.release()
    }

    @Test
    fun reverbOffCompletelyDisablesWetAndPreservesAllSettingsOnToggle() {
        val dsp = PlayFiSmoothReverbProcessor(48_000f)
        dsp.applyState(
            ReverbState(
                enabled = false,
                algorithmId = PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id,
                volumePercent = 82f,
                distancePercent = 63f,
                spreadPercent = 91f,
            ),
        )

        // Bit-for-bit clean dry bypass when OFF.
        val input = FloatArray(1024 * 2) { i ->
            val f = i / 2
            val ch = i % 2
            val freq = if (ch == 0) 440.0 else 660.0
            (0.45 * sin(2.0 * PI * freq * f / 48_000.0)).toFloat()
        }
        val expected = input.copyOf()
        dsp.processBlock(input, 1024)
        for (i in input.indices) {
            assertEquals("OFF must preserve dry sample bit-for-bit at $i", expected[i], input[i], 0.0f)
        }

        // Turn ON -> OFF -> ON and confirm settings stay intact and transitions stay click-free.
        dsp.setMechanismEnabled(true)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, dsp.getAlgorithmId())
        assertEquals(82f, dsp.getUserState().volumePercent, 0.001f)
        assertEquals(63f, dsp.getUserState().distancePercent, 0.001f)
        assertEquals(91f, dsp.getUserState().spreadPercent, 0.001f)

        var maxStep = 0f
        var prevL = 0f
        var prevR = 0f
        var phase = 0.0
        val block = FloatArray(256 * 2)
        for (b in 0 until 120) {
            if (b == 40) dsp.setMechanismEnabled(false)
            if (b == 80) dsp.setMechanismEnabled(true)
            for (f in 0 until 256) {
                val s = (0.35 * sin(phase)).toFloat()
                block[f * 2] = s
                block[f * 2 + 1] = s * 0.85f
                phase += 2.0 * PI * 320.0 / 48_000.0
            }
            dsp.processBlock(block, 256)
            for (f in 0 until 256) {
                val l = block[f * 2]
                val r = block[f * 2 + 1]
                assertTrue("Non-finite sample during ON/OFF toggle", l.isFinite() && r.isFinite())
                assertTrue("Clipping during ON/OFF toggle", abs(l) <= 1.0f && abs(r) <= 1.0f)
                if (b > 0 || f > 0) {
                    maxStep = maxOf(maxStep, abs(l - prevL), abs(r - prevR))
                }
                prevL = l
                prevR = r
            }
        }
        assertTrue("Expected smooth click-free ON/OFF transitions, maxStep=$maxStep", maxStep < 0.25f)

        val preserved = dsp.getUserState()
        assertTrue(preserved.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, preserved.algorithmId)
        assertEquals(82f, preserved.volumePercent, 0.001f)
        assertEquals(63f, preserved.distancePercent, 0.001f)
        assertEquals(91f, preserved.spreadPercent, 0.001f)
        dsp.release()
    }

    @Test
    fun volumeControlScalesWetMonotonicallyWithoutChangingDryOrClippingAtMax() {
        val sr = 48_000f
        val vol0 = runStereoImpulse(sampleRate = sr, durationSeconds = 0.8f, volumePercent = 0f, leftAmp = 0.55f, rightAmp = 0.35f)
        val vol25 = runStereoImpulse(sampleRate = sr, durationSeconds = 0.8f, volumePercent = 25f, leftAmp = 0.55f, rightAmp = 0.35f)
        val vol65 = runStereoImpulse(sampleRate = sr, durationSeconds = 0.8f, volumePercent = 65f, leftAmp = 0.55f, rightAmp = 0.35f)
        val vol100 = runStereoImpulse(sampleRate = sr, durationSeconds = 0.8f, volumePercent = 100f, leftAmp = 0.55f, rightAmp = 0.35f)

        // At 0% volume, dry impulse stays intact and wet tail is silent.
        assertEquals(0.55f, vol0[0], 0.0005f)
        assertEquals(0.35f, vol0[1], 0.0005f)
        val tail0 = rmsRange(vol0, 1200, 32_000)
        val tail25 = rmsRange(vol25, 1200, 32_000)
        val tail65 = rmsRange(vol65, 1200, 32_000)
        val tail100 = rmsRange(vol100, 1200, 32_000)
        assertTrue("Wet tail at 0% volume must be silent ($tail0)", tail0 < 1e-6)
        assertTrue("Expected monotonic wet RMS: 0%=$tail0 < 25%=$tail25 < 65%=$tail65 < 100%=$tail100",
            tail25 > tail0 + 1e-4 && tail65 > tail25 * 1.8 && tail100 > tail65 * 1.2)

        // Dry direct impulse must remain consistent regardless of volume (below soft ceiling).
        assertEquals(0.55f, vol25[0], 0.01f)
        assertEquals(0.55f, vol65[0], 0.01f)
        assertEquals(0.55f, vol100[0], 0.01f)

        // At 100% volume under hot stereo program material, output must not hard-clip or go non-finite.
        val dsp = PlayFiSmoothReverbProcessor(sr)
        dsp.applyState(ReverbState(enabled = true, algorithmId = 4, volumePercent = 100f, distancePercent = 80f, spreadPercent = 100f))
        val hot = FloatArray(256 * 2)
        var p = 0.0
        repeat(100) {
            for (f in 0 until 256) {
                hot[f * 2] = (0.95 * sin(p)).toFloat()
                hot[f * 2 + 1] = (0.95 * sin(p * 1.5)).toFloat()
                p += 2.0 * PI * 440.0 / sr
            }
            dsp.processBlock(hot, 256)
            for (s in hot) {
                assertTrue("Non-finite output at 100% reverb volume", s.isFinite())
                assertTrue("Hard clipping at 100% reverb volume: $s", abs(s) <= 1.0f)
            }
        }
        dsp.release()
    }

    @Test
    fun distanceControlShiftsEarlyToLateBalanceAndPreDelayWithoutAttenuatingDry() {
        val sr = 48_000f
        val d0 = runStereoImpulse(sampleRate = sr, durationSeconds = 1.2f, distancePercent = 0f, leftAmp = 0.6f, rightAmp = 0.6f)
        val d40 = runStereoImpulse(sampleRate = sr, durationSeconds = 1.2f, distancePercent = 40f, leftAmp = 0.6f, rightAmp = 0.6f)
        val d100 = runStereoImpulse(sampleRate = sr, durationSeconds = 1.2f, distancePercent = 100f, leftAmp = 0.6f, rightAmp = 0.6f)

        // Dry direct impulse must remain unchanged across distance settings.
        assertEquals(0.6f, d0[0], 0.005f)
        assertEquals(0.6f, d40[0], 0.005f)
        assertEquals(0.6f, d100[0], 0.005f)

        // Late spatial tail grows significantly as distance increases.
        val lateStart = (0.20f * sr).toInt()
        val lateEnd = (0.95f * sr).toInt()
        val late0 = rmsRange(d0, lateStart, lateEnd)
        val late40 = rmsRange(d40, lateStart, lateEnd)
        val late100 = rmsRange(d100, lateStart, lateEnd)
        assertTrue(
            "Expected late tail energy to increase with distance: 0%=$late0, 40%=$late40, 100%=$late100",
            late40 > late0 * 1.05 && late100 > late40 * 1.05,
        )

        // Verify pre-delay increases smoothly with distance.
        val dsp = PlayFiSmoothReverbProcessor(sr)
        dsp.setAlgorithm(PlayFiReverbAlgorithm.CONCERT_STAGE.id)
        dsp.setDistancePercent(0f)
        val pre0 = dsp.getInternalParams().preDelayMs
        dsp.setDistancePercent(40f)
        val pre40 = dsp.getInternalParams().preDelayMs
        dsp.setDistancePercent(100f)
        val pre100 = dsp.getInternalParams().preDelayMs
        assertTrue("Expected pre-delay to increase with distance: 0%=$pre0 < 40%=$pre40 < 100%=$pre100",
            pre40 > pre0 + 1f && pre100 > pre40 + 1f)
        dsp.release()
    }

    @Test
    fun spreadControlWidensBandPassAndPreservesStereoDecorrelationMonoCompatibilityAndDryStereo() {
        val sr = 48_000f
        fun runSpreadBurst(spreadPct: Float, freqHz: Double): FloatArray {
            val dsp = PlayFiSmoothReverbProcessor(sr)
            dsp.applyState(
                ReverbState(
                    enabled = true,
                    volumePercent = 70f,
                    distancePercent = 70f,
                    spreadPercent = spreadPct,
                ),
            )
            dsp.processBlock(FloatArray(512 * 2), 512)
            val totalFrames = (sr * 0.9f).toInt()
            val buf = FloatArray(totalFrames * 2)
            val burstFrames = 256
            for (i in 0 until burstFrames) {
                val win = 0.5 * (1.0 - kotlin.math.cos(2.0 * PI * i / (burstFrames - 1)))
                val s = (0.5 * win * sin(2.0 * PI * freqHz * i / sr)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            var off = 0
            while (off < totalFrames) {
                val chunk = minOf(256, totalFrames - off)
                dsp.processBlockRange(buf, offsetFrames = off, frameCount = chunk)
                off += chunk
            }
            dsp.release()
            return buf
        }

        // CleanReverb Spread widens 1 kHz BandPass Q (0.70 -> 0.05), increasing off-center wet tail energy while preserving stereo decorrelation
        val s0 = runSpreadBurst(0f, 350.0)
        val s50 = runSpreadBurst(50f, 350.0)
        val s100 = runSpreadBurst(100f, 350.0)

        val start = 2400
        val end = 36_000
        val rms0 = rmsRange(s0, start, end)
        val rms50 = rmsRange(s50, start, end)
        val rms100 = rmsRange(s100, start, end)
        val side100 = sideRmsRange(s100, start, end)
        val mid100 = midRmsRange(s100, start, end)

        assertTrue(
            "Expected Spread widening off-center wet tail: 0%=$rms0 < 50%=$rms50 < 100%=$rms100",
            rms0 > 1e-4 && rms50 > rms0 * 1.2 && rms100 > rms50 * 1.25,
        )
        assertTrue("Expected natural L/R stereo decorrelation at 100% spread: side=$side100", side100 > 1e-4)
        assertTrue("Expected strong mono compatibility at 100% spread: mid=$mid100, side=$side100", mid100 > side100 * 0.40)

        // Dry stereo separation must stay completely intact even when spread is 0% and volume is 0%.
        val dryStereo = runStereoImpulse(
            sampleRate = sr,
            durationSeconds = 0.1f,
            volumePercent = 0f,
            spreadPercent = 0f,
            leftAmp = 0.8f,
            rightAmp = 0.1f,
        )
        assertEquals(0.8f, dryStereo[0], 0.0005f)
        assertEquals(0.1f, dryStereo[1], 0.0005f)
    }

    @Test
    fun controlsUpdateIndependentlyAndSweepSimultaneouslyWithoutClicksOrDropouts() {
        val sr = 48_000f
        val dsp = PlayFiSmoothReverbProcessor(sr)
        dsp.applyState(
            ReverbState(
                enabled = true,
                algorithmId = PlayFiReverbAlgorithm.VELVET_BLOOM.id,
                volumePercent = 65f,
                distancePercent = 40f,
                spreadPercent = 70f,
            ),
        )

        // Verify independent parameter updates never overwrite other controls.
        dsp.setVolumePercent(88f)
        var u = dsp.getUserState()
        assertEquals(88f, u.volumePercent, 0.001f)
        assertEquals(40f, u.distancePercent, 0.001f)
        assertEquals(70f, u.spreadPercent, 0.001f)
        assertEquals(PlayFiReverbAlgorithm.VELVET_BLOOM.id, u.algorithmId)
        assertTrue(u.enabled)

        dsp.setDistancePercent(17f)
        u = dsp.getUserState()
        assertEquals(88f, u.volumePercent, 0.001f)
        assertEquals(17f, u.distancePercent, 0.001f)
        assertEquals(70f, u.spreadPercent, 0.001f)

        dsp.setSpreadPercent(95f)
        u = dsp.getUserState()
        assertEquals(88f, u.volumePercent, 0.001f)
        assertEquals(17f, u.distancePercent, 0.001f)
        assertEquals(95f, u.spreadPercent, 0.001f)

        // Simultaneous real-time sweeps of Volume, Distance, and Spread during continuous stereo audio.
        val blockFrames = 256
        val buf = FloatArray(blockFrames * 2)
        var phaseL = 0.0
        var phaseR = 0.0
        var prevL = 0f
        var prevR = 0f
        var maxStep = 0f
        val blocks = 240 // ~1.28 s continuous playback
        for (b in 0 until blocks) {
            val t = b.toFloat() / (blocks - 1).toFloat()
            val vol = 100f * (0.5f + 0.5f * sin(t * 2.0 * PI * 3.0).toFloat())
            val dist = 100f * t
            val spread = 100f * (1f - t)
            dsp.setVolumePercent(vol)
            dsp.setDistancePercent(dist)
            dsp.setSpreadPercent(spread)

            for (f in 0 until blockFrames) {
                buf[f * 2] = (0.32 * sin(phaseL)).toFloat()
                buf[f * 2 + 1] = (0.32 * sin(phaseR)).toFloat()
                phaseL += 2.0 * PI * 261.63 / sr
                phaseR += 2.0 * PI * 329.63 / sr
            }
            dsp.processBlock(buf, blockFrames)

            for (f in 0 until blockFrames) {
                val l = buf[f * 2]
                val r = buf[f * 2 + 1]
                assertTrue("Non-finite sample during simultaneous sweep", l.isFinite() && r.isFinite())
                assertTrue("Clipping during simultaneous sweep: l=$l r=$r", abs(l) <= 1.0f && abs(r) <= 1.0f)
                if (b > 0 || f > 0) {
                    maxStep = maxOf(maxStep, abs(l - prevL), abs(r - prevR))
                }
                prevL = l
                prevR = r
            }
        }
        assertTrue("Expected smooth simultaneous slider sweep, maxStep=$maxStep", maxStep < 0.25f)
        dsp.release()
    }

    @Test
    fun viewModelReverbControlsAreIndependentAndPersistAcrossRepositoryReload() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = PlayFiViewModel(app)

        vm.switchDestination(AudioFxDestination.AUDIO)
        val before = vm.uiState.value.audioFxConfig
        val initialReverbEnabled = before.reverb.enabled

        // Mutate every Reverb control independently.
        vm.toggleReverbEnabled()
        vm.selectReverbAlgorithm(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id)
        vm.updateReverbVolume(78f)
        vm.updateReverbDistance(29f)
        vm.updateReverbSpread(84f)
        vm.flushPendingAudioFxSave()

        val after = vm.uiState.value.audioFxConfig
        assertEquals(!initialReverbEnabled, after.reverb.enabled)
        assertEquals(PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id, after.reverb.algorithmId)
        assertEquals(78f, after.reverb.volumePercent, 0.001f)
        assertEquals(29f, after.reverb.distancePercent, 0.001f)
        assertEquals(84f, after.reverb.spreadPercent, 0.001f)

        // Ensure no other AudioFX module was altered.
        assertEquals(before.equalizer, after.equalizer)
        assertEquals(before.sub, after.sub)
        assertEquals(before.treble, after.treble)
        assertEquals(before.channel, after.channel)
        assertEquals(before.adjust, after.adjust)

        // Simulate navigating away (switching destination) and returning / reloading from persistence.
        vm.switchDestination(AudioFxDestination.VIDEO)
        vm.switchDestination(AudioFxDestination.AUDIO)
        val returned = vm.uiState.value.audioFxConfig
        assertEquals(after.reverb, returned.reverb)

        val reloaded = AudioFxRepository(app).loadConfig(AudioFxDestination.AUDIO)
        assertEquals(after.reverb, reloaded.reverb)
    }

    @Test
    fun nativeBridgeFallbackBehaviorIsConsistentWhenLibraryAbsent() {
        val dsp = PlayFiSmoothReverbProcessor(48_000f)
        // In local JVM/Robolectric tests, libplayfi_reverb_dsp.so is not bundled.
        assertFalse(dsp.isUsingNativeEngine())
        dsp.setMechanismEnabled(true)
        dsp.setVolumePercent(65f)
        dsp.setDistancePercent(40f)
        dsp.setSpreadPercent(70f)
        val buf = FloatArray(128 * 2)
        buf[0] = 0.5f
        buf[1] = 0.5f
        dsp.processBlock(buf, 128)
        assertTrue(buf.all { it.isFinite() })
        // Idempotent release must be safe when handle == 0L.
        dsp.release()
        dsp.release()
    }
}
