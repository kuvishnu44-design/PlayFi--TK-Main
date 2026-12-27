package com.example.service

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.model.MediaType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reliable Android Foreground Service for PlayFi background audio playback (Android 10–16+).
 *
 * Responsibilities:
 *  - Owns the MediaSession & lock-screen metadata/controls (with metadata caching to eliminate
 *    repeated Binder bitmap serialization and GC-induced audio cracking).
 *  - Posts & updates the persistent MediaStyle notification (artwork, title, artist,
 *    Previous, Play/Pause, Next, Close/Stop).
 *  - Delegates AudioFocus state transitions to the single process-wide PlayFiPlaybackController
 *    so external video playback never spawns competing focus requests or kills PlayFi.
 *  - Handles headphone disconnection (ACTION_AUDIO_BECOMING_NOISY).
 *  - Holds a partial WakeLock ONLY while audio is actively playing with screen off.
 *  - Keeps foreground active during transient focus interruptions and survives Recent Apps clearing.
 */
class PlayFiPlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateObserverJob: Job? = null

    private lateinit var notificationManager: NotificationManager
    private var mediaSession: MediaSession? = null
    internal var mediaSessionCallbackForTesting: MediaSession.Callback? = null
        private set
    private var wakeLock: PowerManager.WakeLock? = null

    private var isServiceDestroyed = false
    private var isForegroundActive = false
    private var lastArtworkResId: Int = 0
    private var cachedArtwork: Bitmap? = null
    @Volatile
    private var themedFallbackArtwork: Bitmap? = null
    private var artworkLoadJob: Job? = null
    private var lastRenderedKey: String? = null
    private var lastRenderedContentKey: String? = null
    private var lastMetadataKey: String? = null
    private var lastPlaybackStateKey: String? = null
    private var lastPublishedTrackId: String? = null
    private var lastPublishedSeekSeq: Long = -1L
    private var lastPublishedAnchorSeq: Long = -1L
    private var lastPublishedPlaybackState: PlaybackState? = null
    private var lastPublishedMetadata: MediaMetadata? = null

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (PlayFiPlaybackController.state.value.isPlaying) {
                    PlayFiPlaybackController.pausePlayback(
                        fromUserStop = false,
                        reason = PauseReason.BECOMING_NOISY,
                    )
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        PlayFiPlaybackController.ensureInitialized(applicationContext)
        PlayFiPlaybackController.isServiceRunning = true

        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        initWakeLock()
        renderThemedFallbackArtwork()
        initMediaSession()
        registerNoisyReceiver()
        observePlaybackState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (isServiceDestroyed) return START_NOT_STICKY
        PlayFiPlaybackController.ensureInitialized(applicationContext)
        initMediaSession()

        val action = intent?.action
        val startedAsFgsCandidate = action == ACTION_PLAY ||
            action == ACTION_NEXT ||
            action == ACTION_PREVIOUS ||
            action == ACTION_TOGGLE_PLAY_PAUSE ||
            action == ACTION_SYNC

        // Handle notification / transport action immediately
        when (action) {
            ACTION_PLAY -> {
                PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
            }
            ACTION_PAUSE -> {
                PlayFiPlaybackController.pausePlayback(
                    fromUserStop = false,
                    reason = PauseReason.USER_PAUSE,
                )
            }
            ACTION_TOGGLE_PLAY_PAUSE -> {
                if (PlayFiPlaybackController.state.value.isPlaying) {
                    PlayFiPlaybackController.pausePlayback(
                        fromUserStop = false,
                        reason = PauseReason.USER_PAUSE,
                    )
                } else {
                    PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
                }
            }
            ACTION_NEXT -> {
                PlayFiPlaybackController.nextTrack(notifyService = false)
            }
            ACTION_PREVIOUS -> {
                PlayFiPlaybackController.previousTrack(notifyService = false)
            }
            ACTION_STOP -> {
                handleExplicitStop()
                return START_NOT_STICKY
            }
            ACTION_SYNC, null -> {
                // Focus is already managed centrally by PlayFiPlaybackController
            }
        }

        val current = PlayFiPlaybackController.state.value
        if (current.isSessionStopped || current.activeMediaItem == null) {
            // Still promote briefly if started via startForegroundService on Android 8+ to satisfy contract
            if (startedAsFgsCandidate && !isForegroundActive) {
                runCatching { buildNotification(current) }.getOrNull()?.let { promoteToForeground(it) }
            }
            handleExplicitStop()
            return START_NOT_STICKY
        }

        val shouldStayForeground = current.isPlaying ||
            current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT
        if (startedAsFgsCandidate && !isForegroundActive && !shouldStayForeground) {
            // Satisfy Android 8+ startForegroundService contract before detaching into a paused notification
            runCatching { buildNotification(current) }.getOrNull()?.let { promoteToForeground(it) }
        }
        syncSessionAndNotification(current, forceForeground = shouldStayForeground)
        // Stay START_STICKY whenever a session is active (playing or interrupted/paused)
        // so external video playback never causes the OS to abandon PlayFi's service.
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (isServiceDestroyed) return
        val current = PlayFiPlaybackController.state.value
        // Persist position & queue synchronously when user clears Recent Apps / RAM
        PlayFiPlaybackController.persistSession(synchronous = true)
        if (current.isPlaying && current.isAudioBackgroundPlayback) {
            // Keep foreground playback alive when the user swipes PlayFi away from Recents
            syncSessionAndNotification(current, forceForeground = true)
        } else if (current.isSessionStopped) {
            handleExplicitStop()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isServiceDestroyed = true
        PlayFiPlaybackController.persistSession(synchronous = true)
        PlayFiPlaybackController.isServiceRunning = false
        stateObserverJob?.cancel()
        serviceScope.cancel()
        releaseWakeLock()
        unregisterNoisyReceiver()
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Throwable) {
        }
        mediaSession = null
        mediaSessionCallbackForTesting = null
        isForegroundActive = false
        artworkLoadJob?.cancel()
        artworkLoadJob = null
        cachedArtwork = null
        themedFallbackArtwork = null
        lastArtworkKey = ""
        inFlightArtworkKey = ""
        missingStorageArtworkUris.clear()
        lastMetadataKey = null
        lastPlaybackStateKey = null
        lastRenderedKey = null
        lastRenderedContentKey = null
        lastPublishedTrackId = null
        lastPublishedSeekSeq = -1L
        lastPublishedAnchorSeq = -1L
        lastPublishedPlaybackState = null
        lastPublishedMetadata = null
        super.onDestroy()
    }

    private fun initMediaSession() {
        if (mediaSession != null || isServiceDestroyed) return
        val callback = object : MediaSession.Callback() {
            override fun onPlay() {
                if (isServiceDestroyed) return
                PlayFiPlaybackController.ensureInitialized(applicationContext)
                PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
                val current = PlayFiPlaybackController.state.value
                if (!current.isSessionStopped) {
                    syncSessionAndNotification(
                        current,
                        forceForeground = current.isPlaying || current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT,
                    )
                }
            }

            override fun onPause() {
                if (isServiceDestroyed) return
                PlayFiPlaybackController.ensureInitialized(applicationContext)
                PlayFiPlaybackController.pausePlayback(
                    fromUserStop = false,
                    reason = PauseReason.USER_PAUSE,
                )
                val current = PlayFiPlaybackController.state.value
                if (!current.isSessionStopped) {
                    syncSessionAndNotification(current, forceForeground = false)
                }
            }

            override fun onSkipToNext() {
                if (isServiceDestroyed) return
                PlayFiPlaybackController.ensureInitialized(applicationContext)
                PlayFiPlaybackController.nextTrack(notifyService = false)
                val current = PlayFiPlaybackController.state.value
                if (!current.isSessionStopped) {
                    syncSessionAndNotification(
                        current,
                        forceForeground = current.isPlaying || current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT,
                    )
                }
            }

            override fun onSkipToPrevious() {
                if (isServiceDestroyed) return
                PlayFiPlaybackController.ensureInitialized(applicationContext)
                PlayFiPlaybackController.previousTrack(notifyService = false)
                val current = PlayFiPlaybackController.state.value
                if (!current.isSessionStopped) {
                    syncSessionAndNotification(
                        current,
                        forceForeground = current.isPlaying || current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT,
                    )
                }
            }

            override fun onSeekTo(pos: Long) {
                if (isServiceDestroyed) return
                PlayFiPlaybackController.ensureInitialized(applicationContext)
                PlayFiPlaybackController.seekToMs(pos)
                val current = PlayFiPlaybackController.state.value
                if (!current.isSessionStopped) {
                    syncSessionAndNotification(
                        current,
                        forceForeground = current.isPlaying || current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT,
                    )
                }
            }

            override fun onStop() {
                if (isServiceDestroyed) return
                handleExplicitStop()
            }

            override fun onCustomAction(action: String, extras: Bundle?) {
                if (isServiceDestroyed) return
                if (action == CUSTOM_ACTION_CLOSE) {
                    handleExplicitStop()
                }
            }
        }
        mediaSessionCallbackForTesting = callback
        mediaSession = try {
            MediaSession(this, MEDIA_SESSION_TAG).apply {
                setSessionActivity(buildContentPendingIntent())
                setCallback(callback)
                isActive = true
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun observePlaybackState() {
        stateObserverJob?.cancel()
        stateObserverJob = serviceScope.launch {
            PlayFiPlaybackController.state.collectLatest { snapshot ->
                if (isServiceDestroyed) return@collectLatest
                if (snapshot.isSessionStopped) {
                    if (isForegroundActive || lastRenderedKey != null) {
                        handleExplicitStop()
                    }
                    return@collectLatest
                }
                // Keep foreground alive during active playback and transient interruptions
                // so external video previews or short focus losses never kill PlayFi.
                val keepForeground = snapshot.isAudioBackgroundPlayback &&
                    (snapshot.isPlaying || snapshot.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT)
                syncSessionAndNotification(snapshot, forceForeground = keepForeground)
            }
        }
    }

    private fun syncSessionAndNotification(snapshot: PlaybackSnapshot, forceForeground: Boolean) {
        if (isServiceDestroyed) return
        val item = snapshot.activeMediaItem ?: return
        val session = mediaSession ?: run {
            initMediaSession()
            mediaSession
        } ?: return

        val durationMs = if (snapshot.activeDurationMs > 0L && snapshot.activeMediaItem?.id == item.id) {
            snapshot.activeDurationMs
        } else {
            item.durationSeconds.coerceAtLeast(0).toLong() * 1000L
        }
        val durationSec = if (durationMs > 0L) {
            ((durationMs + 500L) / 1000L).toInt().coerceAtLeast(1)
        } else {
            item.durationSeconds.coerceAtLeast(0)
        }
        val clampedPosMs = if (durationMs > 0L) {
            snapshot.positionMs.coerceIn(0L, durationMs)
        } else {
            snapshot.positionMs.coerceAtLeast(0L)
        }
        val progressSec = if (durationSec > 0) {
            (clampedPosMs / 1000L).toInt().coerceIn(0, durationSec)
        } else {
            (clampedPosMs / 1000L).toInt().coerceAtLeast(0)
        }

        val trackChanged = lastPublishedTrackId != item.id
        val seekChanged = lastPublishedSeekSeq != snapshot.seekRequestSeq
        val anchorChanged = lastPublishedAnchorSeq != snapshot.playbackAnchorSeq
        val artwork = resolveArtwork(
            itemId = item.id,
            resId = item.thumbnailRes,
            storageUri = item.storageUri,
        )
        val currentArtworkTag = if (artwork != null && !artwork.isRecycled) lastArtworkKey else "none"

        // Ensure MediaSession stays active whenever a session exists (including paused after focus loss)
        try {
            if (!session.isActive && !snapshot.isSessionStopped) {
                session.isActive = true
            }
        } catch (_: Throwable) {
        }

        // 1. Update MediaSession metadata whenever song, title/artist/album, duration, or artwork changes.
        // Send METADATA_KEY_ALBUM_ART once (avoiding double Binder bitmap serialization).
        val metadataKey = "${item.id}|${item.title}|${item.artistOrChannel}|${item.folder}|$durationMs|${item.thumbnailRes}|${item.storageUri.orEmpty()}|$currentArtworkTag"
        if (trackChanged || metadataKey != lastMetadataKey) {
            lastMetadataKey = metadataKey
            val metadata = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, item.id)
                .putString(MediaMetadata.METADATA_KEY_TITLE, item.title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, item.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, item.artistOrChannel)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, item.artistOrChannel)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, item.folder)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
                .apply {
                    if (artwork != null && !artwork.isRecycled) {
                        putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork)
                    }
                }
                .build()
            lastPublishedMetadata = metadata
            try {
                session.setMetadata(metadata)
            } catch (_: Throwable) {
                // MediaSession may be invalidated concurrently during rapid focus/lifecycle transitions
            }
        }

        val isScreenInteractive = try {
            getSystemService(PowerManager::class.java)?.isInteractive ?: true
        } catch (_: Throwable) {
            true
        }

        // 2. Publish PlaybackState with explicit SystemClock.elapsedRealtime() anchor whenever:
        //    - song changes (even if both tracks start at 0s!),
        //    - manual seek occurs (even within the same second!),
        //    - real audio engine finishes preparing/prefilling/seeking and begins audible output,
        //    - actual playback position drifts from MediaSession's extrapolated position,
        //    - playing/paused state, speed, duration, or pause reason changes.
        //    When steady-state playback tracks extrapolated time within tolerance, we skip
        //    redundant per-second Binder IPC to keep 1 GB RAM devices & Reverb stutter-free.
        val stateCode = when {
            snapshot.isSessionStopped -> PlaybackState.STATE_STOPPED
            snapshot.isPlaying -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val prevState = lastPublishedPlaybackState
        val extrapolatedPosMs = when {
            prevState == null -> -1L
            prevState.state == PlaybackState.STATE_PLAYING && prevState.playbackSpeed > 0f -> {
                val dtMs = (nowElapsedMs - prevState.lastPositionUpdateTime).coerceAtLeast(0L)
                (prevState.position + (dtMs * prevState.playbackSpeed).toLong()).coerceAtLeast(0L)
            }
            else -> prevState.position
        }
        val positionDriftMs = if (extrapolatedPosMs >= 0L) {
            kotlin.math.abs(clampedPosMs - extrapolatedPosMs)
        } else {
            Long.MAX_VALUE
        }
        val driftThresholdMs = if (snapshot.isPlaying) {
            PLAYBACK_STATE_PLAYING_DRIFT_RESYNC_MS
        } else {
            PLAYBACK_STATE_PAUSED_DRIFT_RESYNC_MS
        }
        val positionDrifted = positionDriftMs >= driftThresholdMs

        val playbackStateKey = "${item.id}|$stateCode|$durationMs|${snapshot.playbackSpeed}|${snapshot.pauseReason}|${snapshot.seekRequestSeq}"
        if (trackChanged || seekChanged || anchorChanged || positionDrifted || playbackStateKey != lastPlaybackStateKey) {
            lastPlaybackStateKey = playbackStateKey
            lastPublishedTrackId = item.id
            lastPublishedSeekSeq = snapshot.seekRequestSeq
            lastPublishedAnchorSeq = snapshot.playbackAnchorSeq
            val closeCustomAction = PlaybackState.CustomAction.Builder(
                CUSTOM_ACTION_CLOSE,
                getString(R.string.notif_action_stop),
                R.drawable.ic_notif_close,
            ).build()

            val effectiveSpeed = if (snapshot.isPlaying) snapshot.playbackSpeed else 0f
            val playbackState = PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_SEEK_TO or
                        PlaybackState.ACTION_STOP,
                )
                .addCustomAction(closeCustomAction)
                .setState(
                    stateCode,
                    clampedPosMs,
                    effectiveSpeed,
                    nowElapsedMs,
                )
                .build()
            lastPublishedPlaybackState = playbackState
            try {
                session.setPlaybackState(playbackState)
            } catch (_: Throwable) {
                // MediaSession may be invalidated concurrently during rapid focus/lifecycle transitions
            }
        }

        // Acquire WakeLock only while actively playing audio
        if (snapshot.isPlaying && snapshot.isAudioBackgroundPlayback) {
            acquireWakeLock()
        } else {
            releaseWakeLock()
        }

        // 3. Post/refresh notification immediately on song change, artwork update, play/pause toggle,
        //    duration update, seek, and foreground promotion. Suppress progress-only notification
        //    rebuilds while the screen is off to eliminate background Binder IPC and GC churn.
        val contentKey = "${item.id}|${item.title}|${item.artistOrChannel}|$durationSec|${item.thumbnailRes}|${item.storageUri.orEmpty()}|${snapshot.isPlaying}|${snapshot.pauseReason}|$currentArtworkTag"
        val renderKey = "$contentKey|$progressSec|${snapshot.seekRequestSeq}"
        val contentChanged = contentKey != lastRenderedContentKey
        val shouldPost = trackChanged ||
            contentChanged ||
            seekChanged ||
            (forceForeground && !isForegroundActive) ||
            (isScreenInteractive && renderKey != lastRenderedKey)
        if (!shouldPost) return
        lastRenderedContentKey = contentKey
        lastRenderedKey = renderKey

        val notification = try {
            buildNotification(
                snapshot = snapshot,
                artwork = artwork,
                progressSec = progressSec,
                durationSec = durationSec,
            )
        } catch (_: Throwable) {
            // Retry without large icon if artwork was recycled concurrently under memory pressure
            runCatching {
                buildNotification(
                    snapshot = snapshot,
                    artwork = null,
                    progressSec = progressSec,
                    durationSec = durationSec,
                )
            }.getOrNull() ?: return
        }
        if (forceForeground || snapshot.isPlaying) {
            if (!isForegroundActive) {
                promoteToForeground(notification)
            } else {
                try {
                    notificationManager.notify(NOTIFICATION_ID, notification)
                } catch (_: Throwable) {
                    // Notification permission denied on Android 13+ or transient Binder failure
                }
            }
        } else {
            // Keep notification visible while paused so user can resume from lock screen/shade,
            // while allowing swipe-away if they choose to dismiss it.
            if (isForegroundActive) {
                try {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                } catch (_: Throwable) {
                } finally {
                    isForegroundActive = false
                }
            }
            try {
                notificationManager.notify(NOTIFICATION_ID, notification)
            } catch (_: Throwable) {
                // Notification permission denied on Android 13+ or transient Binder failure
            }
        }
    }

    private fun buildNotification(
        snapshot: PlaybackSnapshot,
        artwork: Bitmap? = snapshot.activeMediaItem?.let { item ->
            resolveArtwork(item.id, item.thumbnailRes, item.storageUri)
        },
        progressSec: Int = snapshot.positionSeconds.coerceAtLeast(0),
        durationSec: Int = (snapshot.activeMediaItem?.durationSeconds ?: 0).coerceAtLeast(0),
    ): Notification {
        val item = snapshot.activeMediaItem
        val artist = item?.artistOrChannel?.trim().orEmpty()
        val safeMax = durationSec.coerceAtLeast(0)
        val safeProgress = if (safeMax > 0) progressSec.coerceIn(0, safeMax) else 0

        val prevAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_notif_previous),
            getString(R.string.notif_action_previous),
            buildServicePendingIntent(ACTION_PREVIOUS, REQUEST_PREVIOUS, useForegroundService = true),
        ).build()

        val playPauseAction = if (snapshot.isPlaying) {
            Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_notif_pause),
                getString(R.string.notif_action_pause),
                buildServicePendingIntent(ACTION_PAUSE, REQUEST_PAUSE, useForegroundService = false),
            ).build()
        } else {
            Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_notif_play),
                getString(R.string.notif_action_play),
                buildServicePendingIntent(ACTION_PLAY, REQUEST_PLAY, useForegroundService = true),
            ).build()
        }

        val nextAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_notif_next),
            getString(R.string.notif_action_next),
            buildServicePendingIntent(ACTION_NEXT, REQUEST_NEXT, useForegroundService = true),
        ).build()

        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_notif_close),
            getString(R.string.notif_action_stop),
            buildServicePendingIntent(ACTION_STOP, REQUEST_STOP, useForegroundService = false),
        ).build()

        val mediaStyle = Notification.MediaStyle()
            .apply {
                mediaSession?.sessionToken?.let { setMediaSession(it) }
            }
            .setShowActionsInCompactView(0, 1, 2)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val themeColor = ContextCompat.getColor(this, R.color.playfi_notif_bg)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setColorized(true)
        }

        builder
            .setSmallIcon(R.drawable.ic_notif_playfi)
            .setColor(themeColor)
            .setContentTitle(item?.title ?: getString(R.string.app_name))
            .setLargeIcon(artwork?.takeUnless { it.isRecycled })
            .setContentIntent(buildContentPendingIntent())
            .setDeleteIntent(buildServicePendingIntent(ACTION_STOP, REQUEST_DELETE, useForegroundService = false))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(snapshot.isPlaying)
            .setProgress(safeMax, safeProgress, false)
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .addAction(stopAction)
            .setStyle(mediaStyle)

        if (artist.isNotEmpty()) {
            builder.setContentText(artist)
        }

        return builder.build()
    }

    private fun promoteToForeground(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundActive = true
        } catch (t: Throwable) {
            // Gracefully handle Android 12+ ForegroundServiceStartNotAllowedException & OEM/API 14+ restrictions
            isForegroundActive = false
            if ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t is ForegroundServiceStartNotAllowedException) ||
                t is SecurityException ||
                t is IllegalStateException
            ) {
                try {
                    notificationManager.notify(NOTIFICATION_ID, notification)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun handleExplicitStop() {
        isForegroundActive = false
        val current = PlayFiPlaybackController.state.value
        if (!current.isSessionStopped || current.pauseReason != PauseReason.STOPPED) {
            PlayFiPlaybackController.pausePlayback(fromUserStop = true, reason = PauseReason.STOPPED)
        }
        val stoppedSnapshot = PlayFiPlaybackController.state.value
        releaseWakeLock()
        artworkLoadJob?.cancel()
        artworkLoadJob = null
        inFlightArtworkKey = ""
        missingStorageArtworkUris.clear()
        cachedArtwork = null
        lastArtworkKey = ""
        lastRenderedKey = null
        lastRenderedContentKey = null
        lastMetadataKey = null
        lastPlaybackStateKey = null
        lastPublishedTrackId = null
        lastPublishedSeekSeq = -1L
        lastPublishedAnchorSeq = -1L
        lastPublishedMetadata = null
        try {
            val stoppedState = PlaybackState.Builder()
                .setState(PlaybackState.STATE_STOPPED, stoppedSnapshot.positionMs, 0f)
                .build()
            lastPublishedPlaybackState = stoppedState
            mediaSession?.setPlaybackState(stoppedState)
            mediaSession?.isActive = false
        } catch (_: Throwable) {
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            notificationManager.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
        try {
            stopSelf()
        } catch (_: Throwable) {
        }
    }

    private fun buildContentPendingIntent(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_AUDIO_PLAYER, true)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(this, REQUEST_CONTENT, openIntent, flags)
    }

    private fun buildServicePendingIntent(
        action: String,
        requestCode: Int,
        useForegroundService: Boolean = false,
    ): PendingIntent {
        val intent = Intent(this, PlayFiPlaybackService::class.java).apply {
            setPackage(packageName)
            this.action = action
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (useForegroundService && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this, requestCode, intent, flags)
        }
    }

    internal fun isMediaSessionValidAndActiveForTesting(): Boolean =
        mediaSession?.isActive == true

    internal fun getMediaSessionTokenForTesting(): MediaSession.Token? =
        mediaSession?.sessionToken

    internal fun getMediaSessionPlaybackStateForTesting(): PlaybackState? =
        mediaSession?.controller?.playbackState ?: lastPublishedPlaybackState

    internal fun getMediaSessionMetadataForTesting(): MediaMetadata? =
        mediaSession?.controller?.metadata ?: lastPublishedMetadata

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel_playback_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = getString(R.string.notif_channel_playback_desc)
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                notificationManager.createNotificationChannel(channel)
            } catch (_: Throwable) {
            }
        }
    }

    private var lastArtworkKey: String = ""
    private var inFlightArtworkKey: String = ""
    private val missingStorageArtworkUris = LinkedHashSet<String>()

    private fun recordMissingStorageArtwork(uriKey: String) {
        if (uriKey.isEmpty()) return
        missingStorageArtworkUris.remove(uriKey)
        missingStorageArtworkUris.add(uriKey)
        while (missingStorageArtworkUris.size > MAX_MISSING_ARTWORK_CACHE) {
            val eldest = missingStorageArtworkUris.iterator().next()
            missingStorageArtworkUris.remove(eldest)
        }
    }

    private fun toNotificationSafeBitmap(bitmap: Bitmap?): Bitmap? {
        if (bitmap == null || bitmap.isRecycled) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
            return try {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                null
            }
        }
        return bitmap
    }

    private fun resolveArtwork(itemId: String, resId: Int, storageUri: String? = null): Bitmap? {
        val cachedStorageBmp = if (!storageUri.isNullOrBlank()) {
            try {
                com.example.ui.components.MediaThumbnailCache.get("$storageUri@256x256")
                    ?: com.example.ui.components.MediaThumbnailCache.get("$storageUri@360x360")
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }?.takeUnless { it.isRecycled }
        val key = when {
            !storageUri.isNullOrBlank() -> "storage:$storageUri"
            resId != 0 && resId != R.drawable.ic_playfi_mark -> "res:$resId"
            else -> "themed_fallback"
        }
        val hasCustomResFallback = resId != 0 && resId != R.drawable.ic_playfi_mark
        if (key == "themed_fallback" || (key.startsWith("storage:") && !hasCustomResFallback && key in missingStorageArtworkUris)) {
            val fallback = renderThemedFallbackArtwork()
            if (fallback != null && !fallback.isRecycled) {
                artworkLoadJob?.cancel()
                inFlightArtworkKey = ""
                lastArtworkKey = "themed_fallback"
                lastArtworkResId = resId
                cachedArtwork = fallback
                return fallback
            }
        }
        if (key == lastArtworkKey) {
            val existing = cachedArtwork
            if (existing != null && !existing.isRecycled) return existing
        }
        if (cachedStorageBmp != null) {
            val safeBmp = toNotificationSafeBitmap(cachedStorageBmp)
            if (safeBmp != null) {
                missingStorageArtworkUris.remove(key)
                artworkLoadJob?.cancel()
                inFlightArtworkKey = ""
                lastArtworkKey = key
                lastArtworkResId = resId
                cachedArtwork = safeBmp
                return safeBmp
            }
        }
        // Immediately replace the previous song's bitmap with PlayFi's stable pre-warmed fallback
        // artwork so stale art never leaks AND colorized MediaStyle notifications never drop
        // largeIcon/METADATA_KEY_ALBUM_ART to null mid-transition (preventing brightness flashes).
        val placeholder = renderThemedFallbackArtwork()
        if (key != lastArtworkKey) {
            cachedArtwork = placeholder
            lastArtworkKey = if (placeholder != null) "themed_fallback" else ""
        }
        if (inFlightArtworkKey != key) {
            inFlightArtworkKey = key
            artworkLoadJob?.cancel()
            artworkLoadJob = serviceScope.launch {
                val decodedRaw = if (!storageUri.isNullOrBlank()) {
                    val embedded = try {
                        com.example.ui.components.MediaThumbnailCache.load(
                            context = applicationContext,
                            uriString = storageUri,
                            mediaType = MediaType.AUDIO,
                            widthPx = 256,
                            heightPx = 256,
                        )
                    } catch (_: Throwable) {
                        null
                    }
                    if (embedded != null) {
                        toNotificationSafeBitmap(embedded)
                    } else if (hasCustomResFallback) {
                        withContext(Dispatchers.Default) {
                            try {
                                decodeScaledResource(resId, 256)
                            } catch (_: Throwable) {
                                null
                            }
                        }
                    } else {
                        null
                    }
                } else {
                    withContext(Dispatchers.Default) {
                        if (hasCustomResFallback) {
                            try {
                                decodeScaledResource(resId, 256)
                            } catch (_: Throwable) {
                                null
                            }
                        } else {
                            null
                        }
                    }
                }
                if (isServiceDestroyed || inFlightArtworkKey != key) return@launch
                inFlightArtworkKey = ""
                val latest = PlayFiPlaybackController.state.value
                if (latest.isSessionStopped || latest.activeMediaItem?.id != itemId) return@launch
                if (decodedRaw != null && !decodedRaw.isRecycled) {
                    missingStorageArtworkUris.remove(key)
                    lastArtworkKey = key
                    lastArtworkResId = resId
                    cachedArtwork = decodedRaw
                    val keepFg = latest.isAudioBackgroundPlayback &&
                        (latest.isPlaying || latest.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT)
                    syncSessionAndNotification(latest, forceForeground = keepFg)
                } else {
                    if (key.startsWith("storage:") && !hasCustomResFallback) {
                        recordMissingStorageArtwork(key)
                    }
                    // Skip redundant notify()/setMetadata() if the stable themed fallback is already shown.
                    if (lastArtworkKey != "themed_fallback" || cachedArtwork == null || cachedArtwork?.isRecycled == true) {
                        val fallback = renderThemedFallbackArtwork()
                        if (fallback != null && !fallback.isRecycled) {
                            lastArtworkKey = "themed_fallback"
                            lastArtworkResId = resId
                            cachedArtwork = fallback
                            val keepFg = latest.isAudioBackgroundPlayback &&
                                (latest.isPlaying || latest.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT)
                            syncSessionAndNotification(latest, forceForeground = keepFg)
                        }
                    }
                }
            }
        }
        return placeholder
    }

    private fun decodeScaledResource(resId: Int, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(resources, resId, bounds)
        val outW = bounds.outWidth
        val outH = bounds.outHeight
        if (outW <= 0 || outH <= 0) return null
        var inSampleSize = 1
        while ((outW / (inSampleSize * 2)) >= targetPx && (outH / (inSampleSize * 2)) >= targetPx) {
            inSampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            this.inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeResource(resources, resId, opts)
    }

    /**
     * Renders a compact PlayFi deep-cobalt branded artwork card (256x256 RGB_565 = 128 KB)
     * when a track lacks embedded cover art, minimizing RAM and Binder IPC on 1 GB RAM devices.
     */
    private fun renderThemedFallbackArtwork(): Bitmap? {
        themedFallbackArtwork?.takeUnless { it.isRecycled }?.let { return it }
        var mark: Bitmap? = null
        return try {
            val size = 256
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            val canvas = Canvas(bitmap)
            val bgBlack = ContextCompat.getColor(this, R.color.playfi_notif_bg_black)
            val bgMid = ContextCompat.getColor(this, R.color.playfi_notif_bg_mid)
            val bgGlow = ContextCompat.getColor(this, R.color.playfi_notif_bg)
            val accentBlue = ContextCompat.getColor(this, R.color.playfi_blue)

            val gradientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    size * 0.5f,
                    size * 0.36f,
                    size * 0.78f,
                    intArrayOf(accentBlue, bgGlow, bgMid, bgBlack),
                    floatArrayOf(0f, 0.35f, 0.72f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), gradientPaint)

            mark = BitmapFactory.decodeResource(resources, R.drawable.ic_playfi_mark)
            if (mark != null) {
                val inset = (size * 0.24f).toInt()
                val dst = Rect(inset, inset, size - inset, size - inset)
                canvas.drawBitmap(mark, null, dst, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            }
            themedFallbackArtwork = bitmap
            bitmap
        } catch (_: Throwable) {
            null
        } finally {
            try {
                if (mark != null && !mark.isRecycled) mark.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Reclaim UI thumbnail cache memory under pressure without interrupting background playback or DSP.
        try {
            com.example.ui.components.MediaThumbnailCache.trimMemory(level)
        } catch (_: Throwable) {
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL && !isForegroundActive) {
            cachedArtwork = null
            themedFallbackArtwork = null
            missingStorageArtworkUris.clear()
            lastArtworkKey = ""
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        try {
            com.example.ui.components.MediaThumbnailCache.clear()
        } catch (_: Throwable) {
        }
        if (!isForegroundActive) {
            cachedArtwork = null
            themedFallbackArtwork = null
            missingStorageArtworkUris.clear()
            lastArtworkKey = ""
        }
    }

    private fun initWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PlayFi:PlaybackWakeLock").apply {
            setReferenceCounted(false)
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(4L * 60L * 60L * 1000L) // Safe 4-hour upper bound
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun registerNoisyReceiver() {
        try {
            ContextCompat.registerReceiver(
                this,
                becomingNoisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        } catch (_: Throwable) {
        }
    }

    private fun unregisterNoisyReceiver() {
        try {
            unregisterReceiver(becomingNoisyReceiver)
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val CHANNEL_ID = "playfi_playback_channel"
        const val NOTIFICATION_ID = 4001
        const val MEDIA_SESSION_TAG = "PlayFiMediaSession"

        const val ACTION_PLAY = "com.tekinfine.playfi.action.PLAY"
        const val ACTION_PAUSE = "com.tekinfine.playfi.action.PAUSE"
        const val ACTION_TOGGLE_PLAY_PAUSE = "com.tekinfine.playfi.action.TOGGLE_PLAY_PAUSE"
        const val ACTION_NEXT = "com.tekinfine.playfi.action.NEXT"
        const val ACTION_PREVIOUS = "com.tekinfine.playfi.action.PREVIOUS"
        const val ACTION_STOP = "com.tekinfine.playfi.action.STOP"
        const val ACTION_SYNC = "com.tekinfine.playfi.action.SYNC"
        const val CUSTOM_ACTION_CLOSE = "com.tekinfine.playfi.custom.CLOSE"

        const val EXTRA_OPEN_AUDIO_PLAYER = "extra_open_audio_player"

        private const val REQUEST_CONTENT = 100
        private const val REQUEST_PREVIOUS = 101
        private const val REQUEST_PLAY = 102
        private const val REQUEST_PAUSE = 103
        private const val REQUEST_NEXT = 104
        private const val REQUEST_STOP = 105
        private const val REQUEST_DELETE = 106
        private const val PLAYBACK_STATE_PLAYING_DRIFT_RESYNC_MS = 1_000L
        private const val PLAYBACK_STATE_PAUSED_DRIFT_RESYNC_MS = 250L
        private const val MAX_MISSING_ARTWORK_CACHE = 256
    }
}
