package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.ui.components.DurationBadge
import com.example.ui.components.MediaItemOverflowButton
import com.example.ui.components.MediaThumbnailImage
import com.example.ui.components.SectionHeaderRow
import com.example.ui.components.SubtleHairlineDivider
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.FavoriteBadgeSurface
import com.example.ui.theme.FavoriteHeartRed
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

/**
 * PlayFi Home Screen implementing the exact required layout:
 * - Recent Videos: 1 large landscape featured video + related video rows with left thumbnail & overflow menu
 * - Recent Audios: vertical list with SQUARE thumbnails on left + all 5 metadata fields + overflow menu
 * - Favorites: horizontal collection of square thumbnails with heart indicators
 * - Subtle, thin, low-visibility hairline dividers between items and sections
 */
@Composable
fun HomeScreen(
    videos: List<MediaItem>,
    audios: List<MediaItem>,
    favorites: List<MediaItem>,
    hasMediaPermission: Boolean = true,
    isScanningDeviceMedia: Boolean = false,
    onRequestMediaPermission: () -> Unit = {},
    onRefreshDeviceMedia: () -> Unit = {},
    onOpenFolder: (folderName: String, hasVideos: Boolean) -> Unit = { _, _ -> },
    onMediaClick: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onAddToQueue: (MediaItem) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
    onSeeAllVideos: () -> Unit,
    onSeeAllAudios: () -> Unit,
    onSeeAllFavorites: () -> Unit,
    onPlayAudioInQueue: (MediaItem, List<String>) -> Unit = { item, _ -> onMediaClick(item) },
    modifier: Modifier = Modifier,
) {
    val featuredVideo = videos.firstOrNull()
    val relatedVideos = videos.drop(1).take(2)
    val recentAudios = audios.take(4)
    val folders = remember(videos, audios) {
        (videos + audios)
            .groupBy { it.folder.ifBlank { "Media" } }
            .map { (name, items) ->
                HomeFolderSummary(
                    name = name,
                    videoCount = items.count { it.type == MediaType.VIDEO },
                    audioCount = items.count { it.type == MediaType.AUDIO },
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    if (!hasMediaPermission && videos.isEmpty() && audios.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp)
                .testTag("home_permission_state"),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = CharcoalSurfaceVariant,
                    modifier = Modifier.size(64.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Outlined.FolderOpen,
                            contentDescription = null,
                            tint = PlayFiBlue,
                            modifier = Modifier.size(32.dp),
                        )
                    }
                }
                Text(
                    text = "Allow Storage Access",
                    style = MaterialTheme.typography.titleLarge.copy(color = TextPrimary),
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "PlayFi automatically finds your offline audio files, videos, and folders from this device.",
                    style = MaterialTheme.typography.bodyMedium.copy(color = TextSecondary),
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = onRequestMediaPermission,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(containerColor = PlayFiBlue),
                    modifier = Modifier.testTag("allow_storage_permission_button"),
                ) {
                    Text(
                        text = "Allow Access",
                        color = TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        return
    }

    if (isScanningDeviceMedia && videos.isEmpty() && audios.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .testTag("home_scanning_state"),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(color = PlayFiBlue, strokeWidth = 2.5.dp)
                Text(
                    text = "Scanning device audios, videos & folders…",
                    style = MaterialTheme.typography.bodyMedium.copy(color = TextSecondary),
                )
            }
        }
        return
    }

    if (videos.isEmpty() && audios.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp)
                .testTag("home_empty_state"),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.FolderOpen,
                    contentDescription = null,
                    tint = TextSecondary,
                    modifier = Modifier.size(44.dp),
                )
                Text(
                    text = "No Offline Media Found",
                    style = MaterialTheme.typography.titleLarge.copy(color = TextPrimary),
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "Add audio or video files to your device and tap Refresh to show them here automatically.",
                    style = MaterialTheme.typography.bodyMedium.copy(color = TextSecondary),
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(
                    onClick = onRefreshDeviceMedia,
                    shape = RoundedCornerShape(50),
                    border = BorderStroke(1.dp, PlayFiBlue),
                    modifier = Modifier.testTag("home_refresh_media_button"),
                ) {
                    Text("Refresh", color = PlayFiBlue, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        return
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("home_screen_list"),
        contentPadding = PaddingValues(bottom = 20.dp),
    ) {
        // Section 1: Recent Videos
        if (videos.isNotEmpty()) {
            item(key = "header_recent_videos") {
                Spacer(modifier = Modifier.height(6.dp))
                SectionHeaderRow(
                    title = stringResource(R.string.section_recent_videos),
                    onSeeAllClick = onSeeAllVideos,
                    seeAllTestTag = "see_all_videos_button",
                )
                Spacer(modifier = Modifier.height(4.dp))
            }

            if (featuredVideo != null) {
                item(key = "featured_${featuredVideo.id}") {
                    FeaturedVideoCard(
                        item = featuredVideo,
                        onClick = { onMediaClick(featuredVideo) },
                        onPlay = onMediaClick,
                        onToggleFavorite = onToggleFavorite,
                        onAddToQueue = onAddToQueue,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                        onAddToPlaylist = onAddToPlaylist,
                        onRequestDelete = onRequestDelete,
                    )
                    if (relatedVideos.isNotEmpty()) {
                        SubtleHairlineDivider(
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
            }

            itemsIndexed(
                items = relatedVideos,
                key = { _, item -> "related_${item.id}" },
            ) { index, video ->
                RelatedVideoRow(
                    item = video,
                    onClick = { onMediaClick(video) },
                    onPlay = onMediaClick,
                    onToggleFavorite = onToggleFavorite,
                    onAddToQueue = onAddToQueue,
                    onShowDetails = onShowDetails,
                    onShare = onShare,
                    onAddToPlaylist = onAddToPlaylist,
                    onRequestDelete = onRequestDelete,
                )
                if (index < relatedVideos.lastIndex) {
                    SubtleHairlineDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }

            item(key = "divider_after_videos") {
                Spacer(modifier = Modifier.height(4.dp))
                SubtleHairlineDivider()
                Spacer(modifier = Modifier.height(6.dp))
            }
        }

        // Section 2: Recent Audios
        if (audios.isNotEmpty()) {
            item(key = "header_recent_audios") {
                SectionHeaderRow(
                    title = stringResource(R.string.section_recent_audios),
                    onSeeAllClick = onSeeAllAudios,
                    seeAllTestTag = "see_all_audios_button",
                )
            }

            itemsIndexed(
                items = recentAudios,
                key = { _, item -> "audio_${item.id}" },
            ) { index, audio ->
                val homeAudioQueueIds = remember(audios) { audios.map { it.id } }
                AudioListRow(
                    item = audio,
                    onClick = { onPlayAudioInQueue(audio, homeAudioQueueIds) },
                    onPlay = { onPlayAudioInQueue(it, homeAudioQueueIds) },
                    onToggleFavorite = onToggleFavorite,
                    onAddToQueue = onAddToQueue,
                    onShowDetails = onShowDetails,
                    onShare = onShare,
                    onAddToPlaylist = onAddToPlaylist,
                    onRequestDelete = onRequestDelete,
                )
                if (index < recentAudios.lastIndex) {
                    SubtleHairlineDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }

            item(key = "divider_after_audios") {
                Spacer(modifier = Modifier.height(4.dp))
                SubtleHairlineDivider()
                Spacer(modifier = Modifier.height(6.dp))
            }
        }

        // Section 3: Device Folders (auto-discovered from real files)
        if (folders.isNotEmpty()) {
            item(key = "header_folders") {
                SectionHeaderRow(
                    title = "Folders",
                    leadingIcon = Icons.Outlined.Folder,
                    onSeeAllClick = if (videos.isNotEmpty()) onSeeAllVideos else onSeeAllAudios,
                    seeAllTestTag = "see_all_folders_button",
                )
                Spacer(modifier = Modifier.height(4.dp))
            }

            itemsIndexed(
                items = folders.take(8),
                key = { _, folder -> "home_folder_${folder.name}" },
            ) { index, folder ->
                val countLabel = buildList {
                    if (folder.videoCount > 0) {
                        add(if (folder.videoCount == 1) "1 video" else "${folder.videoCount} videos")
                    }
                    if (folder.audioCount > 0) {
                        add(if (folder.audioCount == 1) "1 audio" else "${folder.audioCount} audios")
                    }
                }.joinToString(" • ")

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenFolder(folder.name, folder.videoCount > 0) }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .testTag("home_folder_row_${folder.name}"),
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
                                contentDescription = folder.name,
                                tint = PlayFiBlue,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = folder.name,
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = TextPrimary,
                                fontSize = 14.5.sp,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = countLabel,
                            style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = TextSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
                if (index < folders.take(8).lastIndex) {
                    SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                }
            }

            item(key = "divider_after_folders") {
                Spacer(modifier = Modifier.height(4.dp))
                SubtleHairlineDivider()
                Spacer(modifier = Modifier.height(6.dp))
            }
        }

        // Section 4: Favorites (Horizontal collection of square thumbnails with heart indicators)
        item(key = "header_favorites") {
            SectionHeaderRow(
                title = stringResource(R.string.section_favorites),
                leadingIcon = Icons.Outlined.FavoriteBorder,
                onSeeAllClick = onSeeAllFavorites,
                seeAllTestTag = "see_all_favorites_button",
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        item(key = "favorites_row") {
            if (favorites.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Tap the menu on any video or audio to save Favorites.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("favorites_horizontal_list"),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(items = favorites, key = { it.id }) { item ->
                        FavoriteSquareTile(
                            item = item,
                            onClick = { onMediaClick(item) },
                            onToggleFavorite = { onToggleFavorite(item.id) },
                            onAddToPlaylist = onAddToPlaylist,
                            onRequestDelete = onRequestDelete,
                        )
                    }
                }
            }
        }
    }
}

private data class HomeFolderSummary(
    val name: String,
    val videoCount: Int,
    val audioCount: Int,
)

@Composable
private fun FeaturedVideoCard(
    item: MediaItem,
    onClick: () -> Unit,
    onPlay: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onAddToQueue: (MediaItem) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 4.dp, bottom = 10.dp)
            .testTag("featured_video_card"),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = 12.dp)
                .aspectRatio(16f / 8.8f)
                .clip(RoundedCornerShape(12.dp)),
        ) {
            MediaThumbnailImage(
                item = item,
                contentDescription = "${stringResource(R.string.cd_video_thumbnail)}: ${item.title}",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                widthPx = 720,
                heightPx = 420,
            )
            DurationBadge(
                duration = item.duration,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(10.dp),
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.5.sp,
                        color = TextPrimary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                // All 4 remaining required metadata fields: Date • File size • Format • Duration
                Text(
                    text = item.formattedMetadataLine(),
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = TextSecondary,
                        fontSize = 12.sp,
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            MediaItemOverflowButton(
                item = item,
                onPlay = onPlay,
                onToggleFavorite = onToggleFavorite,
                onAddToQueue = onAddToQueue,
                onShowDetails = onShowDetails,
                onShare = onShare,
                onAddToPlaylist = onAddToPlaylist,
                onRequestDelete = onRequestDelete,
            )
        }
    }
}

@Composable
fun RelatedVideoRow(
    item: MediaItem,
    onClick: () -> Unit,
    onPlay: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onAddToQueue: (MediaItem) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)
            .testTag("video_row_${item.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(118.dp)
                .height(66.dp)
                .clip(RoundedCornerShape(8.dp)),
        ) {
            MediaThumbnailImage(
                item = item,
                contentDescription = "${stringResource(R.string.cd_video_thumbnail)}: ${item.title}",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
            DurationBadge(
                duration = item.duration,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp),
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleMedium.copy(color = TextPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = item.formattedMetadataLine(),
                style = MaterialTheme.typography.bodySmall.copy(
                    color = TextSecondary,
                    lineHeight = 16.sp,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        MediaItemOverflowButton(
            item = item,
            onPlay = onPlay,
            onToggleFavorite = onToggleFavorite,
            onAddToQueue = onAddToQueue,
            onShowDetails = onShowDetails,
            onShare = onShare,
            onAddToPlaylist = onAddToPlaylist,
            onRequestDelete = onRequestDelete,
        )
    }
}

/**
 * Vertical Audio row with SQUARE thumbnail on left, title + complete 5-field metadata on right, and overflow menu.
 */
@Composable
fun AudioListRow(
    item: MediaItem,
    onClick: () -> Unit,
    onPlay: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onAddToQueue: (MediaItem) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
    isActive: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)
            .testTag("audio_row_${item.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Square thumbnail strictly matching prompt specification
        MediaThumbnailImage(
            item = item,
            contentDescription = "${stringResource(R.string.cd_audio_thumbnail)}: ${item.title}",
            modifier = Modifier
                .size(58.dp)
                .clip(RoundedCornerShape(8.dp)),
            contentScale = ContentScale.Crop,
        )

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleMedium.copy(
                    color = if (isActive) MaterialTheme.colorScheme.primary else TextPrimary,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = item.formattedMetadataLine(),
                style = MaterialTheme.typography.bodySmall.copy(
                    color = TextSecondary,
                    lineHeight = 16.sp,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        MediaItemOverflowButton(
            item = item,
            onPlay = onPlay,
            onToggleFavorite = onToggleFavorite,
            onAddToQueue = onAddToQueue,
            onShowDetails = onShowDetails,
            onShare = onShare,
            onAddToPlaylist = onAddToPlaylist,
            onRequestDelete = onRequestDelete,
        )
    }
}

@Composable
private fun FavoriteSquareTile(
    item: MediaItem,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit,
    onRequestDelete: (MediaItem) -> Unit,
) {
    Box(
        modifier = Modifier
            .size(92.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .testTag("favorite_tile_${item.id}"),
    ) {
        MediaThumbnailImage(
            item = item,
            contentDescription = "${stringResource(R.string.cd_favorite_thumbnail)}: ${item.title}",
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )
        // Heart indicator pill in top-right corner with 48dp accessible tap target
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .minimumInteractiveComponentSize()
                .clickable(onClick = onToggleFavorite)
                .padding(6.dp),
            contentAlignment = Alignment.TopEnd,
        ) {
            Surface(
                modifier = Modifier.size(22.dp),
                shape = CircleShape,
                color = FavoriteBadgeSurface,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Favorite,
                        contentDescription = stringResource(R.string.action_unfavorite),
                        tint = FavoriteHeartRed,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
        // Subtle universal three-dot overflow trigger centered in bottom-right corner
        com.example.ui.components.UniversalMediaOverflowButton(
            item = item,
            onToggleFavorite = { onToggleFavorite() },
            onAddToPlaylist = onAddToPlaylist,
            onRequestDelete = onRequestDelete,
            iconSize = 15.dp,
            badgeColor = FavoriteBadgeSurface,
            modifier = Modifier.align(Alignment.BottomEnd),
        )
    }
}
