package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.outlined.Album
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.SdStorage
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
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
import com.example.model.AudioGroupSummary
import com.example.model.AudioPlaylist
import com.example.model.MediaItem
import com.example.model.StorageVolumeType
import com.example.ui.theme.CharcoalBackground
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.FavoriteHeartRed
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.SubtleDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun AudioLibraryEmptyState(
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
                    modifier = Modifier.testTag("audlib_empty_action_button"),
                ) {
                    Text(actionLabel, color = PlayFiBlue, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
fun AudioLibraryTrackRow(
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

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onPlay(item) }
            .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)
            .testTag("audlib_row_${item.id}"),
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
                text = item.artistOrChannel,
                style = MaterialTheme.typography.bodySmall.copy(
                    color = TextSecondary,
                    fontSize = 12.5.sp,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(1.dp))
            Text(
                text = "${item.format} • ${item.duration} • ${item.fileSize}",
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
                modifier = Modifier.testTag("audlib_fav_${item.id}"),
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
            testTagPrefix = "audlib_overflow",
        )
    }
}

@Composable
fun AudioGroupRow(
    group: AudioGroupSummary,
    fallbackIcon: ImageVector,
    showStorageLabel: Boolean,
    tagPrefix: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag("${tagPrefix}_${group.name}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = CharcoalSurfaceVariant,
            modifier = Modifier.size(56.dp),
        ) {
            if (group.artworkRes != null) {
                Image(
                    painter = painterResource(id = group.artworkRes),
                    contentDescription = group.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = fallbackIcon,
                        contentDescription = null,
                        tint = PlayFiBlue,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = group.name,
                style = MaterialTheme.typography.titleMedium.copy(
                    color = TextPrimary,
                    fontSize = 14.5.sp,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(2.dp))
            val countLabel = if (group.trackCount == 1) "1 track" else "${group.trackCount} tracks"
            val meta = if (showStorageLabel) {
                "$countLabel • ${"%.1f".format(group.totalSizeMb)} MB • ${group.storageType.label}"
            } else {
                "$countLabel • ${"%.1f".format(group.totalSizeMb)} MB"
            }
            Text(
                text = meta,
                style = MaterialTheme.typography.bodySmall.copy(
                    color = TextSecondary,
                    fontSize = 12.sp,
                ),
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
fun AudioPlaylistTabContent(
    playlists: List<AudioPlaylist>,
    selectedPlaylist: AudioPlaylist?,
    allAudios: List<MediaItem>,
    onSelectPlaylist: (String?) -> Unit,
    onOpenCreateDialog: () -> Unit,
    onOpenRenameDialog: (AudioPlaylist) -> Unit,
    onOpenDeleteDialog: (AudioPlaylist) -> Unit,
    onOpenAddTracksDialog: (AudioPlaylist) -> Unit,
    onMovePlaylist: (List<String>, Int, Int) -> Unit,
    onRemoveTrackFromPlaylist: (String, String) -> Unit,
    onMoveTrackInPlaylist: (String, Int, Int) -> Unit,
    onPlayAudio: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
    onPlayAudioInQueue: (MediaItem, List<String>) -> Unit = { item, _ -> onPlayAudio(item) },
) {
    val audioMap = remember(allAudios) { allAudios.associateBy { it.id } }

    if (selectedPlaylist != null) {
        val orderedTracks = selectedPlaylist.audioIds.mapNotNull { audioMap[it] }
        Column(modifier = Modifier.fillMaxSize()) {
            InlineBreadcrumbBar(
                title = selectedPlaylist.name,
                subtitle = if (orderedTracks.size == 1) "1 track" else "${orderedTracks.size} tracks",
                onBack = { onSelectPlaylist(null) },
                trailingAction = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { onOpenAddTracksDialog(selectedPlaylist) },
                            modifier = Modifier.testTag("audlib_playlist_add_tracks_button"),
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = "Add tracks", tint = PlayFiBlue)
                        }
                        IconButton(onClick = { onOpenRenameDialog(selectedPlaylist) }) {
                            Icon(
                                Icons.Outlined.Edit,
                                contentDescription = "Rename playlist",
                                tint = TextSecondary,
                                modifier = Modifier.size(19.dp),
                            )
                        }
                    }
                },
            )
            if (orderedTracks.isEmpty()) {
                AudioLibraryEmptyState(
                    icon = Icons.AutoMirrored.Rounded.PlaylistPlay,
                    title = "Playlist is empty",
                    subtitle = "Add audio tracks to build your ordered playlist.",
                    actionLabel = "Add Tracks",
                    onActionClick = { onOpenAddTracksDialog(selectedPlaylist) },
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    itemsIndexed(
                        items = orderedTracks,
                        key = { idx, item -> "apl_${selectedPlaylist.id}_${item.id}_$idx" },
                    ) { index, track ->
                        val playlistQueueIds = remember(orderedTracks) { orderedTracks.map { it.id } }
                        AudioLibraryTrackRow(
                            item = track,
                            onPlay = { onPlayAudioInQueue(it, playlistQueueIds) },
                            onToggleFavorite = onToggleFavorite,
                            onShowDetails = onShowDetails,
                            onShare = onShare,
                            onAddToPlaylist = onAddToPlaylist,
                            onRequestDelete = onRequestDelete,
                            trailingExtra = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (index > 0) {
                                        IconButton(
                                            onClick = { onMoveTrackInPlaylist(selectedPlaylist.id, index, index - 1) },
                                            modifier = Modifier.testTag("audlib_track_up_${track.id}"),
                                        ) {
                                            Icon(
                                                Icons.Rounded.ArrowUpward,
                                                contentDescription = "Move track up",
                                                tint = TextSecondary,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                    if (index < orderedTracks.lastIndex) {
                                        IconButton(
                                            onClick = { onMoveTrackInPlaylist(selectedPlaylist.id, index, index + 1) },
                                            modifier = Modifier.testTag("audlib_track_down_${track.id}"),
                                        ) {
                                            Icon(
                                                Icons.Rounded.ArrowDownward,
                                                contentDescription = "Move track down",
                                                tint = TextSecondary,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                    IconButton(
                                        onClick = { onRemoveTrackFromPlaylist(selectedPlaylist.id, track.id) },
                                        modifier = Modifier.testTag("audlib_track_remove_${track.id}"),
                                    ) {
                                        Icon(
                                            Icons.Outlined.Delete,
                                            contentDescription = "Remove from playlist",
                                            tint = TextSecondary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            },
                        )
                        if (index < orderedTracks.lastIndex) {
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
                    text = if (playlists.size == 1) "1 playlist" else "${playlists.size} playlists",
                    style = MaterialTheme.typography.labelMedium.copy(color = TextSecondary),
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = onOpenCreateDialog,
                    shape = RoundedCornerShape(50),
                    border = BorderStroke(1.dp, PlayFiBlue),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("create_audio_playlist_button"),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, tint = PlayFiBlue, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("New Playlist", color = PlayFiBlue, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            SubtleHairlineDivider()

            if (playlists.isEmpty()) {
                AudioLibraryEmptyState(
                    icon = Icons.AutoMirrored.Rounded.PlaylistPlay,
                    title = "No audio playlists yet",
                    subtitle = "Create a playlist to organize, reorder, and play your tracks.",
                    actionLabel = "Create Playlist",
                    onActionClick = onOpenCreateDialog,
                )
            } else {
                val displayedIds = remember(playlists) { playlists.map { it.id } }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    itemsIndexed(
                        items = playlists,
                        key = { _, pl -> "apl_card_${pl.id}" },
                    ) { index, playlist ->
                        var plMenu by remember { mutableStateOf(false) }
                        val firstThumb = playlist.audioIds.firstOrNull()?.let { audioMap[it]?.thumbnailRes }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectPlaylist(playlist.id) }
                                .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)
                                .testTag("audio_playlist_${playlist.id}"),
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
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        color = TextPrimary,
                                        fontSize = 14.5.sp,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = if (playlist.audioIds.size == 1) "1 track" else "${playlist.audioIds.size} tracks",
                                    style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                                )
                            }
                            if (index > 0) {
                                IconButton(
                                    onClick = { onMovePlaylist(displayedIds, index, index - 1) },
                                    modifier = Modifier.testTag("audlib_pl_up_${playlist.id}"),
                                ) {
                                    Icon(
                                        Icons.Rounded.ArrowUpward,
                                        contentDescription = "Move playlist up",
                                        tint = TextSecondary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            if (index < playlists.lastIndex) {
                                IconButton(
                                    onClick = { onMovePlaylist(displayedIds, index, index + 1) },
                                    modifier = Modifier.testTag("audlib_pl_down_${playlist.id}"),
                                ) {
                                    Icon(
                                        Icons.Rounded.ArrowDownward,
                                        contentDescription = "Move playlist down",
                                        tint = TextSecondary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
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
                                        text = { Text("Add Tracks", color = TextPrimary) },
                                        leadingIcon = { Icon(Icons.Rounded.Add, contentDescription = null, tint = PlayFiBlue) },
                                        onClick = {
                                            plMenu = false
                                            onOpenAddTracksDialog(playlist)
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
fun AudioGroupTabContent(
    groups: List<AudioGroupSummary>,
    selectedGroup: String?,
    tracksInSelectedGroup: List<MediaItem>,
    fallbackIcon: ImageVector,
    emptyTitle: String,
    emptySubtitle: String,
    showStorageLabel: Boolean,
    tagPrefix: String,
    onSelectGroup: (String?) -> Unit,
    onPlayAudio: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit,
    onRequestDelete: (MediaItem) -> Unit = {},
    onPlayAudioInQueue: (MediaItem, List<String>) -> Unit = { item, _ -> onPlayAudio(item) },
) {
    if (selectedGroup != null) {
        Column(modifier = Modifier.fillMaxSize()) {
            InlineBreadcrumbBar(
                title = selectedGroup,
                subtitle = if (tracksInSelectedGroup.size == 1) "1 track" else "${tracksInSelectedGroup.size} tracks",
                onBack = { onSelectGroup(null) },
            )
            if (tracksInSelectedGroup.isEmpty()) {
                AudioLibraryEmptyState(
                    icon = fallbackIcon,
                    title = "No tracks found",
                    subtitle = "No audio tracks available in $selectedGroup.",
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    itemsIndexed(
                        items = tracksInSelectedGroup,
                        key = { _, item -> "${tagPrefix}_trk_${item.id}" },
                    ) { idx, track ->
                        val groupQueueIds = remember(tracksInSelectedGroup) { tracksInSelectedGroup.map { it.id } }
                        AudioLibraryTrackRow(
                            item = track,
                            onPlay = { onPlayAudioInQueue(it, groupQueueIds) },
                            onToggleFavorite = onToggleFavorite,
                            onShowDetails = onShowDetails,
                            onShare = onShare,
                            onAddToPlaylist = onAddToPlaylist,
                            onRequestDelete = onRequestDelete,
                        )
                        if (idx < tracksInSelectedGroup.lastIndex) {
                            SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }
        }
    } else if (groups.isEmpty()) {
        AudioLibraryEmptyState(
            icon = fallbackIcon,
            title = emptyTitle,
            subtitle = emptySubtitle,
        )
    } else {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            itemsIndexed(
                items = groups,
                key = { _, g -> "${tagPrefix}_grp_${g.storageType}_${g.name}" },
            ) { idx, group ->
                AudioGroupRow(
                    group = group,
                    fallbackIcon = fallbackIcon,
                    showStorageLabel = showStorageLabel,
                    tagPrefix = tagPrefix,
                    onClick = { onSelectGroup(group.name) },
                )
                if (idx < groups.lastIndex) {
                    SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
        }
    }
}

@Composable
fun AudioStorageTabContent(
    storageType: StorageVolumeType,
    folders: List<AudioGroupSummary>,
    selectedFolder: String?,
    tracks: List<MediaItem>,
    headerStatus: String,
    actionLabel: String,
    onActionClick: () -> Unit,
    onSelectFolder: (String?) -> Unit,
    onPlayAudio: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit,
    onRequestDelete: (MediaItem) -> Unit = {},
    onPlayAudioInQueue: (MediaItem, List<String>) -> Unit = { item, _ -> onPlayAudio(item) },
) {
    Column(modifier = Modifier.fillMaxSize()) {
        if (selectedFolder != null) {
            InlineBreadcrumbBar(
                title = "${storageType.label} / $selectedFolder",
                subtitle = if (tracks.size == 1) "1 track" else "${tracks.size} tracks",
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
                    modifier = Modifier.testTag("audlib_storage_action_${storageType.name.lowercase()}"),
                ) {
                    Text(actionLabel, color = PlayFiBlue, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            SubtleHairlineDivider()
        }

        if (folders.isEmpty() && tracks.isEmpty()) {
            AudioLibraryEmptyState(
                icon = if (storageType == StorageVolumeType.INTERNAL) {
                    Icons.Outlined.LibraryMusic
                } else {
                    Icons.Outlined.SdStorage
                },
                title = if (storageType == StorageVolumeType.INTERNAL) {
                    "No internal audio files found"
                } else {
                    "No external audio connected"
                },
                subtitle = if (storageType == StorageVolumeType.INTERNAL) {
                    "Tap \"$actionLabel\" to add audio files from your device."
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
                        key = { _, f -> "aud_st_fld_${storageType}_${f.name}" },
                    ) { idx, folder ->
                        AudioGroupRow(
                            group = folder,
                            fallbackIcon = Icons.Outlined.Folder,
                            showStorageLabel = true,
                            tagPrefix = "audlib_st_folder_${storageType.name.lowercase()}",
                            onClick = { onSelectFolder(folder.name) },
                        )
                        if (idx < folders.lastIndex || tracks.isNotEmpty()) {
                            SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
                itemsIndexed(
                    items = tracks,
                    key = { _, t -> "aud_st_trk_${storageType}_${t.id}" },
                ) { idx, track ->
                    val storageQueueIds = remember(tracks) { tracks.map { it.id } }
                    AudioLibraryTrackRow(
                        item = track,
                        onPlay = { onPlayAudioInQueue(it, storageQueueIds) },
                        onToggleFavorite = onToggleFavorite,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = onAddToPlaylist,
                        onRequestDelete = onRequestDelete,
                    )
                    if (idx < tracks.lastIndex) {
                        SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        }
    }
}

@Composable
fun CreateAudioPlaylistDialog(
    onCreate: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = { Text("Create Audio Playlist", style = MaterialTheme.typography.titleMedium) },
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
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("create_audio_playlist_name_input"),
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) }
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.trim().isNotEmpty()) onCreate(name.trim()) },
                enabled = name.trim().isNotEmpty(),
                modifier = Modifier.testTag("create_audio_playlist_confirm_button"),
            ) {
                Text("Create", color = PlayFiBlue, fontWeight = FontWeight.SemiBold)
            }
        },
    )
}

@Composable
fun RenameAudioPlaylistDialog(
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
fun DeleteAudioPlaylistDialog(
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
                text = "Delete \"$playlistName\"? The audio files themselves will not be removed.",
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
fun AddTracksToAudioPlaylistDialog(
    playlist: AudioPlaylist,
    allAudios: List<MediaItem>,
    onToggleTrack: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = { Text("Manage \"${playlist.name}\"", style = MaterialTheme.typography.titleMedium) },
        text = {
            if (allAudios.isEmpty()) {
                Text("No audio tracks available.", style = MaterialTheme.typography.bodyMedium)
            } else {
                LazyColumn(modifier = Modifier.height(260.dp)) {
                    itemsIndexed(items = allAudios, key = { _, a -> "aud_pick_${a.id}" }) { _, track ->
                        val included = track.id in playlist.audioIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleTrack(track.id) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = included,
                                onCheckedChange = { onToggleTrack(track.id) },
                                colors = CheckboxDefaults.colors(
                                    checkedColor = PlayFiBlue,
                                    uncheckedColor = TextSecondary,
                                    checkmarkColor = TextPrimary,
                                ),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = track.title,
                                    color = if (included) PlayFiBlue else TextPrimary,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${track.artistOrChannel} • ${track.duration}",
                                    color = TextSecondary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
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
