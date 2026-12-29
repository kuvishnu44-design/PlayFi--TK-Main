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
            "BoostedEQ+Sub" to BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
                equalizer = EqualizerState(true, -6f, listOf(8f, 6f, 2f, 0f, -1f, 0f, 1f, 3f, 5f, 4f)),
                reverb = ReverbState(enabled = false),
                sub = SubState(true, 12f, 10f, 12f, 8f, true),
                treble = TrebleState(enabled = true, gainDb = 3f),
            ),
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
        val subLim = getObjField(proc, "subBoostLimiter")
        val subTracker = getObjField(subLim, "tracker")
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
        val engagedSub = getFloatField(subTracker, "heldGain")
        val engagedLow = getFloatField(lowLim, "heldGain")
        val engagedMas = getFloatField(masterLim, "heldGain")
        assertTrue("Expected subBoostLimiter engaged under heavy Sub boost ($engagedSub)", engagedSub < 0.35f)
        assertTrue("lowBandLimiter must remain uncrushed by isolated Sub boost ($engagedLow)", engagedLow > 0.7f)
        assertTrue("masterLimiter must remain near unity under heavy Sub boost ($engagedMas)", engagedMas > 0.9f)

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
        val recoveredSub = getFloatField(subTracker, "heldGain")
        val recoveredLow = getFloatField(lowLim, "heldGain")
        val recoveredMas = getFloatField(masterLim, "heldGain")
        val subGainRiseDb = db((recoveredSub / engagedSub.coerceAtLeast(1e-4f)).toDouble())
        assertTrue("subBoostLimiter must recover smoothly after returning to Flat (+$subGainRiseDb dB, $engagedSub -> $recoveredSub)", subGainRiseDb > 10.0)
        assertTrue("lowBandLimiter must recover smoothly after returning to Flat ($recoveredLow)", recoveredLow > 0.95f)
        assertTrue("masterLimiter must recover smoothly after returning to Flat ($recoveredMas)", recoveredMas > 0.95f)
    }

    @Test
    fun subBassVolumeAndBandsAreIndependentAndNeverPumpFullSong() {
        val base = BuiltInPresets.defaultConfigFor(AudioFxDestination.AUDIO).copy(
            masterEnabled = true,
            equalizer = EqualizerState(enabled = false, gainDb = 0f, bandsDb = List(10) { 0f }),
            reverb = ReverbState(enabled = false),
            sub = SubState(enabled = true, volumeDb = 0f, gain32HzDb = 0f, gain42HzDb = 0f, gain52HzDb = 0f),
            treble = TrebleState(enabled = false),
        )

        fun measureToneRms(freqHz: Double, cfg: AudioFxConfig, amp: Double): Double {
            val proc = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(cfg) }
            val buf = FloatArray(block * 2)
            var sq = 0.0
            var count = 0
            for (b in 0 until 80) {
                for (i in 0 until block) {
                    val s = (amp * sin(2.0 * PI * freqHz * (b * block + i) / sr)).toFloat()
                    buf[i * 2] = s
                    buf[i * 2 + 1] = s
                }
                proc.processBlock(buf, block)
                if (b >= 45) {
                    for (i in 0 until block) {
                        val y = buf[i * 2].toDouble()
                        sq += y * y
                        count++
                    }
                }
            }
            return sqrt(sq / count)
        }

        // 1. Sub Volume and 32/42/52 Hz independence (raising 52 Hz must not attenuate 32 or 42 Hz)
        val dry32 = measureToneRms(32.0, base, 0.03)
        val dry42 = measureToneRms(42.0, base, 0.03)
        val dry52 = measureToneRms(52.0, base, 0.03)
        val twoBands = base.copy(sub = SubState(true, 24f, 24f, 24f, 0f))
        val threeBands = base.copy(sub = SubState(true, 24f, 24f, 24f, 24f))
        val g32Two = db(measureToneRms(32.0, twoBands, 0.03) / dry32)
        val g42Two = db(measureToneRms(42.0, twoBands, 0.03) / dry42)
        val g32Three = db(measureToneRms(32.0, threeBands, 0.03) / dry32)
        val g42Three = db(measureToneRms(42.0, threeBands, 0.03) / dry42)
        val g52Three = db(measureToneRms(52.0, threeBands, 0.03) / dry52)
        println(String.format("SUB_INDEP | 32Hz: %.2f -> %.2f dB | 42Hz: %.2f -> %.2f dB | 52Hz(all24): %.2f dB", g32Two, g32Three, g42Two, g42Three, g52Three))
        assertTrue("Raising 52 Hz must not reduce 32 Hz gain ($g32Two -> $g32Three dB)", g32Three >= g32Two - 0.1)
        assertTrue("Raising 52 Hz must not reduce 42 Hz gain ($g42Two -> $g42Three dB)", g42Three >= g42Two - 0.1)

        // 2. Measure min / neutral / max responses for Volume and 32/42/52 Hz independently (amp=0.03)
        for ((label, sub) in listOf(
            "Vol=0" to SubState(true, 0f, 0f, 0f, 0f),
            "Vol=12" to SubState(true, 12f, 0f, 0f, 0f),
            "Vol=24" to SubState(true, 24f, 0f, 0f, 0f),
            "32Hz=12 (V24)" to SubState(true, 24f, 12f, 0f, 0f),
            "32Hz=24 (V24)" to SubState(true, 24f, 24f, 0f, 0f),
            "42Hz=12 (V24)" to SubState(true, 24f, 0f, 12f, 0f),
            "42Hz=24 (V24)" to SubState(true, 24f, 0f, 24f, 0f),
            "52Hz=12 (V24)" to SubState(true, 24f, 0f, 0f, 12f),
            "52Hz=24 (V24)" to SubState(true, 24f, 0f, 0f, 24f),
            "All=24 (V24)" to SubState(true, 24f, 24f, 24f, 24f),
        )) {
            val c = base.copy(sub = sub)
            val d32 = db(measureToneRms(32.0, c, 0.03) / dry32)
            val d42 = db(measureToneRms(42.0, c, 0.03) / dry42)
            val d52 = db(measureToneRms(52.0, c, 0.03) / dry52)
            val dry80 = measureToneRms(80.0, base, 0.03)
            val d80 = db(measureToneRms(80.0, c, 0.03) / dry80)
            println(String.format("SUB_RESP %-14s | 32:%+6.2f | 42:%+6.2f | 52:%+6.2f | 80:%+5.2f dB", label, d32, d42, d52, d80))
        }

        // 3. Slow 2-second bass wave song: (a) realistic headroom and (b) hot 0.98 clipped wave
        fun hannDftMag(buf: DoubleArray, freq: Double): Double {
            var c = 0.0
            var s = 0.0
            var wSum = 0.0
            val w = 2.0 * PI * freq / sr
            val n = buf.size
            for (i in 0 until n) {
                val hw = 0.5 * (1.0 - cos(2.0 * PI * i / (n - 1)))
                val y = buf[i] * hw
                c += y * cos(w * i)
                s += y * sin(w * i)
                wSum += hw
            }
            return 2.0 * sqrt(c * c + s * s) / wSum
        }

        fun runWave(cfg: AudioFxConfig, gainScale: Double): String {
            val procWave = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(cfg) }
            val lowLim = getObjField(procWave, "lowBandLimiter")
            val masLim = getObjField(procWave, "masterLimiter")
            val subTracker = getObjField(getObjField(procWave, "subBoostLimiter"), "tracker")
            val winFrames = 9600 // 200 ms Hann window (5 Hz bins) suppresses 42 Hz sidelobes >55 dB at 80 Hz
            val win = DoubleArray(winFrames)
            var winPos = 0
            var sampleIdx = 0
            var minLow = 1f; var maxLow = 0f
            var minMas = 1f; var maxMas = 0f
            var minSub = 1f; var maxSub = 0f
            var min80 = Double.MAX_VALUE; var max80 = 0.0
            var min1k2 = Double.MAX_VALUE; var max1k2 = 0.0
            var wavePeak = 0f
            val localBuf = FloatArray(block * 2)
            val totalBlocks = (8.0 * sr / block).toInt()
            for (b in 0 until totalBlocks) {
                for (i in 0 until block) {
                    val t = sampleIdx.toDouble() / sr
                    val beat = t % 2.0
                    val kickEnv = when {
                        beat < 0.01 -> 0.5 - 0.5 * cos(PI * beat / 0.01)
                        beat < 0.79 -> 1.0
                        beat < 0.80 -> 0.5 + 0.5 * cos(PI * (beat - 0.79) / 0.01)
                        else -> 0.0
                    }
                    val s = (
                        gainScale * (
                            0.42 * kickEnv * sin(2.0 * PI * 42.0 * t) +
                                0.18 * sin(2.0 * PI * 80.0 * t) +
                                0.16 * sin(2.0 * PI * 260.0 * t) +
                                0.16 * sin(2.0 * PI * 440.0 * t) +
                                0.28 * sin(2.0 * PI * 1200.0 * t)
                            )
                        ).coerceIn(-0.98, 0.98).toFloat()
                    localBuf[i * 2] = s
                    localBuf[i * 2 + 1] = s
                    sampleIdx++
                }
                procWave.processBlock(localBuf, block)
                if (b >= (2.0 * sr / block).toInt()) {
                    minLow = min(minLow, getFloatField(lowLim, "heldGain"))
                    maxLow = max(maxLow, getFloatField(lowLim, "heldGain"))
                    minMas = min(minMas, getFloatField(masLim, "heldGain"))
                    maxMas = max(maxMas, getFloatField(masLim, "heldGain"))
                    minSub = min(minSub, getFloatField(subTracker, "heldGain"))
                    maxSub = max(maxSub, getFloatField(subTracker, "heldGain"))
                }
                for (i in 0 until block) {
                    val v = localBuf[i * 2]
                    assertTrue("Wave test emitted non-finite sample", v.isFinite())
                    if (sampleIdx > 2 * sr) wavePeak = max(wavePeak, abs(v))
                    win[winPos++] = v.toDouble()
                    if (winPos == winFrames) {
                        if (sampleIdx > 2 * sr) {
                            val m80 = hannDftMag(win, 80.0)
                            val m1k2 = hannDftMag(win, 1200.0)
                            min80 = min(min80, m80); max80 = max(max80, m80)
                            min1k2 = min(min1k2, m1k2); max1k2 = max(max1k2, m1k2)
                        }
                        winPos = 0
                    }
                }
            }
            val lowSwDb = db((maxLow / minLow.coerceAtLeast(1e-4f)).toDouble())
            val masSwDb = db((maxMas / minMas.coerceAtLeast(1e-4f)).toDouble())
            val subSwDb = db((maxSub / minSub.coerceAtLeast(1e-4f)).toDouble())
            val sw80Db = db(max80 / min80.coerceAtLeast(1e-9))
            val sw1k2Db = db(max1k2 / min1k2.coerceAtLeast(1e-9))
            return String.format(
                "pk=%.3f | lowG=[%.3f..%.3f](%.2fdB) | masG=[%.3f..%.3f](%.2fdB) | subG=[%.3f..%.3f](%.2fdB) | 80HzSw=%.2fdB | 1.2kSw=%.2fdB",
                wavePeak, minLow, maxLow, lowSwDb, minMas, maxMas, masSwDb, minSub, maxSub, subSwDb, sw80Db, sw1k2Db,
            ) + "|$wavePeak|$lowSwDb|$masSwDb|$sw80Db|$sw1k2Db"
        }

        val maxSubCfg = base.copy(sub = SubState(true, 24f, 24f, 24f, 24f))
        val vol0Cfg = base.copy(sub = SubState(true, 0f, 0f, 0f, 0f))

        val cleanParts = runWave(maxSubCfg, 0.55).split("|")
        println("WAVE_2S_REALISTIC_MAX | " + cleanParts.take(6).joinToString(" | "))
        val cleanPeak = cleanParts[6].toFloat()
        val cleanLowSw = cleanParts[7].toDouble()
        val cleanMasSw = cleanParts[8].toDouble()
        val clean80Sw = cleanParts[9].toDouble()
        val clean1k2Sw = cleanParts[10].toDouble()
        assertTrue("Realistic wave peak must not clip ($cleanPeak)", cleanPeak <= 1.0f)
        assertTrue("Realistic wave lowBandLimiter must stay flat ($cleanLowSw dB)", cleanLowSw < 0.1)
        assertTrue("Realistic wave masterLimiter must stay flat ($cleanMasSw dB)", cleanMasSw < 0.1)
        assertTrue("Realistic wave 80 Hz bass must stay stable ($clean80Sw dB)", clean80Sw < 0.8)
        assertTrue("Realistic wave 1.2 kHz vocal must not pump ($clean1k2Sw dB)", clean1k2Sw < 0.25)

        val hotVol0Parts = runWave(vol0Cfg, 1.0).split("|")
        val hotMaxParts = runWave(maxSubCfg, 1.0).split("|")
        println("WAVE_2S_HOT_VOL0      | " + hotVol0Parts.take(6).joinToString(" | "))
        println("WAVE_2S_HOT_MAX       | " + hotMaxParts.take(6).joinToString(" | "))
        val hotPeak = hotMaxParts[6].toFloat()
        val hotLowSw = hotMaxParts[7].toDouble()
        val hotMasSwDelta = abs(hotMaxParts[8].toDouble() - hotVol0Parts[8].toDouble())
        val hot1k2SwDelta = abs(hotMaxParts[10].toDouble() - hotVol0Parts[10].toDouble())
        assertTrue("Hot wave peak must not clip ($hotPeak)", hotPeak <= 1.0f)
        assertTrue("Hot wave lowBandLimiter must stay flat ($hotLowSw dB)", hotLowSw < 0.1)
        assertTrue("Sub MAX must not add masterLimiter pumping vs Vol=0 ($hotMasSwDelta dB)", hotMasSwDelta < 0.15)
        assertTrue("Sub MAX must not add 1.2 kHz vocal pumping vs Vol=0 ($hot1k2SwDelta dB)", hot1k2SwDelta < 0.15)

        val winFrames = 4800
        val win = DoubleArray(winFrames)
        var winPos = 0
        var sampleIdx = 0
        val buf = FloatArray(block * 2)

        // 4. Live Sub Volume sweep 0 -> 24 dB during continuous song
        val procSweep = PlayFiDspProcessor(sr.toFloat())
        val swLow = getObjField(procSweep, "lowBandLimiter")
        val swMas = getObjField(procSweep, "masterLimiter")
        var swMinLow = 1f; var swMinMas = 1f; var swPeak = 0f
        var swMin1k2 = Double.MAX_VALUE; var swMax1k2 = 0.0
        winPos = 0; sampleIdx = 0
        for (b in 0 until 200) {
            val vol = (b / 6f).coerceIn(0f, 24f)
            procSweep.applyConfig(base.copy(sub = SubState(true, vol, 12f, 18f, 12f)))
            for (i in 0 until block) {
                val t = sampleIdx.toDouble() / sr
                val beat = t % 0.6
                val env = if (beat < 0.25) exp(-beat * 5.0) else 0.0
                val s = (0.40 * env * sin(2.0 * PI * 42.0 * t) + 0.20 * sin(2.0 * PI * 80.0 * t) + 0.35 * sin(2.0 * PI * 1200.0 * t))
                    .coerceIn(-0.98, 0.98).toFloat()
                buf[i * 2] = s
                buf[i * 2 + 1] = s
                sampleIdx++
            }
            procSweep.processBlock(buf, block)
            swMinLow = min(swMinLow, getFloatField(swLow, "heldGain"))
            swMinMas = min(swMinMas, getFloatField(swMas, "heldGain"))
            for (i in 0 until block) {
                val v = buf[i * 2]
                assertTrue("Live sweep emitted non-finite sample", v.isFinite())
                swPeak = max(swPeak, abs(v))
                win[winPos++] = v.toDouble()
                if (winPos == winFrames) {
                    if (sampleIdx > winFrames) {
                        val m1k2 = hannDftMag(win, 1200.0)
                        swMin1k2 = min(swMin1k2, m1k2)
                        swMax1k2 = max(swMax1k2, m1k2)
                    }
                    winPos = 0
                }
            }
        }
        val sweep1k2Db = db(swMax1k2 / swMin1k2.coerceAtLeast(1e-9))
        println(String.format("LIVE_SWEEP_0_24 | pk=%.3f | minLowG=%.3f | minMasG=%.3f | 1.2kSw=%.2fdB", swPeak, swMinLow, swMinMas, sweep1k2Db))
        assertTrue("Live sweep peak must not clip ($swPeak)", swPeak <= 1.0f)
        assertTrue("Live sweep lowBandLimiter must stay unity ($swMinLow)", swMinLow > 0.98f)
        assertTrue("Live sweep masterLimiter must stay unity ($swMinMas)", swMinMas > 0.98f)
        assertTrue("Live sweep 1.2 kHz vocal must not pump ($sweep1k2Db dB)", sweep1k2Db < 0.1)

        // 5. Combined EQ + Reverb + max Sub: zero clipping, zero non-finite samples, lowBandLimiter untouched
        val comboCfg = base.copy(
            equalizer = EqualizerState(true, 0f, listOf(3f, 2f, 1f, 0f, -1f, 0f, 1f, 2f, 4f, 3f)),
            reverb = ReverbState(enabled = true, volumePercent = 65f, distancePercent = 40f, spreadPercent = 70f),
            sub = SubState(true, 24f, 24f, 24f, 24f),
        )
        val revOnlyCfg = comboCfg.copy(sub = SubState(enabled = false))
        fun runCombo(cfg: AudioFxConfig): Triple<Float, Float, Float> {
            val p = PlayFiDspProcessor(sr.toFloat()).apply { applyConfig(cfg) }
            val ll = getObjField(p, "lowBandLimiter")
            val ml = getObjField(p, "masterLimiter")
            var pk = 0f; var mLow = 1f; var mMas = 1f; var n = 0
            for (b in 0 until 200) {
                for (i in 0 until block) {
                    val t = n.toDouble() / sr
                    val beat = t % 1.0
                    val env = if (beat < 0.35) exp(-beat * 4.0) else 0.0
                    val s = (0.42 * env * sin(2.0 * PI * 42.0 * t) + 0.18 * sin(2.0 * PI * 80.0 * t) + 0.32 * sin(2.0 * PI * 1200.0 * t))
                        .coerceIn(-0.98, 0.98).toFloat()
                    buf[i * 2] = s; buf[i * 2 + 1] = s
                    n++
                }
                p.processBlock(buf, block)
                if (b >= 60) {
                    mLow = min(mLow, getFloatField(ll, "heldGain"))
                    mMas = min(mMas, getFloatField(ml, "heldGain"))
                    for (v in buf) {
                        assertTrue("Combo emitted non-finite sample", v.isFinite())
                        pk = max(pk, abs(v))
                    }
                }
            }
            return Triple(pk, mLow, mMas)
        }
        val (revPk, revLow, revMas) = runCombo(revOnlyCfg)
        val (cmbPk, cmbLow, cmbMas) = runCombo(comboCfg)
        println(String.format("COMBO_EQ_REV    | SubOFF pk=%.3f minLowG=%.3f minMasG=%.3f | SubMAX pk=%.3f minLowG=%.3f minMasG=%.3f", revPk, revLow, revMas, cmbPk, cmbLow, cmbMas))
        assertTrue("Combo EQ+Reverb+Sub must not clip ($cmbPk)", cmbPk <= 1.0f)
        assertTrue("Combo lowBandLimiter must stay untouched by Sub ($cmbLow vs $revLow)", abs(cmbLow - revLow) < 0.02f)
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
