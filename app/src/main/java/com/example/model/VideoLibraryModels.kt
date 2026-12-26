package com.example.model

/**
 * Tabs inside the dedicated PlayFi Video Library page (in exact required order).
 */
enum class VideoLibraryTab(
    val label: String,
    val defaultSort: SortOption,
) {
    RECENT("Recent Videos", SortOption.RECENT),
    FAVORITE("Favorite", SortOption.TITLE),
    PLAYLIST("Playlist", SortOption.RECENT),
    FOLDERS("Folders", SortOption.TITLE),
    INTERNAL("Internal", SortOption.TITLE),
    EXTERNAL("External", SortOption.TITLE),
}

enum class StorageVolumeType(val label: String) {
    INTERNAL("Internal"),
    EXTERNAL("External"),
}

/**
 * Ordered video playlist preserving the exact sequence of video IDs.
 */
data class VideoPlaylist(
    val id: String,
    val name: String,
    val videoIds: List<String> = emptyList(),
)

/**
 * Represents a grouped folder view inside Folders / Internal / External tabs.
 */
data class VideoFolderSummary(
    val name: String,
    val videoCount: Int,
    val totalSizeMb: Float,
    val storageType: StorageVolumeType,
    val pathHint: String,
)

/**
 * Dedicated state holder for PlayFi Video Library.
 */
data class VideoLibraryState(
    val selectedTab: VideoLibraryTab = VideoLibraryTab.RECENT,
    val sortByTab: Map<VideoLibraryTab, SortOption> = VideoLibraryTab.entries.associateWith { it.defaultSort },
    val recentAccessOrder: List<String> = emptyList(),
    val playlists: List<VideoPlaylist> = emptyList(),
    val selectedPlaylistId: String? = null,
    val selectedFolderName: String? = null,
    val selectedInternalFolder: String? = null,
    val selectedExternalFolder: String? = null,
    val externalTreeUri: String? = null,
    val externalTreeLabel: String? = null,
    val hasRemovableExternalVolume: Boolean = false,
    val externalVolumes: List<com.example.data.ExternalStorageVolumeInfo> = emptyList(),
    val selectedExternalVolumeName: String? = null,
    val internalImportedVideos: List<MediaItem> = emptyList(),
    val externalVideos: List<MediaItem> = emptyList(),
) {
    fun sortOptionFor(tab: VideoLibraryTab): SortOption =
        sortByTab[tab] ?: tab.defaultSort

    val selectedPlaylist: VideoPlaylist?
        get() = selectedPlaylistId?.let { id -> playlists.firstOrNull { it.id == id } }
}
