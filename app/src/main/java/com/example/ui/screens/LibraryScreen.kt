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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.model.LibraryFilter
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.ui.components.SubtleHairlineDivider
import com.example.ui.theme.CharcoalBackground
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.SubtleDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun LibraryScreen(
    allItems: List<MediaItem>,
    selectedFilter: LibraryFilter,
    onSelectFilter: (LibraryFilter) -> Unit,
    onMediaClick: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onAddToQueue: (MediaItem) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val displayed = when (selectedFilter) {
        LibraryFilter.ALL -> allItems
        LibraryFilter.VIDEOS -> allItems.filter { it.type == MediaType.VIDEO }
        LibraryFilter.AUDIOS -> allItems.filter { it.type == MediaType.AUDIO }
        LibraryFilter.FAVORITES -> allItems.filter { it.isFavorite }
        LibraryFilter.FOLDERS -> emptyList()
    }

    val folders = allItems.groupBy { it.folder }.entries.toList()

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("library_screen"),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        item(key = "library_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Library",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${allItems.size} items",
                    style = MaterialTheme.typography.labelMedium.copy(color = TextSecondary),
                )
            }

            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(LibraryFilter.entries) { filter ->
                    val isSelected = filter == selectedFilter
                    FilterChip(
                        selected = isSelected,
                        onClick = { onSelectFilter(filter) },
                        label = {
                            Text(
                                text = filter.label,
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
                        modifier = Modifier.testTag("library_filter_${filter.name.lowercase()}"),
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            SubtleHairlineDivider()
        }

        if (selectedFilter == LibraryFilter.FOLDERS) {
            itemsIndexed(
                items = folders,
                key = { _, entry -> "folder_${entry.key}" },
            ) { index, (folderName, itemsInFolder) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            val hasOnlyVideos = itemsInFolder.all { it.type == MediaType.VIDEO }
                            val hasOnlyAudios = itemsInFolder.all { it.type == MediaType.AUDIO }
                            onSelectFilter(
                                when {
                                    hasOnlyVideos -> LibraryFilter.VIDEOS
                                    hasOnlyAudios -> LibraryFilter.AUDIOS
                                    else -> LibraryFilter.ALL
                                }
                            )
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = CharcoalSurfaceVariant,
                        modifier = Modifier.size(48.dp),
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
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = folderName,
                            style = MaterialTheme.typography.titleMedium.copy(color = TextPrimary),
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        val totalMb = itemsInFolder.sumOf { it.sizeBytesMb.toDouble() }
                        Text(
                            text = "${itemsInFolder.size} items • ${"%.1f".format(totalMb)} MB",
                            style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = TextSecondary,
                    )
                }
                if (index < folders.lastIndex) {
                    SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
        } else if (displayed.isEmpty()) {
            item(key = "library_empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "No items in ${selectedFilter.label} yet.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        } else {
            itemsIndexed(
                items = displayed,
                key = { _, item -> "lib_${item.id}" },
            ) { index, item ->
                if (item.type == MediaType.VIDEO) {
                    RelatedVideoRow(
                        item = item,
                        onClick = { onMediaClick(item) },
                        onPlay = onMediaClick,
                        onToggleFavorite = onToggleFavorite,
                        onAddToQueue = onAddToQueue,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                    )
                } else {
                    AudioListRow(
                        item = item,
                        onClick = { onMediaClick(item) },
                        onPlay = onMediaClick,
                        onToggleFavorite = onToggleFavorite,
                        onAddToQueue = onAddToQueue,
                        onShowDetails = onShowDetails,
                        onShare = onShare,
                    )
                }
                if (index < displayed.lastIndex) {
                    SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
        }
    }
}
