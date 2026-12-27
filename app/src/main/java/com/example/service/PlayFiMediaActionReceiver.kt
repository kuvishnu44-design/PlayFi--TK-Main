package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.KeyEvent

/**
 * Manifest-registered receiver for all notification action buttons, swipe-to-dismiss,
 * and MediaSession hardware/Bluetooth media button events.
 *
 * Using [android.app.PendingIntent.getBroadcast] instead of `PendingIntent.getService`
 * prevents Android 8–16+ from silently dropping **Close**, **Pause**, **Play**, **Next**,
 * and **Previous** after extended idle periods, Doze mode, or process death.
 */
class PlayFiMediaActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val rawAction = intent?.action ?: return
        val appContext = context.applicationContext
        val action = if (rawAction == Intent.ACTION_MEDIA_BUTTON) {
            resolveMediaButtonAction(intent) ?: return
        } else {
            rawAction
        }

        PlayFiPlaybackController.ensureInitialized(appContext)

        when (action) {
            PlayFiPlaybackService.ACTION_STOP -> {
                PlayFiPlaybackService.cancelNotificationAndStopSession(appContext)
            }

            PlayFiPlaybackService.ACTION_PAUSE -> {
                PlayFiPlaybackController.pausePlayback(
                    fromUserStop = false,
                    reason = PauseReason.USER_PAUSE,
                )
                PlayFiPlaybackController.persistSession(synchronous = true, flushToDisk = true)
                PlayFiPlaybackService.postOrSyncPausedNotification(appContext)
            }

            PlayFiPlaybackService.ACTION_PLAY,
            PlayFiPlaybackService.ACTION_TOGGLE_PLAY_PAUSE,
            PlayFiPlaybackService.ACTION_NEXT,
            PlayFiPlaybackService.ACTION_PREVIOUS -> {
                PlayFiPlaybackService.dispatchOrFallbackAction(
                    context = appContext,
                    action = action,
                    allowForegroundStart = true,
                )
            }
        }
    }

    private fun resolveMediaButtonAction(intent: Intent): String? {
        val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        } ?: return null

        if (keyEvent.action != KeyEvent.ACTION_DOWN) return null

        return when (keyEvent.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> PlayFiPlaybackService.ACTION_PLAY
            KeyEvent.KEYCODE_MEDIA_PAUSE -> PlayFiPlaybackService.ACTION_PAUSE
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK -> PlayFiPlaybackService.ACTION_TOGGLE_PLAY_PAUSE
            KeyEvent.KEYCODE_MEDIA_NEXT -> PlayFiPlaybackService.ACTION_NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> PlayFiPlaybackService.ACTION_PREVIOUS
            KeyEvent.KEYCODE_MEDIA_STOP -> PlayFiPlaybackService.ACTION_STOP
            else -> null
        }
    }
}
