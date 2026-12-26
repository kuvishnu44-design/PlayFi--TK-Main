package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.model.MediaItem
import com.example.model.VideoColorAdjustState
import com.example.model.VideoSizeMode
import com.example.ui.theme.DeepCobaltBlack
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.PlusJakartaSans
import com.example.ui.theme.TextPrimary
import kotlin.math.roundToInt

/**
 * Draggable, repositionable in-app mini floating video player.
 * Stays cleanly above PlayFi screens (Home, Audio, AudioFX, Library, Videos)
 * without blocking navigation or resetting playback position.
 */
@Composable
fun MiniFloatingVideoPlayer(
    video: MediaItem,
    isPlaying: Boolean,
    positionSeconds: Int,
    videoSizeMode: VideoSizeMode,
    colorAdjust: VideoColorAdjustState,
    onTogglePlayPause: () -> Unit,
    onExpand: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val playerWidthDp = 224.dp
    val playerHeightDp = 126.dp
    val edgeMarginDp = 12.dp
    val topSafeMarginDp = 64.dp
    val bottomSafeMarginDp = 92.dp

    val colorFilter = remember(colorAdjust) { buildVideoColorFilter(colorAdjust) }
    val smoothRadius = if (colorAdjust.smoothEnabled && colorAdjust.smooth > 0f) {
        (colorAdjust.smooth / 100f * 2.5f).dp
    } else {
        0.dp
    }
    val duration = video.durationSeconds.coerceAtLeast(1)
    val progress = (positionSeconds.toFloat() / duration.toFloat()).coerceIn(0f, 1f)

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val maxWidthPx = with(density) { maxWidth.toPx() }
        val maxHeightPx = with(density) { maxHeight.toPx() }
        val widthPx = with(density) { playerWidthDp.toPx() }
        val heightPx = with(density) { playerHeightDp.toPx() }
        val marginPx = with(density) { edgeMarginDp.toPx() }
        val minYPx = with(density) { topSafeMarginDp.toPx() }
        val maxYPx = (maxHeightPx - heightPx - with(density) { bottomSafeMarginDp.toPx() }).coerceAtLeast(minYPx)
        val maxXPx = (maxWidthPx - widthPx - marginPx).coerceAtLeast(marginPx)

        // Default anchor: bottom-right safely above bottom navigation dock
        var offsetX by remember { mutableFloatStateOf(maxXPx) }
        var offsetY by remember { mutableFloatStateOf(maxYPx) }

        // Clamp cleanly whenever container size or orientation changes
        LaunchedEffect(maxXPx, maxYPx) {
            offsetX = offsetX.coerceIn(marginPx, maxXPx)
            offsetY = offsetY.coerceIn(minYPx, maxYPx)
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = DeepCobaltBlack,
            border = BorderStroke(1.dp, PlayFiBlue.copy(alpha = 0.7f)),
            shadowElevation = 10.dp,
            modifier = Modifier
                .offset { IntOffset(offsetX.roundToInt(), offsetY.roundToInt()) }
                .size(width = playerWidthDp, height = playerHeightDp)
                .pointerInput(maxXPx, maxYPx, marginPx, minYPx) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        offsetX = (offsetX + dragAmount.x).coerceIn(marginPx, maxXPx)
                        offsetY = (offsetY + dragAmount.y).coerceIn(minYPx, maxYPx)
                    }
                }
                .testTag("mini_floating_video_player"),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(onClick = onExpand),
            ) {
                val contentScale = when (videoSizeMode) {
                    VideoSizeMode.ORIGINAL -> ContentScale.None
                    VideoSizeMode.FIT -> ContentScale.Fit
                    VideoSizeMode.FILL -> ContentScale.Crop
                    VideoSizeMode.STRETCH -> ContentScale.FillBounds
                    VideoSizeMode.SIXTEEN_NINE -> ContentScale.Crop
                }
                val videoMod = when (videoSizeMode) {
                    VideoSizeMode.SIXTEEN_NINE -> Modifier
                        .fillMaxHeight()
                        .aspectRatio(16f / 9f)
                        .align(Alignment.Center)
                    else -> Modifier.fillMaxSize()
                }.then(if (smoothRadius > 0.dp) Modifier.blur(smoothRadius) else Modifier)

                MediaThumbnailImage(
                    item = video,
                    contentDescription = video.title,
                    contentScale = contentScale,
                    colorFilter = colorFilter,
                    modifier = videoMod,
                )

                // Soft edge scrims for crisp control legibility
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(DeepCobaltBlack.copy(alpha = 0.78f), Color.Transparent),
                            ),
                        ),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, DeepCobaltBlack.copy(alpha = 0.85f)),
                            ),
                        ),
                )

                // Top bar: Title + Expand + Close (48.dp accessible touch targets)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = video.title,
                        color = TextPrimary,
                        fontFamily = PlusJakartaSans,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 10.dp),
                    )
                    IconButton(
                        onClick = onExpand,
                        modifier = Modifier.testTag("mini_video_expand_button"),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .background(DeepCobaltBlack.copy(alpha = 0.65f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.OpenInFull,
                                contentDescription = stringResource(R.string.action_expand_video),
                                tint = TextPrimary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.testTag("mini_video_close_button"),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .background(DeepCobaltBlack.copy(alpha = 0.65f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.action_close),
                                tint = TextPrimary,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }

                // Centered Play / Pause toggle button
                IconButton(
                    onClick = onTogglePlayPause,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .testTag("mini_video_play_pause_button"),
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .background(DeepCobaltBlack.copy(alpha = 0.72f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (isPlaying) {
                                stringResource(R.string.action_pause)
                            } else {
                                stringResource(R.string.action_play)
                            },
                            tint = TextPrimary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                // Thin bottom progress indicator
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .align(Alignment.BottomCenter)
                        .background(TextPrimary.copy(alpha = 0.25f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress)
                            .fillMaxHeight()
                            .background(PlayFiBlue),
                    )
                }
            }
        }
    }
}

/**
 * Clean chrome-free video surface rendered inside Android's system Picture-in-Picture window.
 */
@Composable
fun PipVideoSurface(
    video: MediaItem,
    videoSizeMode: VideoSizeMode,
    colorAdjust: VideoColorAdjustState,
    modifier: Modifier = Modifier,
) {
    val colorFilter = remember(colorAdjust) { buildVideoColorFilter(colorAdjust) }
    val smoothRadius = if (colorAdjust.smoothEnabled && colorAdjust.smooth > 0f) {
        (colorAdjust.smooth / 100f * 2.5f).dp
    } else {
        0.dp
    }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(DeepCobaltBlack)
            .testTag("pip_video_surface"),
        contentAlignment = Alignment.Center,
    ) {
        val contentScale = when (videoSizeMode) {
            VideoSizeMode.ORIGINAL -> ContentScale.None
            VideoSizeMode.FIT -> ContentScale.Fit
            VideoSizeMode.FILL -> ContentScale.Crop
            VideoSizeMode.STRETCH -> ContentScale.FillBounds
            VideoSizeMode.SIXTEEN_NINE -> ContentScale.Crop
        }
        val videoMod = when (videoSizeMode) {
            VideoSizeMode.SIXTEEN_NINE -> Modifier
                .fillMaxHeight()
                .aspectRatio(16f / 9f)
            else -> Modifier.fillMaxSize()
        }.then(if (smoothRadius > 0.dp) Modifier.blur(smoothRadius) else Modifier)

        MediaThumbnailImage(
            item = video,
            contentDescription = video.title,
            contentScale = contentScale,
            colorFilter = colorFilter,
            modifier = videoMod,
        )
    }
}
