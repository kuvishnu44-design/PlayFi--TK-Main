package com.example

import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.BuiltInPresets
import com.example.audio.EqualizerState
import com.example.audio.PlayFiDspProcessor
import com.example.audio.PlayFiSmoothReverbProcessor
import com.example.audio.ReverbState
import com.example.audio.SubState
import com.example.audio.TrebleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Regression test verifying that boosting EQ & Sub (with or without Reverb) does NOT cause
 * ~1-second volume pumping ("down & up every second") while keeping EQ/Sub frequencies unchanged
 * and ensuring limiters recover smoothly back to 1.0x unity after loud passages.
 */
class AudioVolumePumpingRegressionTest {
    private val sr = 48_000
    private val block = 1024

    private fun db(v: Double) = 20.0 * log10(v.coerceAtLeast(1e-9))

    private fun dftMag(buf: DoubleArray, freq: Double): Double {
        var c = 0.0
        var s = 0.0
        val w = 2.0 * PI * freq / sr
        for (i in buf.indices) {
            c += buf[i] * cos(w * i)
            s += buf[i] * sin(w * i)
        }
        return 2.0 * sqrt(c * c + s * s) / buf.size
    }

    private fun getFloatField(obj: Any, name: String): Float {
        val f = obj.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.getFloat(obj)
    }

    private fun getObjField(obj: Any, name: String): Any {
        val f = obj.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(obj)!!
    }

    @Test
    fun eqAndSubFrequenciesRemainUnchanged() {
        assertEquals(
            listOf(42f, 64f, 128f, 256f, 512f, 1000f, 2000f, 4000f, 8000f, 16000f),
            EqualizerState.BAND_FREQUENCIES_HZ.toList(),
        )
        assertEquals(0f, SubState.MIN_VOLUME_DB, 0.001f)
        assertEquals(24f, SubState.MAX_VOLUME_DB, 0.001f)
        assertEquals(0f, SubState.MIN_GAIN_DB, 0.001f)
        assertEquals(24f, SubState.MAX_GAIN_DB, 0.001f)
    }

    @Test
    fun boostedEqAndSubOnOneSecondBeatsDoNotPumpDownAndUpEverySecond() {
        val totalSec = 10
        val totalFrames = sr * totalSec
        val signal = FloatArray(totalFrames * 2)
        for (i in 0 until totalFrames) {
            val t = i.toDouble() / sr
            val beat = t % 1.0
            val kick = if (beat < 0.25) 0.65 * sin(2.0 * PI * 42.0 * t) * exp(-beat * 7.0) else 0.0
            val mid = 0.22 * sin(2.0 * PI * 1000.0 * t)
            val s = (kick + mid).coerceIn(-0.98, 0.98).toFloat()
            signal[i * 2] = s
            signal[i * 2 + 1] = s
        }

        val configs = listOf(
            "EQ(+4, 42/64+10) NoRev" to BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
                equalizer = EqualizerState(true, 4f, listOf(10f, 10f, 6f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
                reverb = ReverbState(enabled = false),
                sub = SubState(enabled = false),
                treble = TrebleState(enabled = false),
            ),
            "EQ(+4, 42/64+10) Sub16/18 +Rev" to BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
                equalizer = EqualizerState(true, 4f, listOf(10f, 10f, 6f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
                reverb = ReverbState(enabled = true, volumePercent = 35f, distancePercent = 50f, spreadPercent = 80f),
                sub = SubState(true, 16f, 16f, 18f, 16f, true),
                treble = TrebleState(enabled = false),
            ),
            "Standard+Sub" to BuiltInPresets.standardSubPreset.let { p ->
                BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
                    equalizer = EqualizerState(true, p.gainDb, p.bandsDb),
                    reverb = p.reverb!!, sub = p.sub!!, treble = p.treble!!,
                )
            },
        )

        val buf = FloatArray(block * 2)
        val win = DoubleArray(block)
        val settleBlocks = (3.0 * sr / block).toInt()
        val totalBlocks = totalFrames / block

        for ((label, cfg) in configs) {
            val proc = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(cfg) }
            val lowLim = getObjField(proc, "lowBandLimiter")
            val masterLim = getObjField(proc, "masterLimiter")

            var minLow = 1f
            var maxLow = 0f
            var minMas = 1f
            var maxMas = 0f
            var minMid = Double.MAX_VALUE
            var maxMid = 0.0
            var maxPk = 0f

            for (b in 0 until totalBlocks) {
                System.arraycopy(signal, b * block * 2, buf, 0, block * 2)
                proc.processBlock(buf, block)
                if (b >= settleBlocks) {
                    val lg = getFloatField(lowLim, "heldGain")
                    val mg = getFloatField(masterLim, "heldGain")
                    minLow = min(minLow, lg)
                    maxLow = max(maxLow, lg)
                    minMas = min(minMas, mg)
                    maxMas = max(maxMas, mg)
                    for (i in 0 until block) {
                        val v = buf[i * 2]
                        assertTrue("$label emitted non-finite sample", v.isFinite())
                        maxPk = max(maxPk, abs(v))
                        win[i] = v.toDouble()
                    }
                    if (!cfg.reverb.enabled) {
                        val mid = dftMag(win, 1000.0)
                        minMid = min(minMid, mid)
                        maxMid = max(maxMid, mid)
                    }
                }
            }

            val lowSwingDb = db((maxLow / minLow.coerceAtLeast(1e-4f)).toDouble())
            val masSwingDb = db((maxMas / minMas.coerceAtLeast(1e-4f)).toDouble())
            assertTrue("$label clipped (peak=$maxPk)", maxPk <= 1.0f)
            assertTrue("$label lowBandLimiter pumped excessively (${lowSwingDb} dB)", lowSwingDb < 4.5)
            assertTrue("$label masterLimiter pumped excessively (${masSwingDb} dB)", masSwingDb < 3.5)
            if (!cfg.reverb.enabled) {
                val midSwingDb = db(maxMid / minMid.coerceAtLeast(1e-9))
                assertTrue("$label 1kHz midrange pumped excessively (${midSwingDb} dB)", midSwingDb < 2.5)
            }
        }
    }

    @Test
    fun limitersRecoverSmoothlyToUnityAfterHeavyBoostOrLoudBurst() {
        val heavy = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
            equalizer = EqualizerState(true, 6f, listOf(15f, 12f, 6f, 2f, 0f, 0f, 0f, 0f, 0f, 0f)),
            reverb = ReverbState(enabled = false),
            sub = SubState(true, 20f, 20f, 20f, 20f, true),
            treble = TrebleState(enabled = false),
        )
        val flat: AudioFxConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO)
        val proc = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(heavy) }
        val lowLim = getObjField(proc, "lowBandLimiter")
        val masterLim = getObjField(proc, "masterLimiter")
        val buf = FloatArray(block * 2)

        for (b in 0 until 40) {
            for (i in 0 until block) {
                val n = b * block + i
                val s = (0.50 * sin(2.0 * PI * 42.0 * n / sr) + 0.30 * sin(2.0 * PI * 1000.0 * n / sr)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, block)
        }
        val engagedLow = getFloatField(lowLim, "heldGain")
        val engagedMas = getFloatField(masterLim, "heldGain")
        assertTrue("Expected lowBandLimiter engaged under heavy boost ($engagedLow)", engagedLow < 0.3f)
        assertTrue("Expected masterLimiter engaged under heavy boost ($engagedMas)", engagedMas < 0.9f)

        proc.applyConfig(flat)
        for (b in 0 until 260) {
            for (i in 0 until block) {
                val n = b * block + i
                val s = (0.20 * sin(2.0 * PI * 42.0 * n / sr) + 0.20 * sin(2.0 * PI * 1000.0 * n / sr)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            proc.processBlock(buf, block)
        }
        val recoveredLow = getFloatField(lowLim, "heldGain")
        val recoveredMas = getFloatField(masterLim, "heldGain")
        val lowGainRiseDb = db((recoveredLow / engagedLow.coerceAtLeast(1e-4f)).toDouble())
        assertTrue("lowBandLimiter must recover smoothly after returning to Flat (+$lowGainRiseDb dB, $engagedLow -> $recoveredLow)", lowGainRiseDb > 10.0)
        assertTrue("masterLimiter must recover smoothly after returning to Flat ($recoveredMas)", recoveredMas > 0.95f)
    }

    @Test
    fun standaloneReverbOutputNeverClipsAndUsesNoDuckingGainPumper() {
        val rev = PlayFiSmoothReverbProcessor(sr.toFloat())
        rev.applyState(ReverbState(enabled = true, volumePercent = 50f, distancePercent = 50f, spreadPercent = 80f))
        val buf = FloatArray(block * 2)
        var peak = 0f
        for (b in 0 until 60) {
            for (i in 0 until block) {
                val n = b * block + i
                val s = (0.98 * sin(2.0 * PI * 440.0 * n / sr)).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
            }
            rev.processBlock(buf, block)
            for (v in buf) {
                assertTrue(v.isFinite())
                peak = max(peak, abs(v))
            }
        }
        assertTrue("Standalone reverb must never clip hot input (peak=$peak)", peak <= 1.0f)
    }
}
