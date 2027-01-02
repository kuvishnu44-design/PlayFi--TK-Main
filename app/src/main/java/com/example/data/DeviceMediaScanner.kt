package com.example.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.example.R
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.formatDurationSeconds
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ExternalStorageVolumeInfo(
    val volumeName: String,
    val label: String,
    val uuid: String? = null,
    val isUsb: Boolean = false,
)

data class DeviceMediaScanResult(
    val videos: List<MediaItem>,
    val audios: List<MediaItem>,
    val removableVolumes: List<ExternalStorageVolumeInfo> = emptyList(),
) {
    val allItems: List<MediaItem> get() = videos + audios
    val internalVideos: List<MediaItem> get() = videos.filter { !it.isExternalStorage }
    val externalVideos: List<MediaItem> get() = videos.filter { it.isExternalStorage }
    val internalAudios: List<MediaItem> get() = audios.filter { !it.isExternalStorage }
    val externalAudios: List<MediaItem> get() = audios.filter { it.isExternalStorage }
}

/**
 * Discovers offline audio and video files across Android storage volumes independently:
 *  - Internal = primary device storage only (external_primary / /storage/emulated/0).
 *  - External = removable SD cards and USB storage only.
 *  - Recent timestamp = max(DATE_MODIFIED, DATE_ADDED) from actual storage metadata (never playback history).
 */
object DeviceMediaScanner {

    fun requiredMediaPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(
            Manifest.permission.READ_MEDIA_AUDIO,
            Manifest.permission.READ_MEDIA_VIDEO,
        )
    } else {
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun hasAudioPermission(context: Context): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasVideoPermission(context: Context): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasAnyMediaPermission(context: Context): Boolean =
        hasAudioPermission(context) || hasVideoPermission(context)

    fun hasAllMediaPermissions(context: Context): Boolean =
        hasAudioPermission(context) && hasVideoPermission(context)

    /**
     * Detects currently mounted removable external storage volumes (SD cards and USB drives).
     */
    fun detectRemovableVolumes(context: Context): List<ExternalStorageVolumeInfo> {
        val detected = LinkedHashMap<String, ExternalStorageVolumeInfo>()
        try {
            val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            if (storageManager != null) {
                for (vol in storageManager.storageVolumes) {
                    val mounted = vol.state == Environment.MEDIA_MOUNTED ||
                        vol.state == Environment.MEDIA_MOUNTED_READ_ONLY
                    if (!mounted || vol.isPrimary || !vol.isRemovable) continue

                    val rawVolName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        vol.mediaStoreVolumeName
                    } else {
                        null
                    }
                    val uuid = vol.uuid?.trim()?.takeIf { it.isNotEmpty() }
                    val key = (rawVolName ?: uuid)?.lowercase(Locale.ROOT) ?: continue
                    val desc = runCatching { vol.getDescription(context) }.getOrNull()?.trim()
                    val isUsb = desc?.let { d ->
                        val lower = d.lowercase(Locale.ROOT)
                        lower.contains("usb") || lower.contains("otg") || lower.contains("flash")
                    } ?: false
                    val label = when {
                        !desc.isNullOrBlank() -> desc
                        isUsb -> "USB Storage"
                        else -> "SD Card"
                    }
                    detected[key] = ExternalStorageVolumeInfo(
                        volumeName = key,
                        label = label,
                        uuid = uuid?.lowercase(Locale.ROOT),
                        isUsb = isUsb,
                    )
                }
            }
        } catch (_: Throwable) {
        }
        // Fallback check via app-specific external directories if StorageManager returned nothing
        if (detected.isEmpty()) {
            runCatching {
                val dirs = context.getExternalFilesDirs(null).filterNotNull()
                dirs.drop(1).forEachIndexed { index, dir ->
                    if (Environment.getExternalStorageState(dir) in setOf(
                            Environment.MEDIA_MOUNTED,
                            Environment.MEDIA_MOUNTED_READ_ONLY,
                        )
                    ) {
                        val path = dir.absolutePath
                        val volId = path.substringAfter("/storage/", "")
                            .substringBefore('/')
                            .lowercase(Locale.ROOT)
                            .takeIf { it.isNotBlank() && it != "emulated" && it != "self" }
                            ?: "external_${index + 1}"
                        if (volId !in detected) {
                            detected[volId] = ExternalStorageVolumeInfo(
                                volumeName = volId,
                                label = "SD Card",
                                uuid = volId.takeIf { it != "external_${index + 1}" },
                                isUsb = false,
                            )
                        }
                    }
                }
            }
        }
        return detected.values.toList()
    }

    private fun detectPrimaryVolumeNames(context: Context): Set<String> {
        val names = mutableSetOf("internal")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            names.add(MediaStore.VOLUME_EXTERNAL_PRIMARY.lowercase(Locale.ROOT))
        } else {
            names.add("external_primary")
        }
        runCatching {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            sm?.storageVolumes?.filter { it.isPrimary || !it.isRemovable }?.forEach { vol ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    vol.mediaStoreVolumeName?.lowercase(Locale.ROOT)?.let { names.add(it) }
                }
                vol.uuid?.lowercase(Locale.ROOT)?.let { names.add(it) }
            }
        }
        return names
    }

    /**
     * Classifies a MediaStore volume name or legacy filesystem path strictly into internal vs. external.
     */
    internal fun isRemovableVolume(
        volumeName: String?,
        legacyPath: String?,
        removableVolumeNames: Set<String> = emptySet(),
        primaryVolumeNames: Set<String> = setOf("internal", "external_primary"),
    ): Boolean {
        val normalizedVol = volumeName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normalizedVol.isNotEmpty()) {
            if (normalizedVol in primaryVolumeNames ||
                normalizedVol == "external_primary" ||
                normalizedVol == "internal"
            ) {
                return false
            }
            if (normalizedVol in removableVolumeNames) {
                return true
            }
            // Any specific mounted volume name other than the aggregate "external" alias is removable SD/USB
            if (normalizedVol != "external") {
                return true
            }
        }
        if (!legacyPath.isNullOrBlank()) {
            val normalizedPath = legacyPath.trim()
            val isInternalPath = normalizedPath.startsWith("/storage/emulated/0") ||
                normalizedPath.startsWith("/storage/emulated/legacy") ||
                normalizedPath.startsWith("/storage/self/primary") ||
                normalizedPath.startsWith("/sdcard")
            if (isInternalPath) return false
            if (normalizedPath.startsWith("/storage/")) return true
            if (normalizedPath.startsWith("/mnt/media_rw/")) return true
        }
        return false
    }

    /**
     * Checks whether a Storage Access Framework document or tree URI points to removable external storage
     * (SD card or USB) rather than primary internal storage ("primary:...").
     */
    fun isExternalDocumentUri(uri: Uri?): Boolean {
        if (uri == null) return false
        val rootId = extractDocumentVolumeId(uri) ?: return false
        return !rootId.equals("primary", ignoreCase = true) &&
            !rootId.equals("home", ignoreCase = true) &&
            !rootId.equals("raw", ignoreCase = true)
    }

    fun isInternalPrimaryTreeUri(treeUri: Uri?): Boolean {
        if (treeUri == null) return false
        val rootId = extractDocumentVolumeId(treeUri) ?: return false
        return rootId.equals("primary", ignoreCase = true) ||
            rootId.equals("home", ignoreCase = true)
    }

    fun extractDocumentVolumeId(uri: Uri): String? {
        val docId = runCatching {
            when {
                DocumentsContract.isTreeUri(uri) -> DocumentsContract.getTreeDocumentId(uri)
                else -> runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
                    ?: uri.lastPathSegment
            }
        }.getOrNull() ?: uri.lastPathSegment

        val candidate = docId?.trim()?.takeIf { it.contains(':') }
            ?: uri.pathSegments.lastOrNull { it.contains(':') }
            ?: return null
        return candidate.substringBefore(':').trim().takeIf { it.isNotEmpty() }
    }

    /**
     * Returns false if a previously granted SAF tree URI can no longer be queried (e.g., SD card ejected or revoked).
     */
    fun isSafTreeAccessible(context: Context, treeUri: Uri): Boolean {
        return try {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            val accessible = context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null,
            )?.use { it.moveToFirst() } ?: false
            if (!accessible) return false
            // Verify children can actually be enumerated (fails quickly on unmounted SD/USB)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId)
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null,
            )?.use { true } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Resolves genuine file recency timestamp (newest of DATE_MODIFIED and DATE_ADDED) in milliseconds.
     * Never uses playback history. Returns 0L if neither timestamp is available so undated files
     * never float above genuinely recent files.
     */
    internal fun resolveRecentTimestampMs(dateModifiedSec: Long, dateAddedSec: Long): Long {
        val modifiedMs = if (dateModifiedSec > 0L) dateModifiedSec * 1000L else 0L
        val addedMs = if (dateAddedSec > 0L) dateAddedSec * 1000L else 0L
        return maxOf(modifiedMs, addedMs)
    }

    /**
     * Deduplicates media items across multiple scanned storage volumes and SAF trees.
     * Preserves the richer entry and carries forward favorite status if either copy is favorited.
     */
    fun deduplicateMedia(items: List<MediaItem>): List<MediaItem> {
        if (items.size <= 1) return items
        val byUri = LinkedHashMap<String, MediaItem>()
        val bySignature = LinkedHashMap<String, String>() // signature -> chosen key

        for (item in items) {
            val uriKey = item.storageUri?.trim()?.takeIf { it.isNotEmpty() }
                ?: "id:${item.id}"
            val sizeBucketKb = (item.sizeBytesMb * 1024f).toLong()
            val sigKey = if (item.title.isNotBlank() && item.durationSeconds > 0 && sizeBucketKb > 0L) {
                "${item.type.name}|${item.isExternalStorage}|${item.title.trim().lowercase(Locale.ROOT)}|${item.durationSeconds}|$sizeBucketKb"
            } else {
                null
            }

            val existingKey = when {
                uriKey in byUri -> uriKey
                sigKey != null && sigKey in bySignature -> bySignature[sigKey]
                else -> null
            }

            if (existingKey == null) {
                byUri[uriKey] = item
                if (sigKey != null) bySignature[sigKey] = uriKey
            } else {
                val existing = byUri[existingKey]!!
                val merged = pickBetterMediaItem(existing, item)
                byUri[existingKey] = merged
            }
        }
        return byUri.values.toList()
    }

    private fun pickBetterMediaItem(first: MediaItem, second: MediaItem): MediaItem {
        val firstIsMs = first.id.startsWith("ms_")
        val secondIsMs = second.id.startsWith("ms_")
        val fav = first.isFavorite || second.isFavorite
        val winner = when {
            firstIsMs && !secondIsMs -> first
            secondIsMs && !firstIsMs -> second
            second.dateOrder > first.dateOrder -> second
            else -> first
        }
        val other = if (winner === first) second else first
        return winner.copy(
            isFavorite = fav,
            dateOrder = maxOf(first.dateOrder, second.dateOrder),
            storageVolumeName = winner.storageVolumeName ?: other.storageVolumeName,
            storageVolumeLabel = winner.storageVolumeLabel ?: other.storageVolumeLabel,
            resolution = winner.resolution ?: other.resolution,
            bitrate = if (winner.bitrate == "Unavailable") other.bitrate else winner.bitrate,
            sampleRate = if (winner.sampleRate == "Unavailable") other.sampleRate else winner.sampleRate,
            channels = if (winner.channels == "Unavailable") other.channels else winner.channels,
        )
    }

    /**
     * Sorts files by actual storage creation/modification timestamp, newest first.
     */
    fun sortByRecentTimestamp(items: List<MediaItem>): List<MediaItem> =
        items.sortedWith(
            compareByDescending<MediaItem> { it.dateOrder }
                .thenBy { it.title.lowercase(Locale.ROOT) },
        )

    fun scanDeviceMedia(context: Context): DeviceMediaScanResult {
        val removableVolumes = detectRemovableVolumes(context)
        val removableNames = buildSet {
            removableVolumes.forEach { vol ->
                add(vol.volumeName.lowercase(Locale.ROOT))
                vol.uuid?.lowercase(Locale.ROOT)?.let { add(it) }
            }
        }
        val removableByName = buildMap {
            removableVolumes.forEach { vol ->
                put(vol.volumeName.lowercase(Locale.ROOT), vol)
                vol.uuid?.lowercase(Locale.ROOT)?.let { put(it, vol) }
            }
        }
        val primaryNames = detectPrimaryVolumeNames(context)
        val volumesToQuery = resolveMediaStoreVolumes(context, removableVolumes)

        val videos = if (hasVideoPermission(context)) {
            val raw = mutableListOf<MediaItem>()
            for (volName in volumesToQuery) {
                val volUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && volName != null) {
                    runCatching { MediaStore.Video.Media.getContentUri(volName) }.getOrNull()
                        ?: MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                }
                raw += scanVideosFromUri(
                    context = context,
                    uri = volUri,
                    explicitVolumeName = volName,
                    removableVolumeNames = removableNames,
                    removableByName = removableByName,
                    primaryVolumeNames = primaryNames,
                )
            }
            sortByRecentTimestamp(deduplicateMedia(raw))
        } else {
            emptyList()
        }

        val audios = if (hasAudioPermission(context)) {
            val raw = mutableListOf<MediaItem>()
            for (volName in volumesToQuery) {
                val volUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && volName != null) {
                    runCatching { MediaStore.Audio.Media.getContentUri(volName) }.getOrNull()
                        ?: MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                }
                raw += scanAudiosFromUri(
                    context = context,
                    uri = volUri,
                    explicitVolumeName = volName,
                    removableVolumeNames = removableNames,
                    removableByName = removableByName,
                    primaryVolumeNames = primaryNames,
                )
            }
            sortByRecentTimestamp(deduplicateMedia(raw))
        } else {
            emptyList()
        }

        return DeviceMediaScanResult(
            videos = videos,
            audios = audios,
            removableVolumes = removableVolumes,
        )
    }

    private fun resolveMediaStoreVolumes(
        context: Context,
        removableVolumes: List<ExternalStorageVolumeInfo>,
    ): List<String?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return listOf(null)
        }
        val names = LinkedHashSet<String>()
        runCatching {
            names.addAll(MediaStore.getExternalVolumeNames(context).map { it.lowercase(Locale.ROOT) })
        }
        // Always include external_primary so internal storage is scanned even if getExternalVolumeNames returns empty
        if (names.isEmpty()) {
            names.add(MediaStore.VOLUME_EXTERNAL_PRIMARY.lowercase(Locale.ROOT))
        }
        // Also ensure every mounted removable volume is explicitly queried
        removableVolumes.forEach { vol ->
            names.add(vol.volumeName.lowercase(Locale.ROOT))
        }
        return names.toList()
    }

    private fun scanVideosFromUri(
        context: Context,
        uri: Uri,
        explicitVolumeName: String?,
        removableVolumeNames: Set<String>,
        removableByName: Map<String, ExternalStorageVolumeInfo>,
        primaryVolumeNames: Set<String>,
    ): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        val projection = buildList {
            add(MediaStore.Video.Media._ID)
            add(MediaStore.Video.Media.DISPLAY_NAME)
            add(MediaStore.Video.Media.TITLE)
            add(MediaStore.Video.Media.DURATION)
            add(MediaStore.Video.Media.SIZE)
            add(MediaStore.Video.Media.MIME_TYPE)
            add(MediaStore.Video.Media.DATE_MODIFIED)
            add(MediaStore.Video.Media.DATE_ADDED)
            add(MediaStore.Video.Media.WIDTH)
            add(MediaStore.Video.Media.HEIGHT)
            add(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Video.Media.RELATIVE_PATH)
                add(MediaStore.Video.Media.VOLUME_NAME)
            }
            @Suppress("DEPRECATION")
            add(MediaStore.Video.Media.DATA)
        }.toTypedArray()

        val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC, ${MediaStore.Video.Media.DATE_ADDED} DESC"
        try {
            context.contentResolver.query(uri, projection, null, null, sortOrder)?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                val titleCol = cursor.getColumnIndex(MediaStore.Video.Media.TITLE)
                val durCol = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
                val sizeCol = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
                val mimeCol = cursor.getColumnIndex(MediaStore.Video.Media.MIME_TYPE)
                val dateModCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
                val dateAddCol = cursor.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
                val widthCol = cursor.getColumnIndex(MediaStore.Video.Media.WIDTH)
                val heightCol = cursor.getColumnIndex(MediaStore.Video.Media.HEIGHT)
                val bucketCol = cursor.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
                } else {
                    -1
                }
                val volumeCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Video.Media.VOLUME_NAME)
                } else {
                    -1
                }
                @Suppress("DEPRECATION")
                val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)

                val dateFmt = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
                val reusableDate = Date()

                while (cursor.moveToNext()) {
                    val mediaId = cursor.getLongOrDefault(idCol, -1L)
                    if (mediaId < 0L) continue
                    val sizeBytes = cursor.getLongOrDefault(sizeCol, 0L)
                    val displayName = cursor.getStringOrNull(nameCol).orEmpty()
                    val rawTitle = cursor.getStringOrNull(titleCol)
                    val title = rawTitle?.takeIf { it.isNotBlank() }
                        ?: displayName.substringBeforeLast('.').ifBlank { "Video" }
                    val durationMs = cursor.getLongOrDefault(durCol, 0L)
                    val durationSec = (durationMs / 1000L).toInt().coerceAtLeast(0)
                    val mime = cursor.getStringOrNull(mimeCol)
                    val modifiedSec = cursor.getLongOrDefault(dateModCol, 0L)
                    val addedSec = cursor.getLongOrDefault(dateAddCol, 0L)
                    val recentMs = resolveRecentTimestampMs(modifiedSec, addedSec)
                    val width = cursor.getIntOrDefault(widthCol, 0)
                    val height = cursor.getIntOrDefault(heightCol, 0)
                    val bucket = cursor.getStringOrNull(bucketCol)
                    val relPath = cursor.getStringOrNull(relPathCol)
                    val legacyData = cursor.getStringOrNull(dataCol)
                    val rowVolume = cursor.getStringOrNull(volumeCol)?.trim()?.lowercase(Locale.ROOT)
                        ?: explicitVolumeName?.trim()?.lowercase(Locale.ROOT)
                    val isExternal = isRemovableVolume(
                        volumeName = rowVolume,
                        legacyPath = legacyData,
                        removableVolumeNames = removableVolumeNames,
                        primaryVolumeNames = primaryVolumeNames,
                    )
                    val resolvedVolName = when {
                        !rowVolume.isNullOrBlank() -> rowVolume
                        isExternal -> extractVolumeFromPath(legacyData) ?: "external"
                        else -> "external_primary"
                    }
                    val resolvedVolLabel = if (isExternal) {
                        removableByName[resolvedVolName]?.label ?: "External Storage"
                    } else {
                        "Internal Storage"
                    }
                    val folder = resolveFolderName(bucket, relPath, legacyData, "Videos")
                    val ext = MediaMetadataHelper.extractExtension(displayName)
                    val formatLabel = resolveFormatLabel(mime, ext, "VIDEO")
                    val resolution = resolveResolutionLabel(width, height)
                    val contentUri = ContentUris.withAppendedId(uri, mediaId)
                    val sizeMb = sizeBytes / (1024f * 1024f)
                    val stableId = if (isExternal) "ms_vid_${resolvedVolName}_$mediaId" else "ms_vid_$mediaId"

                    out.add(
                        MediaItem(
                            id = stableId,
                            title = title,
                            date = if (recentMs > 0L) formatDateLabel(recentMs, dateFmt, reusableDate) else "Unknown",
                            fileSize = formatSizeLabel(sizeBytes),
                            sizeBytesMb = sizeMb,
                            format = formatLabel,
                            duration = if (durationSec > 0) formatDurationSeconds(durationSec) else "00:00",
                            durationSeconds = durationSec,
                            type = MediaType.VIDEO,
                            thumbnailRes = R.drawable.ic_playfi_mark,
                            isFavorite = false,
                            resolution = resolution,
                            bitrate = "Unavailable",
                            sampleRate = "Unavailable",
                            channels = "Unavailable",
                            genre = "Video",
                            folder = folder,
                            artistOrChannel = folder,
                            dateOrder = recentMs,
                            storageUri = contentUri.toString(),
                            isExternalStorage = isExternal,
                            fileExtension = ext.ifBlank { null },
                            mimeType = mime,
                            storageVolumeName = resolvedVolName,
                            storageVolumeLabel = resolvedVolLabel,
                        ),
                    )
                }
            }
        } catch (_: Throwable) {
            // Volume may be unmounted, permission revoked, or MediaStore temporarily unavailable
        }
        return out
    }

    private fun scanAudiosFromUri(
        context: Context,
        uri: Uri,
        explicitVolumeName: String?,
        removableVolumeNames: Set<String>,
        removableByName: Map<String, ExternalStorageVolumeInfo>,
        primaryVolumeNames: Set<String>,
    ): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        val projection = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.DISPLAY_NAME)
            add(MediaStore.Audio.Media.TITLE)
            add(MediaStore.Audio.Media.ARTIST)
            add(MediaStore.Audio.Media.ALBUM)
            add(MediaStore.Audio.Media.DURATION)
            add(MediaStore.Audio.Media.SIZE)
            add(MediaStore.Audio.Media.MIME_TYPE)
            add(MediaStore.Audio.Media.DATE_MODIFIED)
            add(MediaStore.Audio.Media.DATE_ADDED)
            add(MediaStore.Audio.Media.IS_MUSIC)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.BUCKET_DISPLAY_NAME)
                add(MediaStore.Audio.Media.RELATIVE_PATH)
                add(MediaStore.Audio.Media.VOLUME_NAME)
            }
            @Suppress("DEPRECATION")
            add(MediaStore.Audio.Media.DATA)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(MediaStore.Audio.Media.BITRATE)
                add(MediaStore.Audio.Media.GENRE)
            }
        }.toTypedArray()

        val sortOrder = "${MediaStore.Audio.Media.DATE_MODIFIED} DESC, ${MediaStore.Audio.Media.DATE_ADDED} DESC"
        try {
            context.contentResolver.query(uri, projection, null, null, sortOrder)?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Audio.Media._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                val titleCol = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val durationCol = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val sizeCol = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val mimeCol = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
                val dateModCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED)
                val dateAddCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)
                val bucketCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.BUCKET_DISPLAY_NAME)
                } else {
                    -1
                }
                val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                } else {
                    -1
                }
                val volumeCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.VOLUME_NAME)
                } else {
                    -1
                }
                @Suppress("DEPRECATION")
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                val bitrateCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.BITRATE)
                } else {
                    -1
                }
                val genreCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.GENRE)
                } else {
                    -1
                }

                val dateFmt = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
                val reusableDate = Date()

                while (cursor.moveToNext()) {
                    val mediaId = cursor.getLongOrDefault(idCol, -1L)
                    if (mediaId < 0L) continue
                    val sizeBytes = cursor.getLongOrDefault(sizeCol, 0L)
                    val displayName = cursor.getStringOrNull(nameCol).orEmpty()
                    val rawTitle = cursor.getStringOrNull(titleCol)
                    val title = rawTitle?.takeIf { it.isNotBlank() }
                        ?: displayName.substringBeforeLast('.').ifBlank { "Audio" }
                    val rawArtist = cursor.getStringOrNull(artistCol)?.trim()
                    val artist = if (rawArtist.isNullOrBlank() || rawArtist == "<unknown>") {
                        "Unknown Artist"
                    } else {
                        rawArtist
                    }
                    val durationMs = cursor.getLongOrDefault(durationCol, 0L)
                    val durationSec = (durationMs / 1000L).toInt().coerceAtLeast(0)
                    val mime = cursor.getStringOrNull(mimeCol)
                    val modifiedSec = cursor.getLongOrDefault(dateModCol, 0L)
                    val addedSec = cursor.getLongOrDefault(dateAddCol, 0L)
                    val recentMs = resolveRecentTimestampMs(modifiedSec, addedSec)
                    val bucket = cursor.getStringOrNull(bucketCol)
                    val relPath = cursor.getStringOrNull(relPathCol)
                    val legacyData = cursor.getStringOrNull(dataCol)
                    val rowVolume = cursor.getStringOrNull(volumeCol)?.trim()?.lowercase(Locale.ROOT)
                        ?: explicitVolumeName?.trim()?.lowercase(Locale.ROOT)
                    val isExternal = isRemovableVolume(
                        volumeName = rowVolume,
                        legacyPath = legacyData,
                        removableVolumeNames = removableVolumeNames,
                        primaryVolumeNames = primaryVolumeNames,
                    )
                    val resolvedVolName = when {
                        !rowVolume.isNullOrBlank() -> rowVolume
                        isExternal -> extractVolumeFromPath(legacyData) ?: "external"
                        else -> "external_primary"
                    }
                    val resolvedVolLabel = if (isExternal) {
                        removableByName[resolvedVolName]?.label ?: "External Storage"
                    } else {
                        "Internal Storage"
                    }
                    val folder = resolveFolderName(bucket, relPath, legacyData, "Music")
                    val ext = MediaMetadataHelper.extractExtension(displayName)
                    val formatLabel = resolveFormatLabel(mime, ext, "AUDIO")
                    val rawBitrate = cursor.getIntOrDefault(bitrateCol, 0)
                    val bitrateLabel = when {
                        rawBitrate > 0 -> MediaMetadataHelper.formatBitrate(rawBitrate.toLong(), MediaType.AUDIO, null)
                        sizeBytes > 0L && durationMs > 0L -> {
                            val avgBps = ((sizeBytes.toDouble() * 8.0) / (durationMs.toDouble() / 1000.0)).toLong()
                            MediaMetadataHelper.formatBitrate(avgBps, MediaType.AUDIO, null)
                        }
                        else -> "Unavailable"
                    }
                    val rawGenre = cursor.getStringOrNull(genreCol)?.trim()
                    val genre = if (rawGenre.isNullOrBlank() || rawGenre == "<unknown>") {
                        "Unknown"
                    } else {
                        rawGenre
                    }
                    val contentUri = ContentUris.withAppendedId(uri, mediaId)
                    val sizeMb = sizeBytes / (1024f * 1024f)
                    val stableId = if (isExternal) "ms_aud_${resolvedVolName}_$mediaId" else "ms_aud_$mediaId"

                    out.add(
                        MediaItem(
                            id = stableId,
                            title = title,
                            date = if (recentMs > 0L) formatDateLabel(recentMs, dateFmt, reusableDate) else "Unknown",
                            fileSize = formatSizeLabel(sizeBytes),
                            sizeBytesMb = sizeMb,
                            format = formatLabel,
                            duration = if (durationSec > 0) formatDurationSeconds(durationSec) else "00:00",
                            durationSeconds = durationSec,
                            type = MediaType.AUDIO,
                            thumbnailRes = R.drawable.ic_playfi_mark,
                            isFavorite = false,
                            resolution = null,
                            bitrate = bitrateLabel,
                            sampleRate = "Unavailable",
                            channels = "Unavailable",
                            genre = genre,
                            folder = folder,
                            artistOrChannel = artist,
                            dateOrder = recentMs,
                            storageUri = contentUri.toString(),
                            isExternalStorage = isExternal,
                            fileExtension = ext.ifBlank { null },
                            mimeType = mime,
                            storageVolumeName = resolvedVolName,
                            storageVolumeLabel = resolvedVolLabel,
                        ),
                    )
                }
            }
        } catch (_: Throwable) {
            // Volume may be unmounted, permission revoked, or MediaStore temporarily unavailable
        }
        return out
    }

    private fun extractVolumeFromPath(path: String?): String? {
        if (path.isNullOrBlank()) return null
        return when {
            path.startsWith("/storage/") -> path.substringAfter("/storage/").substringBefore('/').lowercase(Locale.ROOT)
                .takeIf { it.isNotBlank() && it != "emulated" && it != "self" }
            path.startsWith("/mnt/media_rw/") -> path.substringAfter("/mnt/media_rw/").substringBefore('/').lowercase(Locale.ROOT)
                .takeIf { it.isNotBlank() }
            else -> null
        }
    }

    private fun resolveFolderName(
        bucket: String?,
        relativePath: String?,
        legacyPath: String?,
        fallback: String,
    ): String {
        if (!bucket.isNullOrBlank()) return bucket.trim()
        if (!relativePath.isNullOrBlank()) {
            val trimmed = relativePath.trim().trimEnd('/')
            val last = trimmed.substringAfterLast('/')
            if (last.isNotBlank()) return last
        }
        if (!legacyPath.isNullOrBlank()) {
            val parent = File(legacyPath).parentFile?.name
            if (!parent.isNullOrBlank()) return parent
        }
        return fallback
    }

    private fun resolveResolutionLabel(width: Int, height: Int): String? {
        val maxDim = maxOf(width, height)
        val minDim = minOf(width, height)
        if (maxDim <= 0 || minDim <= 0) return null
        return when {
            maxDim >= 3800 || minDim >= 2100 -> "4K"
            maxDim >= 2500 || minDim >= 1400 -> "2K"
            maxDim >= 1880 || minDim >= 1040 -> "1080p"
            maxDim >= 1200 || minDim >= 680 -> "720p"
            minDim >= 460 -> "480p"
            else -> "${width}×${height}"
        }
    }

    private fun resolveFormatLabel(mimeType: String?, ext: String, fallback: String): String {
        if (ext.isNotBlank()) return ext.uppercase(Locale.getDefault())
        val mime = mimeType?.lowercase(Locale.getDefault()).orEmpty()
        return when {
            mime.contains("mp4") -> "MP4"
            mime.contains("matroska") -> "MKV"
            mime.contains("webm") -> "WebM"
            mime.contains("avi") -> "AVI"
            mime.contains("quicktime") -> "MOV"
            mime.contains("mpeg") -> "MP3"
            mime.contains("flac") -> "FLAC"
            mime.contains("wav") -> "WAV"
            mime.contains("ogg") -> "OGG"
            mime.contains("opus") -> "Opus"
            mime.contains("aac") -> "AAC"
            else -> fallback
        }
    }

    private fun formatSizeLabel(bytes: Long): String {
        if (bytes <= 0L) return "Unavailable"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.getDefault(), "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.getDefault(), "%.1f MB", mb)
            kb >= 1.0 -> String.format(Locale.getDefault(), "%.0f KB", kb)
            else -> "$bytes B"
        }
    }

    private fun formatDateLabel(timeMs: Long, dateFmt: SimpleDateFormat, reusableDate: Date): String = try {
        reusableDate.time = timeMs
        dateFmt.format(reusableDate)
    } catch (_: Throwable) {
        "Unknown"
    }

    private fun Cursor.getLongOrDefault(index: Int, default: Long): Long =
        if (index >= 0 && !isNull(index)) getLong(index) else default

    private fun Cursor.getIntOrDefault(index: Int, default: Int): Int =
        if (index >= 0 && !isNull(index)) getInt(index) else default

    private fun Cursor.getStringOrNull(index: Int): String? =
        if (index >= 0 && !isNull(index)) getString(index) else null
}
