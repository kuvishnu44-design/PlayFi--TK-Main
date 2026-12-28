package com.example.ui.components

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.model.AudioFxState
import com.example.model.CastDevice
import com.example.model.EqPreset
import com.example.model.MediaItem
import com.example.model.MediaType
import com.example.model.SortOption
import com.example.model.formatDurationSeconds
import com.example.ui.screens.AudioListRow
import com.example.ui.screens.RelatedVideoRow
import com.example.ui.screens.playFiCobaltBackdrop
import com.example.ui.theme.CharcoalBackground
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.FavoriteHeartRed
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.SubtleDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.util.PlayFiAppInfo

@Composable
fun SearchOverlay(
    query: String,
    results: List<MediaItem>,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit,
    onMediaClick: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onAddToQueue: (MediaItem) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
) {
    BackHandler { onClose() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .playFiCobaltBackdrop()
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .testTag("search_overlay"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onClose,
                modifier = Modifier.testTag("search_back_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                    tint = TextPrimary,
                )
            }
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = {
                    Text(
                        text = stringResource(R.string.search_placeholder),
                        color = TextSecondary,
                        fontSize = 14.sp,
                    )
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = CharcoalSurface,
                    unfocusedContainerColor = CharcoalSurface,
                    focusedBorderColor = PlayFiBlue,
                    unfocusedBorderColor = SubtleDivider,
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary,
                    cursorColor = PlayFiBlue,
                ),
                leadingIcon = {
                    Icon(Icons.Rounded.Search, contentDescription = null, tint = TextSecondary)
                },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_clear), tint = TextSecondary)
                        }
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp)
                    .testTag("search_input"),
            )
        }
        SubtleHairlineDivider()

        if (results.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = stringResource(R.string.search_empty_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.search_empty_hint),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                itemsIndexed(
                    items = results,
                    key = { _, item -> "search_${item.id}" },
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
                            onAddToPlaylist = onAddToPlaylist,
                            onRequestDelete = onRequestDelete,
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
                            onAddToPlaylist = onAddToPlaylist,
                            onRequestDelete = onRequestDelete,
                        )
                    }
                    if (index < results.lastIndex) {
                        SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioFxBottomSheet(
    state: AudioFxState,
    onDismiss: () -> Unit,
    onToggleEnabled: () -> Unit,
    onSelectPreset: (EqPreset) -> Unit,
    onBandChange: (Int, Float) -> Unit,
    onBassBoostChange: (Float) -> Unit,
    onVirtualizerChange: (Float) -> Unit,
    onToggleLoudness: () -> Unit,
    onReset: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = CharcoalSurface,
        contentColor = TextPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
                .testTag("audiofx_sheet"),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = null,
                    tint = PlayFiBlue,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.audio_fx_title),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        text = stringResource(R.string.audio_fx_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(
                    checked = state.enabled,
                    onCheckedChange = { onToggleEnabled() },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = TextPrimary,
                        checkedTrackColor = PlayFiBlue,
                        uncheckedThumbColor = TextSecondary,
                        uncheckedTrackColor = CharcoalSurfaceVariant,
                    ),
                    modifier = Modifier.testTag("audiofx_master_switch"),
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(EqPreset.entries) { preset ->
                    val selected = state.preset == preset
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectPreset(preset) },
                        label = { Text(preset.label) },
                        shape = RoundedCornerShape(50),
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = CharcoalBackground,
                            labelColor = TextSecondary,
                            selectedContainerColor = CharcoalBackground,
                            selectedLabelColor = PlayFiBlue,
                        ),
                        border = BorderStroke(1.dp, if (selected) PlayFiBlue else SubtleDivider),
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            SubtleHairlineDivider()
            Spacer(modifier = Modifier.height(10.dp))

            // 5-band Equalizer sliders
            AudioFxState.BandLabels.forEachIndexed { idx, freq ->
                val value = state.bandsDb.getOrElse(idx) { 0f }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = freq,
                        style = MaterialTheme.typography.labelMedium.copy(color = TextSecondary),
                        modifier = Modifier.width(50.dp),
                    )
                    Slider(
                        value = value,
                        onValueChange = { onBandChange(idx, it) },
                        valueRange = -12f..12f,
                        enabled = state.enabled,
                        colors = SliderDefaults.colors(
                            thumbColor = PlayFiBlue,
                            activeTrackColor = PlayFiBlue,
                            inactiveTrackColor = CharcoalSurfaceVariant,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${if (value >= 0) "+" else ""}${value.toInt()} dB",
                        style = MaterialTheme.typography.labelSmall.copy(color = TextPrimary),
                        modifier = Modifier.width(48.dp),
                    )
                }
            }

            SubtleHairlineDivider(modifier = Modifier.padding(vertical = 8.dp))

            // Bass Boost & Virtualizer
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.audio_fx_bass_boost),
                    style = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary),
                    modifier = Modifier.width(96.dp),
                )
                Slider(
                    value = state.bassBoostPercent,
                    onValueChange = onBassBoostChange,
                    valueRange = 0f..100f,
                    enabled = state.enabled,
                    colors = SliderDefaults.colors(
                        thumbColor = PlayFiBlue,
                        activeTrackColor = PlayFiBlue,
                        inactiveTrackColor = CharcoalSurfaceVariant,
                    ),
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${state.bassBoostPercent.toInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.width(38.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.audio_fx_virtualizer),
                    style = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary),
                    modifier = Modifier.width(96.dp),
                )
                Slider(
                    value = state.virtualizerPercent,
                    onValueChange = onVirtualizerChange,
                    valueRange = 0f..100f,
                    enabled = state.enabled,
                    colors = SliderDefaults.colors(
                        thumbColor = PlayFiBlue,
                        activeTrackColor = PlayFiBlue,
                        inactiveTrackColor = CharcoalSurfaceVariant,
                    ),
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${state.virtualizerPercent.toInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.width(38.dp),
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.audio_fx_loudness),
                    style = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary),
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = state.loudnessEnhancer,
                    onCheckedChange = { onToggleLoudness() },
                    enabled = state.enabled,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = TextPrimary,
                        checkedTrackColor = PlayFiBlue,
                        uncheckedThumbColor = TextSecondary,
                        uncheckedTrackColor = CharcoalSurfaceVariant,
                    ),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onReset) {
                    Text(stringResource(R.string.audio_fx_reset), color = PlayFiBlue)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CastBottomSheet(
    devices: List<CastDevice>,
    connectedDevice: CastDevice?,
    onConnect: (CastDevice) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        contentColor = TextPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
                .testTag("cast_sheet"),
        ) {
            Text(
                text = stringResource(R.string.cast_title),
                style = MaterialTheme.typography.titleLarge,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = stringResource(R.string.cast_subtitle),
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(modifier = Modifier.height(14.dp))
            SubtleHairlineDivider()

            devices.forEachIndexed { idx, device ->
                val isCurrent = connectedDevice?.id == device.id
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onConnect(device) }
                        .padding(vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (isCurrent) Icons.Rounded.CastConnected else Icons.Outlined.Cast,
                        contentDescription = null,
                        tint = if (isCurrent) PlayFiBlue else TextSecondary,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = device.name,
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = if (isCurrent) PlayFiBlue else TextPrimary,
                            ),
                        )
                        Text(
                            text = "${device.typeLabel} • Signal: ${device.signalStrength}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (isCurrent) {
                        Icon(Icons.Rounded.Check, contentDescription = null, tint = PlayFiBlue)
                    }
                }
                if (idx < devices.lastIndex) SubtleHairlineDivider()
            }

            if (connectedDevice != null) {
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = CharcoalBackground,
                    border = BorderStroke(1.dp, PlayFiBlue),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onDisconnect),
                ) {
                    Box(
                        modifier = Modifier.padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.cast_disconnect),
                            color = PlayFiBlue,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun VideoPlayerOverlay(
    video: MediaItem,
    relatedVideos: List<MediaItem>,
    isPlaying: Boolean,
    positionSeconds: Int,
    onClose: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Int) -> Unit,
    onSkipBy: (Int) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onSelectVideo: (MediaItem) -> Unit,
    onAddToQueue: (MediaItem) -> Unit,
    onShowDetails: (String) -> Unit,
    onShare: (MediaItem) -> Unit,
) {
    BackHandler { onClose() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .playFiCobaltBackdrop()
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .testTag("video_player_overlay"),
    ) {
        // Video stage
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9.6f),
        ) {
            MediaThumbnailImage(
                item = video,
                contentDescription = video.title,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
            // Top bar overlay
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CharcoalBackground.copy(alpha = 0.55f))
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.align(Alignment.CenterStart),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = TextPrimary,
                    )
                }
                Text(
                    text = video.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 52.dp),
                )
            }

            // Center transport controls
            Row(
                modifier = Modifier.align(Alignment.Center),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = CircleShape,
                    color = CharcoalBackground.copy(alpha = 0.65f),
                    modifier = Modifier
                        .size(48.dp)
                        .clickable { onSkipBy(-10) },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Replay10, contentDescription = "Rewind 10s", tint = TextPrimary)
                    }
                }

                Surface(
                    shape = CircleShape,
                    color = PlayFiBlue,
                    modifier = Modifier
                        .size(58.dp)
                        .clickable(onClick = onTogglePlayPause),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = TextPrimary,
                            modifier = Modifier.size(32.dp),
                        )
                    }
                }

                Surface(
                    shape = CircleShape,
                    color = CharcoalBackground.copy(alpha = 0.65f),
                    modifier = Modifier
                        .size(48.dp)
                        .clickable { onSkipBy(10) },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Forward10, contentDescription = "Forward 10s", tint = TextPrimary)
                    }
                }
            }
        }

        // Scrubber strip
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(CharcoalSurface)
                .padding(horizontal = 16.dp, vertical = 6.dp),
        ) {
            val dur = video.durationSeconds.coerceAtLeast(1)
            Slider(
                value = positionSeconds.coerceIn(0, dur).toFloat(),
                onValueChange = { onSeekTo(it.toInt()) },
                valueRange = 0f..dur.toFloat(),
                colors = SliderDefaults.colors(
                    thumbColor = PlayFiBlue,
                    activeTrackColor = PlayFiBlue,
                    inactiveTrackColor = CharcoalSurfaceVariant,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(formatDurationSeconds(positionSeconds), style = MaterialTheme.typography.labelSmall.copy(color = TextSecondary))
                Text(video.duration, style = MaterialTheme.typography.labelSmall.copy(color = TextSecondary))
            }
        }

        // Title + complete 5-field metadata + favorite action
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(video.title, style = MaterialTheme.typography.titleLarge)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = video.formattedMetadataLine(),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            IconButton(onClick = { onToggleFavorite(video.id) }) {
                Icon(
                    imageVector = if (video.isFavorite) Icons.Rounded.Favorite else Icons.Outlined.FavoriteBorder,
                    contentDescription = "Favorite",
                    tint = if (video.isFavorite) FavoriteHeartRed else TextSecondary,
                )
            }
        }

        SubtleHairlineDivider()
        Spacer(modifier = Modifier.height(10.dp))
        SectionHeaderRow(title = "Up Next Videos")

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            itemsIndexed(
                items = relatedVideos,
                key = { _, item -> "rel_ov_${item.id}" },
            ) { idx, rel ->
                RelatedVideoRow(
                    item = rel,
                    onClick = { onSelectVideo(rel) },
                    onPlay = onSelectVideo,
                    onToggleFavorite = onToggleFavorite,
                    onAddToQueue = onAddToQueue,
                    onShowDetails = onShowDetails,
                    onShare = onShare,
                )
                if (idx < relatedVideos.lastIndex) {
                    SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
        }
    }
}

@Composable
fun MediaDetailsDialog(
    item: MediaItem,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = {
            Text(item.title, style = MaterialTheme.typography.titleMedium)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DetailRow("Type", if (item.type == MediaType.VIDEO) "Video" else "Audio")
                DetailRow("Artist", item.artistOrChannel)
                DetailRow("Genre", item.genre)
                DetailRow("Date", item.date)
                DetailRow("File size", item.fileSize)
                DetailRow("Format", if (item.resolution != null) "${item.format} (${item.resolution})" else item.format)
                DetailRow("Duration", item.duration)
                DetailRow("Bitrate", item.bitrate)
                DetailRow("Sample rate", item.sampleRate)
                DetailRow("Channels", item.channels)
                DetailRow("Folder", item.folder)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_close), color = PlayFiBlue)
            }
        },
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary))
        Text(value, style = MaterialTheme.typography.bodySmall.copy(color = TextPrimary, fontWeight = FontWeight.Medium))
    }
}

@Composable
fun SleepTimerDialog(
    currentMinutes: Int?,
    onSelect: (Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = listOf<Int?>(null, 15, 30, 45, 60)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = { Text("Sleep Timer", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column {
                options.forEach { mins ->
                    val label = if (mins == null) "Off" else "$mins minutes"
                    val selected = mins == currentMinutes
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(mins) }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = label,
                            color = if (selected) PlayFiBlue else TextPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            Icon(Icons.Rounded.Check, contentDescription = null, tint = PlayFiBlue, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_close), color = PlayFiBlue)
            }
        },
    )
}

@Composable
fun SortOptionDialog(
    current: SortOption,
    onSelect: (SortOption) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = { Text("Sort Media By", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column {
                SortOption.entries.forEach { option ->
                    val selected = option == current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(option) }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = option.label,
                            color = if (selected) PlayFiBlue else TextPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            Icon(Icons.Rounded.Check, contentDescription = null, tint = PlayFiBlue, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_close), color = PlayFiBlue)
            }
        },
    )
}

@Composable
fun AddToPlaylistDialog(
    item: MediaItem,
    playlists: List<String>,
    playlistTracks: Map<String, Set<String>>,
    onTogglePlaylist: (String) -> Unit,
    onCreatePlaylist: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val newNameState = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = { Text("Add to Playlist", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                playlists.forEach { playlistName ->
                    val included = playlistTracks[playlistName]?.contains(item.id) == true
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onTogglePlaylist(playlistName) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = playlistName,
                            color = if (included) PlayFiBlue else TextPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        if (included) {
                            Icon(Icons.Rounded.Check, contentDescription = null, tint = PlayFiBlue, modifier = Modifier.size(18.dp))
                        }
                    }
                }
                SubtleHairlineDivider()
                OutlinedTextField(
                    value = newNameState.value,
                    onValueChange = { newNameState.value = it },
                    placeholder = { Text("New playlist name", color = TextSecondary, fontSize = 13.sp) },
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
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val trimmed = newNameState.value.trim()
                    if (trimmed.isNotEmpty()) {
                        onCreatePlaylist(trimmed)
                    } else {
                        onDismiss()
                    }
                },
            ) {
                Text(
                    if (newNameState.value.trim().isNotEmpty()) "Create & Add" else stringResource(R.string.action_close),
                    color = PlayFiBlue,
                )
            }
        },
    )
}

@Composable
fun AboutPlayFiDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val appInfo = remember(context) { PlayFiAppInfo.resolve(context) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(
                    painter = painterResource(id = R.drawable.ic_playfi_mark),
                    contentDescription = stringResource(R.string.cd_playfi_logo),
                    modifier = Modifier.size(28.dp),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(appInfo.appDisplayName, style = MaterialTheme.typography.titleMedium)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(appInfo.brandName, style = MaterialTheme.typography.titleSmall, color = PlayFiBlue)
                Text(
                    stringResource(R.string.about_value_version_format, appInfo.versionName, appInfo.versionCode),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    stringResource(R.string.privacy_policy_updated_label, appInfo.updatedDate),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    stringResource(R.string.about_app_summary),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = appInfo.contactEmail,
                    style = MaterialTheme.typography.bodySmall,
                    color = PlayFiBlue,
                    modifier = Modifier.clickable {
                        PlayFiAppInfo.openContactEmail(context, appInfo.contactEmail)
                    },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_close), color = PlayFiBlue)
            }
        },
    )
}
