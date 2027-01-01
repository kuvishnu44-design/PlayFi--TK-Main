package com.example.audio

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Media3 [BaseAudioProcessor] that runs PlayFi's real-time, zero-allocation
 * [PlayFiDspProcessor] (10-band EQ, PlayFi-7 Reverb, Sub Bass, Treble, Channel Stereo/Mono,
 * Adjust L/C/R, and transparent Lookahead Limiter) directly inside ExoPlayer's
 * synchronized audio sink pipeline.
 *
 * Key guarantees:
 *  - Single master clock & single audio/video pipeline (no duplicate decoding or drift).
 *  - Clean mono/stereo/multichannel PCM conversion to 2-channel 16-bit PCM so speaker,
 *    wired/USB headphones, and Bluetooth A2DP always receive valid audio without 5.1 channel drops.
 *  - Fail-safe bypass guarantee: any unexpected DSP error or non-finite output falls back
 *    immediately to untouched dry PCM so AudioFX issues can never silence video playback.
 */
@OptIn(UnstableApi::class)
class PlayFiExoAudioProcessor(
    initialConfig: AudioFxConfig = BuiltInPresets.defaultConfigFor(AudioFxDestination.VIDEO),
    initialHeadphonesConnected: Boolean = false,
    initialDucked: Boolean = false,
) : BaseAudioProcessor() {

    @Volatile
    private var currentConfig: AudioFxConfig = initialConfig

    @Volatile
    private var headphonesConnected: Boolean = initialHeadphonesConnected

    @Volatile
    private var isDucked: Boolean = initialDucked

    @Volatile
    private var dspProcessor: PlayFiDspProcessor? = null

    @Volatile
    private var configuredSampleRate: Float = 0f

    @Volatile
    internal var dspDisabledDueToFault: Boolean = false
        private set

    @Volatile
    internal var lastDspFault: Throwable? = null
        private set

    @Volatile
    internal var faultInjectionHook: (() -> Boolean)? = null

    private var smoothDuckGain: Float = if (initialDucked) DUCKED_GAIN else 1.0f
    private var duckAlpha: Float = 0.002f

    // Preallocated scratch buffers (never reallocated in steady state)
    private var stereoFloatBuf = FloatArray(INITIAL_SCRATCH_FLOATS)
    private var dryBackupBuf = FloatArray(INITIAL_SCRATCH_FLOATS)

    fun applyConfig(config: AudioFxConfig) {
        currentConfig = config
        dspProcessor?.applyConfig(config)
    }

    fun setHeadphonesConnected(connected: Boolean) {
        headphonesConnected = connected
        dspProcessor?.setHeadphonesConnected(connected)
    }

    fun setDucking(ducked: Boolean) {
        isDucked = ducked
    }

    fun resetDspStates() {
        dspProcessor?.resetStates()
    }

    fun isProcessingThroughDsp(): Boolean = !dspDisabledDueToFault && dspProcessor != null

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val sampleRate = inputAudioFormat.sampleRate
        val channels = inputAudioFormat.channelCount
        val encoding = inputAudioFormat.encoding
        if (sampleRate <= 0 || channels <= 0 || !isSupportedPcmEncoding(encoding)) {
            return AudioFormat.NOT_SET
        }

        val srFloat = sampleRate.toFloat()
        duckAlpha = (1.0 - exp(-1.0 / (sampleRate.toDouble() * 0.015))).toFloat().coerceIn(0.0005f, 0.08f)

        val existing = dspProcessor
        if (existing == null || abs(configuredSampleRate - srFloat) > 1f) {
            existing?.release()
            dspDisabledDueToFault = false
            lastDspFault = null
            dspProcessor = try {
                PlayFiDspProcessor(srFloat).apply {
                    applyConfig(currentConfig)
                    setHeadphonesConnected(headphonesConnected)
                }
            } catch (t: Throwable) {
                dspDisabledDueToFault = true
                lastDspFault = t
                Log.e(TAG, "Failed to initialize PlayFiDspProcessor at ${sampleRate}Hz; passing dry audio: ${t.message}", t)
                null
            }
            configuredSampleRate = srFloat
        } else {
            existing.applyConfig(currentConfig)
            existing.setHeadphonesConnected(headphonesConnected)
        }

        return AudioFormat(sampleRate, 2, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val inFormat = inputAudioFormat
        val bytesPerFrame = inFormat.bytesPerFrame
        if (bytesPerFrame <= 0) return

        val remaining = inputBuffer.remaining()
        val frameCount = remaining / bytesPerFrame
        if (frameCount <= 0) return

        val sampleCount = frameCount * 2
        ensureScratchCapacity(sampleCount)

        readInputFramesAsStereoFloats(
            inputBuffer = inputBuffer,
            encoding = inFormat.encoding,
            channelCount = inFormat.channelCount,
            frameCount = frameCount,
            dest = stereoFloatBuf,
        )

        // Preserve dry audio snapshot so DSP errors or NaN output can never silence playback
        System.arraycopy(stereoFloatBuf, 0, dryBackupBuf, 0, sampleCount)

        val dsp = dspProcessor
        var dspSuccess = false
        if (dsp != null && !dspDisabledDueToFault) {
            try {
                if (faultInjectionHook?.invoke() == true) {
                    error("Injected PlayFi DSP fault")
                }
                dsp.processBlock(stereoFloatBuf, frameCount)
                dspSuccess = validateFiniteSamples(stereoFloatBuf, sampleCount)
                if (!dspSuccess) {
                    dspDisabledDueToFault = true
                    Log.w(TAG, "PlayFiDspProcessor produced non-finite samples; falling back to dry PCM")
                }
            } catch (t: Throwable) {
                dspDisabledDueToFault = true
                lastDspFault = t
                Log.e(TAG, "PlayFiDspProcessor threw during video audio processing; falling back to dry PCM: ${t.message}", t)
            }
        }

        if (!dspSuccess) {
            System.arraycopy(dryBackupBuf, 0, stereoFloatBuf, 0, sampleCount)
        }

        val outBuffer = replaceOutputBuffer(sampleCount * 2)
        val targetDuck = if (isDucked) DUCKED_GAIN else 1.0f
        var duck = smoothDuckGain
        val alpha = duckAlpha
        val needDuckLoop = isDucked || abs(duck - 1.0f) > 1e-4f

        if (needDuckLoop) {
            for (f in 0 until frameCount) {
                duck += (targetDuck - duck) * alpha
                val base = f * 2
                val l = (stereoFloatBuf[base] * duck * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
                val r = (stereoFloatBuf[base + 1] * duck * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
                outBuffer.putShort(l)
                outBuffer.putShort(r)
            }
            if (!isDucked && abs(duck - 1.0f) <= 1e-4f) {
                duck = 1.0f
            }
            smoothDuckGain = duck
        } else {
            smoothDuckGain = 1.0f
            for (i in 0 until sampleCount) {
                val sample = (stereoFloatBuf[i] * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
                outBuffer.putShort(sample)
            }
        }

        outBuffer.flip()
    }

    override fun onFlush() {
        dspProcessor?.resetStates()
        smoothDuckGain = if (isDucked) DUCKED_GAIN else 1.0f
    }

    override fun onReset() {
        dspProcessor?.release()
        dspProcessor = null
        configuredSampleRate = 0f
        dspDisabledDueToFault = false
        lastDspFault = null
        smoothDuckGain = if (isDucked) DUCKED_GAIN else 1.0f
    }

    private fun ensureScratchCapacity(requiredSamples: Int) {
        if (stereoFloatBuf.size < requiredSamples) {
            val nextCap = maxOf(requiredSamples, stereoFloatBuf.size * 2)
            stereoFloatBuf = FloatArray(nextCap)
            dryBackupBuf = FloatArray(nextCap)
        }
    }

    companion object {
        private const val TAG = "PlayFiExoAudio"
        private const val INITIAL_SCRATCH_FLOATS = 16_384
        private const val DUCKED_GAIN = 0.25f
        private const val INV_32768 = 1.0f / 32768.0f
        private const val INV_8388608 = 1.0f / 8388608.0f
        private const val INV_2147483648 = 1.0 / 2147483648.0
        private const val INV_128 = 1.0f / 128.0f
        private const val CENTER_SURROUND_WEIGHT = 0.70710677f

        internal fun isSupportedPcmEncoding(encoding: Int): Boolean =
            encoding == C.ENCODING_PCM_16BIT ||
                encoding == C.ENCODING_PCM_FLOAT ||
                encoding == C.ENCODING_PCM_24BIT ||
                encoding == C.ENCODING_PCM_32BIT ||
                encoding == C.ENCODING_PCM_8BIT

        private fun validateFiniteSamples(samples: FloatArray, count: Int): Boolean {
            for (i in 0 until count) {
                if (!samples[i].isFinite()) return false
            }
            return true
        }

        private fun readInputFramesAsStereoFloats(
            inputBuffer: ByteBuffer,
            encoding: Int,
            channelCount: Int,
            frameCount: Int,
            dest: FloatArray,
        ) {
            if (channelCount == 2 && encoding == C.ENCODING_PCM_16BIT) {
                val sampleCount = frameCount * 2
                for (i in 0 until sampleCount) {
                    dest[i] = inputBuffer.getShort().toInt() * INV_32768
                }
                return
            }
            if (channelCount == 1 && encoding == C.ENCODING_PCM_16BIT) {
                for (f in 0 until frameCount) {
                    val mono = inputBuffer.getShort().toInt() * INV_32768
                    val idx = f * 2
                    dest[idx] = mono
                    dest[idx + 1] = mono
                }
                return
            }

            for (f in 0 until frameCount) {
                var l = 0f
                var r = 0f
                when (channelCount) {
                    1 -> {
                        val s = readNormalizedSample(inputBuffer, encoding)
                        l = s
                        r = s
                    }
                    2 -> {
                        l = readNormalizedSample(inputBuffer, encoding)
                        r = readNormalizedSample(inputBuffer, encoding)
                    }
                    6 -> {
                        // Standard 5.1 layout: FL, FR, FC, LFE, RL, RR -> balanced stereo downmix
                        val fl = readNormalizedSample(inputBuffer, encoding)
                        val fr = readNormalizedSample(inputBuffer, encoding)
                        val fc = readNormalizedSample(inputBuffer, encoding)
                        val lfe = readNormalizedSample(inputBuffer, encoding)
                        val rl = readNormalizedSample(inputBuffer, encoding)
                        val rr = readNormalizedSample(inputBuffer, encoding)
                        val centerAndLfe = CENTER_SURROUND_WEIGHT * fc + 0.5f * lfe
                        l = ((fl + centerAndLfe + CENTER_SURROUND_WEIGHT * rl) * 0.65f).coerceIn(-1f, 1f)
                        r = ((fr + centerAndLfe + CENTER_SURROUND_WEIGHT * rr) * 0.65f).coerceIn(-1f, 1f)
                    }
                    else -> {
                        // General multichannel downmix (L/R + attenuated surround fold-down)
                        val ch0 = readNormalizedSample(inputBuffer, encoding)
                        val ch1 = readNormalizedSample(inputBuffer, encoding)
                        var extraL = 0f
                        var extraR = 0f
                        for (c in 2 until channelCount) {
                            val s = readNormalizedSample(inputBuffer, encoding)
                            if (c == 2) {
                                extraL += s * 0.5f
                                extraR += s * 0.5f
                            } else if ((c and 1) == 0) {
                                extraL += s * 0.35f
                            } else {
                                extraR += s * 0.35f
                            }
                        }
                        val norm = 1.0f / (1.0f + (channelCount - 2) * 0.15f)
                        l = ((ch0 + extraL) * norm).coerceIn(-1f, 1f)
                        r = ((ch1 + extraR) * norm).coerceIn(-1f, 1f)
                    }
                }
                val idx = f * 2
                dest[idx] = l
                dest[idx + 1] = r
            }
        }

        private fun readNormalizedSample(buf: ByteBuffer, encoding: Int): Float =
            when (encoding) {
                C.ENCODING_PCM_16BIT -> buf.getShort().toInt() * INV_32768
                C.ENCODING_PCM_FLOAT -> {
                    val v = buf.getFloat()
                    if (v.isFinite()) v.coerceIn(-1.5f, 1.5f) else 0f
                }
                C.ENCODING_PCM_8BIT -> ((buf.get().toInt() and 0xFF) - 128) * INV_128
                C.ENCODING_PCM_24BIT -> {
                    val b0 = buf.get().toInt() and 0xFF
                    val b1 = buf.get().toInt() and 0xFF
                    val b2 = buf.get().toInt() // signed high byte
                    val sample24 = b0 or (b1 shl 8) or (b2 shl 16)
                    sample24 * INV_8388608
                }
                C.ENCODING_PCM_32BIT -> (buf.getInt().toDouble() * INV_2147483648).toFloat()
                else -> 0f
            }
    }
}
