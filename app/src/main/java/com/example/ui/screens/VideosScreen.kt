package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.rounded.Sort
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.model.MediaItem
import com.example.model.SortOption
import com.example.ui.components.SubtleHairlineDivider
import com.example.ui.theme.CharcoalBackground
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.SubtleDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun VideosScreen(
    videos: List<MediaItem>,
    selectedFormat: String,
    sortOption: SortOption,
    onSelectFormat: (String) -> Unit,
    onOpenSort: () -> Unit,
    onOpenVideoLibrary: () -> Unit,
    onVideoClick: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onAddToQueue: (MediaItem) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val formats = listOf("All", "4K", "MP4", "MKV")
    val filtered = videos.filter { video ->
        when (selectedFormat) {
            "All" -> true
            "4K" -> video.resolution == "4K"
            else -> video.format.equals(selectedFormat, ignoreCase = true)
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("videos_screen"),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        item(key = "videos_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Videos (${filtered.size})",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = onOpenVideoLibrary,
                    shape = RoundedCornerShape(50),
                    border = BorderStroke(1.dp, PlayFiBlue),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.testTag("open_video_library_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.VideoLibrary,
                        contentDescription = null,
                        tint = PlayFiBlue,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.size(5.dp))
                    Text(
                        text = "Video Library",
                        color = PlayFiBlue,
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                IconButton(
                    onClick = onOpenSort,
                    modifier = Modifier.testTag("videos_sort_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Sort,
                        contentDescription = "Sort videos",
                        tint = TextPrimary,
                        modifier = Modifier.size(21.dp),
                    )
                }
            }

            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(formats) { format ->
                    val isSelected = format == selectedFormat
                    FilterChip(
                        selected = isSelected,
                        onClick = { onSelectFormat(format) },
                        label = {
                            Text(
                                text = format,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            )
                        },
                        shape = RoundedCornerShape(50),
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = CharcoalSurface,
                            labelColor = TextSecondary,
                            selectedContainerColor = CharcoalSurface,
                            selectedLabelColor = PlayFiBlue,
                        ),
                        border = BorderStroke(
                            width = 1.dp,
                            color = if (isSelected) PlayFiBlue else SubtleDivider,
                        ),
                        modifier = Modifier.testTag("video_filter_$format"),
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            SubtleHairlineDivider()
        }

        itemsIndexed(
            items = filtered,
            key = { _, item -> "all_vid_${item.id}" },
        ) { index, video ->
            RelatedVideoRow(
                item = video,
                onClick = { onVideoClick(video) },
                onPlay = onVideoClick,
                onToggleFavorite = onToggleFavorite,
                onAddToQueue = onAddToQueue,
                onShowDetails = onShowDetails,
                onShare = onShare,
                onAddToPlaylist = onAddToPlaylist,
                onRequestDelete = onRequestDelete,
            )
            if (index < filtered.lastIndex) {
                SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
            }
        }
    }
}
