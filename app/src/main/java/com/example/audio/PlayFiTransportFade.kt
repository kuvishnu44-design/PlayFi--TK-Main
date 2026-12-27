package com.example.audio

import kotlin.math.ceil
import kotlin.math.max

/**
 * Click-free, zero-allocation raised-smoothstep transport gain envelope bounded strictly in [0f, 1f].
 *
 * Used to eliminate startup bursts, filter step ringing, pause pops, and seek transients without
 * modifying the user's selected volume or AudioFX gains.
 */
class TransportFadeEnvelope(
    sampleRate: Float,
    fadeInMs: Float = DEFAULT_FADE_IN_MS,
    fadeOutMs: Float = DEFAULT_FADE_OUT_MS,
) {
    private val fadeInSamples = max(1, ceil(sampleRate.coerceAtLeast(8_000f) * fadeInMs.coerceAtLeast(1f) * 0.001f).toInt())
    private val fadeOutSamples = max(1, ceil(sampleRate.coerceAtLeast(8_000f) * fadeOutMs.coerceAtLeast(1f) * 0.001f).toInt())

    private var gain = 0f
    private var startGain = 0f
    private var targetGain = 1f
    private var stepIndex = 0
    private var totalSteps = fadeInSamples
    private var active = true

    val currentGain: Float
        get() = gain

    val isSilent: Boolean
        get() = !active && gain <= 0.0001f

    val isFullyOpen: Boolean
        get() = !active && gain >= 0.9999f

    /**
     * Immediately arms a fresh fade-in starting from exact silence (0f -> 1f).
     * Use after buffer flushes, track starts, or DSP state resets.
     */
    fun resetSilent() {
        gain = 0f
        startGain = 0f
        targetGain = 1f
        stepIndex = 0
        totalSteps = fadeInSamples
        active = true
    }

    /**
     * Smoothly fades from the current gain up to unity (1f) without jumping downward or overshooting.
     */
    fun beginFadeIn() {
        if (gain >= 0.9999f) {
            gain = 1f
            targetGain = 1f
            active = false
            return
        }
        startGain = gain
        targetGain = 1f
        stepIndex = 0
        totalSteps = max(1, ceil(fadeInSamples * (1f - gain)).toInt())
        active = true
    }

    /**
     * Smoothly fades from the current gain down to silence (0f).
     */
    fun beginFadeOut() {
        if (gain <= 0.0001f) {
            gain = 0f
            targetGain = 0f
            active = false
            return
        }
        startGain = gain
        targetGain = 0f
        stepIndex = 0
        totalSteps = max(1, ceil(fadeOutSamples * gain).toInt())
        active = true
    }

    /**
     * Advances one sample frame and returns the strictly bounded [0f, 1f] multiplier.
     */
    fun nextGain(): Float {
        if (!active) return gain
        stepIndex++
        if (stepIndex >= totalSteps) {
            gain = targetGain
            active = false
            return gain
        }
        val t = stepIndex.toFloat() / totalSteps.toFloat()
        val s = PlayFiGainRamp.smoothstep(t)
        gain = (startGain + (targetGain - startGain) * s).coerceIn(0f, 1f)
        return gain
    }

    companion object {
        const val DEFAULT_FADE_IN_MS = 20f
        const val DEFAULT_FADE_OUT_MS = 12f
    }
}

/**
 * Shared smoothstep gain-ramp math and lightweight non-blocking ramp scheduler for
 * AudioTrack / MediaPlayer hardware output volume transitions.
 *
 * Guarantees:
 *  - Strictly monotonic ramps bounded in [0f, 1f] (zero overshoot/spike above target).
 *  - Superseded ramps abort immediately via per-owner generation tokens (safe for rapid taps).
 *  - Never blocks the Android main thread.
 */
object PlayFiGainRamp {
    fun smoothstep(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    /**
     * Generates [steps] smoothstep gain points starting after [startGain] and ending exactly at [targetGain].
     */
    fun buildRampLevels(startGain: Float, targetGain: Float, steps: Int): FloatArray {
        val s0 = startGain.coerceIn(0f, 1f)
        val s1 = targetGain.coerceIn(0f, 1f)
        val n = steps.coerceAtLeast(1)
        val out = FloatArray(n)
        for (i in 0 until n) {
            val t = (i + 1).toFloat() / n.toFloat()
            val eased = smoothstep(t)
            out[i] = (s0 + (s1 - s0) * eased).coerceIn(0f, 1f)
        }
        out[n - 1] = s1
        return out
    }
}

/**
 * Lightweight, non-blocking scheduled ramp runner for AudioTrack / MediaPlayer volume envelopes.
 *
 * Uses a single daemon scheduler thread (zero sleeps on caller or main thread) and checks
 * [isStillValid] before every step so rapid Play/Pause/Next/Previous taps cancel superseded
 * ramps immediately with zero glitches or overlaps.
 */
object PlayFiVolumeRampScheduler {
    private val scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            }
            r.run()
        }, "PlayFi-VolRamp").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY - 1
        }
    }

    fun scheduleRamp(
        startGain: Float,
        targetGain: Float,
        durationMs: Int,
        stepIntervalMs: Long = 2L,
        isStillValid: () -> Boolean,
        onStep: (Float) -> Unit,
        onComplete: () -> Unit = {},
    ) {
        val stillValidAtStart = try {
            isStillValid()
        } catch (_: Throwable) {
            false
        }
        if (!stillValidAtStart) return
        val s0 = startGain.coerceIn(0f, 1f)
        val s1 = targetGain.coerceIn(0f, 1f)
        val safeInterval = stepIntervalMs.coerceAtLeast(1L)
        val steps = max(1, (durationMs.coerceAtLeast(0) / safeInterval.toInt()))
        if (kotlin.math.abs(s1 - s0) <= 0.001f || durationMs <= 0) {
            runCatching { onStep(s1) }
            if (runCatching { isStillValid() }.getOrDefault(false)) {
                runCatching { onComplete() }
            }
            return
        }
        val delta = s1 - s0
        val invSteps = 1f / steps.toFloat()
        val task = object : Runnable {
            var index = 0
            override fun run() {
                try {
                    if (!isStillValid()) return
                    val i = index++
                    val level = if (i >= steps - 1) {
                        s1
                    } else {
                        val eased = PlayFiGainRamp.smoothstep((i + 1).toFloat() * invSteps)
                        (s0 + delta * eased).coerceIn(0f, 1f)
                    }
                    runCatching { onStep(level) }
                    if (i >= steps - 1) {
                        if (isStillValid()) {
                            runCatching { onComplete() }
                        }
                    } else if (isStillValid()) {
                        scheduler.schedule(this, safeInterval, java.util.concurrent.TimeUnit.MILLISECONDS)
                    }
                } catch (_: Throwable) {
                    // Never allow a stale player callback or scheduler error to kill the shared ramp thread
                }
            }
        }
        runCatching {
            scheduler.schedule(task, safeInterval, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }
}
