package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.model.AudioLibraryTab
import com.example.model.PlayFiTab
import com.example.model.SampleMediaCatalog
import com.example.model.SortOption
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
class AudioLibraryIntegrationTest {

    @Test
    fun defaultTabsOrderAndSortingMatchSpecification() {
        assertEquals(
            listOf(
                AudioLibraryTab.RECENT,
                AudioLibraryTab.FAVORITE,
                AudioLibraryTab.PLAYLIST,
                AudioLibraryTab.ARTIST,
                AudioLibraryTab.GENRE,
                AudioLibraryTab.FOLDERS,
                AudioLibraryTab.INTERNAL,
                AudioLibraryTab.EXTERNAL,
            ),
            AudioLibraryTab.entries,
        )
        assertEquals(
            listOf(
                "Recent Audios",
                "Favorite",
                "Playlist",
                "Artist",
                "Genre",
                "Folders",
                "Internal",
                "External",
            ),
            AudioLibraryTab.entries.map { it.label },
        )
        assertEquals(SortOption.RECENT, AudioLibraryTab.RECENT.defaultSort)
        assertEquals(SortOption.TITLE, AudioLibraryTab.FAVORITE.defaultSort)
        assertEquals(SortOption.TITLE, AudioLibraryTab.PLAYLIST.defaultSort)
        assertEquals(SortOption.TITLE, AudioLibraryTab.ARTIST.defaultSort)
        assertEquals(SortOption.TITLE, AudioLibraryTab.GENRE.defaultSort)
        assertEquals(SortOption.TITLE, AudioLibraryTab.FOLDERS.defaultSort)
        assertEquals(SortOption.TITLE, AudioLibraryTab.INTERNAL.defaultSort)
        assertEquals(SortOption.TITLE, AudioLibraryTab.EXTERNAL.defaultSort)
    }

    @Test
    fun navLabelIsAudioLibraryAndSeeAllRoutesCorrectly() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertEquals("Audio Library", app.getString(R.string.nav_library))

        val vm = PlayFiViewModel(app)
        assertEquals(AudioLibraryTab.RECENT, vm.uiState.value.audioLibrary.selectedTab)

        vm.openSeeAllFavorites()
        assertEquals(PlayFiTab.LIBRARY, vm.uiState.value.currentTab)
        assertEquals(AudioLibraryTab.FAVORITE, vm.uiState.value.audioLibrary.selectedTab)

        vm.openSeeAllAudios()
        assertEquals(PlayFiTab.LIBRARY, vm.uiState.value.currentTab)
        assertEquals(AudioLibraryTab.RECENT, vm.uiState.value.audioLibrary.selectedTab)
    }

    @Test
    fun recentOrderFavoritesAndPlaylistCrudAndReorderingPersist() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = PlayFiViewModel(app)
        vm.setMediaItemsForTesting(SampleMediaCatalog.items)

        val a1 = SampleMediaCatalog.items.first { it.id == "aud_forest_whispers" }
        val a2 = SampleMediaCatalog.items.first { it.id == "aud_ocean_breeze" }
        vm.openMedia(a1)
        vm.openMedia(a2)
        assertEquals("aud_ocean_breeze", vm.uiState.value.audioLibrary.recentAccessOrder[0])
        assertEquals("aud_forest_whispers", vm.uiState.value.audioLibrary.recentAccessOrder[1])

        // Favorites toggle updates state cleanly
        vm.toggleFavorite(a1.id)
        assertTrue(vm.uiState.value.mediaItems.first { it.id == a1.id }.isFavorite)

        // Playlist create, reorder playlists, add/remove/reorder tracks, rename, delete
        vm.createAudioPlaylist("Morning")
        vm.createAudioPlaylist("Acoustic")
        val morning = vm.uiState.value.audioLibrary.playlists.first { it.name == "Morning" }
        val acoustic = vm.uiState.value.audioLibrary.playlists.first { it.name == "Acoustic" }

        val displayedBeforeMove = listOf(acoustic.id, morning.id)
        vm.moveAudioPlaylist(displayedBeforeMove, 1, 0)
        assertEquals(morning.id, vm.uiState.value.audioLibrary.playlists[0].id)
        assertEquals(acoustic.id, vm.uiState.value.audioLibrary.playlists[1].id)
        assertEquals(SortOption.RECENT, vm.uiState.value.audioLibrary.sortOptionFor(AudioLibraryTab.PLAYLIST))

        vm.toggleTrackInAudioPlaylist(morning.id, a1.id)
        vm.toggleTrackInAudioPlaylist(morning.id, a2.id)
        assertEquals(
            listOf(a1.id, a2.id),
            vm.uiState.value.audioLibrary.playlists.first { it.id == morning.id }.audioIds,
        )

        vm.moveTrackInAudioPlaylist(morning.id, 1, 0)
        assertEquals(
            listOf(a2.id, a1.id),
            vm.uiState.value.audioLibrary.playlists.first { it.id == morning.id }.audioIds,
        )

        vm.renameAudioPlaylist(morning.id, "Morning Mix")
        assertEquals("Morning Mix", vm.uiState.value.audioLibrary.playlists.first { it.id == morning.id }.name)

        vm.toggleTrackInAudioPlaylist(morning.id, a1.id)
        assertEquals(
            listOf(a2.id),
            vm.uiState.value.audioLibrary.playlists.first { it.id == morning.id }.audioIds,
        )

        vm.deleteAudioPlaylist(morning.id)
        assertFalse(vm.uiState.value.audioLibrary.playlists.any { it.id == morning.id })
        vm.deleteAudioPlaylist(acoustic.id)
        assertFalse(vm.uiState.value.audioLibrary.playlists.any { it.id == acoustic.id })

        // Verify persistence via fresh ViewModel instance
        val reloaded = PlayFiViewModel(app)
        reloaded.setMediaItemsForTesting(SampleMediaCatalog.items)
        assertEquals("aud_ocean_breeze", reloaded.uiState.value.audioLibrary.recentAccessOrder[0])
        assertTrue(reloaded.uiState.value.mediaItems.first { it.id == a1.id }.isFavorite)
    }
}
