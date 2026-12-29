package com.example

import com.example.audio.AdjustPosition
import com.example.audio.AdjustState
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.ChannelState
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiReverbAlgorithm
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class LivePresetAdjustmentAndRampingTest {

    private fun fillTestTone(buf: FloatArray, frames: Int, sampleRate: Float, phaseOffset: Double): Double {
        var phase = phaseOffset
        val dPhase = 2.0 * PI * 220.0 / sampleRate
        val dSub = 2.0 * PI * 42.0 / sampleRate
        var subPhase = phaseOffset * 0.2
        for (i in 0 until frames) {
            val s = (0.32 * sin(phase) + 0.12 * sin(subPhase)).toFloat()
            val idx = i * 2
            buf[idx] = s
            buf[idx + 1] = s * 0.92f
            phase += dPhase
            subPhase += dSub
        }
        return phase
    }

    private fun computeRms(buf: FloatArray, frames: Int): Float {
        var sum = 0.0
        val count = frames * 2
        for (i in 0 until count) {
            val v = buf[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / count).toFloat()
    }

    @Test
    fun livePresetSwitchesIncludingMonoSpeakerAndCustomStayAudibleAndFinite() {
        val sampleRates = floatArrayOf(48_000f, 44_100f)
        val blockFrames = 256
        val buf = FloatArray(blockFrames * 2)

        val customSpeakerCfg = AudioFxConfig(
            masterEnabled = true,
            selectedPresetId = "custom_speaker_punch",
            equalizer = EqualizerState(
                enabled = true,
                gainDb = 1.5f,
                bandsDb = listOf(6f, 4f, 2f, 1f, 0f, 1f, 2f, 3f, 5f, 6f),
            ),
            reverb = ReverbState(
                enabled = true,
                volumePercent = 48f,
                distancePercent = 25f,
                spreadPercent = 82f,
                algorithmId = PlayFiReverbAlgorithm.VELVET_BLOOM.id,
            ),
            sub = SubState(
                enabled = true,
                volumeDb = 6f,
                gain32HzDb = 6f,
                gain42HzDb = 8f,
                gain52HzDb = 4f,
                monoSubEnabled = true,
            ),
            treble = TrebleState(enabled = true, gainDb = 4f),
            channel = ChannelState(enabled = true, mode = ChannelMode.MONO),
            adjust = AdjustState(enabled = true, position = AdjustPosition.CENTER),
        )

        val sequence = listOf(
            "SPEAKER_MONO" to AudioFxConfig(
                masterEnabled = true,
                selectedPresetId = "custom_mono_speaker",
                equalizer = EqualizerState(enabled = true, gainDb = 2f, bandsDb = listOf(0f, 1f, 3f, 2f, 0f, 0f, 2f, 3f, 4f, 3f)),
                reverb = ReverbState(enabled = false),
                sub = SubState(enabled = false),
                treble = TrebleState(enabled = false),
                channel = ChannelState(enabled = true, mode = ChannelMode.MONO),
            ),
            "SPEAKER_REVERB" to AudioFxConfig(
                masterEnabled = true,
                selectedPresetId = "custom_mono_reverb",
                equalizer = EqualizerState(enabled = true, gainDb = 2f, bandsDb = listOf(0f, 1f, 3f, 2f, 0f, 0f, 2f, 3f, 4f, 3f)),
                reverb = ReverbState(enabled = true, volumePercent = 56f, distancePercent = 40f, spreadPercent = 80f),
                sub = SubState(enabled = false),
                treble = TrebleState(enabled = false),
                channel = ChannelState(enabled = true, mode = ChannelMode.MONO),
            ),
            "CUSTOM_SPEAKER" to customSpeakerCfg,
            "FLAT" to BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO),
            "HEAVY_REVERB" to AudioFxConfig(
                masterEnabled = true,
                selectedPresetId = "custom_heavy_reverb",
                equalizer = EqualizerState(enabled = true, gainDb = -3f, bandsDb = listOf(2f, 3f, 1f, 0f, -1f, 0f, 2f, 3f, 4f, 3f)),
                reverb = ReverbState(enabled = true, volumePercent = 72f, distancePercent = 35f, spreadPercent = 79f, algorithmId = PlayFiReverbAlgorithm.CATHEDRAL_AIR.id),
                sub = SubState(enabled = false),
                treble = TrebleState(enabled = false),
                channel = BuiltInPresets.defaultFlatChannel(),
            ),
            "EXTREME_DEEP_SUB_REVERB" to AudioFxConfig(
                masterEnabled = true,
                selectedPresetId = "custom_extreme_deep_sub_reverb",
                equalizer = EqualizerState(enabled = true, gainDb = -16f, bandsDb = listOf(16f, 12f, 5f, 0f, 0f, 0f, 2f, 4f, 6f, 5f)),
                reverb = ReverbState(enabled = true, volumePercent = 69f, distancePercent = 20f, spreadPercent = 96f, algorithmId = PlayFiReverbAlgorithm.CINEMATIC_HORIZON.id),
                sub = SubState(enabled = true, volumeDb = 18f, gain32HzDb = 16f, gain42HzDb = 16f, gain52HzDb = 10f, monoSubEnabled = true),
                treble = TrebleState(enabled = true, gainDb = 5f),
                channel = BuiltInPresets.defaultFlatChannel(),
            ),
        )

        for (sr in sampleRates) {
            val processor = PlayFiDspProcessor(sr)
            processor.setHeadphonesConnected(false)
            var phase = 0.0
            try {
                for ((label, cfg) in sequence) {
                    processor.applyConfig(cfg)
                    var minBlockRms = Float.MAX_VALUE
                    var hasNonFinite = false
                    for (b in 0 until 24) {
                        phase = fillTestTone(buf, blockFrames, sr, phase)
                        processor.processBlock(buf, blockFrames)
                        for (i in buf.indices) {
                            if (!buf[i].isFinite() || abs(buf[i]) > 1.001f) {
                                hasNonFinite = true
                            }
                        }
                        val rms = computeRms(buf, blockFrames)
                        if (b >= 2 && rms < minBlockRms) {
                            minBlockRms = rms
                        }
                    }
                    assertFalse("Non-finite or clipped sample at sr=$sr preset=$label", hasNonFinite)
                    assertTrue(
                        "Audible signal dropped too low at sr=$sr preset=$label minRms=$minBlockRms",
                        minBlockRms > 0.02f,
                    )
                }
            } finally {
                processor.release()
            }
        }
    }

    @Test
    fun rapidLiveSliderAdjustmentsDuringDualTankCrossfadeStayRealTimeAndAudible() {
        val sr = 48_000f
        val blockFrames = 256
        val totalBlocks = 120 // 640 ms of continuous live preset + slider dragging
        val buf = FloatArray(blockFrames * 2)
        val processor = PlayFiDspProcessor(sr)
        processor.setHeadphonesConnected(false)

        var cfg = BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER).copy(
            reverb = ReverbState(enabled = true, volumePercent = 56f, distancePercent = 40f, spreadPercent = 80f),
            sub = SubState(enabled = true, volumeDb = 4f, gain32HzDb = 6f, gain42HzDb = 6f, gain52HzDb = 3f, monoSubEnabled = true),
            treble = TrebleState(enabled = true, gainDb = 3f),
        )
        processor.applyConfig(cfg)

        var phase = 0.0
        var totalNs = 0L
        var anyNonFinite = false
        var silentBlocks = 0

        try {
            // Warm up JIT slightly
            repeat(8) {
                phase = fillTestTone(buf, blockFrames, sr, phase)
                processor.processBlock(buf, blockFrames)
            }

            val algos = PlayFiReverbAlgorithm.entries
            for (b in 0 until totalBlocks) {
                // Simulate rapid live preset/slider changes every 4 blocks (~21 ms)
                if (b % 4 == 0) {
                    val step = b / 4
                    val nextAlgo = algos[step % algos.size].id
                    cfg = cfg.copy(
                        masterEnabled = true,
                        equalizer = cfg.equalizer.copy(
                            enabled = true,
                            gainDb = ((step % 5) - 2).toFloat(),
                            bandsDb = List(EqualizerState.BAND_COUNT) { idx ->
                                (((step + idx) % 7) - 2).toFloat()
                            },
                        ),
                        reverb = cfg.reverb.copy(
                            enabled = true,
                            volumePercent = 20f + ((step * 13) % 70),
                            distancePercent = 10f + ((step * 17) % 80),
                            spreadPercent = 30f + ((step * 19) % 70),
                            algorithmId = nextAlgo,
                        ),
                        sub = cfg.sub.copy(
                            enabled = true,
                            volumeDb = (step % 10).toFloat(),
                            gain42HzDb = (step % 14).toFloat(),
                        ),
                        treble = cfg.treble.copy(
                            enabled = true,
                            gainDb = (step % 10).toFloat(),
                        ),
                        channel = ChannelState(
                            enabled = true,
                            mode = if (step % 2 == 0) ChannelMode.MONO else ChannelMode.STEREO,
                        ),
                    )
                    processor.applyConfig(cfg)
                }

                phase = fillTestTone(buf, blockFrames, sr, phase)
                val t0 = System.nanoTime()
                processor.processBlock(buf, blockFrames)
                totalNs += (System.nanoTime() - t0)

                for (i in buf.indices) {
                    if (!buf[i].isFinite()) anyNonFinite = true
                }
                if (computeRms(buf, blockFrames) < 0.015f) {
                    silentBlocks++
                }
            }

            val audioDurationNs = (totalBlocks.toLong() * blockFrames.toLong() * 1_000_000_000L) / sr.toLong()
            val rtRatio = totalNs.toDouble() / audioDurationNs.toDouble()
            assertFalse("Non-finite sample during rapid live adjustment", anyNonFinite)
            assertTrue("Too many silent blocks ($silentBlocks) during live adjustment", silentBlocks == 0)
            assertTrue(
                "Live ramping DSP exceeded real-time budget: ratio=$rtRatio (${totalNs / 1_000_000}ms for ${audioDurationNs / 1_000_000}ms)",
                rtRatio < 1.0,
            )
        } finally {
            processor.release()
        }
    }
}
