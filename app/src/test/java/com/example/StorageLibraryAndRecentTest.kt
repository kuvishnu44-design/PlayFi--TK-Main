package com.example

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import com.example.data.DeviceMediaScanner
import com.example.data.ExternalStorageVolumeInfo
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.PlayFiUiState
import com.example.ui.PlayFiViewModel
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
class StorageLibraryAndRecentTest {

    private fun makeItem(
        id: String,
        title: String,
        type: MediaType,
        isExternal: Boolean,
        dateOrder: Long,
        durationSeconds: Int = 180,
        sizeBytesMb: Float = 5.0f,
        storageUri: String? = "content://media/external/audio/media/$id",
        isFavorite: Boolean = false,
        storageVolumeName: String? = if (isExternal) "1234-5678" else "external_primary",
        storageVolumeLabel: String? = if (isExternal) "SD Card" else "Internal Storage",
    ): MediaItem = MediaItem(
        id = id,
        title = title,
        date = "Jan 1, 2025",
        fileSize = "$sizeBytesMb MB",
        sizeBytesMb = sizeBytesMb,
        format = if (type == MediaType.VIDEO) "MP4" else "FLAC",
        duration = "03:00",
        durationSeconds = durationSeconds,
        type = type,
        thumbnailRes = R.drawable.ic_playfi_mark,
        isFavorite = isFavorite,
        resolution = if (type == MediaType.VIDEO) "1080p" else null,
        bitrate = "Unavailable",
        sampleRate = "Unavailable",
        channels = "Unavailable",
        genre = if (type == MediaType.VIDEO) "Video" else "Music",
        folder = "TestFolder",
        artistOrChannel = "Artist",
        dateOrder = dateOrder,
        storageUri = storageUri,
        isExternalStorage = isExternal,
        storageVolumeName = storageVolumeName,
        storageVolumeLabel = storageVolumeLabel,
    )

    @Test
    fun isRemovableVolume_separatesInternalAndExternalStrictly() {
        val removable = setOf("1234-5678", "abcd-ef01")
        val primary = setOf("internal", "external_primary")

        // Internal storage must always classify as false
        assertFalse(DeviceMediaScanner.isRemovableVolume("external_primary", "/storage/emulated/0/Music/a.mp3", removable, primary))
        assertFalse(DeviceMediaScanner.isRemovableVolume("internal", "/system/media/audio/ringtones/a.ogg", removable, primary))
        assertFalse(DeviceMediaScanner.isRemovableVolume(null, "/storage/emulated/0/Movies/clip.mp4", removable, primary))
        assertFalse(DeviceMediaScanner.isRemovableVolume(null, "/sdcard/Download/song.flac", removable, primary))
        assertFalse(DeviceMediaScanner.isRemovableVolume(null, "/storage/self/primary/DCIM/v.mp4", removable, primary))
        assertFalse(DeviceMediaScanner.isRemovableVolume("external", "/storage/emulated/0/Music/track.mp3", removable, primary))

        // SD cards and USB drives must always classify as true
        assertTrue(DeviceMediaScanner.isRemovableVolume("1234-5678", "/storage/1234-5678/Music/sd.mp3", removable, primary))
        assertTrue(DeviceMediaScanner.isRemovableVolume("abcd-ef01", null, removable, primary))
        assertTrue(DeviceMediaScanner.isRemovableVolume("9999-0001", null, emptySet(), primary))
        assertTrue(DeviceMediaScanner.isRemovableVolume(null, "/storage/9999-AAAA/Movies/usb.mp4", emptySet(), primary))
        assertTrue(DeviceMediaScanner.isRemovableVolume(null, "/mnt/media_rw/usb1/audio.wav", emptySet(), primary))
        assertTrue(DeviceMediaScanner.isRemovableVolume("external", "/storage/1234-5678/Music/sd.mp3", removable, primary))
    }

    @Test
    fun safUriClassification_distinguishesPrimaryFromRemovableTrees() {
        val internalTree = DocumentsContract.buildTreeDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Music",
        )
        val sdTree = DocumentsContract.buildTreeDocumentUri(
            "com.android.externalstorage.documents",
            "1234-5678:Movies",
        )
        val usbDoc = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "ABCD-EF01:Videos/clip.mp4",
        )

        assertTrue(DeviceMediaScanner.isInternalPrimaryTreeUri(internalTree))
        assertFalse(DeviceMediaScanner.isExternalDocumentUri(internalTree))
        assertEquals("primary", DeviceMediaScanner.extractDocumentVolumeId(internalTree))

        assertFalse(DeviceMediaScanner.isInternalPrimaryTreeUri(sdTree))
        assertTrue(DeviceMediaScanner.isExternalDocumentUri(sdTree))
        assertEquals("1234-5678", DeviceMediaScanner.extractDocumentVolumeId(sdTree))

        assertFalse(DeviceMediaScanner.isInternalPrimaryTreeUri(usbDoc))
        assertTrue(DeviceMediaScanner.isExternalDocumentUri(usbDoc))
        assertEquals("ABCD-EF01", DeviceMediaScanner.extractDocumentVolumeId(usbDoc))
    }

    @Test
    fun resolveRecentTimestampMs_usesNewestOfModifiedAndAdded_andZeroWhenMissing() {
        assertEquals(2_000_000L, DeviceMediaScanner.resolveRecentTimestampMs(dateModifiedSec = 2_000L, dateAddedSec = 1_500L))
        assertEquals(3_000_000L, DeviceMediaScanner.resolveRecentTimestampMs(dateModifiedSec = 1_500L, dateAddedSec = 3_000L))
        assertEquals(0L, DeviceMediaScanner.resolveRecentTimestampMs(dateModifiedSec = 0L, dateAddedSec = 0L))
        assertEquals(0L, DeviceMediaScanner.resolveRecentTimestampMs(dateModifiedSec = -5L, dateAddedSec = -1L))
    }

    @Test
    fun sortByRecentTimestamp_ordersStrictlyByFileTimestampNewestFirst() {
        val oldest = makeItem(id = "a", title = "Oldest Track", type = MediaType.AUDIO, isExternal = false, dateOrder = 1_000L)
        val middle = makeItem(id = "b", title = "Middle Track", type = MediaType.AUDIO, isExternal = true, dateOrder = 5_000L)
        val newest = makeItem(id = "c", title = "Newest Track", type = MediaType.AUDIO, isExternal = false, dateOrder = 9_000L)
        val undated = makeItem(id = "d", title = "Undated Track", type = MediaType.AUDIO, isExternal = false, dateOrder = 0L)

        val sorted = DeviceMediaScanner.sortByRecentTimestamp(listOf(undated, oldest, newest, middle))
        assertEquals(listOf("c", "b", "a", "d"), sorted.map { it.id })
    }

    @Test
    fun deduplicateMedia_mergesDuplicateAcrossVolumesAndPreservesFavorite() {
        val msAudio = makeItem(
            id = "ms_aud_10",
            title = "Shared Song",
            type = MediaType.AUDIO,
            isExternal = true,
            dateOrder = 2_000L,
            durationSeconds = 200,
            sizeBytesMb = 8.0f,
            storageUri = "content://media/1234-5678/audio/media/10",
            isFavorite = false,
            storageVolumeName = "1234-5678",
        ).copy(bitrate = "320 kbps")
        val safAudio = makeItem(
            id = "saf_aud_1",
            title = "Shared Song",
            type = MediaType.AUDIO,
            isExternal = true,
            dateOrder = 4_000L,
            durationSeconds = 200,
            sizeBytesMb = 8.0f,
            storageUri = "content://com.android.externalstorage.documents/document/1234-5678%3AMusic%2FShared.flac",
            isFavorite = true,
            storageVolumeName = "1234-5678",
        )
        val internalSameTitle = makeItem(
            id = "ms_aud_20",
            title = "Shared Song",
            type = MediaType.AUDIO,
            isExternal = false,
            dateOrder = 3_000L,
            durationSeconds = 200,
            sizeBytesMb = 8.0f,
            storageUri = "content://media/external_primary/audio/media/20",
            isFavorite = false,
            storageVolumeName = "external_primary",
        )

        val deduped = DeviceMediaScanner.deduplicateMedia(listOf(msAudio, safAudio, internalSameTitle))
        assertEquals(2, deduped.size)
        val externalMerged = deduped.first { it.isExternalStorage }
        assertEquals("ms_aud_10", externalMerged.id)
        assertTrue(externalMerged.isFavorite)
        assertEquals(4_000L, externalMerged.dateOrder)
        assertEquals("320 kbps", externalMerged.bitrate)
        assertTrue(deduped.any { !it.isExternalStorage && it.id == "ms_aud_20" })
    }

    @Test
    fun playFiUiState_deduplicatesCatalogAndSearchAcrossInternalAndExternal() {
        val dupInternal = makeItem(
            id = "ms_vid_1",
            title = "Alpine",
            type = MediaType.VIDEO,
            isExternal = false,
            dateOrder = 10_000L,
            storageUri = "content://media/external_primary/video/media/1",
        )
        val dupImported = makeItem(
            id = "imp_vid_1",
            title = "Alpine",
            type = MediaType.VIDEO,
            isExternal = false,
            dateOrder = 12_000L,
            storageUri = "content://media/external_primary/video/media/1",
        )
        val extVideo = makeItem(
            id = "ms_vid_1234-5678_9",
            title = "Roadtrip",
            type = MediaType.VIDEO,
            isExternal = true,
            dateOrder = 20_000L,
            storageUri = "content://media/1234-5678/video/media/9",
        )
        val state = PlayFiUiState(
            mediaItems = listOf(dupInternal, extVideo),
            videoLibrary = com.example.model.VideoLibraryState(
                internalImportedVideos = listOf(dupImported),
            ),
            searchQuery = "alpine",
        )

        assertEquals(2, state.allPlayableVideos.size)
        assertEquals(1, state.searchResults.size)
    }

    @Test
    fun viewModel_rejectsInternalPrimaryTreeForExternalFolders_andTracksVolumeSelection() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val viewModel = PlayFiViewModel(app)
        val internalTreeUri = DocumentsContract.buildTreeDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Movies",
        )

        viewModel.onExternalTreeGranted(internalTreeUri, "Internal Storage")
        assertTrue(viewModel.uiState.value.videoLibrary.externalVideos.isEmpty())
        assertNull(viewModel.uiState.value.videoLibrary.externalTreeUri)
        assertTrue(
            viewModel.uiState.value.statusMessage.orEmpty().contains("internal", ignoreCase = true) ||
                viewModel.uiState.value.statusMessage.orEmpty().contains("external", ignoreCase = true),
        )

        viewModel.onExternalAudioTreeGranted(internalTreeUri, "Internal Storage")
        assertTrue(viewModel.uiState.value.audioLibrary.externalAudios.isEmpty())
        assertNull(viewModel.uiState.value.audioLibrary.externalTreeUri)

        // Volume selection toggle works cleanly
        viewModel.selectExternalVolume("1234-5678")
        assertEquals("1234-5678", viewModel.uiState.value.videoLibrary.selectedExternalVolumeName)
        viewModel.selectExternalVolume(null)
        assertNull(viewModel.uiState.value.videoLibrary.selectedExternalVolumeName)

        viewModel.selectAudioExternalVolume("abcd-ef01")
        assertEquals("abcd-ef01", viewModel.uiState.value.audioLibrary.selectedExternalVolumeName)
        viewModel.selectAudioExternalVolume(null)
        assertNull(viewModel.uiState.value.audioLibrary.selectedExternalVolumeName)

        // Calling storage sync never throws and preserves playlists/favorites
        val savedPlaylists = viewModel.uiState.value.videoLibrary.playlists
        val savedFavs = viewModel.uiState.value.favorites.map { it.id }
        viewModel.onStorageChanged()
        assertEquals(savedPlaylists, viewModel.uiState.value.videoLibrary.playlists)
        assertEquals(savedFavs, viewModel.uiState.value.favorites.map { it.id })
    }

    @Test
    fun externalStorageVolumeInfo_retainsUsbMetadata() {
        val usb = ExternalStorageVolumeInfo(
            volumeName = "abcd-1234",
            label = "USB Drive",
            uuid = "abcd-1234",
            isUsb = true,
        )
        assertTrue(usb.isUsb)
        assertEquals("USB Drive", usb.label)
        assertEquals("abcd-1234", usb.volumeName)
        assertEquals(Uri.parse("content://media/abcd-1234/audio/media"), Uri.parse("content://media/${usb.volumeName}/audio/media"))
    }
}
