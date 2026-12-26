package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.SdStorage
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.MediaItem
import com.example.model.StorageVolumeType
import com.example.model.VideoFolderSummary
import com.example.model.VideoPlaylist
import com.example.ui.theme.CharcoalBackground
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.FavoriteHeartRed
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.SubtleDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun VideoLibraryEmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = TextSecondary.copy(alpha = 0.7f),
                modifier = Modifier.size(44.dp),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(color = TextPrimary),
                textAlign = TextAlign.Center,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                textAlign = TextAlign.Center,
            )
            if (actionLabel != null && onActionClick != null) {
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onActionClick,
                    shape = RoundedCornerShape(50),
                    border = BorderStroke(1.dp, PlayFiBlue),
                    modifier = Modifier.testTag("empty_state_action_button"),
                ) {
                    Text(actionLabel, color = PlayFiBlue, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
fun VideoLibraryRow(
    item: MediaItem,
    onPlay: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
    trailingExtra: @Composable (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val resolutionAndFormat = listOfNotNull(
        item.resolution?.trim()?.takeIf { it.isNotEmpty() },
        item.format.trim().takeIf { it.isNotEmpty() },
    ).joinToString(" • ").ifBlank { "Video" }

    val durationAndSize = "${item.formattedDuration()} • ${item.formattedSize()}"

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onPlay(item) }
            .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)
            .testTag("vidlib_row_${item.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(8.dp)),
        ) {
            MediaThumbnailImage(
                item = item,
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleMedium.copy(
                    color = TextPrimary,
                    fontSize = 14.5.sp,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = resolutionAndFormat,
                style = MaterialTheme.typography.bodySmall.copy(
                    color = TextSecondary,
                    fontSize = 12.5.sp,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(1.dp))
            Text(
                text = durationAndSize,
                style = MaterialTheme.typography.labelSmall.copy(
                    color = TextSecondary.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (trailingExtra != null) {
            trailingExtra()
        } else {
            IconButton(
                onClick = { onToggleFavorite(item.id) },
                modifier = Modifier.testTag("vidlib_fav_${item.id}"),
            ) {
                Icon(
                    imageVector = if (item.isFavorite) Icons.Rounded.Favorite else Icons.Outlined.FavoriteBorder,
                    contentDescription = if (item.isFavorite) "Remove from Favorites" else "Add to Favorites",
                    tint = if (item.isFavorite) FavoriteHeartRed else TextSecondary,
                    modifier = Modifier.size(19.dp),
                )
            }
        }

        UniversalMediaOverflowButton(
            item = item,
            onToggleFavorite = onToggleFavorite,
            onAddToPlaylist = onAddToPlaylist,
            onRequestDelete = onRequestDelete,
            testTagPrefix = "vidlib_overflow",
        )
    }
}

@Composable
fun VideoFolderRow(
    folder: VideoFolderSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("vidlib_folder_${folder.name}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = CharcoalSurfaceVariant,
            modifier = Modifier.size(46.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Outlined.Folder,
                    contentDescription = null,
                    tint = PlayFiBlue,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = folder.name,
                style = MaterialTheme.typography.titleMedium.copy(color = TextPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(2.dp))
            val countLabel = if (folder.videoCount == 1) "1 video" else "${folder.videoCount} videos"
            Text(
                text = "$countLabel • ${"%.1f".format(folder.totalSizeMb)} MB • ${folder.storageType.label}",
                style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = TextSecondary,
        )
    }
}

@Composable
fun InlineBreadcrumbBar(
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    trailingAction: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.testTag("vidlib_inline_back")) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "Back",
                tint = TextPrimary,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(color = TextPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(color = TextSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailingAction?.invoke()
    }
    SubtleHairlineDivider()
}

@Composable
fun VideoPlaylistTabContent(
    playlists: List<VideoPlaylist>,
    selectedPlaylist: VideoPlaylist?,
    allVideos: List<MediaItem>,
    onSelectPlaylist: (String?) -> Unit,
    onOpenCreateDialog: () -> Unit,
    onOpenRenameDialog: (VideoPlaylist) -> Unit,
    onOpenDeleteDialog: (VideoPlaylist) -> Unit,
    onOpenAddVideosDialog: (VideoPlaylist) -> Unit,
    onRemoveVideoFromPlaylist: (String, String) -> Unit,
    onMoveVideoInPlaylist: (String, Int, Int) -> Unit,
    onPlayVideo: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
) {
    val videoMap = remember(allVideos) { allVideos.associateBy { it.id } }

    if (selectedPlaylist != null) {
        val orderedVideos = selectedPlaylist.videoIds.mapNotNull { videoMap[it] }
        Column(modifier = Modifier.fillMaxSize()) {
            InlineBreadcrumbBar(
                title = selectedPlaylist.name,
                subtitle = if (orderedVideos.size == 1) "1 video" else "${orderedVideos.size} videos",
                onBack = { onSelectPlaylist(null) },
                trailingAction = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { onOpenAddVideosDialog(selectedPlaylist) },
                            modifier = Modifier.testTag("playlist_add_videos_button"),
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = "Add videos", tint = PlayFiBlue)
                        }
                        IconButton(onClick = { onOpenRenameDialog(selectedPlaylist) }) {
                            Icon(Icons.Outlined.Edit, contentDescription = "Rename playlist", tint = TextSecondary, modifier = Modifier.size(19.dp))
                        }
                    }
                },
            )
            if (orderedVideos.isEmpty()) {
                VideoLibraryEmptyState(
                    icon = Icons.AutoMirrored.Rounded.PlaylistPlay,
                    title = "Playlist is empty",
                    subtitle = "Add videos to build your ordered playlist.",
                    actionLabel = "Add Videos",
                    onActionClick = { onOpenAddVideosDialog(selectedPlaylist) },
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    itemsIndexed(
                        items = orderedVideos,
                        key = { idx, item -> "pl_${selectedPlaylist.id}_${item.id}_$idx" },
                    ) { index, video ->
                        VideoLibraryRow(
                            item = video,
                            onPlay = onPlayVideo,
                            onToggleFavorite = onToggleFavorite,
                            onShowDetails = onShowDetails,
                            onShare = onShare,
                            onAddToPlaylist = onAddToPlaylist,
                            onRequestDelete = onRequestDelete,
                            trailingExtra = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (index > 0) {
                                        IconButton(onClick = { onMoveVideoInPlaylist(selectedPlaylist.id, index, index - 1) }) {
                                            Icon(Icons.Rounded.ArrowUpward, contentDescription = "Move up", tint = TextSecondary, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                    if (index < orderedVideos.lastIndex) {
                                        IconButton(onClick = { onMoveVideoInPlaylist(selectedPlaylist.id, index, index + 1) }) {
                                            Icon(Icons.Rounded.ArrowDownward, contentDescription = "Move down", tint = TextSecondary, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                    IconButton(onClick = { onRemoveVideoFromPlaylist(selectedPlaylist.id, video.id) }) {
                                        Icon(Icons.Outlined.Delete, contentDescription = "Remove from playlist", tint = TextSecondary, modifier = Modifier.size(18.dp))
                                    }
                                }
                            },
                        )
                        if (index < orderedVideos.lastIndex) {
                            SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }
        }
    } else {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${playlists.size} playlists",
                    style = MaterialTheme.typography.labelMedium.copy(color = TextSecondary),
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = onOpenCreateDialog,
                    shape = RoundedCornerShape(50),
                    border = BorderStroke(1.dp, PlayFiBlue),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("create_video_playlist_button"),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, tint = PlayFiBlue, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("New Playlist", color = PlayFiBlue, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            SubtleHairlineDivider()

            if (playlists.isEmpty()) {
                VideoLibraryEmptyState(
                    icon = Icons.AutoMirrored.Rounded.PlaylistPlay,
                    title = "No video playlists yet",
                    subtitle = "Create a playlist to organize and play videos in your chosen order.",
                    actionLabel = "Create Playlist",
                    onActionClick = onOpenCreateDialog,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    itemsIndexed(
                        items = playlists,
                        key = { _, pl -> "pl_card_${pl.id}" },
                    ) { index, playlist ->
                        var plMenu by remember { mutableStateOf(false) }
                        val firstThumb = playlist.videoIds.firstOrNull()?.let { videoMap[it]?.thumbnailRes }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectPlaylist(playlist.id) }
                                .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)
                                .testTag("video_playlist_${playlist.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = CharcoalSurfaceVariant,
                                modifier = Modifier.size(56.dp),
                            ) {
                                if (firstThumb != null) {
                                    Image(
                                        painter = painterResource(id = firstThumb),
                                        contentDescription = playlist.name,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Rounded.PlaylistPlay,
                                            contentDescription = null,
                                            tint = PlayFiBlue,
                                            modifier = Modifier.size(26.dp),
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = playlist.name,
                                    style = MaterialTheme.typography.titleMedium.copy(color = TextPrimary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = if (playlist.videoIds.size == 1) "1 video" else "${playlist.videoIds.size} videos",
                                    style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                                )
                            }
                            Box {
                                IconButton(onClick = { plMenu = true }) {
                                    Icon(Icons.Rounded.MoreVert, contentDescription = "Playlist options", tint = TextPrimary)
                                }
                                DropdownMenu(
                                    expanded = plMenu,
                                    onDismissRequest = { plMenu = false },
                                    containerColor = CharcoalSurfaceVariant,
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Add Videos", color = TextPrimary) },
                                        leadingIcon = { Icon(Icons.Rounded.Add, contentDescription = null, tint = PlayFiBlue) },
                                        onClick = {
                                            plMenu = false
                                            onOpenAddVideosDialog(playlist)
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Rename", color = TextPrimary) },
                                        leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null, tint = TextSecondary) },
                                        onClick = {
                                            plMenu = false
                                            onOpenRenameDialog(playlist)
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete", color = FavoriteHeartRed) },
                                        leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null, tint = FavoriteHeartRed) },
                                        onClick = {
                                            plMenu = false
                                            onOpenDeleteDialog(playlist)
                                        },
                                    )
                                }
                            }
                        }
                        if (index < playlists.lastIndex) {
                            SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun VideoFoldersTabContent(
    folders: List<VideoFolderSummary>,
    selectedFolder: String?,
    videosInSelectedFolder: List<MediaItem>,
    onSelectFolder: (String?) -> Unit,
    onPlayVideo: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit,
    onRequestDelete: (MediaItem) -> Unit = {},
) {
    if (selectedFolder != null) {
        Column(modifier = Modifier.fillMaxSize()) {
            InlineBreadcrumbBar(
                title = selectedFolder,
                subtitle = if (videosInSelectedFolder.size == 1) "1 video" else "${videosInSelectedFolder.size} videos",
                onBack = { onSelectFolder(null) },
            )
            if (videosInSelectedFolder.isEmpty()) {
                VideoLibraryEmptyState(
                    icon = Icons.Outlined.Folder,
                    title = "Empty folder",
                    subtitle = "No videos found inside $selectedFolder.",
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    itemsIndexed(
                        items = videosInSelectedFolder,
                        key = { _, item -> "fld_vid_${item.id}" },
                    ) { idx, video ->
                        VideoLibraryRow(
                            item = video,
                            onPlay = onPlayVideo,
                            onToggleFavorite = onToggleFavorite,
                            onShowDetails = onShowDetails,
                            onShare = onShare,
                            onAddToPlaylist = onAddToPlaylist,
                            onRequestDelete = onRequestDelete,
                        )
                        if (idx < videosInSelectedFolder.lastIndex) {
                            SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }
        }
    } else if (folders.isEmpty()) {
        VideoLibraryEmptyState(
            icon = Icons.Outlined.Folder,
            title = "No video folders found",
            subtitle = "Add videos from Internal or External storage to see folders here.",
        )
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            itemsIndexed(
                items = folders,
                key = { _, f -> "fld_${f.storageType}_${f.name}" },
            ) { idx, folder ->
                VideoFolderRow(folder = folder, onClick = { onSelectFolder(folder.name) })
                if (idx < folders.lastIndex) {
                    SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
        }
    }
}

@Composable
fun VideoStorageTabContent(
    storageType: StorageVolumeType,
    folders: List<VideoFolderSummary>,
    selectedFolder: String?,
    videos: List<MediaItem>,
    headerStatus: String,
    actionLabel: String,
    onActionClick: () -> Unit,
    onSelectFolder: (String?) -> Unit,
    onPlayVideo: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit,
    onRequestDelete: (MediaItem) -> Unit = {},
) {
    Column(modifier = Modifier.fillMaxSize()) {
        if (selectedFolder != null) {
            InlineBreadcrumbBar(
                title = "${storageType.label} / $selectedFolder",
                subtitle = if (videos.size == 1) "1 video" else "${videos.size} videos",
                onBack = { onSelectFolder(null) },
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (storageType == StorageVolumeType.INTERNAL) {
                        Icons.Outlined.PhoneAndroid
                    } else {
                        Icons.Outlined.SdStorage
                    },
                    contentDescription = null,
                    tint = PlayFiBlue,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = headerStatus,
                    style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.width(8.dp))
                OutlinedButton(
                    onClick = onActionClick,
                    shape = RoundedCornerShape(50),
                    border = BorderStroke(1.dp, PlayFiBlue),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.testTag("storage_action_${storageType.name.lowercase()}"),
                ) {
                    Text(actionLabel, color = PlayFiBlue, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            SubtleHairlineDivider()
        }

        if (folders.isEmpty() && videos.isEmpty()) {
            VideoLibraryEmptyState(
                icon = if (storageType == StorageVolumeType.INTERNAL) {
                    Icons.Outlined.VideoLibrary
                } else {
                    Icons.Outlined.SdStorage
                },
                title = if (storageType == StorageVolumeType.INTERNAL) {
                    "No internal videos found"
                } else {
                    "No external videos connected"
                },
                subtitle = if (storageType == StorageVolumeType.INTERNAL) {
                    "Tap \"$actionLabel\" to add videos from your device."
                } else {
                    "Tap \"$actionLabel\" to safely grant folder access to an SD card or external storage folder (Android 10+ scoped storage)."
                },
                actionLabel = actionLabel,
                onActionClick = onActionClick,
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                if (selectedFolder == null && folders.isNotEmpty()) {
                    itemsIndexed(
                        items = folders,
                        key = { _, f -> "st_fld_${storageType}_${f.name}" },
                    ) { idx, folder ->
                        VideoFolderRow(folder = folder, onClick = { onSelectFolder(folder.name) })
                        if (idx < folders.lastIndex || videos.isNotEmpty()) {
                            SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
                itemsIndexed(
                    items = videos,
                    key = { _, v -> "st_vid_${storageType}_${v.id}" },
                ) { idx, video ->
                    VideoLibraryRow(
                        item = video,
                        onPlay = onPlayVideo,
                        onToggleFavorite = onToggleFavorite,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = onAddToPlaylist,
                        onRequestDelete = onRequestDelete,
                    )
                    if (idx < videos.lastIndex) {
                        SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        }
    }
}

@Composable
fun CreatePlaylistDialog(
    onCreate: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = { Text("Create Video Playlist", style = MaterialTheme.typography.titleMedium) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                placeholder = { Text("Playlist name…", color = TextSecondary) },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = CharcoalBackground,
                    unfocusedContainerColor = CharcoalBackground,
                    focusedBorderColor = PlayFiBlue,
                    unfocusedBorderColor = SubtleDivider,
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary,
                ),
                modifier = Modifier.fillMaxWidth().testTag("create_playlist_name_input"),
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) }
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.trim().isNotEmpty()) onCreate(name.trim()) },
                enabled = name.trim().isNotEmpty(),
                modifier = Modifier.testTag("create_playlist_confirm_button"),
            ) {
                Text("Create", color = PlayFiBlue, fontWeight = FontWeight.SemiBold)
            }
        },
    )
}

@Composable
fun RenamePlaylistDialog(
    currentName: String,
    onRename: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember(currentName) { mutableStateOf(currentName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = { Text("Rename Playlist", style = MaterialTheme.typography.titleMedium) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                shape = RoundedCornerShape(10.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = CharcoalBackground,
                    unfocusedContainerColor = CharcoalBackground,
                    focusedBorderColor = PlayFiBlue,
                    unfocusedBorderColor = SubtleDivider,
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) }
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.trim().isNotEmpty()) onRename(name.trim()) },
                enabled = name.trim().isNotEmpty(),
            ) {
                Text("Save", color = PlayFiBlue, fontWeight = FontWeight.SemiBold)
            }
        },
    )
}

@Composable
fun DeletePlaylistDialog(
    playlistName: String,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = { Text("Delete Playlist", style = MaterialTheme.typography.titleMedium) },
        text = {
            Text(
                text = "Delete \"$playlistName\"? The video files themselves will not be removed.",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) }
        },
        confirmButton = {
            TextButton(onClick = onDelete) {
                Text("Delete", color = FavoriteHeartRed, fontWeight = FontWeight.SemiBold)
            }
        },
    )
}

@Composable
fun AddVideosToPlaylistDialog(
    playlist: VideoPlaylist,
    allVideos: List<MediaItem>,
    onToggleVideo: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = { Text("Manage \"${playlist.name}\"", style = MaterialTheme.typography.titleMedium) },
        text = {
            if (allVideos.isEmpty()) {
                Text("No videos available.", style = MaterialTheme.typography.bodyMedium)
            } else {
                LazyColumn(modifier = Modifier.height(260.dp)) {
                    itemsIndexed(items = allVideos, key = { _, v -> "pick_${v.id}" }) { _, video ->
                        val included = video.id in playlist.videoIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleVideo(video.id) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = included,
                                onCheckedChange = { onToggleVideo(video.id) },
                                colors = CheckboxDefaults.colors(
                                    checkedColor = PlayFiBlue,
                                    uncheckedColor = TextSecondary,
                                    checkmarkColor = TextPrimary,
                                ),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = video.title,
                                    color = if (included) PlayFiBlue else TextPrimary,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${video.format} • ${video.duration}",
                                    color = TextSecondary,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done", color = PlayFiBlue, fontWeight = FontWeight.SemiBold)
            }
        },
    )
}
