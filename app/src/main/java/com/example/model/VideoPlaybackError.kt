package com.example.model

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import androidx.media3.common.PlaybackException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale

/**
 * High-level user-facing failure categories for video playback.
 */
enum class VideoPlaybackErrorCategory {
    UNSUPPORTED_FORMAT,
    UNSUPPORTED_CODEC,
    CORRUPTED_FILE,
    PERMISSION_DENIED,
    UNAVAILABLE_FILE,
    DECODER_FAILURE,
    NETWORK_ERROR,
    PLAYBACK_INTERRUPTED,
    UNKNOWN,
}

/**
 * User-friendly playback error state with no raw exceptions, stack traces,
 * file paths, or internal error codes.
 */
data class VideoPlaybackError(
    val category: VideoPlaybackErrorCategory,
    val categoryLabel: String,
    val message: String,
    val suggestedAction: String,
    val canRetry: Boolean,
)

/**
 * Lightweight metadata probed off the main thread to pinpoint I/O, permission,
 * or format causes without leaking raw paths or exception strings to the UI.
 */
data class VideoErrorProbeResult(
    val isFileMissing: Boolean? = null,
    val isPermissionDenied: Boolean? = null,
    val isEmptyFile: Boolean? = null,
    val mimeType: String? = null,
    val displayName: String? = null,
)

/**
 * Translates Android [MediaPlayer] errors and open/prepare [Throwable]s into
 * concise, plain-language [VideoPlaybackError] messages for the video player.
 */
object VideoPlaybackErrorClassifier {

    // Standard errno values surfaced by Android's MediaPlayer / Stagefright layer
    private const val ERRNO_EPERM = -1
    private const val ERRNO_ENOENT = -2
    private const val ERRNO_EIO = -5
    private const val ERRNO_ENOMEM = -12
    private const val ERRNO_EACCES = -13
    private const val ERRNO_ENODEV = -19
    private const val ERRNO_EINVAL = -22
    private const val ERRNO_INVALID_STATE = -38
    private const val MEDIA_ERROR_SYSTEM = Int.MIN_VALUE

    private val LEGACY_CONTAINER_LABELS = mapOf(
        "avi" to "AVI",
        "mkv" to "MKV",
        "flv" to "FLV",
        "wmv" to "WMV",
        "asf" to "ASF",
        "rm" to "RM",
        "rmvb" to "RMVB",
        "vob" to "VOB",
        "mov" to "MOV",
        "divx" to "DivX",
        "xvid" to "Xvid",
        "ogv" to "OGV",
        "ogg" to "OGG",
        "m2ts" to "M2TS",
        "mts" to "MTS",
        "ts" to "TS",
        "3g2" to "3G2",
        "f4v" to "F4V",
        "mpg" to "MPEG",
        "mpeg" to "MPEG",
        "mxf" to "MXF",
        "swf" to "SWF",
    )

    private val LEGACY_MIME_LABELS = mapOf(
        "video/x-msvideo" to "AVI",
        "video/avi" to "AVI",
        "video/msvideo" to "AVI",
        "video/x-ms-wmv" to "WMV",
        "video/x-ms-asf" to "ASF",
        "video/x-flv" to "FLV",
        "video/flv" to "FLV",
        "video/x-matroska" to "MKV",
        "video/quicktime" to "MOV",
        "video/ogg" to "OGV",
        "video/mpeg" to "MPEG",
        "video/mp2t" to "TS",
        "video/divx" to "DivX",
        "video/x-divx" to "DivX",
        "video/vnd.rn-realvideo" to "RMVB",
        "video/mxf" to "MXF",
    )

    fun fromMediaPlayerError(
        what: Int,
        extra: Int,
        uriString: String? = null,
        probe: VideoErrorProbeResult? = null,
    ): VideoPlaybackError {
        val isNetwork = isNetworkUri(uriString)
        val unsupportedFormatLabel = resolveUnsupportedContainerLabel(
            uriString = uriString,
            displayName = probe?.displayName,
            mimeType = probe?.mimeType,
        )

        if (probe?.isPermissionDenied == true) {
            return permissionDeniedError()
        }
        if (probe?.isFileMissing == true) {
            return unavailableFileError(isNetwork = isNetwork)
        }
        if (probe?.isEmptyFile == true) {
            return emptyFileError()
        }

        // Check specific low-level extra codes first when present
        when (extra) {
            MediaPlayer.MEDIA_ERROR_IO -> {
                return if (isNetwork) {
                    networkError()
                } else {
                    unreadableFileError()
                }
            }
            MediaPlayer.MEDIA_ERROR_MALFORMED -> return corruptedFileError()
            MediaPlayer.MEDIA_ERROR_UNSUPPORTED -> {
                return if (unsupportedFormatLabel != null) {
                    unsupportedFormatError(unsupportedFormatLabel)
                } else {
                    unsupportedCodecError()
                }
            }
            MediaPlayer.MEDIA_ERROR_TIMED_OUT -> return timedOutError(isNetwork = isNetwork)
            ERRNO_EACCES, ERRNO_EPERM -> return permissionDeniedError()
            ERRNO_ENOENT -> return unavailableFileError(isNetwork = isNetwork)
            ERRNO_ENOMEM -> return lowMemoryDecoderError()
            ERRNO_ENODEV -> return decoderFailureError()
            ERRNO_EINVAL -> {
                return if (unsupportedFormatLabel != null) {
                    unsupportedFormatError(unsupportedFormatLabel)
                } else {
                    corruptedOrUnsupportedError()
                }
            }
            ERRNO_INVALID_STATE -> return interruptedError()
            ERRNO_EIO -> return if (isNetwork) networkError() else unreadableFileError()
            MEDIA_ERROR_SYSTEM -> {
                return if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED) {
                    serverDiedError()
                } else if (unsupportedFormatLabel != null) {
                    unsupportedFormatError(unsupportedFormatLabel)
                } else {
                    decoderFailureError()
                }
            }
        }

        // Fall back to MediaPlayer `what` code
        return when (what) {
            MediaPlayer.MEDIA_ERROR_SERVER_DIED -> serverDiedError()
            MediaPlayer.MEDIA_ERROR_NOT_VALID_FOR_PROGRESSIVE_PLAYBACK -> {
                VideoPlaybackError(
                    category = VideoPlaybackErrorCategory.UNSUPPORTED_FORMAT,
                    categoryLabel = "Unsupported format",
                    message = "This video format isn't supported for direct playback.",
                    suggestedAction = "Convert the video to MP4 (H.264) or try another copy.",
                    canRetry = false,
                )
            }
            MediaPlayer.MEDIA_ERROR_IO -> if (isNetwork) networkError() else unreadableFileError()
            MediaPlayer.MEDIA_ERROR_MALFORMED -> corruptedFileError()
            MediaPlayer.MEDIA_ERROR_UNSUPPORTED -> {
                if (unsupportedFormatLabel != null) {
                    unsupportedFormatError(unsupportedFormatLabel)
                } else {
                    unsupportedCodecError()
                }
            }
            MediaPlayer.MEDIA_ERROR_TIMED_OUT -> timedOutError(isNetwork = isNetwork)
            MediaPlayer.MEDIA_ERROR_UNKNOWN -> {
                if (unsupportedFormatLabel != null) {
                    unsupportedFormatError(unsupportedFormatLabel)
                } else {
                    unknownError()
                }
            }
            else -> unknownError()
        }
    }

    fun fromThrowable(
        throwable: Throwable,
        uriString: String? = null,
        probe: VideoErrorProbeResult? = null,
    ): VideoPlaybackError {
        val isNetwork = isNetworkUri(uriString)
        val unsupportedFormatLabel = resolveUnsupportedContainerLabel(
            uriString = uriString,
            displayName = probe?.displayName,
            mimeType = probe?.mimeType,
        )

        if (probe?.isPermissionDenied == true || throwable is SecurityException) {
            return permissionDeniedError()
        }
        if (probe?.isFileMissing == true || throwable is FileNotFoundException) {
            return unavailableFileError(isNetwork = isNetwork)
        }
        if (probe?.isEmptyFile == true) {
            return emptyFileError()
        }

        val hint = throwable.message?.lowercase(Locale.US).orEmpty()

        return when (throwable) {
            is UnsupportedOperationException -> {
                if (unsupportedFormatLabel != null) {
                    unsupportedFormatError(unsupportedFormatLabel)
                } else {
                    unsupportedCodecError()
                }
            }
            is IllegalStateException -> interruptedError()
            is IllegalArgumentException -> {
                when {
                    hint.contains("permission") || hint.contains("denied") -> permissionDeniedError()
                    hint.contains("no such file") || hint.contains("not found") -> unavailableFileError(isNetwork = isNetwork)
                    unsupportedFormatLabel != null -> unsupportedFormatError(unsupportedFormatLabel)
                    else -> unsupportedFormatError(null)
                }
            }
            is IOException -> {
                when {
                    hint.contains("permission") || hint.contains("eacces") || hint.contains("eperm") -> permissionDeniedError()
                    hint.contains("no such file") || hint.contains("enoent") || hint.contains("not found") -> unavailableFileError(isNetwork = isNetwork)
                    hint.contains("malformed") || hint.contains("corrupt") || hint.contains("invalid") -> corruptedFileError()
                    hint.contains("unsupported") || hint.contains("codec") -> {
                        if (unsupportedFormatLabel != null) unsupportedFormatError(unsupportedFormatLabel) else unsupportedCodecError()
                    }
                    isNetwork -> networkError()
                    else -> unreadableFileError()
                }
            }
            is RuntimeException -> {
                when {
                    hint.contains("codec") || hint.contains("decoder") -> decoderFailureError()
                    hint.contains("permission") -> permissionDeniedError()
                    hint.contains("not found") -> unavailableFileError(isNetwork = isNetwork)
                    else -> unknownError()
                }
            }
            else -> unknownError()
        }
    }

    /**
     * Checks whether a URI or display name points to a failure-prone error case
     * that can be refined off the main thread.
     */
    fun shouldProbeSource(what: Int, extra: Int): Boolean {
        return extra == MediaPlayer.MEDIA_ERROR_IO ||
            extra == MediaPlayer.MEDIA_ERROR_UNSUPPORTED ||
            extra == MediaPlayer.MEDIA_ERROR_MALFORMED ||
            extra == ERRNO_ENOENT ||
            extra == ERRNO_EACCES ||
            extra == ERRNO_EPERM ||
            extra == ERRNO_EINVAL ||
            extra == MEDIA_ERROR_SYSTEM ||
            what == MediaPlayer.MEDIA_ERROR_UNKNOWN ||
            what == MediaPlayer.MEDIA_ERROR_IO
    }

    fun fromExoPlaybackException(
        error: PlaybackException,
        uriString: String? = null,
        probe: VideoErrorProbeResult? = null,
    ): VideoPlaybackError {
        val isNetwork = isNetworkUri(uriString)
        val unsupportedFormatLabel = resolveUnsupportedContainerLabel(
            uriString = uriString,
            displayName = probe?.displayName,
            mimeType = probe?.mimeType,
        )

        if (probe?.isPermissionDenied == true) {
            return permissionDeniedError()
        }
        if (probe?.isFileMissing == true) {
            return unavailableFileError(isNetwork = isNetwork)
        }
        if (probe?.isEmptyFile == true) {
            return emptyFileError()
        }

        val hint = buildString {
            error.message?.let { append(it.lowercase(Locale.US)).append(' ') }
            var c: Throwable? = error.cause
            var depth = 0
            while (c != null && depth < 4) {
                c.message?.let { append(it.lowercase(Locale.US)).append(' ') }
                c = c.cause
                depth++
            }
        }

        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> permissionDeniedError()
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> unavailableFileError(isNetwork = isNetwork)
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
            -> networkError()
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_TIMEOUT,
            -> timedOutError(isNetwork = isNetwork)
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            -> {
                when {
                    hint.contains("permission") || hint.contains("eacces") || hint.contains("eperm") -> permissionDeniedError()
                    hint.contains("no such file") || hint.contains("enoent") || hint.contains("not found") -> unavailableFileError(isNetwork = isNetwork)
                    isNetwork -> networkError()
                    else -> unreadableFileError()
                }
            }
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            -> corruptedFileError()
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            -> {
                if (unsupportedFormatLabel != null) {
                    unsupportedFormatError(unsupportedFormatLabel)
                } else {
                    unsupportedFormatError(null)
                }
            }
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            -> {
                if (unsupportedFormatLabel != null) {
                    unsupportedFormatError(unsupportedFormatLabel)
                } else {
                    unsupportedCodecError()
                }
            }
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
            -> decoderFailureError()
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            -> decoderFailureError()
            else -> {
                error.cause?.let { cause ->
                    return fromThrowable(cause, uriString = uriString, probe = probe)
                }
                if (unsupportedFormatLabel != null) {
                    unsupportedFormatError(unsupportedFormatLabel)
                } else {
                    unknownError()
                }
            }
        }
    }

    fun shouldProbeExoException(error: PlaybackException): Boolean {
        return error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NO_PERMISSION ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_UNSPECIFIED
    }

    fun shouldProbeThrowable(throwable: Throwable): Boolean {
        return throwable is IOException ||
            throwable is IllegalArgumentException ||
            throwable is RuntimeException
    }

    private fun isNetworkUri(uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        val lower = uriString.trim().lowercase(Locale.US)
        return lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("rtsp://") ||
            lower.startsWith("rtmp://")
    }

    private fun resolveUnsupportedContainerLabel(
        uriString: String?,
        displayName: String?,
        mimeType: String?,
    ): String? {
        val normalizedMime = mimeType?.trim()?.lowercase(Locale.US)
        if (!normalizedMime.isNullOrEmpty()) {
            LEGACY_MIME_LABELS[normalizedMime]?.let { return it }
        }
        val candidates = listOfNotNull(displayName, uriString)
        for (raw in candidates) {
            val cleaned = raw.substringBefore('?').substringBefore('#')
            val ext = cleaned.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.US)
            LEGACY_CONTAINER_LABELS[ext]?.let { return it }
        }
        return null
    }

    private fun unsupportedFormatError(formatLabel: String?): VideoPlaybackError {
        val msg = if (formatLabel != null) {
            "This $formatLabel video format isn't supported on this device."
        } else {
            "This video format isn't supported on this device."
        }
        return VideoPlaybackError(
            category = VideoPlaybackErrorCategory.UNSUPPORTED_FORMAT,
            categoryLabel = "Unsupported format",
            message = msg,
            suggestedAction = "Convert the video to MP4 (H.264) or choose another file.",
            canRetry = false,
        )
    }

    private fun unsupportedCodecError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.UNSUPPORTED_CODEC,
        categoryLabel = "Unsupported codec",
        message = "This video uses an audio or video codec your device can't decode.",
        suggestedAction = "Try a copy encoded with H.264/AAC in an MP4 container.",
        canRetry = false,
    )

    private fun corruptedFileError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.CORRUPTED_FILE,
        categoryLabel = "Corrupted file",
        message = "This video file appears to be damaged or incomplete.",
        suggestedAction = "Re-download the video or try another copy.",
        canRetry = false,
    )

    private fun corruptedOrUnsupportedError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.UNSUPPORTED_FORMAT,
        categoryLabel = "Unsupported format",
        message = "This video file is damaged or uses an unsupported format.",
        suggestedAction = "Try another copy or convert the video to MP4 (H.264).",
        canRetry = false,
    )

    private fun emptyFileError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.CORRUPTED_FILE,
        categoryLabel = "Corrupted file",
        message = "This video file is empty or didn't finish downloading.",
        suggestedAction = "Re-download the file or choose another video.",
        canRetry = false,
    )

    private fun permissionDeniedError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.PERMISSION_DENIED,
        categoryLabel = "Permission denied",
        message = "PlayFi doesn't have permission to access this video file.",
        suggestedAction = "Grant media access in Settings, then tap Retry.",
        canRetry = true,
    )

    private fun unavailableFileError(isNetwork: Boolean): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.UNAVAILABLE_FILE,
        categoryLabel = "File unavailable",
        message = if (isNetwork) {
            "This video stream is currently unavailable or was removed."
        } else {
            "This video file couldn't be found. It may have been moved or deleted."
        },
        suggestedAction = if (isNetwork) {
            "Check the link or try again later."
        } else {
            "Refresh your video library or choose another video."
        },
        canRetry = isNetwork,
    )

    private fun unreadableFileError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.UNAVAILABLE_FILE,
        categoryLabel = "File unavailable",
        message = "This video file couldn't be read from storage.",
        suggestedAction = "Check that storage is available and tap Retry.",
        canRetry = true,
    )

    private fun networkError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.NETWORK_ERROR,
        categoryLabel = "Connection error",
        message = "Couldn't load this video due to a network issue.",
        suggestedAction = "Check your internet connection and tap Retry.",
        canRetry = true,
    )

    private fun timedOutError(isNetwork: Boolean): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.DECODER_FAILURE,
        categoryLabel = if (isNetwork) "Connection error" else "Decoder timeout",
        message = if (isNetwork) {
            "Loading this video timed out before playback could start."
        } else {
            "The video decoder took too long to respond."
        },
        suggestedAction = "Tap Retry to try loading it again.",
        canRetry = true,
    )

    private fun decoderFailureError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.DECODER_FAILURE,
        categoryLabel = "Decoder error",
        message = "Your device's video decoder couldn't play this file.",
        suggestedAction = "Tap Retry or close other apps using video playback.",
        canRetry = true,
    )

    private fun lowMemoryDecoderError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.DECODER_FAILURE,
        categoryLabel = "Decoder error",
        message = "Not enough memory is available to play this video right now.",
        suggestedAction = "Close background apps and tap Retry.",
        canRetry = true,
    )

    private fun serverDiedError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.PLAYBACK_INTERRUPTED,
        categoryLabel = "Playback interrupted",
        message = "The device media service stopped unexpectedly.",
        suggestedAction = "Tap Retry to restart playback.",
        canRetry = true,
    )

    private fun interruptedError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.PLAYBACK_INTERRUPTED,
        categoryLabel = "Playback interrupted",
        message = "Playback couldn't be started because the player was reset.",
        suggestedAction = "Tap Retry to start the video again.",
        canRetry = true,
    )

    private fun unknownError(): VideoPlaybackError = VideoPlaybackError(
        category = VideoPlaybackErrorCategory.UNKNOWN,
        categoryLabel = "Playback error",
        message = "This video couldn't be played on your device.",
        suggestedAction = "Tap Retry or try another video.",
        canRetry = true,
    )
}

/**
 * Performs a safe, best-effort off-main-thread inspection of a video URI after
 * a playback failure so the error box can distinguish missing files, denied
 * permissions, empty files, and unsupported container formats.
 */
object VideoPlaybackErrorProbe {

    fun inspect(context: Context, uriString: String): VideoErrorProbeResult {
        val parsed = runCatching { Uri.parse(uriString) }.getOrNull()
            ?: return VideoErrorProbeResult()

        return when (parsed.scheme?.lowercase(Locale.US)) {
            "file" -> inspectFileUri(parsed)
            "content" -> inspectContentUri(context, parsed)
            else -> VideoErrorProbeResult()
        }
    }

    private fun inspectFileUri(uri: Uri): VideoErrorProbeResult {
        val path = uri.path ?: return VideoErrorProbeResult(isFileMissing = true)
        return try {
            val file = File(path)
            when {
                !file.exists() -> VideoErrorProbeResult(
                    isFileMissing = true,
                    displayName = file.name,
                )
                !file.canRead() -> VideoErrorProbeResult(
                    isPermissionDenied = true,
                    displayName = file.name,
                )
                file.isFile && file.length() == 0L -> VideoErrorProbeResult(
                    isEmptyFile = true,
                    displayName = file.name,
                )
                else -> VideoErrorProbeResult(
                    isFileMissing = false,
                    isPermissionDenied = false,
                    isEmptyFile = false,
                    displayName = file.name,
                )
            }
        } catch (_: SecurityException) {
            VideoErrorProbeResult(isPermissionDenied = true)
        } catch (_: Throwable) {
            VideoErrorProbeResult()
        }
    }

    private fun inspectContentUri(context: Context, uri: Uri): VideoErrorProbeResult {
        val resolver = context.contentResolver
        val mimeType = runCatching { resolver.getType(uri) }.getOrNull()
        val displayName = runCatching {
            resolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()

        return try {
            val afd = resolver.openAssetFileDescriptor(uri, "r")
            if (afd == null) {
                VideoErrorProbeResult(
                    isFileMissing = true,
                    mimeType = mimeType,
                    displayName = displayName,
                )
            } else {
                val isEmpty = afd.use { descriptor ->
                    descriptor.length == 0L
                }
                VideoErrorProbeResult(
                    isFileMissing = false,
                    isPermissionDenied = false,
                    isEmptyFile = isEmpty,
                    mimeType = mimeType,
                    displayName = displayName,
                )
            }
        } catch (_: SecurityException) {
            VideoErrorProbeResult(
                isPermissionDenied = true,
                mimeType = mimeType,
                displayName = displayName,
            )
        } catch (_: FileNotFoundException) {
            VideoErrorProbeResult(
                isFileMissing = true,
                mimeType = mimeType,
                displayName = displayName,
            )
        } catch (_: Throwable) {
            VideoErrorProbeResult(
                mimeType = mimeType,
                displayName = displayName,
            )
        }
    }
}
