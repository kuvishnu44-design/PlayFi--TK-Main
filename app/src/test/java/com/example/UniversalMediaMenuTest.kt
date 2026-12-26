package com.example

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.data.DeleteFileResult
import com.example.data.MediaMetadataHelper
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.SampleMediaCatalog
import com.example.ui.PlayFiViewModel
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UniversalMediaMenuTest {

    @Test
    fun allRequiredAudioAndVideoFormatsAreSupported() {
        val requiredAudio = setOf(
            "mp3", "aac", "m4a", "flac", "wav", "ogg", "opus",
            "wma", "amr", "aiff", "alac", "midi", "ac3", "eac3", "dts",
        )
        val requiredVideo = setOf(
            "mp4", "mkv", "avi", "mov", "webm", "3gp", "flv", "wmv",
            "mpeg", "mpg", "ts", "mts", "m2ts", "vob", "ogv",
        )

        assertTrue(
            "Missing audio formats: ${requiredAudio - MediaMetadataHelper.SUPPORTED_AUDIO_EXTENSIONS}",
            MediaMetadataHelper.SUPPORTED_AUDIO_EXTENSIONS.containsAll(requiredAudio),
        )
        assertTrue(
            "Missing video formats: ${requiredVideo - MediaMetadataHelper.SUPPORTED_VIDEO_EXTENSIONS}",
            MediaMetadataHelper.SUPPORTED_VIDEO_EXTENSIONS.containsAll(requiredVideo),
        )
    }

    @Test
    fun metadataFormattingIsAccurateAndNeverFabricatesMissingValues() {
        assertEquals("Unavailable", MediaMetadataHelper.formatFileSize(0L))
        assertEquals("Unavailable", MediaMetadataHelper.formatFileSize(-12L))
        assertEquals("512 B", MediaMetadataHelper.formatFileSize(512L))
        assertEquals("2 KB", MediaMetadataHelper.formatFileSize(2048L))
        assertEquals("1.5 MB", MediaMetadataHelper.formatFileSize(1_572_864L))
        assertEquals("1.50 GB", MediaMetadataHelper.formatFileSize(1_610_612_736L))

        assertEquals("Unavailable", MediaMetadataHelper.formatBitrate(0L, MediaType.AUDIO, null))
        assertEquals("320 kbps (CBR)", MediaMetadataHelper.formatBitrate(320_000L, MediaType.AUDIO, "CBR"))
        assertEquals("256 kbps (VBR)", MediaMetadataHelper.formatBitrate(256_000L, MediaType.AUDIO, "VBR"))
        assertEquals("12.5 Mbps (VBR)", MediaMetadataHelper.formatBitrate(12_500_000L, MediaType.VIDEO, "VBR"))
        assertEquals("850 kbps", MediaMetadataHelper.formatBitrate(850_000L, MediaType.VIDEO, null))

        assertEquals(
            "MP3 (.mp3)",
            MediaMetadataHelper.formatFormatWithExtension("MP3", "mp3", null),
        )
        assertEquals(
            "MP4 (.mp4) • H.264",
            MediaMetadataHelper.formatFormatWithExtension("MP4", ".mp4", "H.264"),
        )
        assertEquals(
            "FLAC (.flac)",
            MediaMetadataHelper.formatFormatWithExtension("FLAC", null, "FLAC"),
        )
        assertEquals(
            "Unknown",
            MediaMetadataHelper.formatFormatWithExtension("Unknown", null, null),
        )

        val bareItem = MediaItem(
            id = "bare",
            title = "Untitled Recording",
            date = "20 Dec 2026",
            fileSize = "",
            sizeBytesMb = 0f,
            format = "Unknown",
            duration = "",
            durationSeconds = 0,
            type = MediaType.AUDIO,
            thumbnailRes = R.drawable.img_media_ocean,
        )
        assertEquals("Unavailable", bareItem.formattedDuration())
        assertEquals("Unavailable", bareItem.formattedSize())
        assertEquals("Unavailable", bareItem.formattedBitrate())
        assertEquals("Unknown", bareItem.formattedFormatWithExtension())
    }

    @Test
    fun deleteMediaFileRemovesRealLocalFileAndHandlesMissingFile() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val tempFile = File.createTempFile("playfi_test_", ".mp3", app.cacheDir)
        assertTrue(tempFile.exists())

        val item = MediaItem(
            id = "local_temp",
            title = "Temp Clip",
            date = "20 Dec 2026",
            fileSize = "1 KB",
            sizeBytesMb = 0.001f,
            format = "MP3",
            duration = "00:05",
            durationSeconds = 5,
            type = MediaType.AUDIO,
            thumbnailRes = R.drawable.img_media_ocean,
            storageUri = Uri.fromFile(tempFile).toString(),
        )

        assertEquals(DeleteFileResult.Deleted, MediaMetadataHelper.deleteMediaFile(app, item))
        assertFalse(tempFile.exists())

        // Calling again when file is gone returns RemovedFromLibraryOnly safely
        assertEquals(
            DeleteFileResult.RemovedFromLibraryOnly,
            MediaMetadataHelper.deleteMediaFile(app, item),
        )
    }

    @Test
    fun playlistPickerCreateAndAddAndDeletePersistAcrossReload() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)

        val audio = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        val video = SampleMediaCatalog.items.first { it.id == "vid_forest_walk" }

        // Playlist picker open / create & add / dismiss
        vm.openPlaylistPicker(audio)
        assertEquals(audio.id, vm.uiState.value.playlistPickerItem?.id)
        vm.createAudioPlaylistAndAdd("Road Trip", audio.id)
        assertTrue(
            vm.uiState.value.audioLibrary.playlists.any {
                it.name == "Road Trip" && audio.id in it.audioIds
            },
        )
        vm.dismissPlaylistPicker()
        assertNull(vm.uiState.value.playlistPickerItem)

        vm.openPlaylistPicker(video)
        assertEquals(video.id, vm.uiState.value.playlistPickerItem?.id)
        vm.createVideoPlaylistAndAdd("Nature Clips", video.id)
        assertTrue(
            vm.uiState.value.videoLibrary.playlists.any {
                it.name == "Nature Clips" && video.id in it.videoIds
            },
        )
        vm.dismissPlaylistPicker()
        assertNull(vm.uiState.value.playlistPickerItem)

        // Delete dialog cancel keeps item intact
        vm.toggleFavorite(audio.id)
        vm.openMedia(audio)
        vm.requestDeleteMedia(audio)
        assertEquals(audio.id, vm.uiState.value.pendingDeleteItem?.id)
        vm.dismissDeleteDialog()
        assertNull(vm.uiState.value.pendingDeleteItem)
        assertTrue(vm.uiState.value.mediaItems.any { it.id == audio.id })

        // Confirm delete removes item from catalog, recents, playlists, favorites, and queue
        vm.requestDeleteMedia(audio)
        vm.confirmDeleteMedia()
        assertNull(vm.uiState.value.pendingDeleteItem)
        assertFalse(vm.uiState.value.mediaItems.any { it.id == audio.id })
        assertFalse(audio.id in vm.uiState.value.queueIds)
        assertFalse(audio.id in vm.uiState.value.audioLibrary.recentAccessOrder)
        assertFalse(vm.uiState.value.audioLibrary.playlists.any { audio.id in it.audioIds })

        // Fresh ViewModel reload remembers deletion
        val reloaded = PlayFiViewModel(app)
        assertFalse(reloaded.uiState.value.mediaItems.any { it.id == audio.id })
        assertFalse(audio.id in reloaded.uiState.value.audioLibrary.recentAccessOrder)
        assertFalse(reloaded.uiState.value.audioLibrary.playlists.any { audio.id in it.audioIds })
    }
}
