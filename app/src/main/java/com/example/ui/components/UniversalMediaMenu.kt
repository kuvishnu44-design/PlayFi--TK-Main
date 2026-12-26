package com.example.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.model.AudioPlaylist
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.VideoPlaylist
import com.example.ui.theme.CharcoalBackground
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.FavoriteHeartRed
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.SubtleDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

/**
 * Universal three-dot (⋮) overflow menu for EVERY audio and video item across PlayFi.
 * Contains these exact 8 entries in this exact order (no duplicates):
 *  1. Title – complete media title
 *  2. Duration – total playback duration
 *  3. Size – actual file size
 *  4. Format – actual file format and extension
 *  5. Bitrate – actual audio/video bitrate when available
 *  6. Add to Favorite / Remove from Favorite
 *  7. Add to Playlist
 *  8. Delete (opens confirmation dialog before deleting)
 */
@Composable
fun UniversalMediaOverflowButton(
    item: MediaItem,
    onToggleFavorite: (String) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit,
    onRequestDelete: (MediaItem) -> Unit,
    modifier: Modifier = Modifier,
    iconTint: Color = TextPrimary,
    iconSize: Dp = 20.dp,
    badgeColor: Color? = null,
    testTagPrefix: String = "overflow",
) {
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier) {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier.testTag("${testTagPrefix}_${item.id}"),
        ) {
            if (badgeColor != null) {
                androidx.compose.material3.Surface(
                    shape = androidx.compose.foundation.shape.CircleShape,
                    color = badgeColor,
                    modifier = Modifier.size(iconSize + 9.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = stringResource(R.string.action_more_options),
                            tint = iconTint,
                            modifier = Modifier.size(iconSize),
                        )
                    }
                }
            } else {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = stringResource(R.string.action_more_options),
                    tint = iconTint,
                    modifier = Modifier.size(iconSize),
                )
            }
        }

        UniversalMediaDropdownMenu(
            expanded = expanded,
            onDismiss = { expanded = false },
            item = item,
            onToggleFavorite = onToggleFavorite,
            onAddToPlaylist = onAddToPlaylist,
            onRequestDelete = onRequestDelete,
        )
    }
}

@Composable
fun UniversalMediaDropdownMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    item: MediaItem,
    onToggleFavorite: (String) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit,
    onRequestDelete: (MediaItem) -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurfaceVariant,
        modifier = Modifier
            .widthIn(min = 248.dp, max = 304.dp)
            .testTag("universal_menu_${item.id}"),
    ) {
        // 1. Title – complete media title
        MenuMetadataRow(
            label = "Title",
            value = item.title,
            maxValueLines = 3,
            testTag = "menu_meta_title_${item.id}",
        )
        // 2. Duration
        MenuMetadataRow(
            label = "Duration",
            value = item.formattedDuration(),
            testTag = "menu_meta_duration_${item.id}",
        )
        // 3. Size
        MenuMetadataRow(
            label = "Size",
            value = item.formattedSize(),
            testTag = "menu_meta_size_${item.id}",
        )
        // 4. Format (with extension)
        MenuMetadataRow(
            label = "Format",
            value = item.formattedFormatWithExtension(),
            testTag = "menu_meta_format_${item.id}",
        )
        // 5. Bitrate
        MenuMetadataRow(
            label = "Bitrate",
            value = item.formattedBitrate(),
            testTag = "menu_meta_bitrate_${item.id}",
        )

        SubtleHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))

        // 6. Add to Favorite / Remove from Favorite
        DropdownMenuItem(
            text = {
                Text(
                    text = if (item.isFavorite) "Remove from Favorite" else "Add to Favorite",
                    color = TextPrimary,
                    fontSize = 13.5.sp,
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = if (item.isFavorite) Icons.Rounded.Favorite else Icons.Outlined.FavoriteBorder,
                    contentDescription = null,
                    tint = if (item.isFavorite) FavoriteHeartRed else TextSecondary,
                    modifier = Modifier.size(19.dp),
                )
            },
            onClick = {
                onDismiss()
                onToggleFavorite(item.id)
            },
            modifier = Modifier.testTag("menu_action_favorite_${item.id}"),
        )

        // 7. Add to Playlist
        DropdownMenuItem(
            text = {
                Text(
                    text = "Add to Playlist",
                    color = TextPrimary,
                    fontSize = 13.5.sp,
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.PlaylistAdd,
                    contentDescription = null,
                    tint = PlayFiBlue,
                    modifier = Modifier.size(20.dp),
                )
            },
            onClick = {
                onDismiss()
                onAddToPlaylist(item)
            },
            modifier = Modifier.testTag("menu_action_playlist_${item.id}"),
        )

        // 8. Delete
        DropdownMenuItem(
            text = {
                Text(
                    text = "Delete",
                    color = FavoriteHeartRed,
                    fontSize = 13.5.sp,
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Outlined.Delete,
                    contentDescription = null,
                    tint = FavoriteHeartRed,
                    modifier = Modifier.size(19.dp),
                )
            },
            onClick = {
                onDismiss()
                onRequestDelete(item)
            },
            modifier = Modifier.testTag("menu_action_delete_${item.id}"),
        )
    }
}

@Composable
private fun MenuMetadataRow(
    label: String,
    value: String,
    maxValueLines: Int = 2,
    testTag: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                color = TextSecondary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            modifier = Modifier.padding(end = 10.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall.copy(
                color = TextPrimary,
                fontSize = 11.5.sp,
                fontWeight = if (label == "Title") FontWeight.SemiBold else FontWeight.Normal,
                lineHeight = 15.sp,
            ),
            textAlign = TextAlign.End,
            maxLines = maxValueLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * Global confirmation dialog before deleting an audio or video file.
 */
@Composable
fun UniversalDeleteMediaDialog(
    item: MediaItem,
    onConfirmDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val fileLabel = if (item.type == MediaType.VIDEO) "video" else "audio"
    val bodyText = if (item.storageUri != null) {
        "Permanently delete \"${item.title}\" (${item.formattedSize()})? This will attempt to remove the actual $fileLabel file from storage and remove it from PlayFi playlists and favorites."
    } else {
        "Delete \"${item.title}\" from your PlayFi library, playlists, and favorites?"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = {
            Text(
                text = "Delete ${if (item.type == MediaType.VIDEO) "Video" else "Audio"}?",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Text(
                text = bodyText,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("delete_media_cancel_button"),
            ) {
                Text("Cancel", color = TextSecondary)
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirmDelete,
                modifier = Modifier.testTag("delete_media_confirm_button"),
            ) {
                Text("Delete", color = FavoriteHeartRed, fontWeight = FontWeight.SemiBold)
            }
        },
    )
}

/**
 * Global Add-to-Playlist chooser supporting both Audio and Video items
 * with existing playlist selection and inline creation of a new playlist.
 */
@Composable
fun UniversalAddToPlaylistDialog(
    item: MediaItem,
    audioPlaylists: List<AudioPlaylist>,
    videoPlaylists: List<VideoPlaylist>,
    onToggleAudioPlaylist: (playlistId: String, audioId: String) -> Unit,
    onCreateAudioPlaylistAndAdd: (name: String, audioId: String) -> Unit,
    onToggleVideoPlaylist: (playlistId: String, videoId: String) -> Unit,
    onCreateVideoPlaylistAndAdd: (name: String, videoId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var newName by remember { mutableStateOf("") }
    val isVideo = item.type == MediaType.VIDEO

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = {
            Text(
                text = if (isVideo) "Add to Video Playlist" else "Add to Audio Playlist",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))

                if (isVideo) {
                    if (videoPlaylists.isEmpty()) {
                        Text(
                            text = "No video playlists yet. Create one below.",
                            style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                        )
                    } else {
                        videoPlaylists.forEach { pl ->
                            val included = item.id in pl.videoIds
                            PlaylistChooserRow(
                                name = pl.name,
                                countLabel = if (pl.videoIds.size == 1) "1 video" else "${pl.videoIds.size} videos",
                                included = included,
                                onClick = { onToggleVideoPlaylist(pl.id, item.id) },
                            )
                        }
                    }
                } else {
                    if (audioPlaylists.isEmpty()) {
                        Text(
                            text = "No audio playlists yet. Create one below.",
                            style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                        )
                    } else {
                        audioPlaylists.forEach { pl ->
                            val included = item.id in pl.audioIds
                            PlaylistChooserRow(
                                name = pl.name,
                                countLabel = if (pl.audioIds.size == 1) "1 track" else "${pl.audioIds.size} tracks",
                                included = included,
                                onClick = { onToggleAudioPlaylist(pl.id, item.id) },
                            )
                        }
                    }
                }

                SubtleHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))

                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    placeholder = { Text("New playlist name…", color = TextSecondary, fontSize = 13.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = CharcoalBackground,
                        unfocusedContainerColor = CharcoalBackground,
                        focusedBorderColor = PlayFiBlue,
                        unfocusedBorderColor = SubtleDivider,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        cursorColor = PlayFiBlue,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("universal_playlist_name_input"),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = TextSecondary)
            }
        },
        confirmButton = {
            val trimmed = newName.trim()
            TextButton(
                onClick = {
                    if (trimmed.isNotEmpty()) {
                        if (isVideo) {
                            onCreateVideoPlaylistAndAdd(trimmed, item.id)
                        } else {
                            onCreateAudioPlaylistAndAdd(trimmed, item.id)
                        }
                        onDismiss()
                    } else {
                        onDismiss()
                    }
                },
                modifier = Modifier.testTag("universal_playlist_confirm_button"),
            ) {
                Text(
                    text = if (trimmed.isNotEmpty()) "Create & Add" else "Done",
                    color = PlayFiBlue,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
    )
}

@Composable
private fun PlaylistChooserRow(
    name: String,
    countLabel: String,
    included: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                color = if (included) PlayFiBlue else TextPrimary,
                fontSize = 13.5.sp,
                fontWeight = if (included) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = countLabel,
                color = TextSecondary,
                fontSize = 11.sp,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        if (included) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "Added",
                tint = PlayFiBlue,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
