package com.example.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.example.MainActivity
import com.example.R

/**
 * Process-scoped owner of PlayFi's single active [MediaSession].
 *
 * Keeping the [MediaSession] scoped to `applicationContext` instead of an individual
 * [PlayFiPlaybackService] instance prevents Android 13–16 SystemUI media cards, lock-screen
 * controls, and Bluetooth buttons from talking to a dead/released session token when the OS
 * destroys an idle paused service. The session is cleanly deactivated and released only on an
 * explicit Stop / Close action (or test reset).
 */
internal object PlayFiMediaSessionHost {

    private val lock = Any()

    @Volatile
    private var mediaSession: MediaSession? = null

    @Volatile
    private var sessionCallback: MediaSession.Callback? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastPublishedPlaybackState: PlaybackState? = null

    @Volatile
    private var lastPublishedMetadata: MediaMetadata? = null

    @Volatile
    private var lastMetadataKey: String? = null

    @Volatile
    private var lastPlaybackStateKey: String? = null

    @Volatile
    private var lastPublishedTrackId: String? = null

    @Volatile
    private var lastPublishedSeekSeq: Long = -1L

    @Volatile
    private var lastPublishedAnchorSeq: Long = -1L

    @Volatile
    private var onSessionActionHandler: ((action: String, seekPosMs: Long) -> Unit)? = null

    fun setActionHandler(handler: ((action: String, seekPosMs: Long) -> Unit)?) {
        onSessionActionHandler = handler
    }

    fun ensureSession(context: Context): MediaSession? {
        val ctx = context.applicationContext
        synchronized(lock) {
            appContext = ctx
            val existing = mediaSession
            if (existing != null) {
                try {
                    if (!existing.isActive && !PlayFiPlaybackController.state.value.isSessionStopped) {
                        existing.isActive = true
                    }
                    existing.setSessionActivity(buildContentPendingIntent(ctx))
                    @Suppress("DEPRECATION")
                    existing.setMediaButtonReceiver(PlayFiPlaybackService.buildMediaButtonPendingIntent(ctx))
                } catch (_: Throwable) {
                }
                return existing
            }
            val callback = createCallback(ctx)
            val mainHandler = Handler(Looper.getMainLooper())
            val created = try {
                MediaSession(ctx, PlayFiPlaybackService.MEDIA_SESSION_TAG).apply {
                    setSessionActivity(buildContentPendingIntent(ctx))
                    @Suppress("DEPRECATION")
                    setMediaButtonReceiver(PlayFiPlaybackService.buildMediaButtonPendingIntent(ctx))
                    setCallback(callback, mainHandler)
                    isActive = true
                }
            } catch (_: Throwable) {
                null
            }
            mediaSession = created
            sessionCallback = if (created != null) callback else null
            resetPublicationCacheLocked()
            return created
        }
    }

    fun getOrNull(): MediaSession? = mediaSession

    internal val sessionCallbackForTesting: MediaSession.Callback?
        get() = sessionCallback

    val sessionToken: MediaSession.Token?
        get() = try {
            mediaSession?.sessionToken
        } catch (_: Throwable) {
            null
        }

    val isActive: Boolean
        get() = try {
            mediaSession?.isActive == true
        } catch (_: Throwable) {
            false
        }

    fun getPlaybackStateForTesting(): PlaybackState? = try {
        mediaSession?.controller?.playbackState ?: lastPublishedPlaybackState
    } catch (_: Throwable) {
        lastPublishedPlaybackState
    }

    fun getMetadataForTesting(): MediaMetadata? = try {
        mediaSession?.controller?.metadata ?: lastPublishedMetadata
    } catch (_: Throwable) {
        lastPublishedMetadata
    }

    fun createServiceScopedCallback(
        context: Context,
        isDestroyed: () -> Boolean,
    ): MediaSession.Callback {
        val ctx = context.applicationContext
        return object : MediaSession.Callback() {
            override fun onPlay() {
                if (isDestroyed()) return
                handleTransportAction(ctx, PlayFiPlaybackService.ACTION_PLAY, -1L)
            }

            override fun onPause() {
                if (isDestroyed()) return
                handleTransportAction(ctx, PlayFiPlaybackService.ACTION_PAUSE, -1L)
            }

            override fun onSkipToNext() {
                if (isDestroyed()) return
                handleTransportAction(ctx, PlayFiPlaybackService.ACTION_NEXT, -1L)
            }

            override fun onSkipToPrevious() {
                if (isDestroyed()) return
                handleTransportAction(ctx, PlayFiPlaybackService.ACTION_PREVIOUS, -1L)
            }

            override fun onSeekTo(pos: Long) {
                if (isDestroyed()) return
                handleTransportAction(ctx, ACTION_INTERNAL_SEEK, pos)
            }

            override fun onStop() {
                if (isDestroyed()) return
                handleTransportAction(ctx, PlayFiPlaybackService.ACTION_STOP, -1L)
            }

            override fun onCustomAction(action: String, extras: Bundle?) {
                if (isDestroyed()) return
                if (action == PlayFiPlaybackService.CUSTOM_ACTION_CLOSE) {
                    handleTransportAction(ctx, PlayFiPlaybackService.ACTION_STOP, -1L)
                }
            }
        }
    }

    private fun createCallback(ctx: Context): MediaSession.Callback {
        return object : MediaSession.Callback() {
            override fun onPlay() {
                handleTransportAction(ctx, PlayFiPlaybackService.ACTION_PLAY, -1L)
            }

            override fun onPause() {
                handleTransportAction(ctx, PlayFiPlaybackService.ACTION_PAUSE, -1L)
            }

            override fun onSkipToNext() {
                handleTransportAction(ctx, PlayFiPlaybackService.ACTION_NEXT, -1L)
            }

            override fun onSkipToPrevious() {
                handleTransportAction(ctx, PlayFiPlaybackService.ACTION_PREVIOUS, -1L)
            }

            override fun onSeekTo(pos: Long) {
                handleTransportAction(ctx, ACTION_INTERNAL_SEEK, pos)
            }

            override fun onStop() {
                handleTransportAction(ctx, PlayFiPlaybackService.ACTION_STOP, -1L)
            }

            override fun onCustomAction(action: String, extras: Bundle?) {
                if (action == PlayFiPlaybackService.CUSTOM_ACTION_CLOSE) {
                    handleTransportAction(ctx, PlayFiPlaybackService.ACTION_STOP, -1L)
                }
            }
        }
    }

    private fun handleTransportAction(ctx: Context, action: String, seekPosMs: Long) {
        val activeHandler = onSessionActionHandler
        if (activeHandler != null) {
            activeHandler(action, seekPosMs)
            return
        }
        // Service was destroyed while idle (process still alive): execute directly and revive service.
        PlayFiPlaybackController.ensureInitialized(ctx)
        when (action) {
            PlayFiPlaybackService.ACTION_STOP -> {
                PlayFiPlaybackService.cancelNotificationAndStopSession(ctx)
            }
            PlayFiPlaybackService.ACTION_PAUSE -> {
                PlayFiPlaybackController.pausePlayback(
                    fromUserStop = false,
                    reason = PauseReason.USER_PAUSE,
                )
                PlayFiPlaybackController.persistSession(synchronous = true, flushToDisk = true)
                PlayFiPlaybackService.postOrSyncPausedNotification(ctx)
            }
            PlayFiPlaybackService.ACTION_PLAY -> {
                PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
                val current = PlayFiPlaybackController.state.value
                if (!current.isSessionStopped && current.activeMediaItem != null) {
                    PlayFiPlaybackService.dispatchOrFallbackAction(
                        context = ctx,
                        action = PlayFiPlaybackService.ACTION_SYNC,
                        allowForegroundStart = current.isPlaying || current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT,
                    )
                }
            }
            PlayFiPlaybackService.ACTION_NEXT -> {
                PlayFiPlaybackController.nextTrack(notifyService = false)
                val current = PlayFiPlaybackController.state.value
                if (!current.isSessionStopped && current.activeMediaItem != null) {
                    PlayFiPlaybackService.dispatchOrFallbackAction(
                        context = ctx,
                        action = PlayFiPlaybackService.ACTION_SYNC,
                        allowForegroundStart = current.isPlaying || current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT,
                    )
                }
            }
            PlayFiPlaybackService.ACTION_PREVIOUS -> {
                PlayFiPlaybackController.previousTrack(notifyService = false)
                val current = PlayFiPlaybackController.state.value
                if (!current.isSessionStopped && current.activeMediaItem != null) {
                    PlayFiPlaybackService.dispatchOrFallbackAction(
                        context = ctx,
                        action = PlayFiPlaybackService.ACTION_SYNC,
                        allowForegroundStart = current.isPlaying || current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT,
                    )
                }
            }
            ACTION_INTERNAL_SEEK -> {
                if (seekPosMs >= 0L) {
                    PlayFiPlaybackController.seekToMs(seekPosMs)
                    PlayFiPlaybackService.postOrSyncPausedNotification(ctx)
                }
            }
        }
    }

    fun shouldPublishMetadata(metadataKey: String, trackChanged: Boolean): Boolean {
        return synchronized(lock) {
            trackChanged || metadataKey != lastMetadataKey
        }
    }

    fun publishMetadata(metadataKey: String, metadata: MediaMetadata) {
        synchronized(lock) {
            lastMetadataKey = metadataKey
            lastPublishedMetadata = metadata
            try {
                mediaSession?.setMetadata(metadata)
            } catch (_: Throwable) {
            }
        }
    }

    fun getLastPublishedStateInfo(): Triple<String?, Long, Long> = synchronized(lock) {
        Triple(lastPublishedTrackId, lastPublishedSeekSeq, lastPublishedAnchorSeq)
    }

    fun getLastPublishedPlaybackState(): PlaybackState? = lastPublishedPlaybackState

    fun getLastPlaybackStateKey(): String? = lastPlaybackStateKey

    fun publishPlaybackState(
        itemId: String,
        seekSeq: Long,
        anchorSeq: Long,
        playbackStateKey: String,
        playbackState: PlaybackState,
    ) {
        synchronized(lock) {
            lastPublishedTrackId = itemId
            lastPublishedSeekSeq = seekSeq
            lastPublishedAnchorSeq = anchorSeq
            lastPlaybackStateKey = playbackStateKey
            lastPublishedPlaybackState = playbackState
            try {
                mediaSession?.setPlaybackState(playbackState)
            } catch (_: Throwable) {
            }
        }
    }

    fun markStoppedAndRelease(positionMs: Long) {
        synchronized(lock) {
            onSessionActionHandler = null
            resetPublicationCacheLocked()
            val session = mediaSession
            mediaSession = null
            sessionCallback = null
            if (session != null) {
                try {
                    val stoppedState = PlaybackState.Builder()
                        .setState(PlaybackState.STATE_STOPPED, positionMs.coerceAtLeast(0L), 0f)
                        .build()
                    lastPublishedPlaybackState = stoppedState
                    session.setPlaybackState(stoppedState)
                    session.isActive = false
                } catch (_: Throwable) {
                }
                try {
                    session.release()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun releaseForTesting() {
        synchronized(lock) {
            onSessionActionHandler = null
            resetPublicationCacheLocked()
            lastPublishedPlaybackState = null
            val session = mediaSession
            mediaSession = null
            sessionCallback = null
            if (session != null) {
                try {
                    session.isActive = false
                    session.release()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun resetPublicationCacheLocked() {
        lastMetadataKey = null
        lastPlaybackStateKey = null
        lastPublishedTrackId = null
        lastPublishedSeekSeq = -1L
        lastPublishedAnchorSeq = -1L
        lastPublishedMetadata = null
    }

    fun buildContentPendingIntent(context: Context): PendingIntent {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(PlayFiPlaybackService.EXTRA_OPEN_AUDIO_PLAYER, true)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(context, REQUEST_CONTENT, openIntent, flags)
    }

    fun buildCloseCustomAction(context: Context): PlaybackState.CustomAction {
        return PlaybackState.CustomAction.Builder(
            PlayFiPlaybackService.CUSTOM_ACTION_CLOSE,
            context.getString(R.string.notif_action_stop),
            R.drawable.ic_notif_close,
        ).build()
    }

    const val ACTION_INTERNAL_SEEK = "com.tekinfine.playfi.internal.SEEK"
    private const val REQUEST_CONTENT = 100
}
