package com.example

import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.ChannelState
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiPcmAudioPlayer
import com.example.audio.PlayFiSessionAudioFx
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TransportFadeEnvelope
import com.example.audio.TrebleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RootCausePlaybackAndDspFixTest {

    @Test
    fun flatPresetBypassIsBitCleanAndMatchesInput() {
        val processor = PlayFiDspProcessor(48_000f)
        val flat = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)
        processor.setHeadphonesConnected(false) // built-in speaker
        processor.applyConfig(flat)

        val frames = 1024
        val input = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val s = (0.35 * sin(2.0 * PI * 440.0 * i / 48_000.0)).toFloat()
            input[i * 2] = s
            input[i * 2 + 1] = s
        }
        val expected = input.copyOf()
        processor.processBlock(input, frames)

        var maxDelta = 0f
        for (i in input.indices) {
            maxDelta = max(maxDelta, abs(input[i] - expected[i]))
        }
        assertEquals("Flat preset on built-in speaker must be bit-clean unity", 0f, maxDelta, 1e-6f)
    }

    @Test
    fun speakerVideoLiveDspControlsAllModifyPcmOutput() {
        val baseFlat = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO).copy(
            masterEnabled = true,
            equalizer = BuiltInPresets.defaultFlatEqualizer(),
            sub = BuiltInPresets.defaultFlatSub(),
            treble = BuiltInPresets.defaultFlatTreble(),
            reverb = BuiltInPresets.defaultFlatReverb(),
            channel = ChannelState(enabled = true, mode = ChannelMode.STEREO),
        )

        fun rmsAfterWarmup(config: AudioFxConfig, freqHz: Double): Float {
            val proc = PlayFiDspProcessor(48_000f)
            proc.setHeadphonesConnected(false) // built-in speaker
            proc.applyConfig(config)
            val frames = 1024
            var buf = FloatArray(frames * 2)
            var phase = 0
            repeat(10) {
                buf = FloatArray(frames * 2)
                for (i in 0 until frames) {
                    val s = (0.20 * sin(2.0 * PI * freqHz * (phase + i) / 48_000.0)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
                phase += frames
            }
            var sumSq = 0.0
            for (v in buf) sumSq += v.toDouble() * v.toDouble()
            return sqrt(sumSq / buf.size).toFloat()
        }

        val flatLowRms = rmsAfterWarmup(baseFlat, 42.0)
        val flatMidRms = rmsAfterWarmup(baseFlat, 1_000.0)
        val flatHighRms = rmsAfterWarmup(baseFlat, 10_000.0)

        val eqBoostRms = rmsAfterWarmup(
            baseFlat.copy(equalizer = EqualizerState(true, 0f, List(10) { if (it == 5) 12f else 0f })),
            1_000.0,
        )
        assertTrue("EQ boost must raise 1 kHz RMS (flat=$flatMidRms eq=$eqBoostRms)", eqBoostRms > flatMidRms * 1.5f)

        val gainBoostRms = rmsAfterWarmup(
            baseFlat.copy(equalizer = EqualizerState(true, 6f, List(10) { 0f })),
            1_000.0,
        )
        assertTrue("Gain boost must raise RMS (flat=$flatMidRms gain=$gainBoostRms)", gainBoostRms > flatMidRms * 1.4f)

        val subBoostRms = rmsAfterWarmup(
            baseFlat.copy(sub = SubState(enabled = true, volumeDb = 12f, gain32HzDb = 6f, gain42HzDb = 10f, gain52HzDb = 6f)),
            42.0,
        )
        assertTrue("Sub boost must raise 42 Hz RMS (flat=$flatLowRms sub=$subBoostRms)", subBoostRms > flatLowRms * 1.5f)

        val trebleBoostRms = rmsAfterWarmup(
            baseFlat.copy(treble = TrebleState(enabled = true, gainDb = 12f)),
            10_000.0,
        )
        assertTrue("Treble boost must raise 10 kHz RMS (flat=$flatHighRms treble=$trebleBoostRms)", trebleBoostRms > flatHighRms * 1.4f)

        val reverbRms = rmsAfterWarmup(
            baseFlat.copy(reverb = ReverbState(enabled = true, volumePercent = 80f)),
            1_000.0,
        )
        assertTrue("Reverb must alter RMS output (flat=$flatMidRms reverb=$reverbRms)", abs(reverbRms - flatMidRms) > 0.002f)
    }

    @Test
    fun transportFadeEnvelopeRampsSmoothlyToUnityWithoutOvershoot() {
        val env = TransportFadeEnvelope(sampleRate = 48_000f, fadeInMs = 18f, fadeOutMs = 14f)
        env.resetSilent()
        assertEquals(0f, env.currentGain, 1e-6f)

        var prev = 0f
        var maxGain = 0f
        repeat(1024) {
            val g = env.nextGain()
            assertTrue("Envelope must be monotonic ($g >= $prev)", g >= prev - 1e-6f)
            assertTrue("Envelope must not overshoot 1f ($g)", g <= 1.0001f)
            prev = g
            maxGain = max(maxGain, g)
        }
        assertEquals(1f, env.currentGain, 1e-5f)
        assertEquals(1f, maxGain, 1e-5f)
        assertTrue(env.isFullyOpen)
    }

    @Test
    fun speakerRouteRecoveryKeepsPlayerUnpausedAndMarksPendingRecovery() {
        val ctx = RuntimeEnvironment.getApplication()
        val player = PlayFiPcmAudioPlayer(
            context = ctx,
            uriString = "content://example.invalid/video.mp4",
            initialConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO),
            startPaused = false,
            videoSyncMode = true,
        )
        player.onOutputRouteChanged(AudioOutputRoute.WIRED_OR_USB, preferredDevice = null, forceRecovery = false)
        player.onOutputRouteChanged(AudioOutputRoute.INBUILT_SPEAKER, preferredDevice = null, forceRecovery = true)

        assertEquals(AudioOutputRoute.INBUILT_SPEAKER, player.currentPreferredOutputRoute())
        assertTrue(player.hasPendingRouteRecovery())
        assertFalse(player.isPausedForTest())
        player.release()
    }

    @Test
    fun sessionAudioFxDetectsFlatVsActiveFxAccurately() {
        val flat = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)
        assertFalse(PlayFiSessionAudioFx.hasActiveFxProcessing(flat))
        assertTrue(
            PlayFiSessionAudioFx.hasActiveFxProcessing(
                flat.copy(equalizer = EqualizerState(true, 0f, List(10) { if (it == 2) 4f else 0f })),
            ),
        )
        assertTrue(
            PlayFiSessionAudioFx.hasActiveFxProcessing(
                flat.copy(sub = SubState(enabled = true, volumeDb = 6f)),
            ),
        )
        assertTrue(
            PlayFiSessionAudioFx.hasActiveFxProcessing(
                flat.copy(treble = TrebleState(enabled = true, gainDb = 6f)),
            ),
        )
    }
}
