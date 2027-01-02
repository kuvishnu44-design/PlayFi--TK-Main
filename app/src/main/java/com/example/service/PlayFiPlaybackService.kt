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
import java.util.concurrent.atomic.AtomicLong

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
 *  - Handles headphone/USB disconnection (ACTION_AUDIO_BECOMING_NOISY) by routing to the built-in speaker.
 *  - Holds a partial WakeLock ONLY while audio is actively playing with screen off.
 *  - Keeps foreground active during transient focus interruptions and survives Recent Apps clearing.
 */
class PlayFiPlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateObserverJob: Job? = null

    private lateinit var notificationManager: NotificationManager
    internal var mediaSessionCallbackForTesting: MediaSession.Callback? = null
        private set
    private var wakeLock: PowerManager.WakeLock? = null

    private var instanceGeneration: Long = 0L
    private var isServiceDestroyed = false
    private var isForegroundActive = false
    private var lastArtworkResId: Int = 0
    private var cachedArtwork: Bitmap? = null
    @Volatile
    private var themedFallbackArtwork: Bitmap? = null
    private var artworkLoadJob: Job? = null
    private var lastRenderedKey: String? = null
    private var lastRenderedContentKey: String? = null

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                PlayFiPlaybackController.handleOutputBecomingNoisy()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        instanceGeneration = activeGenerationCounter.incrementAndGet()
        activeServiceGeneration = instanceGeneration
        PlayFiPlaybackController.ensureInitialized(applicationContext)
        PlayFiPlaybackController.isServiceRunning = true

        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel(this)
        initWakeLock()
        renderThemedFallbackArtwork()
        initMediaSession()
        registerNoisyReceiver()
        observePlaybackState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (isServiceDestroyed) return START_NOT_STICKY
        activeServiceGeneration = instanceGeneration
        PlayFiPlaybackController.isServiceRunning = true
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
        if (!current.hasLiveSession || current.activeMediaItem == null) {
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
        val keepAudioAlive = current.isPlaying && current.isAudioBackgroundPlayback
        // Update SharedPreferences synchronously without Main-thread fsync() stall while audio plays
        PlayFiPlaybackController.persistSession(synchronous = true, flushToDisk = !keepAudioAlive)
        if (keepAudioAlive) {
            // Force a fresh foreground notification update when the user swipes PlayFi away from Recents
            lastRenderedKey = null
            lastRenderedContentKey = null
            syncSessionAndNotification(current, forceForeground = true)
        } else if (current.hasLiveSession && current.activeMediaItem != null && current.isAudioBackgroundPlayback) {
            lastRenderedKey = null
            lastRenderedContentKey = null
            syncSessionAndNotification(current, forceForeground = false)
        } else if (!current.hasLiveSession) {
            handleExplicitStop()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isServiceDestroyed = true
        PlayFiPlaybackController.persistSession(synchronous = true, flushToDisk = true)
        val isCurrentActiveInstance = activeServiceGeneration == instanceGeneration
        if (isCurrentActiveInstance) {
            PlayFiPlaybackController.isServiceRunning = false
            PlayFiMediaSessionHost.setActionHandler(null)
            if (!PlayFiPlaybackController.state.value.hasLiveSession) {
                PlayFiMediaSessionHost.markStoppedAndRelease(PlayFiPlaybackController.state.value.positionMs)
            }
        }
        stateObserverJob?.cancel()
        serviceScope.cancel()
        releaseWakeLock()
        unregisterNoisyReceiver()
        mediaSessionCallbackForTesting = null
        isForegroundActive = false
        artworkLoadJob?.cancel()
        artworkLoadJob = null
        cachedArtwork = null
        themedFallbackArtwork = null
        lastArtworkKey = ""
        inFlightArtworkKey = ""
        missingStorageArtworkUris.clear()
        lastRenderedKey = null
        lastRenderedContentKey = null
        super.onDestroy()
    }

    private fun initMediaSession() {
        if (isServiceDestroyed) return
        PlayFiMediaSessionHost.ensureSession(applicationContext)
        PlayFiMediaSessionHost.setActionHandler { action, seekPosMs ->
            if (isServiceDestroyed) return@setActionHandler
            PlayFiPlaybackController.ensureInitialized(applicationContext)
            when (action) {
                ACTION_PLAY -> {
                    PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
                    val current = PlayFiPlaybackController.state.value
                    if (current.hasLiveSession) {
                        syncSessionAndNotification(
                            current,
                            forceForeground = current.isPlaying || current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT,
                        )
                    }
                }
                ACTION_PAUSE -> {
                    PlayFiPlaybackController.pausePlayback(
                        fromUserStop = false,
                        reason = PauseReason.USER_PAUSE,
                    )
                    val current = PlayFiPlaybackController.state.value
                    if (current.hasLiveSession) {
                        syncSessionAndNotification(current, forceForeground = false)
                    }
                }
                ACTION_NEXT -> {
                    PlayFiPlaybackController.nextTrack(notifyService = false)
                    val current = PlayFiPlaybackController.state.value
                    if (current.hasLiveSession) {
                        syncSessionAndNotification(
                            current,
                            forceForeground = current.isPlaying || current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT,
                        )
                    }
                }
                ACTION_PREVIOUS -> {
                    PlayFiPlaybackController.previousTrack(notifyService = false)
                    val current = PlayFiPlaybackController.state.value
                    if (current.hasLiveSession) {
                        syncSessionAndNotification(
                            current,
                            forceForeground = current.isPlaying || current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT,
                        )
                    }
                }
                PlayFiMediaSessionHost.ACTION_INTERNAL_SEEK -> {
                    if (seekPosMs >= 0L) {
                        PlayFiPlaybackController.seekToMs(seekPosMs)
                        val current = PlayFiPlaybackController.state.value
                        if (current.hasLiveSession) {
                            syncSessionAndNotification(
                                current,
                                forceForeground = current.isPlaying || current.pauseReason == PauseReason.AUDIO_FOCUS_TRANSIENT,
                            )
                        }
                    }
                }
                ACTION_STOP -> handleExplicitStop()
            }
        }
        if (mediaSessionCallbackForTesting == null) {
            mediaSessionCallbackForTesting = PlayFiMediaSessionHost.createServiceScopedCallback(
                context = applicationContext,
                isDestroyed = { isServiceDestroyed },
            )
        }
    }

    private fun observePlaybackState() {
        stateObserverJob?.cancel()
        stateObserverJob = serviceScope.launch {
            PlayFiPlaybackController.state.collectLatest { snapshot ->
                if (isServiceDestroyed) return@collectLatest
                if (!snapshot.hasLiveSession) {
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
        val session = PlayFiMediaSessionHost.ensureSession(applicationContext) ?: return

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

        val (lastTrackId, lastSeekSeq, lastAnchorSeq) = PlayFiMediaSessionHost.getLastPublishedStateInfo()
        val trackChanged = lastTrackId != item.id
        val seekChanged = lastSeekSeq != snapshot.seekRequestSeq
        val anchorChanged = lastAnchorSeq != snapshot.playbackAnchorSeq
        val artwork = resolveArtwork(
            itemId = item.id,
            resId = item.thumbnailRes,
            storageUri = item.storageUri,
        )
        val currentArtworkTag = if (artwork != null && !artwork.isRecycled) lastArtworkKey else "none"

        // Ensure MediaSession stays active whenever a session exists (including paused after focus loss)
        try {
            if (!session.isActive && snapshot.hasLiveSession) {
                session.isActive = true
            }
        } catch (_: Throwable) {
        }

        // 1. Update MediaSession metadata whenever song, title/artist/album, duration, or artwork changes.
        // Send METADATA_KEY_ALBUM_ART once (avoiding double Binder bitmap serialization).
        val metadataKey = "${item.id}|${item.title}|${item.artistOrChannel}|${item.folder}|$durationMs|${item.thumbnailRes}|${item.storageUri.orEmpty()}|$currentArtworkTag"
        if (PlayFiMediaSessionHost.shouldPublishMetadata(metadataKey, trackChanged)) {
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
            PlayFiMediaSessionHost.publishMetadata(metadataKey, metadata)
        }

        // 2. Publish PlaybackState with explicit SystemClock.elapsedRealtime() anchor whenever:
        //    - song changes (even if both tracks start at 0s!),
        //    - manual seek occurs (even within the same second!),
        //    - real audio engine finishes preparing/prefilling/seeking and begins audible output,
        //    - actual playback position drifts from MediaSession's extrapolated position,
        //    - playing/paused state, speed, duration, or pause reason changes.
        val stateCode = when {
            snapshot.isSessionStopped -> PlaybackState.STATE_STOPPED
            snapshot.isPlaying -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val prevState = PlayFiMediaSessionHost.getLastPublishedPlaybackState()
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
        if (trackChanged || seekChanged || anchorChanged || positionDrifted || playbackStateKey != PlayFiMediaSessionHost.getLastPlaybackStateKey()) {
            val closeCustomAction = PlayFiMediaSessionHost.buildCloseCustomAction(this)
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
            PlayFiMediaSessionHost.publishPlaybackState(
                itemId = item.id,
                seekSeq = snapshot.seekRequestSeq,
                anchorSeq = snapshot.playbackAnchorSeq,
                playbackStateKey = playbackStateKey,
                playbackState = playbackState,
            )
        }

        // Acquire WakeLock only while actively playing audio
        if (snapshot.isPlaying && snapshot.isAudioBackgroundPlayback) {
            acquireWakeLock()
        } else {
            releaseWakeLock()
        }

        // 3. Post/refresh notification immediately on song change, artwork update, play/pause toggle,
        //    duration update, seek, and foreground promotion. Suppress progress-only notification
        //    rebuilds while actively playing because MediaStyle animates progress natively from
        //    MediaSession PlaybackState, eliminating per-second Bitmap Binder IPC & GC churn when
        //    other apps (YouTube, Facebook, browsers) are running in the foreground.
        val contentKey = "${item.id}|${item.title}|${item.artistOrChannel}|$durationSec|${item.thumbnailRes}|${item.storageUri.orEmpty()}|${snapshot.isPlaying}|${snapshot.pauseReason}|$currentArtworkTag"
        val renderKey = "$contentKey|$progressSec|${snapshot.seekRequestSeq}"
        val contentChanged = contentKey != lastRenderedContentKey
        val shouldPost = trackChanged ||
            contentChanged ||
            seekChanged ||
            (forceForeground && !isForegroundActive) ||
            (!snapshot.isPlaying && renderKey != lastRenderedKey)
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
    ): Notification = buildPlaybackNotification(
        context = this,
        snapshot = snapshot,
        artwork = artwork,
        progressSec = progressSec,
        durationSec = durationSec,
    )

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
        if (!current.isSessionStopped || current.pauseReason != PauseReason.STOPPED || current.stoppedAtBoundary) {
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
        PlayFiMediaSessionHost.markStoppedAndRelease(stoppedSnapshot.positionMs)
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

    internal fun isMediaSessionValidAndActiveForTesting(): Boolean =
        PlayFiMediaSessionHost.isActive

    internal fun getMediaSessionTokenForTesting(): MediaSession.Token? =
        PlayFiMediaSessionHost.sessionToken

    internal fun getMediaSessionPlaybackStateForTesting(): PlaybackState? =
        PlayFiMediaSessionHost.getPlaybackStateForTesting()

    internal fun getMediaSessionMetadataForTesting(): MediaMetadata? =
        PlayFiMediaSessionHost.getMetadataForTesting()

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
        val key = when {
            !storageUri.isNullOrBlank() -> "storage:$storageUri"
            resId != 0 && resId != R.drawable.ic_playfi_mark -> "res:$resId"
            else -> "themed_fallback"
        }
        val hasCustomResFallback = resId != 0 && resId != R.drawable.ic_playfi_mark
        if (key == lastArtworkKey) {
            val existing = cachedArtwork
            if (existing != null && !existing.isRecycled) return existing
        }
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
                if (!latest.hasLiveSession || latest.activeMediaItem?.id != itemId) return@launch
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
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            missingStorageArtworkUris.clear()
            if (!isForegroundActive) {
                cachedArtwork = null
                themedFallbackArtwork = null
                lastArtworkKey = ""
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        try {
            com.example.ui.components.MediaThumbnailCache.clear()
        } catch (_: Throwable) {
        }
        missingStorageArtworkUris.clear()
        if (!isForegroundActive) {
            cachedArtwork = null
            themedFallbackArtwork = null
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

        private const val REQUEST_PREVIOUS = 101
        private const val REQUEST_PLAY = 102
        private const val REQUEST_PAUSE = 103
        private const val REQUEST_NEXT = 104
        private const val REQUEST_STOP = 105
        private const val REQUEST_DELETE = 106
        private const val REQUEST_MEDIA_BUTTON = 107
        private const val PLAYBACK_STATE_PLAYING_DRIFT_RESYNC_MS = 1_000L
        private const val PLAYBACK_STATE_PAUSED_DRIFT_RESYNC_MS = 250L
        private const val MAX_MISSING_ARTWORK_CACHE = 256

        private val activeGenerationCounter = AtomicLong(0L)

        @Volatile
        private var activeServiceGeneration: Long = 0L

        internal fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.notif_channel_playback_name),
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = context.getString(R.string.notif_channel_playback_desc)
                        setShowBadge(false)
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    }
                    nm.createNotificationChannel(channel)
                } catch (_: Throwable) {
                }
            }
        }

        internal fun buildActionPendingIntent(
            context: Context,
            action: String,
            requestCode: Int,
        ): PendingIntent {
            val intent = Intent(context, PlayFiMediaActionReceiver::class.java).apply {
                setPackage(context.packageName)
                this.action = action
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(context, requestCode, intent, flags)
        }

        internal fun buildMediaButtonPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, PlayFiMediaActionReceiver::class.java).apply {
                setPackage(context.packageName)
                action = Intent.ACTION_MEDIA_BUTTON
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(context, REQUEST_MEDIA_BUTTON, intent, flags)
        }

        internal fun buildPlaybackNotification(
            context: Context,
            snapshot: PlaybackSnapshot,
            artwork: Bitmap? = null,
            progressSec: Int = snapshot.positionSeconds.coerceAtLeast(0),
            durationSec: Int = (snapshot.activeMediaItem?.durationSeconds ?: 0).coerceAtLeast(0),
        ): Notification {
            val item = snapshot.activeMediaItem
            val artist = item?.artistOrChannel?.trim().orEmpty()
            val safeMax = durationSec.coerceAtLeast(0)
            val safeProgress = if (safeMax > 0) progressSec.coerceIn(0, safeMax) else 0

            val prevAction = Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_notif_previous),
                context.getString(R.string.notif_action_previous),
                buildActionPendingIntent(context, ACTION_PREVIOUS, REQUEST_PREVIOUS),
            ).build()

            val playPauseAction = if (snapshot.isPlaying) {
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_notif_pause),
                    context.getString(R.string.notif_action_pause),
                    buildActionPendingIntent(context, ACTION_PAUSE, REQUEST_PAUSE),
                ).build()
            } else {
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_notif_play),
                    context.getString(R.string.notif_action_play),
                    buildActionPendingIntent(context, ACTION_PLAY, REQUEST_PLAY),
                ).build()
            }

            val nextAction = Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_notif_next),
                context.getString(R.string.notif_action_next),
                buildActionPendingIntent(context, ACTION_NEXT, REQUEST_NEXT),
            ).build()

            val stopAction = Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_notif_close),
                context.getString(R.string.notif_action_stop),
                buildActionPendingIntent(context, ACTION_STOP, REQUEST_STOP),
            ).build()

            val mediaStyle = Notification.MediaStyle()
                .apply {
                    PlayFiMediaSessionHost.sessionToken?.let { setMediaSession(it) }
                }
                .setShowActionsInCompactView(0, 1, 2)

            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }

            val themeColor = ContextCompat.getColor(context, R.color.playfi_notif_bg)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setColorized(true)
            }

            builder
                .setSmallIcon(R.drawable.ic_notif_playfi)
                .setColor(themeColor)
                .setContentTitle(item?.title ?: context.getString(R.string.app_name))
                .setLargeIcon(artwork?.takeUnless { it.isRecycled })
                .setContentIntent(PlayFiMediaSessionHost.buildContentPendingIntent(context))
                .setDeleteIntent(buildActionPendingIntent(context, ACTION_STOP, REQUEST_DELETE))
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

        internal fun cancelNotificationAndStopSession(context: Context) {
            val appCtx = context.applicationContext
            val current = PlayFiPlaybackController.state.value
            if (!current.isSessionStopped || current.pauseReason != PauseReason.STOPPED || current.stoppedAtBoundary) {
                PlayFiPlaybackController.pausePlayback(fromUserStop = true, reason = PauseReason.STOPPED)
            }
            PlayFiPlaybackController.persistSession(synchronous = true, flushToDisk = true)
            PlayFiMediaSessionHost.markStoppedAndRelease(PlayFiPlaybackController.state.value.positionMs)
            try {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(NOTIFICATION_ID)
            } catch (_: Throwable) {
            }
            try {
                appCtx.stopService(Intent(appCtx, PlayFiPlaybackService::class.java))
            } catch (_: Throwable) {
            }
        }

        internal fun postOrSyncPausedNotification(context: Context) {
            val appCtx = context.applicationContext
            val current = PlayFiPlaybackController.state.value
            if (!current.hasLiveSession || current.activeMediaItem == null) {
                cancelNotificationAndStopSession(appCtx)
                return
            }
            if (PlayFiPlaybackController.isServiceRunning) {
                try {
                    val intent = Intent(appCtx, PlayFiPlaybackService::class.java).apply {
                        action = ACTION_SYNC
                    }
                    appCtx.startService(intent)
                    return
                } catch (_: Throwable) {
                }
            }
            postDirectNotificationAndSessionUpdate(appCtx, current)
        }

        internal fun dispatchOrFallbackAction(
            context: Context,
            action: String,
            allowForegroundStart: Boolean,
        ) {
            val appCtx = context.applicationContext
            val serviceIntent = Intent(appCtx, PlayFiPlaybackService::class.java).apply {
                this.action = action
            }
            val started = try {
                if (allowForegroundStart && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(appCtx, serviceIntent)
                } else {
                    appCtx.startService(serviceIntent)
                }
                true
            } catch (_: Throwable) {
                false
            }
            if (!started) {
                when (action) {
                    ACTION_PLAY -> PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
                    ACTION_PAUSE -> PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
                    ACTION_TOGGLE_PLAY_PAUSE -> {
                        if (PlayFiPlaybackController.state.value.isPlaying) {
                            PlayFiPlaybackController.pausePlayback(fromUserStop = false, reason = PauseReason.USER_PAUSE)
                        } else {
                            PlayFiPlaybackController.resumePlayback(notifyService = false, userInitiated = true)
                        }
                    }
                    ACTION_NEXT -> PlayFiPlaybackController.nextTrack(notifyService = false)
                    ACTION_PREVIOUS -> PlayFiPlaybackController.previousTrack(notifyService = false)
                    ACTION_STOP -> {
                        cancelNotificationAndStopSession(appCtx)
                        return
                    }
                }
                val latest = PlayFiPlaybackController.state.value
                if (!latest.hasLiveSession || latest.activeMediaItem == null) {
                    cancelNotificationAndStopSession(appCtx)
                } else {
                    postDirectNotificationAndSessionUpdate(appCtx, latest)
                }
            }
        }

        private fun postDirectNotificationAndSessionUpdate(context: Context, snapshot: PlaybackSnapshot) {
            val item = snapshot.activeMediaItem ?: return
            ensureNotificationChannel(context)
            val session = PlayFiMediaSessionHost.ensureSession(context)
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
            if (session != null) {
                val stateCode = if (snapshot.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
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
                    .addCustomAction(PlayFiMediaSessionHost.buildCloseCustomAction(context))
                    .setState(stateCode, clampedPosMs, effectiveSpeed, SystemClock.elapsedRealtime())
                    .build()
                val playbackStateKey = "${item.id}|$stateCode|$durationMs|${snapshot.playbackSpeed}|${snapshot.pauseReason}|${snapshot.seekRequestSeq}"
                PlayFiMediaSessionHost.publishPlaybackState(
                    itemId = item.id,
                    seekSeq = snapshot.seekRequestSeq,
                    anchorSeq = snapshot.playbackAnchorSeq,
                    playbackStateKey = playbackStateKey,
                    playbackState = playbackState,
                )
            }
            try {
                val notification = buildPlaybackNotification(
                    context = context,
                    snapshot = snapshot,
                    artwork = null,
                    progressSec = progressSec,
                    durationSec = durationSec,
                )
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, notification)
            } catch (_: Throwable) {
            }
        }
    }
}
