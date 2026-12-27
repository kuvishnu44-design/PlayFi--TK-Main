package com.example

import android.media.MediaPlayer
import com.example.model.VideoErrorProbeResult
import com.example.model.VideoPlaybackError
import com.example.model.VideoPlaybackErrorCategory
import com.example.model.VideoPlaybackErrorClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

class VideoPlaybackErrorClassifierTest {

    private fun assertUserFriendly(error: VideoPlaybackError, forbiddenFragments: List<String> = emptyList()) {
        assertTrue("categoryLabel must not be blank", error.categoryLabel.isNotBlank())
        assertTrue("message must not be blank", error.message.isNotBlank())
        assertTrue("suggestedAction must not be blank", error.suggestedAction.isNotBlank())
        val combined = "${error.categoryLabel} | ${error.message} | ${error.suggestedAction}"
        val defaultForbidden = listOf(
            "Exception",
            "StackTrace",
            "android.",
            "java.",
            "error 1/",
            "-1004",
            "-1007",
            "-1010",
            "-110",
            "/storage/",
            "content://",
        )
        for (token in defaultForbidden + forbiddenFragments) {
            assertFalse("User-facing error must not contain '$token': $combined", combined.contains(token, ignoreCase = true))
        }
    }

    @Test
    fun mediaErrorMalformedMapsToCorruptedFile() {
        val error = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = MediaPlayer.MEDIA_ERROR_MALFORMED,
            uriString = "file:///storage/emulated/0/Movies/broken.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.CORRUPTED_FILE, error.category)
        assertEquals("Corrupted file", error.categoryLabel)
        assertFalse(error.canRetry)
        assertUserFriendly(error)
    }

    @Test
    fun mediaErrorUnsupportedWithLegacyContainerMapsToUnsupportedFormat() {
        val error = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = MediaPlayer.MEDIA_ERROR_UNSUPPORTED,
            uriString = "content://media/external/video/media/42",
            probe = VideoErrorProbeResult(displayName = "clip.avi", mimeType = "video/x-msvideo"),
        )
        assertEquals(VideoPlaybackErrorCategory.UNSUPPORTED_FORMAT, error.category)
        assertEquals("Unsupported format", error.categoryLabel)
        assertTrue(error.message.contains("AVI"))
        assertFalse(error.canRetry)
        assertUserFriendly(error)
    }

    @Test
    fun mediaErrorUnsupportedOnMp4MapsToUnsupportedCodec() {
        val error = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = MediaPlayer.MEDIA_ERROR_UNSUPPORTED,
            uriString = "file:///storage/emulated/0/Movies/sample.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.UNSUPPORTED_CODEC, error.category)
        assertEquals("Unsupported codec", error.categoryLabel)
        assertFalse(error.canRetry)
        assertUserFriendly(error)
    }

    @Test
    fun mediaErrorIoUsesProbeToDistinguishMissingAndPermissionAndEmpty() {
        val missing = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = MediaPlayer.MEDIA_ERROR_IO,
            uriString = "file:///storage/emulated/0/Movies/gone.mp4",
            probe = VideoErrorProbeResult(isFileMissing = true),
        )
        assertEquals(VideoPlaybackErrorCategory.UNAVAILABLE_FILE, missing.category)
        assertEquals("File unavailable", missing.categoryLabel)
        assertUserFriendly(missing)

        val denied = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = MediaPlayer.MEDIA_ERROR_IO,
            uriString = "content://media/external/video/media/99",
            probe = VideoErrorProbeResult(isPermissionDenied = true),
        )
        assertEquals(VideoPlaybackErrorCategory.PERMISSION_DENIED, denied.category)
        assertEquals("Permission denied", denied.categoryLabel)
        assertTrue(denied.canRetry)
        assertUserFriendly(denied)

        val empty = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = MediaPlayer.MEDIA_ERROR_IO,
            uriString = "file:///storage/emulated/0/Movies/zero.mp4",
            probe = VideoErrorProbeResult(isEmptyFile = true),
        )
        assertEquals(VideoPlaybackErrorCategory.CORRUPTED_FILE, empty.category)
        assertTrue(empty.message.contains("empty", ignoreCase = true))
        assertUserFriendly(empty)
    }

    @Test
    fun mediaErrorNetworkAndTimeoutAndServerDied() {
        val network = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = MediaPlayer.MEDIA_ERROR_IO,
            uriString = "https://example.com/video.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.NETWORK_ERROR, network.category)
        assertTrue(network.canRetry)
        assertUserFriendly(network)

        val timeout = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = MediaPlayer.MEDIA_ERROR_TIMED_OUT,
            uriString = "file:///storage/emulated/0/Movies/slow.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.DECODER_FAILURE, timeout.category)
        assertTrue(timeout.canRetry)
        assertUserFriendly(timeout)

        val serverDied = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_SERVER_DIED,
            extra = 0,
            uriString = "file:///storage/emulated/0/Movies/ok.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.PLAYBACK_INTERRUPTED, serverDied.category)
        assertTrue(serverDied.canRetry)
        assertUserFriendly(serverDied)
    }

    @Test
    fun mediaErrorDecoderAndErrnoCodesAreHumanReadable() {
        val decoder = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = Int.MIN_VALUE,
            uriString = "file:///storage/emulated/0/Movies/hdr.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.DECODER_FAILURE, decoder.category)
        assertEquals("Decoder error", decoder.categoryLabel)
        assertTrue(decoder.canRetry)
        assertUserFriendly(decoder)

        val noMem = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = -12,
            uriString = "file:///storage/emulated/0/Movies/4k.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.DECODER_FAILURE, noMem.category)
        assertTrue(noMem.message.contains("memory", ignoreCase = true))
        assertUserFriendly(noMem)

        val eacces = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = -13,
            uriString = "file:///storage/emulated/0/Movies/private.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.PERMISSION_DENIED, eacces.category)
        assertUserFriendly(eacces)

        val enoent = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_UNKNOWN,
            extra = -2,
            uriString = "file:///storage/emulated/0/Movies/deleted.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.UNAVAILABLE_FILE, enoent.category)
        assertUserFriendly(enoent)
    }

    @Test
    fun progressivePlaybackErrorMapsToUnsupportedFormat() {
        val error = VideoPlaybackErrorClassifier.fromMediaPlayerError(
            what = MediaPlayer.MEDIA_ERROR_NOT_VALID_FOR_PROGRESSIVE_PLAYBACK,
            extra = 0,
            uriString = "file:///storage/emulated/0/Movies/stream.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.UNSUPPORTED_FORMAT, error.category)
        assertFalse(error.canRetry)
        assertUserFriendly(error)
    }

    @Test
    fun throwablesNeverLeakRawExceptionMessagesOrPaths() {
        val rawSecret = "status=0x80000000 /storage/emulated/0/DCIM/secret.mp4 BinderProxy@1234"

        val security = VideoPlaybackErrorClassifier.fromThrowable(
            SecurityException("Permission Denial: reading $rawSecret"),
            uriString = "content://media/external/video/media/7",
        )
        assertEquals(VideoPlaybackErrorCategory.PERMISSION_DENIED, security.category)
        assertUserFriendly(security, listOf(rawSecret, "BinderProxy", "0x80000000", "secret.mp4"))

        val notFound = VideoPlaybackErrorClassifier.fromThrowable(
            FileNotFoundException("ENOENT: $rawSecret"),
            uriString = "file:///storage/emulated/0/DCIM/secret.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.UNAVAILABLE_FILE, notFound.category)
        assertUserFriendly(notFound, listOf(rawSecret, "ENOENT", "secret.mp4"))

        val io = VideoPlaybackErrorClassifier.fromThrowable(
            IOException("setDataSource failed: $rawSecret"),
            uriString = "file:///storage/emulated/0/DCIM/secret.mp4",
        )
        assertEquals(VideoPlaybackErrorCategory.UNAVAILABLE_FILE, io.category)
        assertUserFriendly(io, listOf(rawSecret, "setDataSource", "secret.mp4"))

        val illegalArg = VideoPlaybackErrorClassifier.fromThrowable(
            IllegalArgumentException("bad header in $rawSecret"),
            uriString = "file:///storage/emulated/0/Movies/old.mkv",
        )
        assertEquals(VideoPlaybackErrorCategory.UNSUPPORTED_FORMAT, illegalArg.category)
        assertTrue(illegalArg.message.contains("MKV"))
        assertUserFriendly(illegalArg, listOf(rawSecret, "bad header", "secret.mp4"))

        val illegalState = VideoPlaybackErrorClassifier.fromThrowable(
            IllegalStateException("mediaplayer went away $rawSecret"),
        )
        assertEquals(VideoPlaybackErrorCategory.PLAYBACK_INTERRUPTED, illegalState.category)
        assertTrue(illegalState.canRetry)
        assertUserFriendly(illegalState, listOf(rawSecret, "mediaplayer went away"))
    }
}
