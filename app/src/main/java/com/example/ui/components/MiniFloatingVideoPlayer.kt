package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.model.MediaItem
import com.example.model.VideoColorAdjustState
import com.example.model.VideoPlaybackError
import com.example.model.VideoSizeMode
import com.example.ui.theme.DeepCobaltBlack
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.PlusJakartaSans
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlin.math.roundToInt

/**
 * Shared position & size state for the draggable, resizable in-app floating video window.
 */
@Stable
class FloatingVideoWindowState {
    var widthPx by mutableFloatStateOf(0f)
    var offsetXPx by mutableFloatStateOf(0f)
    var offsetYPx by mutableFloatStateOf(0f)
    var initialized by mutableStateOf(false)

    fun clamp(
        containerWidthPx: Float,
        containerHeightPx: Float,
        minWidthPx: Float,
        maxWidthPx: Float,
        defaultWidthPx: Float,
        edgeMarginPx: Float,
        topSafeMarginPx: Float,
        bottomSafeMarginPx: Float,
    ) {
        val safeMaxW = maxWidthPx.coerceAtLeast(minWidthPx)
        val targetW = if (!initialized || widthPx <= 0f) {
            defaultWidthPx.coerceIn(minWidthPx, safeMaxW)
        } else {
            widthPx.coerceIn(minWidthPx, safeMaxW)
        }
        val targetH = targetW * (9f / 16f)
        val maxX = (containerWidthPx - targetW - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val maxY = (containerHeightPx - targetH - bottomSafeMarginPx).coerceAtLeast(topSafeMarginPx)
        widthPx = targetW
        if (!initialized) {
            offsetXPx = maxX
            offsetYPx = maxY
            initialized = true
        } else {
            offsetXPx = offsetXPx.coerceIn(edgeMarginPx, maxX)
            offsetYPx = offsetYPx.coerceIn(topSafeMarginPx, maxY)
        }
    }

    fun moveBy(
        dx: Float,
        dy: Float,
        containerWidthPx: Float,
        containerHeightPx: Float,
        edgeMarginPx: Float,
        topSafeMarginPx: Float,
        bottomSafeMarginPx: Float,
    ) {
        val h = widthPx * (9f / 16f)
        val maxX = (containerWidthPx - widthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val maxY = (containerHeightPx - h - bottomSafeMarginPx).coerceAtLeast(topSafeMarginPx)
        offsetXPx = (offsetXPx + dx).coerceIn(edgeMarginPx, maxX)
        offsetYPx = (offsetYPx + dy).coerceIn(topSafeMarginPx, maxY)
    }

    fun resizeBy(
        dx: Float,
        containerWidthPx: Float,
        containerHeightPx: Float,
        minWidthPx: Float,
        maxWidthPx: Float,
        edgeMarginPx: Float,
        topSafeMarginPx: Float,
        bottomSafeMarginPx: Float,
    ) {
        val safeMaxW = maxWidthPx.coerceAtLeast(minWidthPx)
        val nextW = (widthPx + dx).coerceIn(minWidthPx, safeMaxW)
        val nextH = nextW * (9f / 16f)
        val maxX = (containerWidthPx - nextW - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val maxY = (containerHeightPx - nextH - bottomSafeMarginPx).coerceAtLeast(topSafeMarginPx)
        widthPx = nextW
        offsetXPx = offsetXPx.coerceIn(edgeMarginPx, maxX)
        offsetYPx = offsetYPx.coerceIn(topSafeMarginPx, maxY)
    }
}

/**
 * Interactive chrome overlay rendered on top of the live GPU video surface inside the
 * draggable, resizable in-app Floating Video Player window.
 */
@Composable
fun FloatingVideoControlsOverlay(
    video: MediaItem,
    isPlaying: Boolean,
    positionSeconds: Int,
    durationSeconds: Int,
    playbackError: VideoPlaybackError?,
    onTogglePlayPause: () -> Unit,
    onSeekToMs: (Long) -> Unit,
    onUserSeekingChanged: (Boolean, Int) -> Unit = { _, _ -> },
    onExpand: () -> Unit,
    onClose: () -> Unit,
    onDragBy: (Float, Float) -> Unit,
    onResizeBy: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val safeDuration = durationSeconds.coerceAtLeast(1)
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubSeconds by remember { mutableFloatStateOf(positionSeconds.toFloat().coerceIn(0f, safeDuration.toFloat())) }

    LaunchedEffect(positionSeconds, isScrubbing) {
        if (!isScrubbing) {
            scrubSeconds = positionSeconds.toFloat().coerceIn(0f, safeDuration.toFloat())
        }
    }

    val shownSeconds = if (isScrubbing) scrubSeconds.roundToInt() else positionSeconds.coerceIn(0, safeDuration)

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    onDragBy(dragAmount.x, dragAmount.y)
                }
            }
            .clickable(onClick = onExpand)
            .testTag("mini_floating_video_player"),
    ) {
        // Soft edge scrims for crisp legibility over bright or dark live video frames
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
                .height(52.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, DeepCobaltBlack.copy(alpha = 0.88f)),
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

        // Centered Play / Pause toggle or compact error badge
        if (playbackError != null) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = DeepCobaltBlack.copy(alpha = 0.88f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 12.dp)
                    .testTag("mini_video_error_badge"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = PlayFiBlue,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = playbackError.categoryLabel,
                        color = TextPrimary,
                        fontFamily = PlusJakartaSans,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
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
        }

        // Bottom interactive seek bar + time + resize handle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(start = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Slider(
                    value = scrubSeconds.coerceIn(0f, safeDuration.toFloat()),
                    onValueChange = { next ->
                        if (!isScrubbing) isScrubbing = true
                        scrubSeconds = next
                        onUserSeekingChanged(true, next.roundToInt())
                    },
                    onValueChangeFinished = {
                        val targetMs = (scrubSeconds.roundToInt().coerceIn(0, safeDuration)).toLong() * 1000L
                        isScrubbing = false
                        onUserSeekingChanged(false, scrubSeconds.roundToInt())
                        onSeekToMs(targetMs)
                    },
                    valueRange = 0f..safeDuration.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = PlayFiBlue,
                        activeTrackColor = PlayFiBlue,
                        inactiveTrackColor = TextPrimary.copy(alpha = 0.30f),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(22.dp)
                        .testTag("mini_video_seek_slider"),
                )
                Text(
                    text = "${formatCompactTime(shownSeconds)} / ${formatCompactTime(safeDuration)}",
                    color = TextSecondary,
                    fontFamily = PlusJakartaSans,
                    fontSize = 9.sp,
                    modifier = Modifier.padding(start = 2.dp, bottom = 3.dp),
                )
            }

            // Corner resize handle (48.dp touch target for accessible smooth resizing)
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .semantics(mergeDescendants = true) {}
                    .pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            onResizeBy(dragAmount.x)
                        }
                    }
                    .testTag("mini_video_resize_handle"),
                contentAlignment = Alignment.BottomEnd,
            ) {
                Box(
                    modifier = Modifier
                        .padding(6.dp)
                        .size(20.dp)
                        .background(DeepCobaltBlack.copy(alpha = 0.65f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = stringResource(R.string.action_resize_floating_video),
                        tint = TextPrimary.copy(alpha = 0.9f),
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
    }
}

private fun formatCompactTime(totalSeconds: Int): String {
    val safe = totalSeconds.coerceAtLeast(0)
    val mins = safe / 60
    val secs = safe % 60
    val hours = mins / 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, mins % 60, secs)
    } else {
        "%d:%02d".format(mins, secs)
    }
}

/**
 * Standalone draggable, repositionable, resizable in-app mini floating video player.
 * When [videoContent] is supplied, renders live GPU video frames inside the card;
 * otherwise falls back to [MediaThumbnailImage].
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
    durationSeconds: Int = video.durationSeconds,
    playbackError: VideoPlaybackError? = null,
    onSeekToMs: (Long) -> Unit = {},
    videoContent: (@Composable () -> Unit)? = null,
) {
    val density = LocalDensity.current
    val edgeMarginDp = 12.dp
    val topSafeMarginDp = 64.dp
    val bottomSafeMarginDp = 92.dp
    val minWidthDp = 176.dp
    val defaultWidthDp = 240.dp
    val maxCapWidthDp = 360.dp

    val windowState = remember { FloatingVideoWindowState() }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val containerWPx = with(density) { maxWidth.toPx() }
        val containerHPx = with(density) { maxHeight.toPx() }
        val edgePx = with(density) { edgeMarginDp.toPx() }
        val topPx = with(density) { topSafeMarginDp.toPx() }
        val bottomPx = with(density) { bottomSafeMarginDp.toPx() }
        val minWPx = with(density) { minWidthDp.toPx() }
        val defaultWPx = with(density) { defaultWidthDp.toPx() }
        val maxWPx = minOf(
            with(density) { maxCapWidthDp.toPx() },
            (containerWPx - edgePx * 2f).coerceAtLeast(minWPx),
        )

        LaunchedEffect(containerWPx, containerHPx, minWPx, maxWPx) {
            windowState.clamp(
                containerWidthPx = containerWPx,
                containerHeightPx = containerHPx,
                minWidthPx = minWPx,
                maxWidthPx = maxWPx,
                defaultWidthPx = defaultWPx,
                edgeMarginPx = edgePx,
                topSafeMarginPx = topPx,
                bottomSafeMarginPx = bottomPx,
            )
        }

        val currentWDp = with(density) {
            (if (windowState.widthPx > 0f) windowState.widthPx else defaultWPx).toDp()
        }
        val currentHDp = currentWDp * (9f / 16f)

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = DeepCobaltBlack,
            border = BorderStroke(1.dp, PlayFiBlue.copy(alpha = 0.7f)),
            shadowElevation = 10.dp,
            modifier = Modifier
                .offset { IntOffset(windowState.offsetXPx.roundToInt(), windowState.offsetYPx.roundToInt()) }
                .size(width = currentWDp, height = currentHDp),
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                if (videoContent != null) {
                    videoContent()
                } else {
                    val colorFilter = remember(colorAdjust) { buildVideoColorFilter(colorAdjust) }
                    val smoothRadius = if (colorAdjust.smoothEnabled && colorAdjust.smooth > 0f) {
                        (colorAdjust.smooth / 100f * 2.5f).dp
                    } else {
                        0.dp
                    }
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
                }

                FloatingVideoControlsOverlay(
                    video = video,
                    isPlaying = isPlaying,
                    positionSeconds = positionSeconds,
                    durationSeconds = durationSeconds,
                    playbackError = playbackError,
                    onTogglePlayPause = onTogglePlayPause,
                    onSeekToMs = onSeekToMs,
                    onExpand = onExpand,
                    onClose = onClose,
                    onDragBy = { dx, dy ->
                        windowState.moveBy(
                            dx = dx,
                            dy = dy,
                            containerWidthPx = containerWPx,
                            containerHeightPx = containerHPx,
                            edgeMarginPx = edgePx,
                            topSafeMarginPx = topPx,
                            bottomSafeMarginPx = bottomPx,
                        )
                    },
                    onResizeBy = { dx ->
                        windowState.resizeBy(
                            dx = dx,
                            containerWidthPx = containerWPx,
                            containerHeightPx = containerHPx,
                            minWidthPx = minWPx,
                            maxWidthPx = maxWPx,
                            edgeMarginPx = edgePx,
                            topSafeMarginPx = topPx,
                            bottomSafeMarginPx = bottomPx,
                        )
                    },
                )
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
    videoContent: (@Composable () -> Unit)? = null,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(DeepCobaltBlack)
            .testTag("pip_video_surface"),
        contentAlignment = Alignment.Center,
    ) {
        if (videoContent != null) {
            videoContent()
        } else {
            val colorFilter = remember(colorAdjust) { buildVideoColorFilter(colorAdjust) }
            val smoothRadius = if (colorAdjust.smoothEnabled && colorAdjust.smooth > 0f) {
                (colorAdjust.smooth / 100f * 2.5f).dp
            } else {
                0.dp
            }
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
}
