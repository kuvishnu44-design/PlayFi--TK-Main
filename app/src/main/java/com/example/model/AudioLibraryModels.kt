package com.example.model

import androidx.annotation.DrawableRes

/**
 * Tabs inside the dedicated PlayFi Audio Library page (in exact required order).
 */
enum class AudioLibraryTab(
    val label: String,
    val defaultSort: SortOption,
) {
    RECENT("Recent Audios", SortOption.RECENT),
    FAVORITE("Favorite", SortOption.TITLE),
    PLAYLIST("Playlist", SortOption.TITLE),
    ARTIST("Artist", SortOption.TITLE),
    GENRE("Genre", SortOption.TITLE),
    FOLDERS("Folders", SortOption.TITLE),
    INTERNAL("Internal", SortOption.TITLE),
    EXTERNAL("External", SortOption.TITLE),
}

/**
 * Ordered audio playlist preserving the exact sequence of audio track IDs.
 */
data class AudioPlaylist(
    val id: String,
    val name: String,
    val audioIds: List<String> = emptyList(),
)

/**
 * Grouped summary entry for Artist, Genre, and Folders tabs.
 */
data class AudioGroupSummary(
    val name: String,
    val trackCount: Int,
    val totalSizeMb: Float,
    @param:DrawableRes val artworkRes: Int? = null,
    val storageType: StorageVolumeType = StorageVolumeType.INTERNAL,
)

/**
 * State holder for the dedicated PlayFi Audio Library page.
 */
data class AudioLibraryState(
    val selectedTab: AudioLibraryTab = AudioLibraryTab.RECENT,
    val sortByTab: Map<AudioLibraryTab, SortOption> = AudioLibraryTab.entries.associateWith { it.defaultSort },
    val recentAccessOrder: List<String> = emptyList(),
    val playlists: List<AudioPlaylist> = emptyList(),
    val selectedPlaylistId: String? = null,
    val selectedArtist: String? = null,
    val selectedGenre: String? = null,
    val selectedFolder: String? = null,
    val selectedInternalFolder: String? = null,
    val selectedExternalFolder: String? = null,
    val externalTreeUri: String? = null,
    val externalTreeLabel: String? = null,
    val hasRemovableExternalVolume: Boolean = false,
    val externalVolumes: List<com.example.data.ExternalStorageVolumeInfo> = emptyList(),
    val selectedExternalVolumeName: String? = null,
    val internalImportedAudios: List<MediaItem> = emptyList(),
    val externalAudios: List<MediaItem> = emptyList(),
) {
    fun sortOptionFor(tab: AudioLibraryTab): SortOption =
        sortByTab[tab] ?: tab.defaultSort

    val selectedPlaylist: AudioPlaylist?
        get() = selectedPlaylistId?.let { id -> playlists.firstOrNull { it.id == id } }
}
