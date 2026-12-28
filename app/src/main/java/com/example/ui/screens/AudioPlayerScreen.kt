package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.example.R
import com.example.data.MediaMetadataHelper
import com.example.model.MediaItem
import com.example.model.RepeatMode
import com.example.model.formatDurationSeconds
import com.example.ui.components.SubtleHairlineDivider
import com.example.ui.theme.ArtworkBorder
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.DeepCobaltBlack
import com.example.ui.theme.DeepCobaltGlow
import com.example.ui.theme.DeepCobaltMid
import com.example.ui.theme.FavoriteHeartRed
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.PlusJakartaSans
import com.example.ui.theme.QualityBorder
import com.example.ui.theme.QualityDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

/**
 * Full-screen subtle black-to-deep-cobalt-blue gradient backdrop for the PlayFi Audio Player.
 * Pre-rasterized once per layout size into a single opaque dithered bitmap so HWUI performs
 * one solid blit per frame with zero multi-pass alpha-blended shader overdraw.
 */
private fun bakeCobaltBackdropBitmap(widthPx: Int, heightPx: Int): ImageBitmap {
    val maxDim = 720f
    val scale = min(1f, maxDim / max(widthPx, heightPx).coerceAtLeast(1).toFloat())
    val bmpW = (widthPx * scale).roundToInt().coerceAtLeast(1)
    val bmpH = (heightPx * scale).roundToInt().coerceAtLeast(1)
    val w = bmpW.toFloat()
    val h = bmpH.toFloat()

    val bitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(bitmap)
    val black = DeepCobaltBlack.toArgb()
    val midStop = Color(0xFF040A16).toArgb()
    val transparent = android.graphics.Color.TRANSPARENT

    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    canvas.drawColor(black)

    paint.shader = LinearGradient(
        0f,
        0f,
        0f,
        h,
        intArrayOf(black, midStop, black),
        null,
        Shader.TileMode.CLAMP,
    )
    canvas.drawRect(0f, 0f, w, h, paint)

    paint.shader = RadialGradient(
        w * 0.48f,
        h * 0.14f,
        (w * 0.92f).coerceAtLeast(1f),
        intArrayOf(DeepCobaltGlow.copy(alpha = 0.42f).toArgb(), transparent),
        null,
        Shader.TileMode.CLAMP,
    )
    canvas.drawRect(0f, 0f, w, h, paint)

    paint.shader = RadialGradient(
        w * 0.72f,
        h * 0.56f,
        (w * 0.85f).coerceAtLeast(1f),
        intArrayOf(DeepCobaltMid.copy(alpha = 0.58f).toArgb(), transparent),
        null,
        Shader.TileMode.CLAMP,
    )
    canvas.drawRect(0f, 0f, w, h, paint)

    paint.shader = RadialGradient(
        w * 0.5f,
        h * 0.96f,
        (w * 0.85f).coerceAtLeast(1f),
        intArrayOf(DeepCobaltGlow.copy(alpha = 0.28f).toArgb(), transparent),
        null,
        Shader.TileMode.CLAMP,
    )
    canvas.drawRect(0f, 0f, w, h, paint)

    bitmap.setHasAlpha(false)
    return bitmap.asImageBitmap()
}

private fun bakeArtworkBackdropBitmap(widthPx: Int, heightPx: Int): ImageBitmap {
    val maxDim = 512f
    val scale = min(1f, maxDim / max(widthPx, heightPx).coerceAtLeast(1).toFloat())
    val bmpW = (widthPx * scale).roundToInt().coerceAtLeast(1)
    val bmpH = (heightPx * scale).roundToInt().coerceAtLeast(1)
    val w = bmpW.toFloat()
    val h = bmpH.toFloat()

    val bitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(bitmap)
    val black = DeepCobaltBlack.toArgb()
    val baseEnd = Color(0xFF040812).toArgb()
    val transparent = android.graphics.Color.TRANSPARENT

    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    canvas.drawColor(black)

    paint.shader = LinearGradient(
        w * 0.65f,
        0f,
        w * 0.2f,
        h,
        intArrayOf(black, baseEnd),
        null,
        Shader.TileMode.CLAMP,
    )
    canvas.drawRect(0f, 0f, w, h, paint)

    paint.shader = RadialGradient(
        w * 0.16f,
        h * 0.08f,
        (w * 0.72f).coerceAtLeast(1f),
        intArrayOf(DeepCobaltGlow.copy(alpha = 0.90f).toArgb(), transparent),
        null,
        Shader.TileMode.CLAMP,
    )
    canvas.drawRect(0f, 0f, w, h, paint)

    paint.shader = RadialGradient(
        w * 0.92f,
        h * 0.88f,
        (w * 0.68f).coerceAtLeast(1f),
        intArrayOf(DeepCobaltGlow.copy(alpha = 0.85f).toArgb(), transparent),
        null,
        Shader.TileMode.CLAMP,
    )
    canvas.drawRect(0f, 0f, w, h, paint)

    bitmap.setHasAlpha(false)
    return bitmap.asImageBitmap()
}

fun Modifier.playFiCobaltBackdrop(): Modifier = this.drawWithCache {
    val targetW = size.width.roundToInt().coerceAtLeast(1)
    val targetH = size.height.roundToInt().coerceAtLeast(1)
    val cachedBitmap = bakeCobaltBackdropBitmap(targetW, targetH)
    val dstSize = IntSize(targetW, targetH)
    onDrawBehind {
        drawImage(
            image = cachedBitmap,
            dstSize = dstSize,
            filterQuality = FilterQuality.Low,
        )
    }
}

/**
 * Premium PlayFi Audio Player Screen matching every specified section:
 * - Large centered square dark artwork placeholder with simple music-note icon
 * - Track title, Artist, Genre
 * - Compact two-line audio quality bar: Format | Size | Channel / Bitrate | Frequency
 * - Track actions row (4 controls, no duplicates): Favorite, Add to Playlist, Add to Queue, Overflow
 * - Playback progress: current time, seek bar, total duration
 * - Exactly 5 playback controls: Shuffle, Previous, Play/Pause, Next, Repeat
 * - No Up Next section and no duplicate AudioFX / EQ shortcuts
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioPlayerScreen(
    currentAudio: MediaItem?,
    isPlaying: Boolean,
    positionSeconds: Int,
    shuffleEnabled: Boolean,
    repeatMode: RepeatMode,
    onTogglePlayPause: () -> Unit,
    onSeekTo: (Int) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onToggleFavorite: (String) -> Unit,
    onAddToPlaylist: () -> Unit,
    onAddToQueue: (MediaItem) -> Unit,
    onShowDetails: (String) -> Unit,
    onSleepTimerClick: () -> Unit,
    onShare: (MediaItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    var actionMenuExpanded by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("audio_player_screen"),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 480.dp)
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Spacer(modifier = Modifier.height(8.dp))

            // 3. Large centered square album-art placeholder with simple music-note icon
            Surface(
                modifier = Modifier
                    .fillMaxWidth(0.76f)
                    .aspectRatio(1f)
                    .testTag("audio_artwork_placeholder"),
                shape = RoundedCornerShape(26.dp),
                color = Color.Transparent,
                border = BorderStroke(1.2.dp, ArtworkBorder),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawWithCache {
                            val targetW = size.width.roundToInt().coerceAtLeast(1)
                            val targetH = size.height.roundToInt().coerceAtLeast(1)
                            val cachedBitmap = bakeArtworkBackdropBitmap(targetW, targetH)
                            val dstSize = IntSize(targetW, targetH)
                            onDrawBehind {
                                drawImage(
                                    image = cachedBitmap,
                                    dstSize = dstSize,
                                    filterQuality = FilterQuality.Low,
                                )
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MusicNote,
                        contentDescription = stringResource(R.string.cd_album_placeholder),
                        tint = TextPrimary,
                        modifier = Modifier.size(116.dp),
                    )
                }
            }

            // 4. Track information
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = currentAudio?.title ?: "No Audio Selected",
                    style = MaterialTheme.typography.headlineSmall.copy(
                        fontFamily = PlusJakartaSans,
                        fontWeight = FontWeight.Bold,
                        fontSize = 26.sp,
                        lineHeight = 32.sp,
                        color = TextPrimary,
                    ),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Artist : ${currentAudio?.artistOrChannel ?: "—"}",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 14.5.sp,
                        color = TextSecondary,
                    ),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Genre : ${currentAudio?.genre ?: "—"}",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 14.5.sp,
                        color = TextSecondary,
                    ),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // 5. Compact audio metadata bar: Format | Size | Channel / Bitrate | Frequency
            val formatLabel = currentAudio?.format?.takeIf { it.isNotBlank() } ?: "Unavailable"
            val sizeLabel = currentAudio?.formattedSize() ?: "Unavailable"
            val channelLabel = MediaMetadataHelper.formatChannelDisplay(currentAudio?.channels)
            val bitrateLabel = MediaMetadataHelper.formatAudioBitrateDisplay(currentAudio?.bitrate)
            val frequencyLabel = currentAudio?.sampleRate?.takeIf { it.isNotBlank() && it != "—" } ?: "Unavailable"

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .testTag("audio_quality_row"),
                shape = RoundedCornerShape(18.dp),
                color = Color(0x55040A16),
                border = BorderStroke(1.dp, QualityBorder),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        QualityToken(formatLabel, Modifier.testTag("audio_meta_format"))
                        QualitySeparator()
                        QualityToken(sizeLabel, Modifier.testTag("audio_meta_size"))
                        QualitySeparator()
                        QualityToken(channelLabel, Modifier.testTag("audio_meta_channel"))
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        QualityToken(bitrateLabel, Modifier.testTag("audio_meta_bitrate"))
                        QualitySeparator()
                        QualityToken(frequencyLabel, Modifier.testTag("audio_meta_sample_rate"))
                    }
                }
            }

            // 6. Track actions (one aligned row: Favorite, Add to Playlist, Add to Queue, Overflow)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    enabled = currentAudio != null,
                    onClick = { currentAudio?.let { onToggleFavorite(it.id) } },
                    modifier = Modifier.testTag("player_favorite_button"),
                ) {
                    Icon(
                        imageVector = if (currentAudio?.isFavorite == true) Icons.Rounded.Favorite else Icons.Outlined.FavoriteBorder,
                        contentDescription = if (currentAudio?.isFavorite == true) stringResource(R.string.action_unfavorite) else stringResource(R.string.action_favorite),
                        tint = if (currentAudio?.isFavorite == true) FavoriteHeartRed else TextPrimary.copy(alpha = if (currentAudio != null) 1f else 0.45f),
                        modifier = Modifier.size(25.dp),
                    )
                }

                IconButton(
                    enabled = currentAudio != null,
                    onClick = onAddToPlaylist,
                    modifier = Modifier.testTag("player_add_playlist_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.PlaylistAdd,
                        contentDescription = stringResource(R.string.action_add_to_playlist),
                        tint = TextPrimary.copy(alpha = if (currentAudio != null) 1f else 0.45f),
                        modifier = Modifier.size(27.dp),
                    )
                }

                IconButton(
                    enabled = currentAudio != null,
                    onClick = { currentAudio?.let(onAddToQueue) },
                    modifier = Modifier.testTag("player_add_queue_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.PlaylistPlay,
                        contentDescription = stringResource(R.string.action_queue),
                        tint = TextPrimary,
                        modifier = Modifier.size(27.dp),
                    )
                }

                Box {
                    IconButton(
                        onClick = { actionMenuExpanded = true },
                        modifier = Modifier.testTag("player_track_overflow_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = stringResource(R.string.action_more_options),
                            tint = TextPrimary,
                            modifier = Modifier.size(24.dp),
                        )
                    }

                    DropdownMenu(
                        expanded = actionMenuExpanded,
                        onDismissRequest = { actionMenuExpanded = false },
                        containerColor = CharcoalSurfaceVariant,
                    ) {
                        DropdownMenuItem(
                            text = { Text("Media details", color = TextPrimary) },
                            leadingIcon = {
                                Icon(Icons.Outlined.Info, contentDescription = null, tint = TextSecondary)
                            },
                            onClick = {
                                actionMenuExpanded = false
                                currentAudio?.let { onShowDetails(it.id) }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Sleep Timer", color = TextPrimary) },
                            leadingIcon = {
                                Icon(Icons.Rounded.Bedtime, contentDescription = null, tint = TextSecondary)
                            },
                            onClick = {
                                actionMenuExpanded = false
                                onSleepTimerClick()
                            },
                        )
                        SubtleHairlineDivider()
                        DropdownMenuItem(
                            text = { Text("Share", color = TextPrimary) },
                            leadingIcon = {
                                Icon(Icons.Outlined.Share, contentDescription = null, tint = TextSecondary)
                            },
                            onClick = {
                                actionMenuExpanded = false
                                currentAudio?.let(onShare)
                            },
                        )
                    }
                }
            }

            // 7. Playback progress: current time | seek bar | total duration
            val duration = (currentAudio?.durationSeconds ?: 0).coerceAtLeast(1)
            var isSeeking by remember(currentAudio?.id) { mutableStateOf(false) }
            var dragPositionSec by remember(currentAudio?.id) { mutableFloatStateOf(positionSeconds.toFloat()) }
            val displayedSeconds = if (isSeeking) {
                dragPositionSec.toInt().coerceIn(0, duration)
            } else {
                positionSeconds.coerceIn(0, duration)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = formatDurationSeconds(displayedSeconds),
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = TextPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    modifier = Modifier.width(42.dp),
                )
                Slider(
                    value = if (isSeeking) {
                        dragPositionSec.coerceIn(0f, duration.toFloat())
                    } else {
                        positionSeconds.coerceIn(0, duration).toFloat()
                    },
                    enabled = currentAudio != null,
                    onValueChange = { value ->
                        if (currentAudio != null) {
                            isSeeking = true
                            dragPositionSec = value
                        }
                    },
                    onValueChangeFinished = {
                        if (currentAudio != null && isSeeking) {
                            val target = dragPositionSec.toInt().coerceIn(0, duration)
                            isSeeking = false
                            onSeekTo(target)
                        } else {
                            isSeeking = false
                        }
                    },
                    valueRange = 0f..duration.toFloat(),
                    thumb = {
                        Spacer(modifier = Modifier.size(0.dp))
                    },
                    track = { sliderState ->
                        val range = (sliderState.valueRange.endInclusive - sliderState.valueRange.start)
                            .coerceAtLeast(1e-4f)
                        val frac = ((sliderState.value - sliderState.valueRange.start) / range)
                            .coerceIn(0f, 1f)
                        val activeColor = if (currentAudio != null) PlayFiBlue else PlayFiBlue.copy(alpha = 0.45f)
                        val inactiveColor = if (currentAudio != null) {
                            Color(0x99C7CFD9)
                        } else {
                            Color(0x99C7CFD9).copy(alpha = 0.45f)
                        }
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.5.dp),
                        ) {
                            val cornerRadius = CornerRadius(size.height / 2f, size.height / 2f)
                            drawRoundRect(
                                color = inactiveColor,
                                size = size,
                                cornerRadius = cornerRadius,
                            )
                            val activeWidth = size.width * frac
                            if (activeWidth > 0f) {
                                drawRoundRect(
                                    color = activeColor,
                                    size = Size(activeWidth, size.height),
                                    cornerRadius = cornerRadius,
                                )
                            }
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp)
                        .testTag("audio_seek_slider"),
                )
                Text(
                    text = currentAudio?.duration ?: "00:00",
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = TextPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    textAlign = TextAlign.End,
                    modifier = Modifier.width(42.dp),
                )
            }

            // 8. Playback controls: EXACTLY five controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onToggleShuffle,
                    modifier = Modifier.testTag("player_shuffle_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shuffle,
                        contentDescription = stringResource(R.string.action_shuffle),
                        tint = if (shuffleEnabled) PlayFiBlue else TextPrimary,
                        modifier = Modifier.size(26.dp),
                    )
                }

                IconButton(
                    onClick = onPrevious,
                    modifier = Modifier.testTag("player_previous_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipPrevious,
                        contentDescription = stringResource(R.string.action_previous),
                        tint = TextPrimary,
                        modifier = Modifier.size(34.dp),
                    )
                }

                IconButton(
                    onClick = onTogglePlayPause,
                    modifier = Modifier.testTag("player_play_pause_button"),
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = if (isPlaying) stringResource(R.string.action_pause) else stringResource(R.string.action_play),
                        tint = TextPrimary,
                        modifier = Modifier.size(34.dp),
                    )
                }

                IconButton(
                    onClick = onNext,
                    modifier = Modifier.testTag("player_next_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = stringResource(R.string.action_next),
                        tint = TextPrimary,
                        modifier = Modifier.size(34.dp),
                    )
                }

                IconButton(
                    onClick = onCycleRepeat,
                    modifier = Modifier.testTag("player_repeat_button"),
                ) {
                    Icon(
                        imageVector = if (repeatMode == RepeatMode.ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                        contentDescription = stringResource(R.string.action_repeat),
                        tint = if (repeatMode != RepeatMode.OFF) PlayFiBlue else TextPrimary,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun QualityToken(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(
            color = TextPrimary,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.1.sp,
        ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
private fun QualitySeparator() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(13.dp)
            .background(QualityDivider),
    )
}
