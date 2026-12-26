package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Sort
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.MediaItem
import com.example.model.SortOption
import com.example.model.StorageVolumeType
import com.example.model.VideoFolderSummary
import com.example.model.VideoLibraryState
import com.example.model.VideoLibraryTab
import com.example.model.VideoPlaylist
import com.example.ui.components.AddVideosToPlaylistDialog
import com.example.ui.components.CreatePlaylistDialog
import com.example.ui.components.DeletePlaylistDialog
import com.example.ui.components.RenamePlaylistDialog
import com.example.ui.components.SubtleHairlineDivider
import com.example.ui.components.VideoFoldersTabContent
import com.example.ui.components.VideoLibraryEmptyState
import com.example.ui.components.VideoLibraryRow
import com.example.ui.components.VideoPlaylistTabContent
import com.example.ui.components.VideoStorageTabContent
import com.example.ui.theme.CharcoalBackground
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.PlusJakartaSans
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.launch

/**
 * Dedicated PlayFi Video Library page accessible via: Home → Video → Video Library.
 * Features a compact horizontally swipeable 6-tab bar synced with HorizontalPager:
 *  1. Recent Videos (default, Recent first)
 *  2. Favorite (A–Z)
 *  3. Playlist (ordered playlists with CRUD)
 *  4. Folders (A–Z)
 *  5. Internal (A–Z, zero-permission Photo Picker import)
 *  6. External (A–Z, Android 10+ SAF SD card / removable folder access)
 */
@Composable
fun VideoLibraryScreen(
    internalCatalogVideos: List<MediaItem>,
    libraryState: VideoLibraryState,
    onClose: () -> Unit,
    onSelectTab: (VideoLibraryTab) -> Unit,
    onSelectSortForTab: (VideoLibraryTab, SortOption) -> Unit,
    onPlayVideo: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onCreatePlaylist: (String) -> Unit,
    onRenamePlaylist: (String, String) -> Unit,
    onDeletePlaylist: (String) -> Unit,
    onSelectPlaylist: (String?) -> Unit,
    onToggleVideoInPlaylist: (String, String) -> Unit,
    onMoveVideoInPlaylist: (String, Int, Int) -> Unit,
    onSelectFolder: (String?) -> Unit,
    onSelectInternalFolder: (String?) -> Unit,
    onSelectExternalFolder: (String?) -> Unit,
    onExternalTreeGranted: (Uri, String) -> Unit,
    onInternalVideoPicked: (Uri) -> Unit,
    onOpenPlaylistPicker: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
    showBackButton: Boolean = false,
    applySystemInsets: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tabs = VideoLibraryTab.entries
    val pagerState = rememberPagerState(
        initialPage = tabs.indexOf(libraryState.selectedTab).coerceAtLeast(0),
        pageCount = { tabs.size },
    )

    // Sync pager -> state after settling to avoid mid-animation feedback loops
    LaunchedEffect(pagerState.settledPage) {
        val tab = tabs[pagerState.settledPage]
        if (tab != libraryState.selectedTab) onSelectTab(tab)
    }

    // Sync external state change -> pager
    LaunchedEffect(libraryState.selectedTab) {
        val targetIndex = tabs.indexOf(libraryState.selectedTab).coerceAtLeast(0)
        if (pagerState.settledPage != targetIndex && !pagerState.isScrollInProgress) {
            pagerState.animateScrollToPage(targetIndex)
        }
    }

    var sortMenuExpanded by remember { mutableStateOf(false) }
    var showCreatePlaylistDialog by remember { mutableStateOf(false) }
    var playlistToRename by remember { mutableStateOf<VideoPlaylist?>(null) }
    var playlistToDelete by remember { mutableStateOf<VideoPlaylist?>(null) }
    var playlistToManageVideos by remember { mutableStateOf<VideoPlaylist?>(null) }
    var videoToAddToPlaylist by remember { mutableStateOf<MediaItem?>(null) }

    // Zero-permission Photo Picker for Internal video import (Google Play compliant)
    val internalPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) onInternalVideoPicked(uri)
    }

    // Zero-permission Storage Access Framework tree picker for External SD card / USB folders (Android 10+)
    val externalTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: Throwable) {
            }
            val label = treeUri.lastPathSegment
                ?.substringAfter(':')
                ?.substringAfterLast('/')
                ?.ifBlank { "External Storage" }
                ?: "External Storage"
            onExternalTreeGranted(treeUri, label)
        }
    }

    // Handle back navigation inside inline folders/playlists before leaving Video Library
    BackHandler {
        when (libraryState.selectedTab) {
            VideoLibraryTab.PLAYLIST if libraryState.selectedPlaylistId != null -> onSelectPlaylist(null)
            VideoLibraryTab.FOLDERS if libraryState.selectedFolderName != null -> onSelectFolder(null)
            VideoLibraryTab.INTERNAL if libraryState.selectedInternalFolder != null -> onSelectInternalFolder(null)
            VideoLibraryTab.EXTERNAL if libraryState.selectedExternalFolder != null -> onSelectExternalFolder(null)
            else -> onClose()
        }
    }

    val allInternalVideos = remember(internalCatalogVideos, libraryState.internalImportedVideos) {
        com.example.data.DeviceMediaScanner.deduplicateMedia(
            (internalCatalogVideos + libraryState.internalImportedVideos).filter { !it.isExternalStorage },
        )
    }
    val allExternalVideos = remember(internalCatalogVideos, libraryState.externalVideos, libraryState.internalImportedVideos) {
        com.example.data.DeviceMediaScanner.deduplicateMedia(
            (internalCatalogVideos + libraryState.externalVideos + libraryState.internalImportedVideos)
                .filter { it.isExternalStorage },
        )
    }
    val allVideos = remember(allInternalVideos, allExternalVideos) {
        com.example.data.DeviceMediaScanner.deduplicateMedia(allInternalVideos + allExternalVideos)
    }

    val activeTab = tabs[pagerState.currentPage]
    val activeSort = libraryState.sortOptionFor(activeTab)

    Column(
        modifier = modifier
            .fillMaxSize()
            .then(
                if (applySystemInsets) {
                    Modifier
                        .playFiCobaltBackdrop()
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .windowInsetsPadding(WindowInsets.navigationBars)
                } else {
                    Modifier
                },
            )
            .testTag("video_library_screen"),
    ) {
        // 1. Compact Header + per-tab sort selector matching Audio Library
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = if (showBackButton) 4.dp else 16.dp,
                    end = 6.dp,
                    top = 8.dp,
                    bottom = 6.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showBackButton) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("video_library_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = TextPrimary,
                    )
                }
            }
            Text(
                text = "Video Library",
                style = MaterialTheme.typography.titleLarge.copy(
                    fontFamily = PlusJakartaSans,
                    color = TextPrimary,
                ),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Box {
                Row(
                    modifier = Modifier
                        .clickable { sortMenuExpanded = true }
                        .padding(horizontal = 8.dp, vertical = 10.dp)
                        .testTag("video_library_sort_button"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = sortShortLabel(activeSort),
                        style = MaterialTheme.typography.labelMedium.copy(color = TextSecondary),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Rounded.Sort,
                        contentDescription = "Sort videos",
                        tint = TextPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                DropdownMenu(
                    expanded = sortMenuExpanded,
                    onDismissRequest = { sortMenuExpanded = false },
                    containerColor = CharcoalSurfaceVariant,
                ) {
                    SortOption.entries.forEach { option ->
                        val selected = option == activeSort
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = if (option == SortOption.RECENT) "Recent first" else option.label,
                                    color = if (selected) PlayFiBlue else TextPrimary,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            trailingIcon = if (selected) {
                                { Icon(Icons.Rounded.Check, contentDescription = null, tint = PlayFiBlue, modifier = Modifier.size(16.dp)) }
                            } else {
                                null
                            },
                            onClick = {
                                sortMenuExpanded = false
                                onSelectSortForTab(activeTab, option)
                            },
                            modifier = Modifier.testTag("vidlib_sort_${option.name.lowercase()}"),
                        )
                    }
                }
            }
        }

        // 2. Compact horizontally swipeable 6-tab bar
        ScrollableTabRow(
            selectedTabIndex = pagerState.currentPage,
            containerColor = Color.Transparent,
            contentColor = PlayFiBlue,
            edgePadding = 12.dp,
            indicator = { tabPositions ->
                if (pagerState.currentPage in tabPositions.indices) {
                    TabRowDefaults.SecondaryIndicator(
                        modifier = Modifier.tabIndicatorOffset(tabPositions[pagerState.currentPage]),
                        height = 2.5.dp,
                        color = PlayFiBlue,
                    )
                }
            },
            divider = { SubtleHairlineDivider() },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("video_library_tab_bar"),
        ) {
            tabs.forEachIndexed { index, tab ->
                val selected = pagerState.currentPage == index
                Tab(
                    selected = selected,
                    onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                    text = {
                        Text(
                            text = tab.label,
                            fontFamily = PlusJakartaSans,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) PlayFiBlue else TextSecondary,
                            maxLines = 1,
                        )
                    },
                    modifier = Modifier.testTag("vidlib_tab_${tab.name.lowercase()}"),
                )
            }
        }

        // 3. Swipeable tab contents (stays inside Video Library)
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) { page ->
            val tab = tabs[page]
            val tabSort = libraryState.sortOptionFor(tab)

            when (tab) {
                VideoLibraryTab.RECENT -> {
                    val recentVideos = sortVideos(
                        videos = allVideos,
                        sortOption = tabSort,
                    )
                    if (recentVideos.isEmpty()) {
                        VideoLibraryEmptyState(
                            icon = Icons.Outlined.VideoLibrary,
                            title = "No recent videos",
                            subtitle = "Recently added or modified videos from your device storage will appear here.",
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 24.dp),
                        ) {
                            itemsIndexed(
                                items = recentVideos,
                                key = { _, item -> "rec_${item.id}" },
                            ) { idx, video ->
                                VideoLibraryRow(
                                    item = video,
                                    onPlay = onPlayVideo,
                                    onToggleFavorite = onToggleFavorite,
                                    onShowDetails = onShowDetails,
                                    onShare = onShare,
                                    onAddToPlaylist = { onOpenPlaylistPicker(it) },
                                    onRequestDelete = onRequestDelete,
                                )
                                if (idx < recentVideos.lastIndex) {
                                    SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                                }
                            }
                        }
                    }
                }

                VideoLibraryTab.FAVORITE -> {
                    val favVideos = sortVideos(
                        videos = allVideos.filter { it.isFavorite },
                        sortOption = tabSort,
                    )
                    if (favVideos.isEmpty()) {
                        VideoLibraryEmptyState(
                            icon = Icons.Outlined.FavoriteBorder,
                            title = "No favorite videos yet",
                            subtitle = "Tap the heart icon on any video to save it to Favorites.",
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 24.dp),
                        ) {
                            itemsIndexed(
                                items = favVideos,
                                key = { _, item -> "fav_${item.id}" },
                            ) { idx, video ->
                                VideoLibraryRow(
                                    item = video,
                                    onPlay = onPlayVideo,
                                    onToggleFavorite = onToggleFavorite,
                                    onShowDetails = onShowDetails,
                                    onShare = onShare,
                                    onAddToPlaylist = { onOpenPlaylistPicker(it) },
                                    onRequestDelete = onRequestDelete,
                                )
                                if (idx < favVideos.lastIndex) {
                                    SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                                }
                            }
                        }
                    }
                }

                VideoLibraryTab.PLAYLIST -> {
                    VideoPlaylistTabContent(
                        playlists = libraryState.playlists,
                        selectedPlaylist = libraryState.selectedPlaylist,
                        allVideos = allVideos,
                        onSelectPlaylist = onSelectPlaylist,
                        onOpenCreateDialog = { showCreatePlaylistDialog = true },
                        onOpenRenameDialog = { playlistToRename = it },
                        onOpenDeleteDialog = { playlistToDelete = it },
                        onOpenAddVideosDialog = { playlistToManageVideos = it },
                        onRemoveVideoFromPlaylist = onToggleVideoInPlaylist,
                        onMoveVideoInPlaylist = onMoveVideoInPlaylist,
                        onPlayVideo = onPlayVideo,
                        onToggleFavorite = onToggleFavorite,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = { onOpenPlaylistPicker(it) },
                        onRequestDelete = onRequestDelete,
                    )
                }

                VideoLibraryTab.FOLDERS -> {
                    val folders = buildFolderSummaries(allVideos, tabSort)
                    val inFolder = libraryState.selectedFolderName?.let { name ->
                        sortVideos(
                            videos = allVideos.filter { it.folder == name },
                            sortOption = tabSort,
                        )
                    }.orEmpty()
                    VideoFoldersTabContent(
                        folders = folders,
                        selectedFolder = libraryState.selectedFolderName,
                        videosInSelectedFolder = inFolder,
                        onSelectFolder = onSelectFolder,
                        onPlayVideo = onPlayVideo,
                        onToggleFavorite = onToggleFavorite,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = { onOpenPlaylistPicker(it) },
                        onRequestDelete = onRequestDelete,
                    )
                }

                VideoLibraryTab.INTERNAL -> {
                    val internalFolders = buildFolderSummaries(allInternalVideos, tabSort)
                    val shownVideos = sortVideos(
                        videos = if (libraryState.selectedInternalFolder != null) {
                            allInternalVideos.filter { it.folder == libraryState.selectedInternalFolder }
                        } else {
                            allInternalVideos
                        },
                        sortOption = tabSort,
                    )
                    VideoStorageTabContent(
                        storageType = StorageVolumeType.INTERNAL,
                        folders = internalFolders,
                        selectedFolder = libraryState.selectedInternalFolder,
                        videos = shownVideos,
                        headerStatus = "${allInternalVideos.size} videos • ${internalFolders.size} folders",
                        actionLabel = "Add Video",
                        onActionClick = {
                            internalPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly),
                            )
                        },
                        onSelectFolder = onSelectInternalFolder,
                        onPlayVideo = onPlayVideo,
                        onToggleFavorite = onToggleFavorite,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = { onOpenPlaylistPicker(it) },
                        onRequestDelete = onRequestDelete,
                    )
                }

                VideoLibraryTab.EXTERNAL -> {
                    val volumeScopedVideos = if (libraryState.selectedExternalVolumeName != null) {
                        allExternalVideos.filter {
                            it.storageVolumeName.equals(libraryState.selectedExternalVolumeName, ignoreCase = true)
                        }
                    } else {
                        allExternalVideos
                    }
                    val extVideos = volumeScopedVideos
                    val extFolders = buildFolderSummaries(extVideos, tabSort)
                    val shownExtVideos = sortVideos(
                        videos = if (libraryState.selectedExternalFolder != null) {
                            extVideos.filter { it.folder == libraryState.selectedExternalFolder }
                        } else {
                            extVideos
                        },
                        sortOption = tabSort,
                    )
                    val volumeSummary = libraryState.externalVolumes.joinToString(" • ") { it.label }
                    val statusText = when {
                        volumeSummary.isNotBlank() && extVideos.isNotEmpty() ->
                            "$volumeSummary (${extVideos.size} videos)"
                        libraryState.externalTreeLabel != null && extVideos.isNotEmpty() ->
                            "Connected: ${libraryState.externalTreeLabel} (${extVideos.size} videos)"
                        volumeSummary.isNotBlank() ->
                            "$volumeSummary connected — ${if (extVideos.isEmpty()) "grant folder access if hidden" else "${extVideos.size} videos"}"
                        libraryState.hasRemovableExternalVolume ->
                            "SD / USB storage detected — grant folder access"
                        else ->
                            "Connect an SD card or USB drive, or grant folder access"
                    }
                    VideoStorageTabContent(
                        storageType = StorageVolumeType.EXTERNAL,
                        folders = extFolders,
                        selectedFolder = libraryState.selectedExternalFolder,
                        videos = shownExtVideos,
                        headerStatus = statusText,
                        actionLabel = if (libraryState.externalTreeUri != null) "Change Folder" else "Grant Access",
                        onActionClick = { externalTreeLauncher.launch(null) },
                        onSelectFolder = onSelectExternalFolder,
                        onPlayVideo = onPlayVideo,
                        onToggleFavorite = onToggleFavorite,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = { onOpenPlaylistPicker(it) },
                        onRequestDelete = onRequestDelete,
                    )
                }
            }
        }
    }

    // Playlist Management Dialogs
    if (showCreatePlaylistDialog) {
        CreatePlaylistDialog(
            onCreate = { name ->
                onCreatePlaylist(name)
                showCreatePlaylistDialog = false
            },
            onDismiss = { showCreatePlaylistDialog = false },
        )
    }

    playlistToRename?.let { pl ->
        RenamePlaylistDialog(
            currentName = pl.name,
            onRename = { nextName ->
                onRenamePlaylist(pl.id, nextName)
                playlistToRename = null
            },
            onDismiss = { playlistToRename = null },
        )
    }

    playlistToDelete?.let { pl ->
        DeletePlaylistDialog(
            playlistName = pl.name,
            onDelete = {
                onDeletePlaylist(pl.id)
                playlistToDelete = null
            },
            onDismiss = { playlistToDelete = null },
        )
    }

    playlistToManageVideos?.let { pl ->
        val freshPlaylist = libraryState.playlists.firstOrNull { it.id == pl.id } ?: pl
        AddVideosToPlaylistDialog(
            playlist = freshPlaylist,
            allVideos = allVideos,
            onToggleVideo = { videoId -> onToggleVideoInPlaylist(pl.id, videoId) },
            onDismiss = { playlistToManageVideos = null },
        )
    }

    // Quick Add-to-Video-Playlist chooser from row overflow menu
    videoToAddToPlaylist?.let { video ->
        AlertDialog(
            onDismissRequest = { videoToAddToPlaylist = null },
            containerColor = CharcoalSurface,
            title = { Text("Add to Video Playlist", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = video.title,
                        style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    if (libraryState.playlists.isEmpty()) {
                        Text(
                            text = "No playlists created yet.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        libraryState.playlists.forEach { pl ->
                            val included = video.id in pl.videoIds
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onToggleVideoInPlaylist(pl.id, video.id)
                                        videoToAddToPlaylist = null
                                    }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = pl.name,
                                    color = if (included) PlayFiBlue else TextPrimary,
                                    modifier = Modifier.weight(1f),
                                )
                                if (included) {
                                    Icon(Icons.Rounded.Check, contentDescription = null, tint = PlayFiBlue, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        videoToAddToPlaylist = null
                        showCreatePlaylistDialog = true
                    },
                ) {
                    Text("New Playlist", color = PlayFiBlue)
                }
            },
            confirmButton = {
                TextButton(onClick = { videoToAddToPlaylist = null }) {
                    Text("Close", color = TextSecondary)
                }
            },
        )
    }
}

private fun sortShortLabel(option: SortOption): String = when (option) {
    SortOption.RECENT -> "Recent"
    SortOption.TITLE -> "A–Z"
    SortOption.SIZE -> "Size"
    SortOption.DURATION -> "Duration"
}

private fun sortVideos(
    videos: List<MediaItem>,
    sortOption: SortOption,
): List<MediaItem> = when (sortOption) {
    SortOption.RECENT -> com.example.data.DeviceMediaScanner.sortByRecentTimestamp(videos)
    SortOption.TITLE -> videos.sortedBy { it.title.lowercase() }
    SortOption.SIZE -> videos.sortedByDescending { it.sizeBytesMb }
    SortOption.DURATION -> videos.sortedByDescending { it.durationSeconds }
}

private fun buildFolderSummaries(
    videos: List<MediaItem>,
    sortOption: SortOption,
): List<VideoFolderSummary> {
    val grouped = videos.groupBy { it.folder }.map { (folderName, items) ->
        val storage = if (items.any { it.isExternalStorage }) {
            StorageVolumeType.EXTERNAL
        } else {
            StorageVolumeType.INTERNAL
        }
        VideoFolderSummary(
            name = folderName,
            videoCount = items.size,
            totalSizeMb = items.sumOf { it.sizeBytesMb.toDouble() }.toFloat(),
            storageType = storage,
            pathHint = if (storage == StorageVolumeType.EXTERNAL) "External / $folderName" else "Internal / $folderName",
        )
    }
    return when (sortOption) {
        SortOption.SIZE -> grouped.sortedByDescending { it.totalSizeMb }
        SortOption.DURATION -> grouped.sortedByDescending { it.videoCount }
        else -> grouped.sortedBy { it.name.lowercase() }
    }
}
