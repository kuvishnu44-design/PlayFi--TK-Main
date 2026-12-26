package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.MediaItem
import com.example.model.VideoColorAdjustState
import com.example.ui.theme.DeepCobaltBlack
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.PlusJakartaSans
import com.example.ui.theme.SubtleDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlin.math.roundToInt

/**
 * Builds a live Compose ColorFilter combining enabled Brightness, Saturation,
 * Contrast, Vibrance, and gentle cross-API Smooth softening without affecting disabled controls.
 */
fun buildVideoColorFilter(state: VideoColorAdjustState): ColorFilter? {
    val brightnessOffset = if (state.brightnessEnabled) (state.brightness / 100f) * 105f else 0f
    val saturationFactor = if (state.saturationEnabled) (state.saturation / 100f).coerceIn(0f, 2f) else 1f
    val contrastFactor = if (state.contrastEnabled) (state.contrast / 100f).coerceIn(0f, 2f) else 1f
    val vibranceBoost = if (state.vibranceEnabled) (state.vibrance / 100f) else 0f
    val smoothAmount = if (state.smoothEnabled) (state.smooth / 100f).coerceIn(0f, 1f) else 0f

    if (
        brightnessOffset == 0f &&
        saturationFactor == 1f &&
        contrastFactor == 1f &&
        vibranceBoost == 0f &&
        smoothAmount == 0f
    ) {
        return null
    }

    // Combined saturation (vibrance adds clean perceptual saturation boost; smooth slightly softens harsh chroma)
    val effectiveSat = (saturationFactor + vibranceBoost * 0.55f - smoothAmount * 0.14f).coerceIn(0f, 2.5f)
    val satMatrix = ColorMatrix().apply { setToSaturation(effectiveSat) }

    // Smooth also gently eases micro-contrast so it works visibly even on API 24–30 where blur() is a no-op
    val effectiveContrast = (contrastFactor + vibranceBoost * 0.12f - smoothAmount * 0.18f).coerceIn(0f, 2.2f)
    val translate = (-0.5f * effectiveContrast + 0.5f) * 255f + brightnessOffset + smoothAmount * 8f

    val bcMatrix = ColorMatrix(
        floatArrayOf(
            effectiveContrast, 0f, 0f, 0f, translate,
            0f, effectiveContrast, 0f, 0f, translate,
            0f, 0f, effectiveContrast, 0f, translate,
            0f, 0f, 0f, 1f, 0f,
        ),
    )

    bcMatrix.timesAssign(satMatrix)
    return ColorFilter.colorMatrix(bcMatrix)
}

/**
 * Compact Colour Adjustment panel containing exactly the five requested controls
 * (Brightness, Saturation, Contrast, Vibrance, Smooth), each with an independent
 * toggle switch and slider adjustment control.
 */
@Composable
fun VideoColorAdjustPanel(
    state: VideoColorAdjustState,
    onUpdate: ((VideoColorAdjustState) -> VideoColorAdjustState) -> Unit,
    onReset: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .width(332.dp)
            .testTag("video_color_adjust_panel"),
        shape = RoundedCornerShape(10.dp),
        color = DeepCobaltBlack.copy(alpha = 0.88f),
        border = BorderStroke(1.dp, SubtleDivider),
    ) {
        Column(
            modifier = Modifier
                .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 10.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Colour Adjustment",
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontFamily = PlusJakartaSans,
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                TextButton(
                    onClick = onReset,
                    modifier = Modifier.testTag("color_adjust_reset_button"),
                ) {
                    Text(
                        text = "Reset",
                        color = PlayFiBlue,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("color_adjust_close_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close colour adjustment",
                        tint = TextPrimary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            SubtleHairlineDivider(modifier = Modifier.padding(end = 8.dp, bottom = 4.dp))

            ColorAdjustRow(
                label = "Brightness",
                checked = state.brightnessEnabled,
                value = state.brightness,
                valueRange = -100f..100f,
                valueText = formatSigned(state.brightness),
                onToggle = { onUpdate { it.copy(brightnessEnabled = !it.brightnessEnabled) } },
                onValueChange = { v -> onUpdate { it.copy(brightnessEnabled = true, brightness = v) } },
                testTagPrefix = "adjust_brightness",
            )

            ColorAdjustRow(
                label = "Saturation",
                checked = state.saturationEnabled,
                value = state.saturation,
                valueRange = 0f..200f,
                valueText = "${state.saturation.roundToInt()}%",
                onToggle = { onUpdate { it.copy(saturationEnabled = !it.saturationEnabled) } },
                onValueChange = { v -> onUpdate { it.copy(saturationEnabled = true, saturation = v) } },
                testTagPrefix = "adjust_saturation",
            )

            ColorAdjustRow(
                label = "Contrast",
                checked = state.contrastEnabled,
                value = state.contrast,
                valueRange = 0f..200f,
                valueText = "${state.contrast.roundToInt()}%",
                onToggle = { onUpdate { it.copy(contrastEnabled = !it.contrastEnabled) } },
                onValueChange = { v -> onUpdate { it.copy(contrastEnabled = true, contrast = v) } },
                testTagPrefix = "adjust_contrast",
            )

            ColorAdjustRow(
                label = "Vibrance",
                checked = state.vibranceEnabled,
                value = state.vibrance,
                valueRange = -100f..100f,
                valueText = formatSigned(state.vibrance),
                onToggle = { onUpdate { it.copy(vibranceEnabled = !it.vibranceEnabled) } },
                onValueChange = { v -> onUpdate { it.copy(vibranceEnabled = true, vibrance = v) } },
                testTagPrefix = "adjust_vibrance",
            )

            ColorAdjustRow(
                label = "Smooth",
                checked = state.smoothEnabled,
                value = state.smooth,
                valueRange = 0f..100f,
                valueText = "${state.smooth.roundToInt()}%",
                onToggle = { onUpdate { it.copy(smoothEnabled = !it.smoothEnabled) } },
                onValueChange = { v -> onUpdate { it.copy(smoothEnabled = true, smooth = v) } },
                testTagPrefix = "adjust_smooth",
            )
        }
    }
}

@Composable
private fun ColorAdjustRow(
    label: String,
    checked: Boolean,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    valueText: String,
    onToggle: () -> Unit,
    onValueChange: (Float) -> Unit,
    testTagPrefix: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                color = if (checked) TextPrimary else TextSecondary,
                fontSize = 12.sp,
                fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
            ),
            modifier = Modifier.width(66.dp),
            maxLines = 1,
        )
        Box(
            modifier = Modifier.width(48.dp),
            contentAlignment = Alignment.Center,
        ) {
            Switch(
                checked = checked,
                onCheckedChange = { onToggle() },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = TextPrimary,
                    checkedTrackColor = PlayFiBlue,
                    uncheckedThumbColor = TextSecondary,
                    uncheckedTrackColor = Color(0x44FFFFFF),
                    uncheckedBorderColor = Color.Transparent,
                ),
                modifier = Modifier
                    .scale(0.68f)
                    .testTag("${testTagPrefix}_toggle"),
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            enabled = checked,
            colors = SliderDefaults.colors(
                thumbColor = TextPrimary,
                activeTrackColor = PlayFiBlue,
                inactiveTrackColor = Color(0x55FFFFFF),
                disabledThumbColor = TextSecondary.copy(alpha = 0.6f),
                disabledActiveTrackColor = PlayFiBlue.copy(alpha = 0.3f),
                disabledInactiveTrackColor = Color(0x33FFFFFF),
            ),
            modifier = Modifier
                .weight(1f)
                .height(28.dp)
                .testTag("${testTagPrefix}_slider"),
        )
        Text(
            text = valueText,
            style = MaterialTheme.typography.labelSmall.copy(
                color = if (checked) TextPrimary else TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            ),
            textAlign = TextAlign.End,
            modifier = Modifier.width(38.dp),
            maxLines = 1,
        )
    }
}

/**
 * Compact slide-in video playlist overlay aligned with the deep navy/black theme.
 */
@Composable
fun VideoPlaylistPanel(
    videos: List<MediaItem>,
    currentVideoId: String,
    onSelectVideo: (MediaItem) -> Unit,
    onToggleFavorite: (String) -> Unit = {},
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .width(292.dp)
            .fillMaxHeight()
            .testTag("video_playlist_panel"),
        shape = RoundedCornerShape(topStart = 10.dp, bottomStart = 10.dp),
        color = DeepCobaltBlack.copy(alpha = 0.90f),
        border = BorderStroke(1.dp, SubtleDivider),
    ) {
        Column(modifier = Modifier.padding(top = 6.dp, bottom = 8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Playlist (${videos.size})",
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontFamily = PlusJakartaSans,
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("video_playlist_close_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close playlist",
                        tint = TextPrimary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            SubtleHairlineDivider()

            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
            ) {
                items(items = videos, key = { "pl_${it.id}" }) { item ->
                    val isCurrent = item.id == currentVideoId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (isCurrent) PlayFiBlue.copy(alpha = 0.16f) else Color.Transparent)
                            .clickable { onSelectVideo(item) }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .testTag("playlist_item_${item.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .width(76.dp)
                                .aspectRatio(16f / 9f)
                                .clip(RoundedCornerShape(4.dp)),
                        ) {
                            MediaThumbnailImage(
                                item = item,
                                contentDescription = item.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.matchParentSize(),
                            )
                            if (isCurrent) {
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .background(DeepCobaltBlack.copy(alpha = 0.45f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.PlayArrow,
                                        contentDescription = "Now playing",
                                        tint = PlayFiBlue,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.labelLarge.copy(
                                    color = if (isCurrent) PlayFiBlue else TextPrimary,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "${item.format}${item.resolution?.let { " • $it" } ?: ""} • ${item.duration}",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    color = TextSecondary,
                                    fontSize = 10.5.sp,
                                ),
                                maxLines = 1,
                            )
                        }
                        UniversalMediaOverflowButton(
                            item = item,
                            onToggleFavorite = onToggleFavorite,
                            onAddToPlaylist = onAddToPlaylist,
                            onRequestDelete = onRequestDelete,
                            iconSize = 18.dp,
                            testTagPrefix = "vplayer_pl_overflow",
                        )
                    }
                }
            }
        }
    }
}

private fun formatSigned(value: Float): String {
    val r = value.roundToInt()
    return if (r > 0) "+$r" else "$r"
}
