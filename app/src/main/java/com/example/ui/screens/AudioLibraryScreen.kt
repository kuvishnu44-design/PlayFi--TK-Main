package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Sort
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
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
import com.example.model.AudioGroupSummary
import com.example.model.AudioLibraryState
import com.example.model.AudioLibraryTab
import com.example.model.AudioPlaylist
import com.example.model.MediaItem
import com.example.model.SortOption
import com.example.model.StorageVolumeType
import com.example.ui.components.AddTracksToAudioPlaylistDialog
import com.example.ui.components.AudioGroupTabContent
import com.example.ui.components.AudioLibraryEmptyState
import com.example.ui.components.AudioLibraryTrackRow
import com.example.ui.components.AudioPlaylistTabContent
import com.example.ui.components.AudioStorageTabContent
import com.example.ui.components.CreateAudioPlaylistDialog
import com.example.ui.components.DeleteAudioPlaylistDialog
import com.example.ui.components.RenameAudioPlaylistDialog
import com.example.ui.components.SubtleHairlineDivider
import com.example.ui.theme.CharcoalBackground
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.PlusJakartaSans
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.launch

/**
 * Dedicated PlayFi Audio Library page accessible via Home → Audio Library.
 * Features a compact horizontally swipeable 8-tab bar synced with HorizontalPager:
 *  1. Recent Audios (default selected, Recent first)
 *  2. Favorite (A–Z)
 *  3. Playlist (A–Z default, CRUD + playlist & track reordering)
 *  4. Artist (A–Z)
 *  5. Genre (A–Z)
 *  6. Folders (A–Z)
 *  7. Internal (A–Z, zero-permission OpenDocument audio import)
 *  8. External (A–Z, Android 10+ SAF SD card / removable folder access)
 */
@Composable
fun AudioLibraryScreen(
    internalCatalogAudios: List<MediaItem>,
    libraryState: AudioLibraryState,
    onSelectTab: (AudioLibraryTab) -> Unit,
    onSelectSortForTab: (AudioLibraryTab, SortOption) -> Unit,
    onPlayAudio: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onCreatePlaylist: (String) -> Unit,
    onRenamePlaylist: (String, String) -> Unit,
    onDeletePlaylist: (String) -> Unit,
    onSelectPlaylist: (String?) -> Unit,
    onMovePlaylist: (List<String>, Int, Int) -> Unit,
    onToggleTrackInPlaylist: (String, String) -> Unit,
    onMoveTrackInPlaylist: (String, Int, Int) -> Unit,
    onSelectArtist: (String?) -> Unit,
    onSelectGenre: (String?) -> Unit,
    onSelectFolder: (String?) -> Unit,
    onSelectInternalFolder: (String?) -> Unit,
    onSelectExternalFolder: (String?) -> Unit,
    onExternalTreeGranted: (Uri, String) -> Unit,
    onInternalAudioPicked: (Uri) -> Unit,
    onBackToHome: () -> Unit,
    onOpenPlaylistPicker: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
    onPlayAudioInQueue: (MediaItem, List<String>) -> Unit = { item, _ -> onPlayAudio(item) },
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tabs = AudioLibraryTab.entries
    val pagerState = rememberPagerState(
        initialPage = tabs.indexOf(libraryState.selectedTab).coerceAtLeast(0),
        pageCount = { tabs.size },
    )

    // Sync pager -> state after settling to avoid mid-animation feedback loops
    LaunchedEffect(pagerState.settledPage) {
        val tab = tabs[pagerState.settledPage]
        if (tab != libraryState.selectedTab) onSelectTab(tab)
    }

    // Sync external state change (e.g., Home "See All") -> pager
    LaunchedEffect(libraryState.selectedTab) {
        val targetIndex = tabs.indexOf(libraryState.selectedTab).coerceAtLeast(0)
        if (pagerState.settledPage != targetIndex && !pagerState.isScrollInProgress) {
            pagerState.animateScrollToPage(targetIndex)
        }
    }

    var sortMenuExpanded by remember { mutableStateOf(false) }
    var showCreatePlaylistDialog by remember { mutableStateOf(false) }
    var playlistToRename by remember { mutableStateOf<AudioPlaylist?>(null) }
    var playlistToDelete by remember { mutableStateOf<AudioPlaylist?>(null) }
    var playlistToManageTracks by remember { mutableStateOf<AudioPlaylist?>(null) }
    var trackToAddToPlaylist by remember { mutableStateOf<MediaItem?>(null) }

    // Zero-permission OpenDocument picker for Internal audio import (Google Play compliant)
    val internalPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: Throwable) {
            }
            onInternalAudioPicked(uri)
        }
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

    // Pop inline detail view before leaving Audio Library
    BackHandler {
        when (libraryState.selectedTab) {
            AudioLibraryTab.PLAYLIST if libraryState.selectedPlaylistId != null -> onSelectPlaylist(null)
            AudioLibraryTab.ARTIST if libraryState.selectedArtist != null -> onSelectArtist(null)
            AudioLibraryTab.GENRE if libraryState.selectedGenre != null -> onSelectGenre(null)
            AudioLibraryTab.FOLDERS if libraryState.selectedFolder != null -> onSelectFolder(null)
            AudioLibraryTab.INTERNAL if libraryState.selectedInternalFolder != null -> onSelectInternalFolder(null)
            AudioLibraryTab.EXTERNAL if libraryState.selectedExternalFolder != null -> onSelectExternalFolder(null)
            else -> onBackToHome()
        }
    }

    val allInternalAudios = remember(internalCatalogAudios, libraryState.internalImportedAudios) {
        com.example.data.DeviceMediaScanner.deduplicateMedia(
            (internalCatalogAudios + libraryState.internalImportedAudios).filter { !it.isExternalStorage },
        )
    }
    val allExternalAudios = remember(internalCatalogAudios, libraryState.externalAudios, libraryState.internalImportedAudios) {
        com.example.data.DeviceMediaScanner.deduplicateMedia(
            (internalCatalogAudios + libraryState.externalAudios + libraryState.internalImportedAudios)
                .filter { it.isExternalStorage },
        )
    }
    val allAudios = remember(allInternalAudios, allExternalAudios) {
        com.example.data.DeviceMediaScanner.deduplicateMedia(allInternalAudios + allExternalAudios)
    }

    val activeTab = tabs[pagerState.currentPage]
    val activeSort = libraryState.sortOptionFor(activeTab)

    Column(
        modifier = modifier
            .fillMaxSize()
            .testTag("audio_library_screen"),
    ) {
        // 1. Compact Header + per-tab sort selector
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Audio Library",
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
                        .testTag("audio_library_sort_button"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = audioSortShortLabel(activeTab, activeSort),
                        style = MaterialTheme.typography.labelMedium.copy(color = TextSecondary),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Rounded.Sort,
                        contentDescription = "Sort audio library",
                        tint = TextPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                DropdownMenu(
                    expanded = sortMenuExpanded,
                    onDismissRequest = { sortMenuExpanded = false },
                    containerColor = CharcoalSurfaceVariant,
                ) {
                    val options = if (activeTab == AudioLibraryTab.PLAYLIST) {
                        listOf(SortOption.TITLE, SortOption.RECENT)
                    } else {
                        SortOption.entries
                    }
                    options.forEach { option ->
                        val selected = option == activeSort
                        val label = when {
                            activeTab == AudioLibraryTab.PLAYLIST && option == SortOption.RECENT -> "Custom Order"
                            option == SortOption.RECENT -> "Recent first"
                            else -> option.label
                        }
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = label,
                                    color = if (selected) PlayFiBlue else TextPrimary,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            trailingIcon = if (selected) {
                                {
                                    Icon(
                                        Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = PlayFiBlue,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                sortMenuExpanded = false
                                onSelectSortForTab(activeTab, option)
                            },
                            modifier = Modifier.testTag("audlib_sort_${option.name.lowercase()}"),
                        )
                    }
                }
            }
        }

        // 2. Compact horizontally swipeable 8-tab bar in exact required order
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
                .testTag("audio_library_tab_bar"),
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
                    modifier = Modifier.testTag("audlib_tab_${tab.name.lowercase()}"),
                )
            }
        }

        // 3. Swipeable tab contents
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) { page ->
            val tab = tabs[page]
            val tabSort = libraryState.sortOptionFor(tab)

            when (tab) {
                AudioLibraryTab.RECENT -> {
                    val recentAudios = sortAudios(
                        audios = allAudios,
                        sortOption = tabSort,
                    )
                    if (recentAudios.isEmpty()) {
                        AudioLibraryEmptyState(
                            icon = Icons.Outlined.LibraryMusic,
                            title = "No recent audios",
                            subtitle = "Recently added or modified audio files from your device storage will appear here.",
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 24.dp),
                        ) {
                            itemsIndexed(
                                items = recentAudios,
                                key = { _, item -> "aud_rec_${item.id}" },
                            ) { idx, track ->
                                val recentQueueIds = remember(recentAudios) { recentAudios.map { it.id } }
                                AudioLibraryTrackRow(
                                    item = track,
                                    onPlay = { onPlayAudioInQueue(it, recentQueueIds) },
                                    onToggleFavorite = onToggleFavorite,
                                    onShowDetails = onShowDetails,
                                    onShare = onShare,
                                    onAddToPlaylist = { onOpenPlaylistPicker(it) },
                                    onRequestDelete = onRequestDelete,
                                )
                                if (idx < recentAudios.lastIndex) {
                                    SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                                }
                            }
                        }
                    }
                }

                AudioLibraryTab.FAVORITE -> {
                    val favAudios = sortAudios(
                        audios = allAudios.filter { it.isFavorite },
                        sortOption = tabSort,
                    )
                    if (favAudios.isEmpty()) {
                        AudioLibraryEmptyState(
                            icon = Icons.Outlined.FavoriteBorder,
                            title = "No favorite tracks yet",
                            subtitle = "Tap the heart icon on any audio track to save it to Favorites.",
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 24.dp),
                        ) {
                            itemsIndexed(
                                items = favAudios,
                                key = { _, item -> "aud_fav_${item.id}" },
                            ) { idx, track ->
                                val favQueueIds = remember(favAudios) { favAudios.map { it.id } }
                                AudioLibraryTrackRow(
                                    item = track,
                                    onPlay = { onPlayAudioInQueue(it, favQueueIds) },
                                    onToggleFavorite = onToggleFavorite,
                                    onShowDetails = onShowDetails,
                                    onShare = onShare,
                                    onAddToPlaylist = { onOpenPlaylistPicker(it) },
                                    onRequestDelete = onRequestDelete,
                                )
                                if (idx < favAudios.lastIndex) {
                                    SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                                }
                            }
                        }
                    }
                }

                AudioLibraryTab.PLAYLIST -> {
                    val sortedPlaylists = sortPlaylists(libraryState.playlists, tabSort)
                    AudioPlaylistTabContent(
                        playlists = sortedPlaylists,
                        selectedPlaylist = libraryState.selectedPlaylist,
                        allAudios = allAudios,
                        onSelectPlaylist = onSelectPlaylist,
                        onOpenCreateDialog = { showCreatePlaylistDialog = true },
                        onOpenRenameDialog = { playlistToRename = it },
                        onOpenDeleteDialog = { playlistToDelete = it },
                        onOpenAddTracksDialog = { playlistToManageTracks = it },
                        onMovePlaylist = onMovePlaylist,
                        onRemoveTrackFromPlaylist = onToggleTrackInPlaylist,
                        onMoveTrackInPlaylist = onMoveTrackInPlaylist,
                        onPlayAudio = onPlayAudio,
                        onPlayAudioInQueue = onPlayAudioInQueue,
                        onToggleFavorite = onToggleFavorite,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = { onOpenPlaylistPicker(it) },
                        onRequestDelete = onRequestDelete,
                    )
                }

                AudioLibraryTab.ARTIST -> {
                    val artists = buildAudioGroupSummaries(
                        audios = allAudios,
                        keySelector = { it.artistOrChannel.ifBlank { "Unknown Artist" } },
                        sortOption = tabSort,
                        includeArtwork = true,
                    )
                    val inArtist = libraryState.selectedArtist?.let { artistName ->
                        sortAudios(
                            audios = allAudios.filter { it.artistOrChannel.ifBlank { "Unknown Artist" } == artistName },
                            sortOption = tabSort,
                        )
                    }.orEmpty()
                    AudioGroupTabContent(
                        groups = artists,
                        selectedGroup = libraryState.selectedArtist,
                        tracksInSelectedGroup = inArtist,
                        fallbackIcon = Icons.Outlined.Person,
                        emptyTitle = "No artists found",
                        emptySubtitle = "Add audio tracks from Internal or External storage to organize by artist.",
                        showStorageLabel = false,
                        tagPrefix = "audlib_artist",
                        onSelectGroup = onSelectArtist,
                        onPlayAudio = onPlayAudio,
                        onPlayAudioInQueue = onPlayAudioInQueue,
                        onToggleFavorite = onToggleFavorite,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = { onOpenPlaylistPicker(it) },
                        onRequestDelete = onRequestDelete,
                    )
                }

                AudioLibraryTab.GENRE -> {
                    val genres = buildAudioGroupSummaries(
                        audios = allAudios,
                        keySelector = { it.genre.ifBlank { "Unknown Genre" } },
                        sortOption = tabSort,
                        includeArtwork = false,
                    )
                    val inGenre = libraryState.selectedGenre?.let { genreName ->
                        sortAudios(
                            audios = allAudios.filter { it.genre.ifBlank { "Unknown Genre" } == genreName },
                            sortOption = tabSort,
                        )
                    }.orEmpty()
                    AudioGroupTabContent(
                        groups = genres,
                        selectedGroup = libraryState.selectedGenre,
                        tracksInSelectedGroup = inGenre,
                        fallbackIcon = Icons.Outlined.MusicNote,
                        emptyTitle = "No genres found",
                        emptySubtitle = "Audio tracks will be categorized automatically by genre metadata.",
                        showStorageLabel = false,
                        tagPrefix = "audlib_genre",
                        onSelectGroup = onSelectGenre,
                        onPlayAudio = onPlayAudio,
                        onPlayAudioInQueue = onPlayAudioInQueue,
                        onToggleFavorite = onToggleFavorite,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = { onOpenPlaylistPicker(it) },
                        onRequestDelete = onRequestDelete,
                    )
                }

                AudioLibraryTab.FOLDERS -> {
                    val folders = buildAudioGroupSummaries(
                        audios = allAudios,
                        keySelector = { it.folder.ifBlank { "Music" } },
                        sortOption = tabSort,
                        includeArtwork = false,
                    )
                    val inFolder = libraryState.selectedFolder?.let { folderName ->
                        sortAudios(
                            audios = allAudios.filter { it.folder.ifBlank { "Music" } == folderName },
                            sortOption = tabSort,
                        )
                    }.orEmpty()
                    AudioGroupTabContent(
                        groups = folders,
                        selectedGroup = libraryState.selectedFolder,
                        tracksInSelectedGroup = inFolder,
                        fallbackIcon = Icons.Outlined.Folder,
                        emptyTitle = "No audio folders found",
                        emptySubtitle = "Add audio files from Internal or External storage to browse folders here.",
                        showStorageLabel = true,
                        tagPrefix = "audlib_folder",
                        onSelectGroup = onSelectFolder,
                        onPlayAudio = onPlayAudio,
                        onPlayAudioInQueue = onPlayAudioInQueue,
                        onToggleFavorite = onToggleFavorite,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = { onOpenPlaylistPicker(it) },
                        onRequestDelete = onRequestDelete,
                    )
                }

                AudioLibraryTab.INTERNAL -> {
                    val internalFolders = buildAudioGroupSummaries(
                        audios = allInternalAudios,
                        keySelector = { it.folder.ifBlank { "Music" } },
                        sortOption = tabSort,
                        includeArtwork = false,
                    )
                    val shownTracks = sortAudios(
                        audios = if (libraryState.selectedInternalFolder != null) {
                            allInternalAudios.filter { it.folder == libraryState.selectedInternalFolder }
                        } else {
                            allInternalAudios
                        },
                        sortOption = tabSort,
                    )
                    AudioStorageTabContent(
                        storageType = StorageVolumeType.INTERNAL,
                        folders = internalFolders,
                        selectedFolder = libraryState.selectedInternalFolder,
                        tracks = shownTracks,
                        headerStatus = "${allInternalAudios.size} tracks • ${internalFolders.size} folders",
                        actionLabel = "Add Audio",
                        onActionClick = { internalPicker.launch(arrayOf("audio/*")) },
                        onSelectFolder = onSelectInternalFolder,
                        onPlayAudio = onPlayAudio,
                        onPlayAudioInQueue = onPlayAudioInQueue,
                        onToggleFavorite = onToggleFavorite,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = { onOpenPlaylistPicker(it) },
                        onRequestDelete = onRequestDelete,
                    )
                }

                AudioLibraryTab.EXTERNAL -> {
                    val volumeScopedAudios = if (libraryState.selectedExternalVolumeName != null) {
                        allExternalAudios.filter {
                            it.storageVolumeName.equals(libraryState.selectedExternalVolumeName, ignoreCase = true)
                        }
                    } else {
                        allExternalAudios
                    }
                    val extAudios = volumeScopedAudios
                    val extFolders = buildAudioGroupSummaries(
                        audios = extAudios,
                        keySelector = { it.folder.ifBlank { "External Storage" } },
                        sortOption = tabSort,
                        includeArtwork = false,
                    )
                    val shownExtTracks = sortAudios(
                        audios = if (libraryState.selectedExternalFolder != null) {
                            extAudios.filter { it.folder == libraryState.selectedExternalFolder }
                        } else {
                            extAudios
                        },
                        sortOption = tabSort,
                    )
                    val volumeSummary = libraryState.externalVolumes.joinToString(" • ") { it.label }
                    val statusText = when {
                        volumeSummary.isNotBlank() && extAudios.isNotEmpty() ->
                            "$volumeSummary (${extAudios.size} tracks)"
                        libraryState.externalTreeLabel != null && extAudios.isNotEmpty() ->
                            "Connected: ${libraryState.externalTreeLabel} (${extAudios.size} tracks)"
                        volumeSummary.isNotBlank() ->
                            "$volumeSummary connected — ${if (extAudios.isEmpty()) "grant folder access if hidden" else "${extAudios.size} tracks"}"
                        libraryState.hasRemovableExternalVolume ->
                            "SD / USB storage detected — grant folder access"
                        else ->
                            "Connect an SD card or USB drive, or grant folder access"
                    }
                    AudioStorageTabContent(
                        storageType = StorageVolumeType.EXTERNAL,
                        folders = extFolders,
                        selectedFolder = libraryState.selectedExternalFolder,
                        tracks = shownExtTracks,
                        headerStatus = statusText,
                        actionLabel = if (libraryState.externalTreeUri != null) "Change Folder" else "Grant Access",
                        onActionClick = { externalTreeLauncher.launch(null) },
                        onSelectFolder = onSelectExternalFolder,
                        onPlayAudio = onPlayAudio,
                        onPlayAudioInQueue = onPlayAudioInQueue,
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
        CreateAudioPlaylistDialog(
            onCreate = { name ->
                onCreatePlaylist(name)
                showCreatePlaylistDialog = false
            },
            onDismiss = { showCreatePlaylistDialog = false },
        )
    }

    playlistToRename?.let { pl ->
        RenameAudioPlaylistDialog(
            currentName = pl.name,
            onRename = { nextName ->
                onRenamePlaylist(pl.id, nextName)
                playlistToRename = null
            },
            onDismiss = { playlistToRename = null },
        )
    }

    playlistToDelete?.let { pl ->
        DeleteAudioPlaylistDialog(
            playlistName = pl.name,
            onDelete = {
                onDeletePlaylist(pl.id)
                playlistToDelete = null
            },
            onDismiss = { playlistToDelete = null },
        )
    }

    playlistToManageTracks?.let { pl ->
        val freshPlaylist = libraryState.playlists.firstOrNull { it.id == pl.id } ?: pl
        AddTracksToAudioPlaylistDialog(
            playlist = freshPlaylist,
            allAudios = allAudios,
            onToggleTrack = { trackId -> onToggleTrackInPlaylist(pl.id, trackId) },
            onDismiss = { playlistToManageTracks = null },
        )
    }

    // Quick Add-to-Audio-Playlist chooser from row overflow menu
    trackToAddToPlaylist?.let { track ->
        AlertDialog(
            onDismissRequest = { trackToAddToPlaylist = null },
            containerColor = CharcoalSurface,
            title = { Text("Add to Audio Playlist", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = track.title,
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
                            val included = track.id in pl.audioIds
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onToggleTrackInPlaylist(pl.id, track.id)
                                        trackToAddToPlaylist = null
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
                                    Icon(
                                        Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = PlayFiBlue,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        trackToAddToPlaylist = null
                        showCreatePlaylistDialog = true
                    },
                ) {
                    Text("New Playlist", color = PlayFiBlue)
                }
            },
            confirmButton = {
                TextButton(onClick = { trackToAddToPlaylist = null }) {
                    Text("Close", color = TextSecondary)
                }
            },
        )
    }
}

private fun audioSortShortLabel(tab: AudioLibraryTab, option: SortOption): String = when (option) {
    SortOption.RECENT -> if (tab == AudioLibraryTab.PLAYLIST) "Order" else "Recent"
    SortOption.TITLE -> "A–Z"
    SortOption.SIZE -> "Size"
    SortOption.DURATION -> "Duration"
}

private fun sortAudios(
    audios: List<MediaItem>,
    sortOption: SortOption,
): List<MediaItem> = when (sortOption) {
    SortOption.RECENT -> com.example.data.DeviceMediaScanner.sortByRecentTimestamp(audios)
    SortOption.TITLE -> audios.sortedBy { it.title.lowercase() }
    SortOption.SIZE -> audios.sortedByDescending { it.sizeBytesMb }
    SortOption.DURATION -> audios.sortedByDescending { it.durationSeconds }
}

private fun sortPlaylists(
    playlists: List<AudioPlaylist>,
    sortOption: SortOption,
): List<AudioPlaylist> = when (sortOption) {
    SortOption.TITLE -> playlists.sortedBy { it.name.lowercase() }
    else -> playlists
}

private fun buildAudioGroupSummaries(
    audios: List<MediaItem>,
    keySelector: (MediaItem) -> String,
    sortOption: SortOption,
    includeArtwork: Boolean,
): List<AudioGroupSummary> {
    val grouped = audios.groupBy(keySelector).map { (groupName, items) ->
        val storage = if (items.any { it.isExternalStorage }) {
            StorageVolumeType.EXTERNAL
        } else {
            StorageVolumeType.INTERNAL
        }
        AudioGroupSummary(
            name = groupName,
            trackCount = items.size,
            totalSizeMb = items.sumOf { it.sizeBytesMb.toDouble() }.toFloat(),
            artworkRes = if (includeArtwork) items.firstOrNull()?.thumbnailRes else null,
            storageType = storage,
        )
    }
    return when (sortOption) {
        SortOption.SIZE -> grouped.sortedByDescending { it.totalSizeMb }
        SortOption.DURATION -> grouped.sortedByDescending { it.trackCount }
        else -> grouped.sortedBy { it.name.lowercase() }
    }
}
