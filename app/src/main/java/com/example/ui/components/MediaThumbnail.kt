package com.example.ui.components

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.PlayFiBlue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Process-scoped byte-bounded LRU thumbnail cache for real device audio artwork & video frames.
 *
 * Tuned for Android 9+ (API 28+) and 1 GB RAM devices:
 *  - Bounds memory by actual bitmap KB (`sizeOf`), not entry count.
 *  - Downsamples embedded album art and scales legacy video frames using RGB_565 to cut RAM 4-8x.
 *  - Responds to `onTrimMemory` / `onLowMemory` by reclaiming UI bitmaps without affecting playback.
 */
object MediaThumbnailCache {
    private const val DEFAULT_CACHE_KB = 8 * 1024 // 8 MB fallback before configure()
    private const val LOW_RAM_CACHE_KB = 4 * 1024 // 4 MB cap on 1 GB / low-RAM devices
    private const val NORMAL_MAX_CACHE_KB = 12 * 1024 // 12 MB cap on higher-RAM devices

    @Volatile
    private var deviceConfigured: Boolean = false

    @Volatile
    private var configuredMaxKb: Int = computeInitialCacheKb()

    private var cache: LruCache<String, Bitmap> = createCache(configuredMaxKb)

    private fun computeInitialCacheKb(): Int {
        val heapKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt().coerceAtLeast(16 * 1024)
        return (heapKb / 12).coerceIn(LOW_RAM_CACHE_KB, NORMAL_MAX_CACHE_KB)
    }

    private fun createCache(maxKb: Int): LruCache<String, Bitmap> =
        object : LruCache<String, Bitmap>(maxKb.coerceAtLeast(1024)) {
            override fun sizeOf(key: String, value: Bitmap): Int {
                val bytes = value.allocationByteCount
                return (bytes / 1024).coerceAtLeast(1)
            }
        }

    /**
     * Adjust cache ceiling once we have a Context to inspect `ActivityManager.isLowRamDevice`.
     * Uses a volatile fast path so subsequent thumbnail loads avoid locking and system service lookups.
     */
    fun configureForDevice(context: Context, force: Boolean = false) {
        if (!force && deviceConfigured) return
        synchronized(this) {
            if (!force && deviceConfigured) return
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val isLowRam = am?.isLowRamDevice == true
            val heapKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt().coerceAtLeast(16 * 1024)
            val desiredKb = if (isLowRam || heapKb <= 192 * 1024) {
                minOf(heapKb / 16, LOW_RAM_CACHE_KB).coerceAtLeast(2 * 1024)
            } else {
                (heapKb / 12).coerceIn(DEFAULT_CACHE_KB, NORMAL_MAX_CACHE_KB)
            }
            if (desiredKb != configuredMaxKb) {
                configuredMaxKb = desiredKb
                cache.resize(desiredKb)
            }
            deviceConfigured = true
        }
    }

    internal fun maxSizeKbForTesting(): Int = cache.maxSize()

    internal fun sizeKbForTesting(): Int = cache.size()

    internal fun resetConfigurationForTesting() {
        synchronized(this) {
            deviceConfigured = false
            cache.evictAll()
        }
    }

    fun get(key: String): Bitmap? = cache.get(key)

    fun put(key: String, bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        val maxEntryKb = (configuredMaxKb / 4).coerceAtLeast(256)
        if ((bitmap.allocationByteCount / 1024) <= maxEntryKb) {
            cache.put(key, bitmap)
        }
    }

    fun trimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                cache.evictAll()
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> {
                cache.trimToSize((cache.maxSize() / 2).coerceAtLeast(1024))
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                cache.trimToSize((cache.maxSize() * 3 / 4).coerceAtLeast(1024))
            }
        }
    }

    fun clear() {
        cache.evictAll()
    }

    suspend fun load(
        context: Context,
        uriString: String,
        mediaType: MediaType,
        widthPx: Int = 256,
        heightPx: Int = 256,
    ): Bitmap? = withContext(Dispatchers.IO) {
        configureForDevice(context)
        val safeW = widthPx.coerceIn(64, 512)
        val safeH = heightPx.coerceIn(64, 512)
        val key = "$uriString@${safeW}x$safeH"
        cache.get(key)?.let { existing ->
            if (!existing.isRecycled) return@withContext existing
            cache.remove(key)
        }
        val uri = try {
            Uri.parse(uriString)
        } catch (_: Throwable) {
            return@withContext null
        }

        val loaded: Bitmap? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.loadThumbnail(uri, Size(safeW, safeH), null)
            } else {
                loadLegacyThumbnail(context, uri, mediaType, safeW, safeH)
            }
        } catch (_: Throwable) {
            try {
                loadLegacyThumbnail(context, uri, mediaType, safeW, safeH)
            } catch (_: Throwable) {
                null
            }
        }

        if (loaded != null && !loaded.isRecycled) {
            put(key, loaded)
        }
        loaded
    }

    private fun loadLegacyThumbnail(
        context: Context,
        uri: Uri,
        mediaType: MediaType,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            if (mediaType == MediaType.VIDEO) {
                val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(
                        1_000_000L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        targetWidth,
                        targetHeight,
                    ) ?: retriever.getScaledFrameAtTime(
                        0L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        targetWidth,
                        targetHeight,
                    )
                } else {
                    retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.frameAtTime
                }
                downscaleToTarget(frame, targetWidth, targetHeight)
            } else {
                retriever.embeddedPicture?.let { bytes ->
                    decodeSampledBitmap(bytes, targetWidth, targetHeight)
                }
            }
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun decodeSampledBitmap(bytes: ByteArray, reqWidth: Int, reqHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val outW = bounds.outWidth
        val outH = bounds.outHeight
        if (outW <= 0 || outH <= 0) return null

        var inSampleSize = 1
        if (outH > reqHeight || outW > reqWidth) {
            val halfH = outH / 2
            val halfW = outW / 2
            while ((halfH / inSampleSize) >= reqHeight && (halfW / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }

        val decodeOpts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            this.inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
        return downscaleToTarget(decoded, reqWidth, reqHeight)
    }

    private fun downscaleToTarget(src: Bitmap?, targetWidth: Int, targetHeight: Int): Bitmap? {
        if (src == null || src.isRecycled) return null
        val w = src.width
        val h = src.height
        val maxDim = maxOf(targetWidth, targetHeight)
        if (w <= maxDim && h <= maxDim) return src

        val scale = maxDim.toFloat() / maxOf(w, h).toFloat()
        val newW = (w * scale).toInt().coerceAtLeast(1)
        val newH = (h * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, newW, newH, true)
        if (scaled !== src) {
            src.recycle()
        }
        return scaled
    }
}

/**
 * Displays the real thumbnail / embedded album artwork for offline device media URIs.
 * Shows a clean PlayFi cobalt icon placeholder when no artwork exists.
 */
@Composable
fun MediaThumbnailImage(
    item: MediaItem,
    contentDescription: String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    colorFilter: ColorFilter? = null,
    widthPx: Int = 256,
    heightPx: Int = 256,
) {
    val storageUri = item.storageUri
    if (storageUri.isNullOrBlank()) {
        Image(
            painter = painterResource(id = item.thumbnailRes),
            contentDescription = contentDescription,
            contentScale = contentScale,
            colorFilter = colorFilter,
            modifier = modifier,
        )
        return
    }

    val context = LocalContext.current
    val safeW = widthPx.coerceIn(64, 512)
    val safeH = heightPx.coerceIn(64, 512)
    val cacheKey = "$storageUri@${safeW}x$safeH"
    val bitmap by produceState<Bitmap?>(
        initialValue = MediaThumbnailCache.get(cacheKey),
        key1 = storageUri,
        key2 = item.type,
        key3 = cacheKey,
    ) {
        if (value == null) {
            value = MediaThumbnailCache.load(
                context = context,
                uriString = storageUri,
                mediaType = item.type,
                widthPx = safeW,
                heightPx = safeH,
            )
        }
    }

    val bmp = bitmap
    if (bmp != null && !bmp.isRecycled) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = contentDescription,
            contentScale = contentScale,
            colorFilter = colorFilter,
            modifier = modifier,
        )
    } else {
        Box(
            modifier = modifier.background(CharcoalSurfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (item.type == MediaType.VIDEO) Icons.Rounded.Movie else Icons.Rounded.MusicNote,
                contentDescription = contentDescription,
                tint = PlayFiBlue.copy(alpha = 0.85f),
                modifier = Modifier.size(26.dp),
            )
        }
    }
}
