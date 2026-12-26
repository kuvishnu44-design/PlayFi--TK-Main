package com.example.data

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.example.R
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.formatDurationSeconds
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed class DeleteFileResult {
    data object Deleted : DeleteFileResult()
    data object RemovedFromLibraryOnly : DeleteFileResult()
    data class PermissionRequired(val message: String) : DeleteFileResult()
    data class Failed(val message: String) : DeleteFileResult()
}

data class PlayabilityCheckResult(
    val isPlayable: Boolean,
    val detectedType: MediaType? = null,
    val reason: String? = null,
)

/**
 * Real metadata extractor, universal container/codec detector, and safe file deletion helper
 * supporting Android-compatible audio & video formats without requiring broad storage permissions.
 */
object MediaMetadataHelper {

    val SUPPORTED_AUDIO_EXTENSIONS: Set<String> = setOf(
        "mp3", "aac", "m4a", "flac", "wav", "ogg", "opus",
        "wma", "amr", "aiff", "aif", "alac", "midi", "mid",
        "ac3", "eac3", "dts", "wave", "mka",
    )

    val SUPPORTED_VIDEO_EXTENSIONS: Set<String> = setOf(
        "mp4", "mkv", "avi", "mov", "webm", "3gp", "3g2",
        "flv", "wmv", "mpeg", "mpg", "ts", "mts", "m2ts",
        "vob", "ogv", "m4v",
    )

    private val MIME_TO_FORMAT_LABEL: Map<String, String> = mapOf(
        "audio/mpeg" to "MP3",
        "audio/mp3" to "MP3",
        "audio/aac" to "AAC",
        "audio/mp4" to "M4A",
        "audio/x-m4a" to "M4A",
        "audio/flac" to "FLAC",
        "audio/x-flac" to "FLAC",
        "audio/wav" to "WAV",
        "audio/x-wav" to "WAV",
        "audio/wave" to "WAV",
        "audio/ogg" to "OGG",
        "audio/opus" to "Opus",
        "audio/x-ms-wma" to "WMA",
        "audio/amr" to "AMR",
        "audio/amr-wb" to "AMR-WB",
        "audio/aiff" to "AIFF",
        "audio/x-aiff" to "AIFF",
        "audio/alac" to "ALAC",
        "audio/midi" to "MIDI",
        "audio/x-midi" to "MIDI",
        "audio/ac3" to "AC3",
        "audio/eac3" to "EAC3",
        "audio/eac3-joc" to "EAC3",
        "audio/vnd.dts" to "DTS",
        "audio/vnd.dts.hd" to "DTS",
        "video/mp4" to "MP4",
        "video/x-matroska" to "MKV",
        "video/x-msvideo" to "AVI",
        "video/avi" to "AVI",
        "video/quicktime" to "MOV",
        "video/webm" to "WebM",
        "video/3gpp" to "3GP",
        "video/3gpp2" to "3GP2",
        "video/x-flv" to "FLV",
        "video/x-ms-wmv" to "WMV",
        "video/mpeg" to "MPEG",
        "video/mp2t" to "TS",
        "video/mp2p" to "MPEG-PS",
        "video/ogg" to "OGV",
    )

    private val CODEC_MIME_TO_LABEL: Map<String, String> = mapOf(
        "audio/mpeg" to "MP3",
        "audio/mp4a-latm" to "AAC",
        "audio/flac" to "FLAC",
        "audio/raw" to "PCM",
        "audio/vorbis" to "Vorbis",
        "audio/opus" to "Opus",
        "audio/alac" to "ALAC",
        "audio/ac3" to "AC3",
        "audio/eac3" to "EAC3",
        "audio/eac3-joc" to "EAC3",
        "audio/vnd.dts" to "DTS",
        "audio/3gpp" to "AMR-NB",
        "audio/amr-wb" to "AMR-WB",
        "audio/x-ms-wma" to "WMA",
        "video/avc" to "H.264",
        "video/hevc" to "HEVC",
        "video/x-vnd.on2.vp8" to "VP8",
        "video/x-vnd.on2.vp9" to "VP9",
        "video/av01" to "AV1",
        "video/mp4v-es" to "MPEG-4",
        "video/mpeg2" to "MPEG-2",
        "video/3gpp" to "H.263",
        "video/x-ms-wmv" to "WMV",
    )

    fun extractExtension(displayName: String): String {
        val raw = displayName.substringAfterLast('.', "").trim().lowercase(Locale.getDefault())
        return if (raw.isNotEmpty() && raw.length <= 5 && raw.all { it.isLetterOrDigit() }) raw else ""
    }

    fun isAudioCandidate(
        context: Context,
        uri: Uri,
        displayName: String,
        mimeType: String?,
    ): Boolean {
        val mime = (mimeType ?: "").lowercase(Locale.getDefault())
        if (mime.startsWith("audio/")) return true
        val ext = extractExtension(displayName)
        if (ext in SUPPORTED_AUDIO_EXTENSIONS) return true
        if (mime.isEmpty() || mime == "application/octet-stream" || mime.startsWith("application/ogg")) {
            return detectTrackType(context, uri) == MediaType.AUDIO
        }
        return false
    }

    fun isVideoCandidate(
        context: Context,
        uri: Uri,
        displayName: String,
        mimeType: String?,
    ): Boolean {
        val mime = (mimeType ?: "").lowercase(Locale.getDefault())
        if (mime.startsWith("video/")) return true
        val ext = extractExtension(displayName)
        if (ext in SUPPORTED_VIDEO_EXTENSIONS) return true
        if (mime.isEmpty() || mime == "application/octet-stream" || mime.startsWith("application/ogg")) {
            return detectTrackType(context, uri) == MediaType.VIDEO
        }
        return false
    }

    private fun detectTrackType(context: Context, uri: Uri): MediaType? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var hasVideo = false
            var hasAudio = false
            for (i in 0 until extractor.trackCount) {
                val trackMime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.lowercase(Locale.getDefault()) ?: continue
                if (trackMime.startsWith("video/")) hasVideo = true
                if (trackMime.startsWith("audio/")) hasAudio = true
            }
            when {
                hasVideo -> MediaType.VIDEO
                hasAudio -> MediaType.AUDIO
                else -> null
            }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Extracts real media metadata from a content:// or file:// URI using ContentResolver,
     * MediaMetadataRetriever, and MediaExtractor. Gracefully handles missing or corrupted
     * metadata without crashing or fabricating placeholder bitrates.
     */
    fun extractMediaItem(
        context: Context,
        uri: Uri,
        id: String,
        fallbackType: MediaType,
        folderName: String,
        isExternalStorage: Boolean,
        knownDisplayName: String? = null,
        knownMimeType: String? = null,
        knownSizeBytes: Long? = null,
        knownLastModifiedMs: Long? = null,
    ): MediaItem {
        val resolver = context.contentResolver
        var displayName = knownDisplayName?.takeIf { it.isNotBlank() }
        var sizeBytes = knownSizeBytes?.takeIf { it > 0L } ?: 0L
        var lastModifiedMs = knownLastModifiedMs?.takeIf { it > 0L } ?: System.currentTimeMillis()

        if (displayName == null || sizeBytes <= 0L) {
            try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (displayName == null && nameIdx >= 0 && !c.isNull(nameIdx)) {
                            displayName = c.getString(nameIdx)
                        }
                        if (sizeBytes <= 0L && sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                            sizeBytes = c.getLong(sizeIdx)
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        if (sizeBytes <= 0L) {
            sizeBytes = resolveFileSizeBytes(context, uri)
        }

        val finalDisplayName = displayName?.ifBlank { null }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null }
            ?: if (fallbackType == MediaType.VIDEO) "Video" else "Audio"

        val ext = extractExtension(finalDisplayName)
        val dotExt = if (ext.isNotEmpty()) ".$ext" else null
        val mimeType = (knownMimeType?.takeIf { it.isNotBlank() } ?: runCatching { resolver.getType(uri) }.getOrNull())
            ?.lowercase(Locale.getDefault())

        var durationMs = 0L
        var rawBitrateBps = 0L
        var containerMime: String? = null
        var titleMeta: String? = null
        var artistMeta: String? = null
        var genreMeta: String? = null
        var width = 0
        var height = 0
        var hasVideoFlag = false
        var sampleRateHz = 0
        var channelCount = 0

        val retriever = MediaMetadataRetriever()
        try {
            setRetrieverDataSource(retriever, context, uri)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            rawBitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            containerMime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)?.lowercase(Locale.getDefault())
            titleMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()?.ifBlank { null }
            artistMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()?.ifBlank { null }
            genreMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)?.trim()
                ?.takeUnless { it.isBlank() || it.equals("<unknown>", ignoreCase = true) }
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            hasVideoFlag = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                ?.equals("yes", ignoreCase = true) == true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                sampleRateHz = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull() ?: 0
            }
        } catch (_: Throwable) {
            // Gracefully handle unsupported/corrupted files or unreadable providers
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }

        // Inspect actual container & codec tracks via MediaExtractor
        var detectedCodecLabel: String? = null
        var detectedBitrateMode: String? = null
        var extractorHasVideo = false
        var extractorHasAudio = false
        var extractorAudioBitrateBps = 0L
        val extractor = MediaExtractor()
        try {
            setExtractorDataSource(extractor, context, uri)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val trackMime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.getDefault()) ?: continue
                if (trackMime.startsWith("video/")) {
                    extractorHasVideo = true
                    if (width <= 0 && fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = fmt.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (height <= 0 && fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (detectedCodecLabel == null) {
                        detectedCodecLabel = CODEC_MIME_TO_LABEL[trackMime]
                    }
                } else if (trackMime.startsWith("audio/")) {
                    extractorHasAudio = true
                    if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        val sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (sr > 0) sampleRateHz = sr
                    }
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        val ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (ch > 0) channelCount = ch
                    }
                    if (extractorAudioBitrateBps <= 0L && fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        val br = fmt.getInteger(MediaFormat.KEY_BIT_RATE).toLong()
                        if (br > 0L) extractorAudioBitrateBps = br
                    }
                    if (durationMs <= 0L && fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        val durUs = fmt.getLong(MediaFormat.KEY_DURATION)
                        if (durUs > 0L) durationMs = durUs / 1000L
                    }
                    if (detectedCodecLabel == null && !extractorHasVideo) {
                        detectedCodecLabel = CODEC_MIME_TO_LABEL[trackMime]
                    }
                }
                if (rawBitrateBps <= 0L && fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                    rawBitrateBps = fmt.getInteger(MediaFormat.KEY_BIT_RATE).toLong()
                }
                if (detectedBitrateMode == null && fmt.containsKey(MediaFormat.KEY_BITRATE_MODE)) {
                    detectedBitrateMode = when (fmt.getInteger(MediaFormat.KEY_BITRATE_MODE)) {
                        1 -> "VBR"
                        2 -> "CBR"
                        else -> null
                    }
                }
            }
        } catch (_: Throwable) {
            // Unsupported container/codec — leave defaults graceful
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }

        val resolvedType = when {
            hasVideoFlag || extractorHasVideo -> MediaType.VIDEO
            extractorHasAudio -> MediaType.AUDIO
            mimeType?.startsWith("video/") == true -> MediaType.VIDEO
            mimeType?.startsWith("audio/") == true -> MediaType.AUDIO
            ext in SUPPORTED_VIDEO_EXTENSIONS -> MediaType.VIDEO
            ext in SUPPORTED_AUDIO_EXTENSIONS -> MediaType.AUDIO
            else -> fallbackType
        }

        val effectiveMime = containerMime ?: mimeType
        val formatLabel = MIME_TO_FORMAT_LABEL[effectiveMime]
            ?: if (ext.isNotEmpty()) ext.uppercase(Locale.getDefault()) else "Unknown"

        val durationSeconds = (durationMs / 1000L).toInt().coerceAtLeast(0)
        val durationText = if (durationSeconds > 0) formatDurationSeconds(durationSeconds) else "Unavailable"

        val sizeMb = if (sizeBytes > 0L) sizeBytes.toFloat() / (1024f * 1024f) else 0f
        val fileSizeText = formatFileSize(sizeBytes)

        // Prefer actual audio track bitrate from MediaExtractor, then MediaMetadataRetriever,
        // then average bitrate computed from actual file size & duration when both are known.
        val resolvedBitrateBps = if (resolvedType == MediaType.AUDIO && extractorAudioBitrateBps > 0L) {
            extractorAudioBitrateBps
        } else {
            rawBitrateBps
        }
        val finalBitrateBps: Long
        val finalBitrateMode: String?
        if (resolvedBitrateBps > 0L) {
            finalBitrateBps = resolvedBitrateBps
            finalBitrateMode = detectedBitrateMode
        } else if (sizeBytes > 0L && durationMs > 0L) {
            finalBitrateBps = ((sizeBytes.toDouble() * 8.0) / (durationMs.toDouble() / 1000.0)).toLong()
            finalBitrateMode = detectedBitrateMode ?: "VBR"
        } else {
            finalBitrateBps = 0L
            finalBitrateMode = null
        }

        val bitrateText = formatBitrate(finalBitrateBps, resolvedType, finalBitrateMode)
        val resolutionText = formatResolution(width, height)
        val sampleRateText = formatSampleRate(sampleRateHz)
        val channelsText = formatChannelCount(channelCount)

        val cleanTitle = titleMeta
            ?: finalDisplayName.substringBeforeLast('.').ifBlank { finalDisplayName }
        val dateFmt = SimpleDateFormat("dd MMM yyyy", Locale.getDefault())

        return MediaItem(
            id = id,
            title = cleanTitle,
            date = dateFmt.format(Date(lastModifiedMs)),
            fileSize = fileSizeText,
            sizeBytesMb = sizeMb,
            format = formatLabel,
            duration = durationText,
            durationSeconds = durationSeconds,
            type = resolvedType,
            thumbnailRes = if (resolvedType == MediaType.VIDEO) R.drawable.img_media_lake else R.drawable.img_media_ocean,
            isFavorite = false,
            resolution = resolutionText,
            bitrate = bitrateText,
            sampleRate = sampleRateText,
            channels = channelsText,
            genre = genreMeta ?: if (isExternalStorage) "External" else "Unknown",
            folder = folderName,
            artistOrChannel = artistMeta ?: if (isExternalStorage) "External Storage" else "Internal Storage",
            dateOrder = lastModifiedMs,
            storageUri = uri.toString(),
            isExternalStorage = isExternalStorage,
            fileExtension = dotExt,
            mimeType = effectiveMime,
            codecLabel = detectedCodecLabel,
            bitrateMode = finalBitrateMode,
        )
    }

    /**
     * Checks whether a URI can actually be parsed/opened by Android's media engine without crashing.
     */
    fun probePlayability(context: Context, uriString: String): PlayabilityCheckResult {
        val uri = try {
            Uri.parse(uriString)
        } catch (_: Throwable) {
            return PlayabilityCheckResult(false, reason = "Invalid media path")
        }
        return try {
            val detected = detectTrackType(context, uri)
            if (detected != null) {
                PlayabilityCheckResult(true, detectedType = detected)
            } else {
                // Confirm the file descriptor itself is readable for formats decoded externally
                val afdReadable = runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
                }.getOrDefault(false)
                val fileReadable = uri.scheme.equals("file", ignoreCase = true) &&
                    !uri.path.isNullOrBlank() &&
                    runCatching { File(uri.path!!).let { it.exists() && it.canRead() } }.getOrDefault(false)
                if (afdReadable || fileReadable) {
                    PlayabilityCheckResult(true, detectedType = null)
                } else {
                    PlayabilityCheckResult(false, reason = "File is unavailable or cannot be read")
                }
            }
        } catch (_: Throwable) {
            PlayabilityCheckResult(false, reason = "Unsupported or corrupted media file")
        }
    }

    /**
     * Deletes the actual underlying file for a MediaItem when backed by a SAF/file/MediaStore URI,
     * handling Android 10+ scoped storage exceptions gracefully.
     */
    fun deleteMediaFile(context: Context, item: MediaItem): DeleteFileResult {
        val uriString = item.storageUri ?: return DeleteFileResult.RemovedFromLibraryOnly
        val uri = try {
            Uri.parse(uriString)
        } catch (_: Throwable) {
            return DeleteFileResult.Failed("Invalid file location.")
        }
        return try {
            when {
                uri.scheme.equals("file", ignoreCase = true) -> {
                    val file = File(uri.path ?: return DeleteFileResult.Failed("File path unavailable."))
                    if (!file.exists()) {
                        DeleteFileResult.RemovedFromLibraryOnly
                    } else if (file.delete()) {
                        DeleteFileResult.Deleted
                    } else {
                        DeleteFileResult.Failed("Could not delete \"${item.title}\" from storage.")
                    }
                }
                DocumentsContract.isDocumentUri(context, uri) -> {
                    val deleted = DocumentsContract.deleteDocument(context.contentResolver, uri)
                    if (deleted) {
                        DeleteFileResult.Deleted
                    } else {
                        DeleteFileResult.Failed("Storage provider denied deleting \"${item.title}\".")
                    }
                }
                else -> {
                    val rows = context.contentResolver.delete(uri, null, null)
                    if (rows > 0) {
                        DeleteFileResult.Deleted
                    } else {
                        DeleteFileResult.RemovedFromLibraryOnly
                    }
                }
            }
        } catch (_: SecurityException) {
            DeleteFileResult.PermissionRequired(
                "Permission required to delete \"${item.title}\" from storage. Grant write access or remove it in your file manager.",
            )
        } catch (t: Throwable) {
            DeleteFileResult.Failed("Unable to delete \"${item.title}\": ${t.localizedMessage ?: "unknown error"}")
        }
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return "Unavailable"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> "${"%.2f".format(Locale.US, gb)} GB"
            mb >= 1.0 -> "${"%.1f".format(Locale.US, mb)} MB"
            kb >= 1.0 -> "${"%.0f".format(Locale.US, kb)} KB"
            else -> "$bytes B"
        }
    }

    fun formatBitrate(bps: Long, type: MediaType, mode: String?): String {
        if (bps <= 0L) return "Unavailable"
        val base = if (type == MediaType.VIDEO && bps >= 1_000_000L) {
            "${"%.1f".format(Locale.US, bps / 1_000_000.0)} Mbps"
        } else {
            val kbps = (bps / 1000.0).toInt().coerceAtLeast(1)
            "$kbps kbps"
        }
        return if (!mode.isNullOrBlank()) "$base ($mode)" else base
    }

    /**
     * Enriches an existing audio MediaItem using real metadata from its content:// or file:// URI
     * (OpenableColumns.SIZE / file descriptor, MediaExtractor audio track format, and
     * MediaMetadataRetriever). Never fabricates missing values or clobbers valid existing fields
     * with "Unavailable"/"Unknown".
     */
    fun enrichAudioItem(context: Context, item: MediaItem): MediaItem {
        val uriString = item.storageUri?.takeIf { it.isNotBlank() } ?: return item
        val uri = try {
            Uri.parse(uriString)
        } catch (_: Throwable) {
            return item
        }

        val sizeBytes = resolveFileSizeBytes(context, uri)
        val knownSizeBytes = if (sizeBytes > 0L) {
            sizeBytes
        } else if (item.sizeBytesMb > 0f) {
            (item.sizeBytesMb * 1024f * 1024f).toLong()
        } else {
            0L
        }

        var durationMs = 0L
        var retrieverBitrateBps = 0L
        var retrieverSampleRateHz = 0
        var containerMime: String? = null
        var artistMeta: String? = null
        var genreMeta: String? = null

        val retriever = MediaMetadataRetriever()
        try {
            setRetrieverDataSource(retriever, context, uri)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            retrieverBitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            containerMime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)?.lowercase(Locale.getDefault())
            artistMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()
                ?.takeUnless { it.isBlank() || it.equals("<unknown>", ignoreCase = true) }
            genreMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)?.trim()
                ?.takeUnless { it.isBlank() || it.equals("<unknown>", ignoreCase = true) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                retrieverSampleRateHz = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull() ?: 0
            }
        } catch (_: Throwable) {
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }

        var sampleRateHz = retrieverSampleRateHz
        var channelCount = 0
        var extractorBitrateBps = 0L
        var detectedCodecLabel: String? = null
        var detectedBitrateMode: String? = null

        val extractor = MediaExtractor()
        try {
            setExtractorDataSource(extractor, context, uri)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val trackMime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.getDefault()) ?: continue
                if (trackMime.startsWith("audio/")) {
                    if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        val sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (sr > 0) sampleRateHz = sr
                    }
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        val ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (ch > 0) channelCount = ch
                    }
                    if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        val br = fmt.getInteger(MediaFormat.KEY_BIT_RATE).toLong()
                        if (br > 0L) extractorBitrateBps = br
                    }
                    if (durationMs <= 0L && fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        val durUs = fmt.getLong(MediaFormat.KEY_DURATION)
                        if (durUs > 0L) durationMs = durUs / 1000L
                    }
                    if (detectedCodecLabel == null) {
                        detectedCodecLabel = CODEC_MIME_TO_LABEL[trackMime]
                    }
                    if (detectedBitrateMode == null && fmt.containsKey(MediaFormat.KEY_BITRATE_MODE)) {
                        detectedBitrateMode = when (fmt.getInteger(MediaFormat.KEY_BITRATE_MODE)) {
                            1 -> "VBR"
                            2 -> "CBR"
                            else -> null
                        }
                    }
                    break
                }
            }
        } catch (_: Throwable) {
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }

        val effectiveDurationMs = if (durationMs > 0L) durationMs else item.durationSeconds * 1000L
        val rawBitrateBps = when {
            extractorBitrateBps > 0L -> extractorBitrateBps
            retrieverBitrateBps > 0L -> retrieverBitrateBps
            else -> 0L
        }
        val finalBitrateBps: Long
        val finalBitrateMode: String?
        if (rawBitrateBps > 0L) {
            finalBitrateBps = rawBitrateBps
            finalBitrateMode = detectedBitrateMode
        } else if (knownSizeBytes > 0L && effectiveDurationMs > 0L) {
            finalBitrateBps = ((knownSizeBytes.toDouble() * 8.0) / (effectiveDurationMs.toDouble() / 1000.0)).toLong()
            finalBitrateMode = detectedBitrateMode
        } else {
            finalBitrateBps = 0L
            finalBitrateMode = null
        }

        val updatedSizeMb = if (sizeBytes > 0L) sizeBytes.toFloat() / (1024f * 1024f) else item.sizeBytesMb
        val updatedFileSize = if (sizeBytes > 0L) formatFileSize(sizeBytes) else item.fileSize

        val updatedDurationSec = if (durationMs > 0L) (durationMs / 1000L).toInt().coerceAtLeast(0) else item.durationSeconds
        val updatedDuration = if (updatedDurationSec > 0 && isMetadataMissing(item.duration)) {
            formatDurationSeconds(updatedDurationSec)
        } else {
            item.duration
        }

        val extractedBitrate = formatBitrate(finalBitrateBps, MediaType.AUDIO, finalBitrateMode)
        val updatedBitrate = if (!isMetadataMissing(extractedBitrate)) extractedBitrate else item.bitrate

        val extractedSampleRate = formatSampleRate(sampleRateHz)
        val updatedSampleRate = if (!isMetadataMissing(extractedSampleRate)) extractedSampleRate else item.sampleRate

        val extractedChannels = formatChannelCount(channelCount)
        val updatedChannels = if (!isMetadataMissing(extractedChannels)) extractedChannels else item.channels

        val updatedFormat = if (isMetadataMissing(item.format) && containerMime != null) {
            MIME_TO_FORMAT_LABEL[containerMime] ?: item.format
        } else {
            item.format
        }

        val updatedArtist = if (artistMeta != null && (item.artistOrChannel.isBlank() || item.artistOrChannel == "Unknown Artist" || item.artistOrChannel == "Internal Storage" || item.artistOrChannel == "External Storage")) {
            artistMeta
        } else {
            item.artistOrChannel
        }

        val updatedGenre = if (genreMeta != null && isMetadataMissing(item.genre)) {
            genreMeta
        } else {
            item.genre
        }

        return item.copy(
            fileSize = updatedFileSize,
            sizeBytesMb = updatedSizeMb,
            format = updatedFormat,
            duration = updatedDuration,
            durationSeconds = updatedDurationSec,
            bitrate = updatedBitrate,
            sampleRate = updatedSampleRate,
            channels = updatedChannels,
            artistOrChannel = updatedArtist,
            genre = updatedGenre,
            mimeType = item.mimeType ?: containerMime,
            codecLabel = item.codecLabel ?: detectedCodecLabel,
            bitrateMode = finalBitrateMode ?: item.bitrateMode,
        )
    }

    /**
     * Resolves actual file size in bytes using OpenableColumns.SIZE, direct File length for
     * file:// URIs, AssetFileDescriptor.length, and ParcelFileDescriptor.statSize.
     */
    fun resolveFileSizeBytes(context: Context, uri: Uri): Long {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path
            if (!path.isNullOrBlank()) {
                val len = runCatching { File(path).length() }.getOrDefault(0L)
                if (len > 0L) return len
            }
        }
        val resolver = context.contentResolver
        try {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                        val size = c.getLong(sizeIdx)
                        if (size > 0L) return size
                    }
                }
            }
        } catch (_: Throwable) {
        }
        try {
            resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0L) return afd.length
            }
        } catch (_: Throwable) {
        }
        try {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                if (pfd.statSize > 0L) return pfd.statSize
            }
        } catch (_: Throwable) {
        }
        return 0L
    }

    private fun setRetrieverDataSource(
        retriever: MediaMetadataRetriever,
        context: Context,
        uri: Uri,
    ) {
        if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
            try {
                retriever.setDataSource(uri.path)
                return
            } catch (_: Throwable) {
            }
        }
        retriever.setDataSource(context, uri)
    }

    private fun setExtractorDataSource(
        extractor: MediaExtractor,
        context: Context,
        uri: Uri,
    ) {
        if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
            try {
                extractor.setDataSource(uri.path!!)
                return
            } catch (_: Throwable) {
            }
        }
        extractor.setDataSource(context, uri, null)
    }

    fun isMetadataMissing(value: String?): Boolean {
        if (value.isNullOrBlank()) return true
        val trimmed = value.trim()
        return trimmed.equals("Unavailable", ignoreCase = true) ||
            trimmed.equals("Unknown", ignoreCase = true) ||
            trimmed == "—" ||
            trimmed == "00:00"
    }

    fun audioNeedsMetadataEnrichment(item: MediaItem): Boolean {
        if (item.type != MediaType.AUDIO || item.storageUri.isNullOrBlank()) return false
        return isMetadataMissing(item.fileSize) ||
            isMetadataMissing(item.channels) ||
            isMetadataMissing(item.bitrate) ||
            isMetadataMissing(item.sampleRate) ||
            isMetadataMissing(item.genre)
    }

    fun formatSampleRate(sampleRateHz: Int): String {
        if (sampleRateHz <= 0) return "Unavailable"
        if (sampleRateHz < 1000) return "$sampleRateHz Hz"
        val khz = sampleRateHz / 1000.0
        if (khz % 1.0 == 0.0) return "${khz.toInt()} kHz"
        val formatted = String.format(Locale.US, "%.3f", khz)
            .trimEnd('0')
            .trimEnd('.')
        return "$formatted kHz"
    }

    fun formatChannelCount(channelCount: Int): String = when (channelCount) {
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1 Surround"
        8 -> "7.1 Surround"
        in 3..32 -> "${channelCount}Ch"
        else -> "Unavailable"
    }

    /**
     * Compact label for the audio player metadata bar (e.g. "Stereo (2Ch)" -> "Stereo").
     */
    fun formatChannelDisplay(rawChannels: String?): String {
        val value = rawChannels?.trim().orEmpty()
        if (value.isEmpty() || value == "—") return "Unavailable"
        return when {
            value.equals("Mono (1Ch)", ignoreCase = true) -> "Mono"
            value.equals("Stereo (2Ch)", ignoreCase = true) -> "Stereo"
            else -> value
        }
    }

    /**
     * Compact bitrate label for the audio player metadata bar (e.g. "128 kbps (VBR)" -> "128 kbps").
     */
    fun formatAudioBitrateDisplay(rawBitrate: String?): String {
        val value = rawBitrate?.trim().orEmpty()
        if (value.isEmpty() || value == "—") return "Unavailable"
        return value.substringBefore(" (").trim().ifEmpty { "Unavailable" }
    }

    fun formatFormatWithExtension(
        format: String,
        extension: String?,
        codecLabel: String? = null,
    ): String {
        val fmt = format.trim().ifBlank { "Unknown" }
        val extClean = extension?.trim()?.lowercase(Locale.getDefault())?.let {
            if (it.isEmpty()) null else if (it.startsWith(".")) it else ".$it"
        } ?: when {
            fmt.equals("Unknown", ignoreCase = true) -> null
            else -> ".${fmt.lowercase(Locale.getDefault()).replace(" ", "")}"
        }
        val withExt = if (extClean != null) "$fmt ($extClean)" else fmt
        return if (!codecLabel.isNullOrBlank() && !codecLabel.equals(fmt, ignoreCase = true)) {
            "$withExt • $codecLabel"
        } else {
            withExt
        }
    }

    private fun formatResolution(width: Int, height: Int): String? {
        if (width <= 0 || height <= 0) return null
        return when {
            width >= 3800 || height >= 2100 -> "4K"
            width >= 2500 || height >= 1400 -> "1440p"
            width >= 1900 || height >= 1000 -> "1080p"
            width >= 1200 || height >= 700 -> "720p"
            height >= 480 -> "480p"
            else -> "${width}×${height}"
        }
    }
}
