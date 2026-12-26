package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.model.SampleMediaCatalog
import com.example.model.SortOption
import com.example.model.VideoLibraryTab
import com.example.ui.PlayFiViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoLibraryIntegrationTest {

    @Test
    fun defaultTabsAndSortingMatchSpecification() {
        assertEquals(
            listOf(
                VideoLibraryTab.RECENT,
                VideoLibraryTab.FAVORITE,
                VideoLibraryTab.PLAYLIST,
                VideoLibraryTab.FOLDERS,
                VideoLibraryTab.INTERNAL,
                VideoLibraryTab.EXTERNAL,
            ),
            VideoLibraryTab.entries,
        )
        assertEquals(SortOption.RECENT, VideoLibraryTab.RECENT.defaultSort)
        assertEquals(SortOption.TITLE, VideoLibraryTab.FAVORITE.defaultSort)
        assertEquals(SortOption.TITLE, VideoLibraryTab.FOLDERS.defaultSort)
        assertEquals(SortOption.TITLE, VideoLibraryTab.INTERNAL.defaultSort)
        assertEquals(SortOption.TITLE, VideoLibraryTab.EXTERNAL.defaultSort)
    }

    @Test
    fun recentOrderPlaylistsAndFavoritesPersistAndPreserveOrder() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)

        // Default tab on open is Recent Videos
        vm.setVideoLibraryVisible(true)
        assertEquals(VideoLibraryTab.RECENT, vm.uiState.value.videoLibrary.selectedTab)

        // Playing videos records newest-first access order
        val v1 = SampleMediaCatalog.items.first { it.id == "vid_lake_sunset" }
        val v2 = SampleMediaCatalog.items.first { it.id == "vid_forest_walk" }
        vm.openMedia(v1)
        vm.openMedia(v2)
        assertEquals("vid_forest_walk", vm.uiState.value.videoLibrary.recentAccessOrder[0])
        assertEquals("vid_lake_sunset", vm.uiState.value.videoLibrary.recentAccessOrder[1])

        // Create, add videos in order, reorder, rename, delete
        vm.createVideoPlaylist("Roadtrip")
        val pl = vm.uiState.value.videoLibrary.playlists.last()
        vm.toggleVideoInVideoPlaylist(pl.id, v1.id)
        vm.toggleVideoInVideoPlaylist(pl.id, v2.id)
        assertEquals(listOf(v1.id, v2.id), vm.uiState.value.videoLibrary.playlists.first { it.id == pl.id }.videoIds)

        vm.moveVideoInVideoPlaylist(pl.id, 1, 0)
        assertEquals(listOf(v2.id, v1.id), vm.uiState.value.videoLibrary.playlists.first { it.id == pl.id }.videoIds)

        vm.renameVideoPlaylist(pl.id, "Nature Clips")
        assertEquals("Nature Clips", vm.uiState.value.videoLibrary.playlists.first { it.id == pl.id }.name)

        vm.toggleFavorite(v1.id)
        assertTrue(vm.uiState.value.mediaItems.first { it.id == v1.id }.isFavorite)

        vm.deleteVideoPlaylist(pl.id)
        assertFalse(vm.uiState.value.videoLibrary.playlists.any { it.id == pl.id })
    }
}
