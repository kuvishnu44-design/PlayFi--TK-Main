package com.example.audio

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.view.Display
import androidx.core.content.ContextCompat
import java.util.function.Consumer

/**
 * Blocks PlayFi internal audio playback from being captured or heard while Android screen
 * recording is active on Android 10+ (API 29+), without disabling microphone recording,
 * affecting other apps, or pausing/stopping PlayFi media playback.
 *
 * Defense-in-depth layers:
 *  1. OS capture policy (`ALLOW_CAPTURE_BY_NONE`) on Application manifest, AudioManager,
 *     and every AudioTrack / MediaPlayer / AudioFocusRequest AudioAttributes instance.
 *  2. Live screen-recording detection:
 *     - Android 15+ (API 35+): authoritative `WindowManager.addScreenRecordingCallback`.
 *     - Android 10–14 (API 29–34): `DisplayManager.DisplayListener` checking for active
 *       non-default screen-recording virtual displays while avoiding HDMI/Cast false positives.
 */
object PlayFiScreenRecordingGuard {

    private val RECORDING_NAME_KEYWORDS = listOf(
        "screenrecord",
        "screen_record",
        "screen record",
        "screenrecorder",
        "screencap",
        "screen_cap",
        "screen capture",
        "screencapture",
        "mediaprojection",
        "media_projection",
        "scrcpy",
        "azscreen",
        "az screen",
        "mobizen",
        "xrecorder",
        "durecorder",
        "du recorder",
        "vidma",
        "glip",
    )

    interface Registration {
        fun unregister()
    }

    /**
     * Marks PlayFi AudioAttributes as non-capturable on Android 10+ (API 29+).
     */
    fun applyNoCapturePolicy(builder: AudioAttributes.Builder): AudioAttributes.Builder {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                builder.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            }
        }
        return builder
    }

    /**
     * Applies process-wide `ALLOW_CAPTURE_BY_NONE` via AudioManager on Android 10+ (API 29+).
     */
    fun applyGlobalNoCapturePolicy(audioManager: AudioManager?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && audioManager != null) {
            runCatching {
                audioManager.allowedCapturePolicy = AudioAttributes.ALLOW_CAPTURE_BY_NONE
            }
        }
    }

    /**
     * Pure testable check determining whether a display represents an active screen-recording
     * virtual display (used on Android 10–14 where `addScreenRecordingCallback` is unavailable).
     */
    internal fun isScreenRecordingDisplayCandidate(
        displayId: Int,
        flags: Int,
        name: String?,
    ): Boolean {
        if (displayId == Display.DEFAULT_DISPLAY) return false
        val normalized = name?.trim()?.lowercase().orEmpty()
        if (normalized.isEmpty()) return false
        if (RECORDING_NAME_KEYWORDS.any { normalized.contains(it) }) return true

        val isPresentation = (flags and Display.FLAG_PRESENTATION) != 0
        val isPrivate = (flags and Display.FLAG_PRIVATE) != 0
        if (isPrivate && !isPresentation &&
            (normalized.contains("record") || normalized.contains("capture"))
        ) {
            return true
        }
        return false
    }

    fun hasActiveRecordingDisplay(displayManager: DisplayManager?): Boolean {
        val displays = runCatching { displayManager?.displays }.getOrNull() ?: return false
        return displays.any { display ->
            isScreenRecordingDisplayCandidate(
                displayId = display.displayId,
                flags = display.flags,
                name = runCatching { display.name }.getOrNull(),
            )
        }
    }

    /**
     * Registers live screen-recording detection for [activity] and immediately reports the
     * current state to [onStateChanged]. Call [Registration.unregister] in `onStop()`.
     */
    fun register(
        activity: Activity,
        onStateChanged: (Boolean) -> Unit,
    ): Registration {
        // Android 15+ (API 35+): authoritative OS callback
        if (Build.VERSION.SDK_INT >= 35) {
            return registerApi35Callback(activity, onStateChanged)
        }
        // Android 10–14 (API 29–34): virtual display listener
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return registerDisplayListener(activity, onStateChanged)
        }
        // Pre-Android 10: no AudioPlaybackCapture API exists
        onStateChanged(false)
        return object : Registration {
            override fun unregister() = Unit
        }
    }

    private fun registerApi35Callback(
        activity: Activity,
        onStateChanged: (Boolean) -> Unit,
    ): Registration {
        val wm = activity.windowManager
        val executor = ContextCompat.getMainExecutor(activity)
        val callback = Consumer<Int> { state ->
            onStateChanged(state == android.view.WindowManager.SCREEN_RECORDING_STATE_VISIBLE)
        }
        var registered = false
        var initialState = false
        runCatching {
            val result = wm.addScreenRecordingCallback(executor, callback)
            registered = true
            initialState = result == android.view.WindowManager.SCREEN_RECORDING_STATE_VISIBLE
        }
        onStateChanged(initialState)
        return object : Registration {
            override fun unregister() {
                if (registered) {
                    registered = false
                    runCatching { wm.removeScreenRecordingCallback(callback) }
                }
            }
        }
    }

    private fun registerDisplayListener(
        activity: Activity,
        onStateChanged: (Boolean) -> Unit,
    ): Registration {
        val dm = activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            ?: run {
                onStateChanged(false)
                return object : Registration {
                    override fun unregister() = Unit
                }
            }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                onStateChanged(hasActiveRecordingDisplay(dm))
            }

            override fun onDisplayRemoved(displayId: Int) {
                onStateChanged(hasActiveRecordingDisplay(dm))
            }

            override fun onDisplayChanged(displayId: Int) {
                onStateChanged(hasActiveRecordingDisplay(dm))
            }
        }
        var registered = false
        runCatching {
            dm.registerDisplayListener(listener, null)
            registered = true
        }
        onStateChanged(hasActiveRecordingDisplay(dm))
        return object : Registration {
            override fun unregister() {
                if (registered) {
                    registered = false
                    runCatching { dm.unregisterDisplayListener(listener) }
                }
            }
        }
    }
}
