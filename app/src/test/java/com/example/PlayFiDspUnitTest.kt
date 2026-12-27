package com.example

import com.example.audio.AdjustPosition
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxElement
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class PlayFiDspUnitTest {

    @Test
    fun audioFxElementsStartWithReverbBeforeSub() {
        assertEquals(
            listOf(
                AudioFxElement.REVERB,
                AudioFxElement.SUB,
                AudioFxElement.TREBLE,
                AudioFxElement.CHANNEL,
                AudioFxElement.ADJUST,
            ),
            AudioFxElement.entries,
        )
    }

    @Test
    fun dspProcessorHandlesExtremeBoostsWithoutClippingOrNan() {
        val processor = PlayFiDspProcessor(48_000f)
        val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        val extreme = base.copy(
            masterEnabled = true,
            equalizer = EqualizerState(
                enabled = true,
                gainDb = 20f,
                bandsDb = List(EqualizerState.BAND_COUNT) { 20f },
            ),
            sub = base.sub.copy(
                enabled = true,
                volumeDb = 24f,
                gain32HzDb = 24f,
                gain42HzDb = 24f,
                gain52HzDb = 24f,
            ),
            treble = base.treble.copy(enabled = true, gainDb = 24f),
            channel = base.channel.copy(enabled = true, mode = ChannelMode.MONO),
        )
        processor.applyConfig(extreme)

        val frames = 512
        val buf = FloatArray(frames * 2)
        for (block in 0 until 20) {
            for (i in 0 until frames) {
                val t = (block * frames + i).toDouble() / 48_000.0
                val s = (0.7 * sin(2.0 * PI * 440.0 * t) + 0.3 * sin(2.0 * PI * 55.0 * t)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            processor.processBlock(buf, frames)
            for (v in buf) {
                assertTrue("Output must be finite, got $v", v.isFinite())
                assertTrue("Output must not clip beyond [-1, 1], got $v", abs(v) <= 1.0f)
            }
        }
    }

    @Test
    fun monoModeProducesIdenticalLeftAndRightAfterSettling() {
        val processor = PlayFiDspProcessor(48_000f)
        val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        processor.applyConfig(
            base.copy(
                channel = base.channel.copy(enabled = true, mode = ChannelMode.MONO),
            ),
        )
        val frames = 512
        val buf = FloatArray(frames * 2)
        for (block in 0 until 80) {
            for (i in 0 until frames) {
                val t = (block * frames + i).toDouble() / 48_000.0
                buf[i * 2] = (0.6 * sin(2.0 * PI * 330.0 * t)).toFloat()
                buf[i * 2 + 1] = (-0.2 * sin(2.0 * PI * 660.0 * t)).toFloat()
            }
            processor.processBlock(buf, frames)
        }
        var maxDiff = 0f
        for (i in 0 until frames) {
            val d = abs(buf[i * 2] - buf[i * 2 + 1])
            if (d > maxDiff) maxDiff = d
        }
        assertTrue("Mono output L and R should converge, maxDiff=$maxDiff", maxDiff < 0.01f)
    }

    @Test
    fun destinationDefaultsAndModuleMutationsAreIndependent() {
        val audio = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        val video = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO)
        val speaker = BuiltInPresets.defaultConfigFor(AudioFxDestination.SPEAKER)

        assertEquals(BuiltInPresets.FLAT_ID, audio.selectedPresetId)
        assertEquals(BuiltInPresets.FLAT_ID, video.selectedPresetId)
        assertEquals(BuiltInPresets.MONO_SPEAKER_ID, speaker.selectedPresetId)
        assertEquals(audio.equalizer, video.equalizer)
        assertNotEquals(video.equalizer, speaker.equalizer)

        val mutatedEq = audio.copy(equalizer = audio.equalizer.copy(gainDb = 6f))
        assertNotEquals(audio.equalizer, mutatedEq.equalizer)
        assertEquals(audio.sub, mutatedEq.sub)
        assertEquals(audio.treble, mutatedEq.treble)
        assertEquals(audio.channel, mutatedEq.channel)
        assertEquals(audio.adjust, mutatedEq.adjust)
    }

    @Test
    fun adjustTabFollowsChannelAndRoutesLeftCenterRight() {
        val elements = AudioFxElement.entries
        assertEquals(AudioFxElement.CHANNEL, elements[elements.indexOf(AudioFxElement.ADJUST) - 1])

        fun renderLrPeak(position: AdjustPosition): Pair<Float, Float> {
            val processor = PlayFiDspProcessor(48_000f)
            val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
            processor.applyConfig(
                base.copy(
                    equalizer = base.equalizer.copy(enabled = false),
                    reverb = base.reverb.copy(enabled = false),
                    sub = base.sub.copy(enabled = false),
                    treble = base.treble.copy(enabled = false),
                    adjust = base.adjust.copy(enabled = true, position = position),
                ),
            )
            val frames = 512
            val buf = FloatArray(frames * 2)
            for (block in 0 until 80) {
                for (i in 0 until frames) {
                    val t = (block * frames + i).toDouble() / 48_000.0
                    val s = (0.5 * sin(2.0 * PI * 440.0 * t)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                processor.processBlock(buf, frames)
            }
            var peakL = 0f
            var peakR = 0f
            for (i in 0 until frames) {
                peakL = maxOf(peakL, abs(buf[i * 2]))
                peakR = maxOf(peakR, abs(buf[i * 2 + 1]))
            }
            return peakL to peakR
        }

        val (leftL, leftR) = renderLrPeak(AdjustPosition.LEFT)
        assertTrue("LEFT should keep left channel active ($leftL)", leftL > 0.2f)
        assertTrue("LEFT should attenuate right channel ($leftR)", leftR < 0.01f)

        val (centerL, centerR) = renderLrPeak(AdjustPosition.CENTER)
        assertTrue("CENTER should balance left and right ($centerL vs $centerR)", abs(centerL - centerR) < 0.01f)

        val (rightL, rightR) = renderLrPeak(AdjustPosition.RIGHT)
        assertTrue("RIGHT should attenuate left channel ($rightL)", rightL < 0.01f)
        assertTrue("RIGHT should keep right channel active ($rightR)", rightR > 0.2f)
    }

    private fun measureRmsAtFreq(
        freqHz: Double,
        config: com.example.audio.AudioFxConfig,
        amplitude: Double = 0.25,
        sampleRate: Float = 48_000f,
    ): Pair<Float, Float> {
        val processor = PlayFiDspProcessor(sampleRate)
        processor.applyConfig(config)
        val frames = 512
        val buf = FloatArray(frames * 2)
        var sumSqL = 0.0
        var sumSqR = 0.0
        var count = 0
        for (block in 0 until 45) {
            for (i in 0 until frames) {
                val t = (block * frames + i).toDouble() / sampleRate.toDouble()
                val s = (amplitude * sin(2.0 * PI * freqHz * t)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            processor.processBlock(buf, frames)
            if (block >= 25) {
                for (i in 0 until frames) {
                    val l = buf[i * 2].toDouble()
                    val r = buf[i * 2 + 1].toDouble()
                    sumSqL += l * l
                    sumSqR += r * r
                    count++
                }
            }
        }
        return kotlin.math.sqrt(sumSqL / count).toFloat() to kotlin.math.sqrt(sumSqR / count).toFloat()
    }

    private fun flatBypassedConfig() = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
        masterEnabled = true,
        equalizer = EqualizerState(enabled = false, gainDb = 0f, bandsDb = List(EqualizerState.BAND_COUNT) { 0f }),
        reverb = com.example.audio.ReverbState(enabled = false),
        sub = com.example.audio.SubState(enabled = false),
        treble = com.example.audio.TrebleState(enabled = false),
        channel = com.example.audio.ChannelState(enabled = true, mode = ChannelMode.STEREO),
        adjust = com.example.audio.AdjustState(enabled = true, position = AdjustPosition.CENTER),
    )

    @Test
    fun everyEqualizerBandAndPreGainProducesRealAudibleChange() {
        val base = flatBypassedConfig()

        // Every single one of the 10 EQ bands boosts and cuts its own target frequency
        for (bandIdx in 0 until EqualizerState.BAND_COUNT) {
            val freq = EqualizerState.BAND_FREQUENCIES_HZ[bandIdx].toDouble()
            val boostBands = MutableList(EqualizerState.BAND_COUNT) { 0f }.apply { this[bandIdx] = 10f }
            val cutBands = MutableList(EqualizerState.BAND_COUNT) { 0f }.apply { this[bandIdx] = -10f }

            val rmsFlat = measureRmsAtFreq(freq, base.copy(equalizer = base.equalizer.copy(enabled = true))).first
            val rmsBoost = measureRmsAtFreq(
                freq,
                base.copy(equalizer = EqualizerState.ENABLED_FLAT.copy(bandsDb = boostBands)),
            ).first
            val rmsCut = measureRmsAtFreq(
                freq,
                base.copy(equalizer = EqualizerState.ENABLED_FLAT.copy(bandsDb = cutBands)),
            ).first

            assertTrue("Band $bandIdx (${freq}Hz) boost ($rmsBoost) must exceed flat ($rmsFlat)", rmsBoost > rmsFlat * 1.5f)
            assertTrue("Band $bandIdx (${freq}Hz) cut ($rmsCut) must fall below flat ($rmsFlat)", rmsCut < rmsFlat * 0.65f)
        }

        // EQ Gain knob adjusts overall level cleanly
        val flatMid = measureRmsAtFreq(1000.0, base.copy(equalizer = EqualizerState.ENABLED_FLAT)).first
        val gainUp = measureRmsAtFreq(1000.0, base.copy(equalizer = EqualizerState.ENABLED_FLAT.copy(gainDb = 6f))).first
        val gainDown = measureRmsAtFreq(1000.0, base.copy(equalizer = EqualizerState.ENABLED_FLAT.copy(gainDb = -6f))).first
        assertTrue("EQ +6dB gain ($gainUp) > flat ($flatMid)", gainUp > flatMid * 1.6f)
        assertTrue("EQ -6dB gain ($gainDown) < flat ($flatMid)", gainDown < flatMid * 0.6f)
    }

    @Test
    fun subCrossoverBoostsLowEndWithoutDroppingOrPumpingMidrange() {
        val base = flatBypassedConfig()
        val midOff = measureRmsAtFreq(2000.0, base).first
        val midSubZero = measureRmsAtFreq(
            2000.0,
            base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 0f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 0f)),
        ).first
        val midSubMax = measureRmsAtFreq(
            2000.0,
            base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 24f, gain42HzDb = 24f, gain52HzDb = 24f)),
        ).first

        // Turning Sub ON at 0 dB or +24 dB must NOT cut or pump midrange
        assertTrue("Sub at 0dB must preserve midrange ($midSubZero vs $midOff)", abs(midSubZero - midOff) < midOff * 0.05f)
        assertTrue("Sub at +24 dB must not bleed into 2kHz midrange ($midSubMax vs $midOff)", abs(midSubMax - midOff) < midOff * 0.05f)

        // Volume = 0 dB MUST completely turn off Subwoofer even with 32/42/52 Hz at +24 dB
        // (measure exact integer-cycle steady-state magnitude since LR20 stays phase-warm to prevent comb-filtering on 0->1 dB drags)
        val subVol0MaxBands = base.copy(
            sub = com.example.audio.SubState(enabled = true, volumeDb = 0f, gain32HzDb = 24f, gain42HzDb = 24f, gain52HzDb = 24f),
        )
        for (f in listOf(32.0, 42.0, 52.0)) {
            val sr = 48_000.0
            val pDry = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(base) }
            val pZero = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(subVol0MaxBands) }
            val dryBuf = FloatArray(512 * 2)
            val zeroBuf = FloatArray(512 * 2)
            var sqDry = 0.0
            var sqZero = 0.0
            var n = 0
            var pos = 0
            val warmup = 48_000
            val total = 96_000
            while (pos < total) {
                val chunk = minOf(512, total - pos)
                for (i in 0 until chunk) {
                    val s = (0.05 * sin(2.0 * PI * f * (pos + i) / sr)).toFloat()
                    dryBuf[i * 2] = s; dryBuf[i * 2 + 1] = s
                    zeroBuf[i * 2] = s; zeroBuf[i * 2 + 1] = s
                }
                pDry.processBlock(dryBuf, chunk)
                pZero.processBlock(zeroBuf, chunk)
                if (pos >= warmup) {
                    for (i in 0 until chunk) {
                        val d = dryBuf[i * 2].toDouble()
                        val z = zeroBuf[i * 2].toDouble()
                        sqDry += d * d
                        sqZero += z * z
                        n++
                    }
                }
                pos += chunk
            }
            val dry = kotlin.math.sqrt(sqDry / n).toFloat()
            val atZero = kotlin.math.sqrt(sqZero / n).toFloat()
            assertTrue("Sub Volume=0dB must be completely OFF at ${f}Hz ($atZero vs $dry)", abs(atZero - dry) < dry * 0.002f)
        }

        // Sub 32 Hz, 42 Hz, and 52 Hz must genuinely boost their respective sub frequencies when Volume > 0
        val sub32Off = measureRmsAtFreq(32.0, base, amplitude = 0.05).first
        val sub32Boost = measureRmsAtFreq(
            32.0,
            base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 12f, gain42HzDb = 0f, gain52HzDb = 0f)),
            amplitude = 0.05,
        ).first
        val sub32High = measureRmsAtFreq(
            32.0,
            base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 20f, gain42HzDb = 0f, gain52HzDb = 0f)),
            amplitude = 0.05,
        ).first
        assertTrue("Sub 32Hz +12dB must strongly boost 32Hz ($sub32Boost vs $sub32Off)", sub32Boost > sub32Off * 4.0f)
        assertTrue("Sub 32Hz +20dB must boost 32Hz above +12dB ($sub32High vs $sub32Boost)", sub32High > sub32Boost * 1.4f)

        val sub42Off = measureRmsAtFreq(42.0, base, amplitude = 0.05).first
        val sub42Boost = measureRmsAtFreq(
            42.0,
            base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 0f, gain42HzDb = 12f, gain52HzDb = 0f)),
            amplitude = 0.05,
        ).first
        assertTrue("Sub 42Hz +12dB must strongly boost 42Hz cleanly ($sub42Boost vs $sub42Off)", sub42Boost > sub42Off * 4.0f)

        val sub52Off = measureRmsAtFreq(52.0, base, amplitude = 0.05).first
        val sub52Boost = measureRmsAtFreq(
            52.0,
            base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 12f)),
            amplitude = 0.05,
        ).first
        assertTrue("Sub 52Hz +12dB must strongly boost 52Hz cleanly ($sub52Boost vs $sub52Off)", sub52Boost > sub52Off * 2.5f)

        // Verify Sub is 100% independent of Equalizer (cutting EQ 42/64Hz by -20dB does NOT kill Sub output)
        val eqCutBands = MutableList(EqualizerState.BAND_COUNT) { 0f }.apply {
            this[0] = -20f
            this[1] = -20f
        }
        val subOnly = measureRmsAtFreq(
            42.0,
            base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 12f, gain32HzDb = 10f, gain42HzDb = 10f, gain52HzDb = 10f)),
            amplitude = 0.05,
        ).first
        val subWithEqCut = measureRmsAtFreq(
            42.0,
            base.copy(
                equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = eqCutBands),
                sub = com.example.audio.SubState(enabled = true, volumeDb = 12f, gain32HzDb = 10f, gain42HzDb = 10f, gain52HzDb = 10f),
            ),
            amplitude = 0.05,
        ).first
        assertTrue("Sub must remain strong even when EQ 42/64Hz are cut -20dB ($subWithEqCut vs $subOnly)", subWithEqCut > subOnly * 0.7f)

        // Verify Sub produces ZERO artificial 3rd-harmonic midrange buzz (156 Hz from pure 52 Hz input)
        val proc = PlayFiDspProcessor(48_000f)
        proc.applyConfig(
            base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 12f)),
        )
        val frames = 512
        val buf = FloatArray(frames * 2)
        var dftCos = 0.0
        var dftSin = 0.0
        var nSamples = 0
        for (block in 0 until 45) {
            for (i in 0 until frames) {
                val t = (block * frames + i).toDouble() / 48_000.0
                val s = (0.12 * sin(2.0 * PI * 52.0 * t)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, frames)
            if (block >= 25) {
                for (i in 0 until frames) {
                    val t = (block * frames + i).toDouble() / 48_000.0
                    val y = buf[i * 2].toDouble()
                    dftCos += y * kotlin.math.cos(2.0 * PI * 156.0 * t)
                    dftSin += y * sin(2.0 * PI * 156.0 * t)
                    nSamples++
                }
            }
        }
        val thirdHarmAmp = kotlin.math.sqrt(dftCos * dftCos + dftSin * dftSin) * 2.0 / nSamples
        assertTrue("Sub must NOT inject 156Hz midrange harmonic distortion (got $thirdHarmAmp)", thirdHarmAmp < 0.01)

        // Verify positive Sub range constants (0 to +20 dB and above)
        assertEquals(0f, com.example.audio.SubState.MIN_GAIN_DB, 0.001f)
        assertTrue(com.example.audio.SubState.MAX_GAIN_DB >= 20f)
        assertEquals(0f, com.example.audio.SubState.MIN_VOLUME_DB, 0.001f)
        assertTrue(com.example.audio.SubState.MAX_VOLUME_DB >= 20f)
    }

    @Test
    fun trebleShelfBoostsHighFrequenciesFromZeroToAbove20DbIndependently() {
        val base = flatBypassedConfig()
        assertEquals(0f, com.example.audio.TrebleState.MIN_DB, 0.001f)
        assertTrue("Treble MAX_DB must be above +20 dB", com.example.audio.TrebleState.MAX_DB > 20f)

        val highFlat = measureRmsAtFreq(12000.0, base, amplitude = 0.05).first
        val highZero = measureRmsAtFreq(12000.0, base.copy(treble = com.example.audio.TrebleState(enabled = true, gainDb = 0f)), amplitude = 0.05).first
        val highBoost10 = measureRmsAtFreq(12000.0, base.copy(treble = com.example.audio.TrebleState(enabled = true, gainDb = 10f)), amplitude = 0.05).first
        val highBoost20 = measureRmsAtFreq(12000.0, base.copy(treble = com.example.audio.TrebleState(enabled = true, gainDb = 20f)), amplitude = 0.05).first
        val lowFlat = measureRmsAtFreq(200.0, base, amplitude = 0.05).first
        val lowBoost20 = measureRmsAtFreq(200.0, base.copy(treble = com.example.audio.TrebleState(enabled = true, gainDb = 20f)), amplitude = 0.05).first

        assertTrue("Treble 0dB must match flat ($highZero vs $highFlat)", abs(highZero - highFlat) < highFlat * 0.02f)
        assertTrue("Treble +10dB must boost 12kHz strongly ($highBoost10 vs $highFlat)", highBoost10 > highFlat * 2.5f)
        assertTrue("Treble +20dB must boost 12kHz far above +10dB ($highBoost20 vs $highBoost10)", highBoost20 > highBoost10 * 2.0f)
        assertTrue("Treble must leave 200Hz unaffected ($lowBoost20 vs $lowFlat)", abs(lowBoost20 - lowFlat) < lowFlat * 0.06f)
    }

    @Test
    fun stereoModePreservesChannelSeparationAndResetClearsState() {
        val processor = PlayFiDspProcessor(48_000f)
        val base = flatBypassedConfig()
        processor.applyConfig(base.copy(channel = base.channel.copy(enabled = true, mode = ChannelMode.STEREO)))
        val frames = 512
        val buf = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val t = i.toDouble() / 48_000.0
            buf[i * 2] = (0.6 * sin(2.0 * PI * 440.0 * t)).toFloat()
            buf[i * 2 + 1] = 0f
        }
        processor.processBlock(buf, frames)
        val peakL = (0 until frames).maxOf { abs(buf[it * 2]) }
        val peakR = (0 until frames).maxOf { abs(buf[it * 2 + 1]) }
        assertTrue("Stereo must preserve left signal ($peakL)", peakL > 0.3f)
        assertTrue("Stereo must keep silent right channel isolated ($peakR)", peakR < 0.001f)

        // resetStates() clears filter memory immediately
        processor.applyConfig(
            base.copy(
                sub = com.example.audio.SubState(enabled = true, volumeDb = 18f, gain32HzDb = 18f, gain42HzDb = 18f, gain52HzDb = 18f),
            ),
        )
        buf[0] = 0.9f
        buf[1] = 0.9f
        processor.processBlock(buf, frames)
        processor.resetStates()
        buf.fill(0f)
        processor.processBlock(buf, frames)
        val residualEnergy = buf.sumOf { (it * it).toDouble() }
        assertTrue("resetStates() must clear filter tails cleanly ($residualEnergy)", residualEnergy < 1e-6)
    }

    @Test
    fun subStrictlyRejectsMidBassAndMidrangeAbove52HzAndHasZeroNotchAtFlat() {
        val base = flatBypassedConfig()
        val subFlat = base.copy(
            sub = com.example.audio.SubState(enabled = true, volumeDb = 0f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 0f),
        )
        // Exact LR24+LR8+AP4 all-pass flatness: ZERO hollow notch at any frequency when Sub is 0 dB
        for (freq in listOf(20.0, 27.0, 32.0, 42.0, 52.0, 60.0, 64.0, 80.0, 120.0, 1000.0)) {
            val dry = measureRmsAtFreq(freq, base).first
            val flat = measureRmsAtFreq(freq, subFlat).first
            val ratio = flat / dry
            val tol = if (freq < 28.0) 0.05f else 0.03f
            assertTrue(
                "Sub 0dB must have zero notch/boost at ${freq}Hz (ratio=$ratio)",
                ratio in (1f - tol)..(1f + tol),
            )
        }

        // Strict <= 52 Hz steady-state stopband rejection even at extreme Sub Volume +24 dB & Bands +24 dB
        val subMax = base.copy(
            sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 24f, gain42HzDb = 24f, gain52HzDb = 24f),
        )
        fun measureSettledRms(freqHz: Double, cfg: com.example.audio.AudioFxConfig, amp: Double): Float {
            val proc = PlayFiDspProcessor(48_000f)
            proc.applyConfig(cfg)
            val frames = 512
            val buf = FloatArray(frames * 2)
            var sumSq = 0.0
            var count = 0
            for (block in 0 until 100) {
                for (i in 0 until frames) {
                    val t = (block * frames + i).toDouble() / 48_000.0
                    val s = (amp * sin(2.0 * PI * freqHz * t)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
                if (block >= 60) {
                    for (i in 0 until frames) {
                        val y = buf[i * 2].toDouble()
                        sumSq += y * y
                        count++
                    }
                }
            }
            return kotlin.math.sqrt(sumSq / count).toFloat()
        }
        for ((freq, maxRatio) in listOf(
            64.0 to 1.10f,
            80.0 to 1.02f,
            100.0 to 1.01f,
            120.0 to 1.01f,
            250.0 to 1.01f,
            1000.0 to 1.005f,
        )) {
            val dry = measureSettledRms(freq, base, amp = 0.06)
            val boosted = measureSettledRms(freq, subMax, amp = 0.06)
            val ratio = boosted / dry
            assertTrue(
                "Sub +24dB must reject ${freq}Hz mid-bass/midrange (ratio=$ratio, limit=$maxRatio)",
                ratio <= maxRatio && ratio >= 1f / maxRatio,
            )
        }
    }

    @Test
    fun loudSubProducesSmoothControlledBassWithoutHarmonicBuzz() {
        val base = flatBypassedConfig()
        for (gainDb in listOf(12f, 24f)) {
            val proc = PlayFiDspProcessor(48_000f)
            proc.applyConfig(
                base.copy(
                    sub = com.example.audio.SubState(
                        enabled = true,
                        volumeDb = 24f,
                        gain32HzDb = gainDb,
                        gain42HzDb = gainDb,
                        gain52HzDb = gainDb,
                    ),
                ),
            )
            val frames = 512
            val buf = FloatArray(frames * 2)
            var cos3 = 0.0; var sin3 = 0.0
            var cos5 = 0.0; var sin5 = 0.0
            var n = 0
            for (block in 0 until 60) {
                for (i in 0 until frames) {
                    val t = (block * frames + i).toDouble() / 48_000.0
                    val s = (0.6 * sin(2.0 * PI * 50.0 * t)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
                if (block >= 35) {
                    for (i in 0 until frames) {
                        val t = (block * frames + i).toDouble() / 48_000.0
                        val y = buf[i * 2].toDouble()
                        cos3 += y * kotlin.math.cos(2.0 * PI * 150.0 * t)
                        sin3 += y * sin(2.0 * PI * 150.0 * t)
                        cos5 += y * kotlin.math.cos(2.0 * PI * 250.0 * t)
                        sin5 += y * sin(2.0 * PI * 250.0 * t)
                        n++
                    }
                }
            }
            val h3 = kotlin.math.sqrt(cos3 * cos3 + sin3 * sin3) * 2.0 / n
            val h5 = kotlin.math.sqrt(cos5 * cos5 + sin5 * sin5) * 2.0 / n
            assertTrue("Loud Sub +${gainDb}dB must not buzz at 150Hz (h3=$h3)", h3 < 0.02)
            assertTrue("Loud Sub +${gainDb}dB must not buzz at 250Hz (h5=$h5)", h5 < 0.015)
        }
    }

    @Test
    fun equalizerAndSubAreStrictlyIndependent() {
        val base = flatBypassedConfig()
        val eqConfig = EqualizerState(
            enabled = true,
            gainDb = 0f,
            bandsDb = MutableList(EqualizerState.BAND_COUNT) { 0f }.apply {
                this[0] = 10f // 42 Hz
                this[5] = 8f  // 1000 Hz
            },
        )
        // EQ output at 42 Hz and 1000 Hz is unchanged when Sub is ON at 0 dB (and 1000 Hz unchanged even at Sub +24 dB)
        val eqOnly42 = measureRmsAtFreq(42.0, base.copy(equalizer = eqConfig)).first
        val eqWithSubFlat42 = measureRmsAtFreq(
            42.0,
            base.copy(
                equalizer = eqConfig,
                sub = com.example.audio.SubState(enabled = true, volumeDb = 0f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 0f),
            ),
        ).first
        assertTrue("Sub 0dB must not alter EQ 42Hz ($eqWithSubFlat42 vs $eqOnly42)", abs(eqWithSubFlat42 - eqOnly42) < eqOnly42 * 0.03f)

        fun measureSettled1k(cfg: com.example.audio.AudioFxConfig): Float {
            val proc = PlayFiDspProcessor(48_000f)
            proc.applyConfig(cfg)
            val frames = 512
            val buf = FloatArray(frames * 2)
            var sumSq = 0.0
            var count = 0
            for (block in 0 until 120) {
                for (i in 0 until frames) {
                    val t = (block * frames + i).toDouble() / 48_000.0
                    val s = (0.20 * sin(2.0 * PI * 1000.0 * t)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
                if (block >= 80) {
                    for (i in 0 until frames) {
                        val y = buf[i * 2].toDouble()
                        sumSq += y * y
                        count++
                    }
                }
            }
            return kotlin.math.sqrt(sumSq / count).toFloat()
        }
        val eqOnly1k = measureSettled1k(base.copy(equalizer = eqConfig))
        val eqWithSubMax1k = measureSettled1k(
            base.copy(
                equalizer = eqConfig,
                sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 24f, gain42HzDb = 24f, gain52HzDb = 24f),
            ),
        )
        assertTrue("Sub +24dB must not alter EQ 1kHz ($eqWithSubMax1k vs $eqOnly1k)", abs(eqWithSubMax1k - eqOnly1k) < eqOnly1k * 0.01f)
    }

    @Test
    fun masterBypassIsBitCleanTransparent() {
        val processor = PlayFiDspProcessor(48_000f)
        val bypassCfg = flatBypassedConfig().copy(masterEnabled = false)
        processor.applyConfig(bypassCfg)
        val frames = 512
        val buf = FloatArray(frames * 2)
        val expected = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val s = (0.95 * sin(2.0 * PI * 440.0 * i / 48_000.0)).toFloat()
            buf[i * 2] = s; buf[i * 2 + 1] = -s
            expected[i * 2] = s; expected[i * 2 + 1] = -s
        }
        processor.processBlock(buf, frames)
        var maxErr = 0f
        for (i in buf.indices) {
            maxErr = maxOf(maxErr, abs(buf[i] - expected[i]))
        }
        assertTrue("Master bypass must be bit-clean transparent (maxErr=$maxErr)", maxErr < 1e-6f)
    }

    @Test
    fun liveEqSweepAndMonoSubToggleProduceZeroClickSpikes() {
        val base = flatBypassedConfig()
        val frames = 512

        // 1. Live EQ 42 Hz / 64 Hz sweep (-20 -> 0 -> +20 dB)
        val eqProc = PlayFiDspProcessor(48_000f)
        val eqBuf = FloatArray(frames * 2)
        var prevL = 0f
        var maxStepEq = 0f
        for (block in 0 until 45) {
            val db = when {
                block < 15 -> -20f
                block < 30 -> 0f
                else -> 20f
            }
            val bands = MutableList(EqualizerState.BAND_COUNT) { 0f }.apply {
                this[0] = db
                this[1] = db
            }
            eqProc.applyConfig(base.copy(equalizer = EqualizerState(enabled = true, gainDb = 0f, bandsDb = bands)))
            for (i in 0 until frames) {
                val t = (block * frames + i).toDouble() / 48_000.0
                val s = (0.3 * sin(2.0 * PI * 50.0 * t)).toFloat()
                eqBuf[i * 2] = s; eqBuf[i * 2 + 1] = s
            }
            eqProc.processBlock(eqBuf, frames)
            if (block > 1) {
                for (i in 0 until frames) {
                    val l = eqBuf[i * 2]
                    maxStepEq = maxOf(maxStepEq, abs(l - prevL))
                    prevL = l
                }
            } else {
                prevL = eqBuf[(frames - 1) * 2]
            }
        }
        assertTrue("Live EQ sweep must be smooth with zero click spikes (maxStep=$maxStepEq)", maxStepEq < 0.08f)

        // 2. Live Mono Sub toggle on stereo low-end audio
        val subProc = PlayFiDspProcessor(48_000f)
        val subBuf = FloatArray(frames * 2)
        var prevSubL = 0f
        var maxStepSub = 0f
        for (block in 0 until 50) {
            val monoSub = block >= 20
            subProc.applyConfig(
                base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 12f, monoSubEnabled = monoSub)),
            )
            for (i in 0 until frames) {
                val t = (block * frames + i).toDouble() / 48_000.0
                subBuf[i * 2] = (0.35 * sin(2.0 * PI * 42.0 * t)).toFloat()
                subBuf[i * 2 + 1] = (0.15 * sin(2.0 * PI * 42.0 * t)).toFloat()
            }
            subProc.processBlock(subBuf, frames)
            if (block >= 15) {
                for (i in 0 until frames) {
                    val l = subBuf[i * 2]
                    maxStepSub = maxOf(maxStepSub, abs(l - prevSubL))
                    prevSubL = l
                }
            } else {
                prevSubL = subBuf[(frames - 1) * 2]
            }
        }
        assertTrue("Live Mono Sub toggle must be click-free (maxStep=$maxStepSub)", maxStepSub < 0.08f)
    }

    @Test
    fun combinedAllModulesRunCleanlyAndFastInRealTime() {
        val processor = PlayFiDspProcessor(48_000f)
        val base = flatBypassedConfig()
        processor.applyConfig(
            base.copy(
                equalizer = EqualizerState(
                    enabled = true,
                    gainDb = 3f,
                    bandsDb = listOf(4f, 3f, 2f, 0f, -1f, 0f, 1f, 2f, 3f, 2f),
                ),
                sub = com.example.audio.SubState(enabled = true, volumeDb = 12f, gain32HzDb = 10f, gain42HzDb = 9f, gain52HzDb = 8f, monoSubEnabled = true),
                treble = com.example.audio.TrebleState(enabled = true, gainDb = 8f),
            ),
        )
        val frames = 512
        val blocks = 188 // ~2.0 seconds of 48 kHz stereo audio
        val buf = FloatArray(frames * 2)
        val startNs = System.nanoTime()
        for (block in 0 until blocks) {
            for (i in 0 until frames) {
                val t = (block * frames + i).toDouble() / 48_000.0
                val s = (
                    0.22 * sin(2.0 * PI * 40.0 * t) +
                        0.18 * sin(2.0 * PI * 180.0 * t) +
                        0.16 * sin(2.0 * PI * 880.0 * t) +
                        0.10 * sin(2.0 * PI * 6000.0 * t)
                    ).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s * 0.95f
            }
            processor.processBlock(buf, frames)
            for (v in buf) {
                assertTrue("Combined output must be finite", v.isFinite())
                assertTrue("Combined output must not clip ($v)", abs(v) <= 1.0f)
            }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("2s of combined 48kHz DSP must run well faster than real-time (took ${elapsedMs}ms)", elapsedMs < 1500L)
    }

    @Test
    fun subwoofer32To52HzOnlyZeroMidLeakageZeroPluckingOrJerking() {
        val base = flatBypassedConfig()
        val sub32 = base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 12f, gain42HzDb = 0f, gain52HzDb = 0f))
        val sub42 = base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 0f, gain42HzDb = 12f, gain52HzDb = 0f))
        val sub52 = base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 12f))
        val subVol = base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 20f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 0f))
        val subMax = base.copy(sub = com.example.audio.SubState(enabled = true, volumeDb = 24f, gain32HzDb = 24f, gain42HzDb = 24f, gain52HzDb = 24f))

        println("=== SUBWOOFER SWEEP (32 / 42 / 52 Hz ONLY, dB vs dry) ===")
        fun dbRatio(a: Float, b: Float) = 20.0 * kotlin.math.log10((a / b.coerceAtLeast(1e-9f)).toDouble().coerceAtLeast(1e-9))
        for (f in listOf(20.0, 32.0, 42.0, 52.0, 60.0, 64.0, 80.0, 100.0, 120.0, 160.0, 250.0, 500.0, 1000.0)) {
            val dry = measureRmsAtFreq(f, base, amplitude = 0.06).first
            val d32 = dbRatio(measureRmsAtFreq(f, sub32, amplitude = 0.06).first, dry)
            val d42 = dbRatio(measureRmsAtFreq(f, sub42, amplitude = 0.06).first, dry)
            val d52 = dbRatio(measureRmsAtFreq(f, sub52, amplitude = 0.06).first, dry)
            val dVol = dbRatio(measureRmsAtFreq(f, subVol, amplitude = 0.06).first, dry)
            val dMax = dbRatio(measureRmsAtFreq(f, subMax, amplitude = 0.06).first, dry)
            println(String.format("Sub %6.0f Hz | 32+12: %+6.2f | 42+12: %+6.2f | 52+12: %+6.2f | Vol+20: %+6.2f | All+24: %+6.2f dB", f, d32, d42, d52, dVol, dMax))
        }

        // Realistic smooth kick-drum bursts (6 ms attack, 160 ms decay) at +24 dB Sub — zero plucking/jerking/overshoot
        val proc = PlayFiDspProcessor(48_000f)
        proc.applyConfig(subMax)
        val frames = 512
        val buf = FloatArray(frames * 2)
        var prev = 0f
        var maxStep = 0f
        var maxPeak = 0f
        var sampleCounter = 0
        for (block in 0 until 60) {
            for (i in 0 until frames) {
                val n = sampleCounter++
                val cyclePos = n % 16_000
                val env = if (cyclePos < 288) {
                    0.55 * (0.5 - 0.5 * kotlin.math.cos(PI * cyclePos / 288.0))
                } else {
                    0.55 * kotlin.math.exp(-(cyclePos - 288).toDouble() / 7_680.0)
                }
                val t = n.toDouble() / 48_000.0
                val s = (env * sin(2.0 * PI * 45.0 * t)).toFloat()
                buf[i * 2] = s; buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, frames)
            for (i in 0 until frames) {
                val l = buf[i * 2]
                assertTrue("Sub burst must stay finite", l.isFinite())
                maxPeak = maxOf(maxPeak, abs(l))
                maxStep = maxOf(maxStep, abs(l - prev))
                prev = l
            }
        }
        println(String.format("Sub kick-burst (+24dB): maxPeak=%.4f, maxStep=%.4f", maxPeak, maxStep))
        assertTrue("Sub burst must not clip ($maxPeak)", maxPeak <= 1.0f)
        assertTrue("Sub burst must have zero plucking/jerking step spikes ($maxStep)", maxStep < 0.04f)
    }

    @Test
    fun equalizerAllTenBandsCleanZeroCracklingZeroClipping() {
        val base = flatBypassedConfig()
        val frames = 512
        println("=== EQUALIZER ALL 10 BANDS ===")
        for (b in 0 until EqualizerState.BAND_COUNT) {
            val f = EqualizerState.BAND_FREQUENCIES_HZ[b].toDouble()
            val dry = measureRmsAtFreq(f, base, amplitude = 0.25).first
            val bandsMax = MutableList(EqualizerState.BAND_COUNT) { 0f }.apply { this[b] = 20f }
            val bandsMin = MutableList(EqualizerState.BAND_COUNT) { 0f }.apply { this[b] = -20f }
            val up = measureRmsAtFreq(f, base.copy(equalizer = EqualizerState(true, 0f, bandsMax)), amplitude = 0.25).first
            val dn = measureRmsAtFreq(f, base.copy(equalizer = EqualizerState(true, 0f, bandsMin)), amplitude = 0.25).first
            val upDb = 20.0 * kotlin.math.log10((up / dry).toDouble())
            val dnDb = 20.0 * kotlin.math.log10((dn / dry).toDouble())

            // Rapid -20 -> +20 -> -20 dB live sweep check on each band
            val proc = PlayFiDspProcessor(48_000f)
            val buf = FloatArray(frames * 2)
            var prev = 0f
            var maxStep = 0f
            val expectedStep = (0.35 * 2.0 * PI * f / 48_000.0).toFloat()
            for (blk in 0 until 45) {
                val g = when {
                    blk < 15 -> -20f
                    blk < 30 -> 20f
                    else -> -20f
                }
                val liveBands = MutableList(EqualizerState.BAND_COUNT) { 0f }.apply { this[b] = g }
                proc.applyConfig(base.copy(equalizer = EqualizerState(true, 0f, liveBands)))
                for (i in 0 until frames) {
                    val t = (blk * frames + i).toDouble() / 48_000.0
                    val s = (0.35 * sin(2.0 * PI * f * t)).toFloat()
                    buf[i * 2] = s; buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
                if (blk > 0) {
                    for (i in 0 until frames) {
                        val l = buf[i * 2]
                        assertTrue("EQ band $b output must be finite", l.isFinite())
                        assertTrue("EQ band $b must not clip ($l)", abs(l) <= 1.0f)
                        val d = abs(l - prev)
                        if (d > maxStep) maxStep = d
                        prev = l
                    }
                } else {
                    prev = buf[(frames - 1) * 2]
                }
            }
            println(String.format("EQ band %2d (%7.0f Hz) | +20dB: %+6.2f dB | -20dB: %+6.2f dB | maxStep=%.4f (ref=%.4f)", b, f, upDb, dnDb, maxStep, expectedStep))
            assertTrue("EQ band $b boost must exceed +6dB (got $upDb)", upDb > 6.0)
            assertTrue("EQ band $b cut must be below -6dB (got $dnDb)", dnDb < -6.0)
            assertTrue("EQ band $b live sweep must not click/spike (maxStep=$maxStep)", maxStep < maxOf(0.08f, expectedStep * 3.8f))
        }
    }

    @Test
    fun trebleIndependentGainLadderAndLiveSweepClean() {
        val base = flatBypassedConfig()
        println("=== TREBLE GAIN LADDER (0..+24 dB) ===")
        for (gainDb in listOf(0f, 6f, 12f, 20f, 24f)) {
            val cfg = base.copy(treble = com.example.audio.TrebleState(enabled = true, gainDb = gainDb))
            val d200 = 20.0 * kotlin.math.log10((measureRmsAtFreq(200.0, cfg, 0.05).first / measureRmsAtFreq(200.0, base, 0.05).first).toDouble())
            val d1k = 20.0 * kotlin.math.log10((measureRmsAtFreq(1000.0, cfg, 0.05).first / measureRmsAtFreq(1000.0, base, 0.05).first).toDouble())
            val d5k = 20.0 * kotlin.math.log10((measureRmsAtFreq(5500.0, cfg, 0.05).first / measureRmsAtFreq(5500.0, base, 0.05).first).toDouble())
            val d12k = 20.0 * kotlin.math.log10((measureRmsAtFreq(12000.0, cfg, 0.05).first / measureRmsAtFreq(12000.0, base, 0.05).first).toDouble())
            println(String.format("Treble +%4.0f dB | 200Hz: %+5.2f | 1kHz: %+5.2f | 5.5kHz: %+5.2f | 12kHz: %+5.2f dB", gainDb, d200, d1k, d5k, d12k))
            assertTrue("Treble +${gainDb}dB must keep 200Hz clean ($d200 dB)", abs(d200) < 0.6)
            if (gainDb >= 12f) assertTrue("Treble +${gainDb}dB must strongly boost 12kHz ($d12k dB)", d12k > gainDb * 0.7)
        }
    }

    @Test
    fun combinedDspAcrossGainLevelsAndMultipleTrackProfiles() {
        val base = flatBypassedConfig()
        val frames = 512
        val blocks = 94 // 1.0 s per combo

        data class TrackProfile(val name: String, val sample: (Int) -> Pair<Float, Float>)
        val tracks = listOf(
            TrackProfile("Electronic Bass") { n ->
                val t = n / 48_000.0
                val kick = kotlin.math.exp(-((n % 24_000).toDouble() / 4_000.0))
                val s = (0.30 * kick * sin(2.0 * PI * 42.0 * t) + 0.16 * sin(2.0 * PI * 58.0 * t) + 0.14 * sin(2.0 * PI * 220.0 * t) + 0.08 * sin(2.0 * PI * 8000.0 * t)).toFloat()
                s to (s * 0.96f)
            },
            TrackProfile("Acoustic Vocal") { n ->
                val t = n / 48_000.0
                val l = (0.16 * sin(2.0 * PI * 180.0 * t) + 0.18 * sin(2.0 * PI * 440.0 * t) + 0.14 * sin(2.0 * PI * 880.0 * t) + 0.08 * sin(2.0 * PI * 3200.0 * t)).toFloat()
                val r = (0.16 * sin(2.0 * PI * 180.0 * t) + 0.17 * sin(2.0 * PI * 442.0 * t) + 0.14 * sin(2.0 * PI * 882.0 * t) + 0.08 * sin(2.0 * PI * 3600.0 * t)).toFloat()
                l to r
            },
            TrackProfile("Dynamic Orchestral") { n ->
                val t = n / 48_000.0
                val swell = 0.25 + 0.75 * (0.5 - 0.5 * kotlin.math.cos(2.0 * PI * n / 48_000.0))
                val s = (swell * (0.18 * sin(2.0 * PI * 65.4 * t) + 0.15 * sin(2.0 * PI * 261.6 * t) + 0.14 * sin(2.0 * PI * 523.3 * t) + 0.10 * sin(2.0 * PI * 4200.0 * t))).toFloat()
                s to (s * 0.94f)
            },
        )

        val tiers = listOf(
            "Moderate" to base.copy(
                equalizer = EqualizerState(true, 0f, listOf(2f, 2f, 1f, 0f, -1f, 0f, 1f, 2f, 2f, 1f)),
                sub = com.example.audio.SubState(true, 8f, 6f, 4f),
                treble = com.example.audio.TrebleState(true, 4f),
            ),
            "Heavy" to base.copy(
                equalizer = EqualizerState(true, 6f, listOf(8f, 6f, 4f, 0f, -2f, 1f, 3f, 5f, 7f, 6f)),
                sub = com.example.audio.SubState(true, 14f, 14f, 12f, monoSubEnabled = true),
                treble = com.example.audio.TrebleState(true, 14f),
            ),
            "Extreme" to base.copy(
                equalizer = EqualizerState(true, 18f, List(EqualizerState.BAND_COUNT) { 18f }),
                sub = com.example.audio.SubState(true, 24f, 24f, 24f, monoSubEnabled = true),
                treble = com.example.audio.TrebleState(true, 24f),
            ),
        )

        println("=== COMBINED DSP: 3 TRACKS x 3 GAIN TIERS ===")
        for (track in tracks) {
            for ((tierName, cfg) in tiers) {
                val proc = PlayFiDspProcessor(48_000f)
                proc.applyConfig(cfg)
                val buf = FloatArray(frames * 2)
                var peak = 0f
                var dc = 0.0
                var count = 0
                var sampleIdx = 0
                for (b in 0 until blocks) {
                    for (i in 0 until frames) {
                        val (l, r) = track.sample(sampleIdx++)
                        buf[i * 2] = l; buf[i * 2 + 1] = r
                    }
                    proc.processBlock(buf, frames)
                    for (v in buf) {
                        assertTrue("${track.name}/$tierName non-finite", v.isFinite())
                        peak = maxOf(peak, abs(v))
                        dc += v
                        count++
                    }
                }
                val dcAvg = abs(dc / count)
                println(String.format("Track %-19s | %-8s | peak=%.4f | |DC|=%.6f", track.name, tierName, peak, dcAvg))
                assertTrue("${track.name}/$tierName clipped ($peak)", peak <= 1.0f)
                assertTrue("${track.name}/$tierName DC drift ($dcAvg)", dcAvg < 0.01)
            }
        }
    }

    @Test
    fun dspCpuHeadroomAndLatencyAudit() {
        val base = flatBypassedConfig()
        val configs = listOf(
            "Bypass" to base.copy(masterEnabled = false),
            "EQ only" to base.copy(equalizer = EqualizerState(true, 3f, listOf(4f, 3f, 2f, 1f, 0f, 1f, 2f, 3f, 4f, 3f))),
            "Sub only" to base.copy(sub = com.example.audio.SubState(true, 12f, 12f, 10f)),
            "Treble only" to base.copy(treble = com.example.audio.TrebleState(true, 12f)),
            "All combined" to base.copy(
                equalizer = EqualizerState(true, 3f, listOf(4f, 3f, 2f, 1f, 0f, 1f, 2f, 3f, 4f, 3f)),
                sub = com.example.audio.SubState(true, 12f, 12f, 10f, monoSubEnabled = true),
                treble = com.example.audio.TrebleState(true, 12f),
            ),
        )
        val frames = 512
        val blocks = 188 // ~2.0 seconds of 48 kHz audio (10.67 ms per block)
        val buf = FloatArray(frames * 2)
        println("=== DSP REAL-TIME CPU BENCHMARK (2.0s @ 48kHz, 512-frame = 10.67ms/block) ===")
        for ((name, cfg) in configs) {
            val proc = PlayFiDspProcessor(48_000f)
            proc.applyConfig(cfg)
            // Warmup JIT
            for (w in 0 until 20) {
                for (i in 0 until frames) {
                    val s = (0.25 * sin(2.0 * PI * 440.0 * i / 48_000.0)).toFloat()
                    buf[i * 2] = s; buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
            }
            val start = System.nanoTime()
            for (b in 0 until blocks) {
                for (i in 0 until frames) {
                    val t = (b * frames + i).toDouble() / 48_000.0
                    val s = (0.22 * sin(2.0 * PI * 50.0 * t) + 0.18 * sin(2.0 * PI * 880.0 * t)).toFloat()
                    buf[i * 2] = s; buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, frames)
            }
            val ms = (System.nanoTime() - start) / 1_000_000.0
            val perBlockMs = ms / blocks
            val cpuPct = (ms / 2005.33) * 100.0
            println(String.format("%-16s | total=%6.2f ms / 2005 ms | %5.3f ms/block | %5.2f%% of 1 core", name, ms, perBlockMs, cpuPct))
            assertTrue("$name must stay far below real-time ($cpuPct%)", cpuPct < 50.0)
        }
    }

    private companion object {
        val EqualizerState.Companion.ENABLED_FLAT: EqualizerState
            get() = EqualizerState(enabled = true, gainDb = 0f, bandsDb = List(EqualizerState.BAND_COUNT) { 0f })
    }
}
