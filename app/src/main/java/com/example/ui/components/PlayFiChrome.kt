package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.OndemandVideo
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.PrivacyTip
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Sort
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.model.MediaItem
import com.example.model.PlayFiTab
import com.example.util.PlayFiAppInfo
import androidx.compose.ui.graphics.Color
import com.example.ui.theme.CharcoalBackground
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.DockBackground
import com.example.ui.theme.DockBorder
import com.example.ui.theme.DurationBadgeBackground
import com.example.ui.theme.FavoriteHeartRed
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.PlusJakartaSans
import com.example.ui.theme.SubtleDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

/**
 * Very thin, low-visibility hairline separator required between list items and sections.
 */
@Composable
fun SubtleHairlineDivider(
    modifier: Modifier = Modifier,
) {
    HorizontalDivider(
        modifier = modifier,
        thickness = 0.6.dp,
        color = SubtleDivider,
    )
}

/**
 * Original PlayFi top header bar:
 * - Left: Original PlayFi logo mark + PlayFi wordmark
 * - Right: Search, Cast, AudioFX pill, and Menu icons
 */
@Composable
fun PlayFiTopBar(
    isCastConnected: Boolean,
    audioFxEnabled: Boolean,
    onSearchClick: () -> Unit,
    onCastClick: () -> Unit,
    onAudioFxClick: () -> Unit,
    onSleepTimerClick: () -> Unit,
    onSortClick: () -> Unit,
    onAboutClick: () -> Unit,
    onPrivacyPolicyClick: () -> Unit = {},
    showBackButton: Boolean = false,
    onBackClick: () -> Unit = {},
    transparentBackground: Boolean = true,
    stackedAudioFx: Boolean = false,
    hideAudioFxInOverflow: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(if (transparentBackground) Color.Transparent else CharcoalBackground)
            .windowInsetsPadding(WindowInsets.statusBars),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(62.dp)
                .padding(start = if (showBackButton) 4.dp else 16.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showBackButton) {
                IconButton(
                    onClick = onBackClick,
                    modifier = Modifier.testTag("header_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = TextPrimary,
                        modifier = Modifier.size(23.dp),
                    )
                }
            }

            // Original PlayFi logo lockup on left
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_playfi_mark),
                    contentDescription = stringResource(R.string.cd_playfi_logo),
                    modifier = Modifier.size(if (showBackButton) 22.dp else 28.dp),
                    contentScale = ContentScale.Fit,
                )
                Spacer(modifier = Modifier.width(if (showBackButton) 5.dp else 8.dp))
                Text(
                    text = buildAnnotatedString {
                        withStyle(
                            SpanStyle(
                                color = TextPrimary,
                                fontWeight = FontWeight.Bold,
                            )
                        ) {
                            append(stringResource(R.string.brand_play))
                        }
                        withStyle(
                            SpanStyle(
                                color = PlayFiBlue,
                                fontWeight = FontWeight.Bold,
                            )
                        ) {
                            append(stringResource(R.string.brand_fi))
                        }
                    },
                    fontFamily = PlusJakartaSans,
                    fontSize = if (showBackButton) 19.sp else 21.sp,
                    letterSpacing = (-0.4).sp,
                    maxLines = 1,
                )
            }

            // Right actions: Search, Cast, AudioFX pill, Menu
            IconButton(
                onClick = onSearchClick,
                modifier = Modifier.testTag("header_search_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Search,
                    contentDescription = stringResource(R.string.action_search),
                    tint = TextPrimary,
                    modifier = Modifier.size(23.dp),
                )
            }

            IconButton(
                onClick = onCastClick,
                modifier = Modifier.testTag("header_cast_button"),
            ) {
                Icon(
                    imageVector = if (isCastConnected) Icons.Rounded.CastConnected else Icons.Outlined.Cast,
                    contentDescription = stringResource(R.string.action_cast),
                    tint = if (isCastConnected) PlayFiBlue else TextPrimary,
                    modifier = Modifier.size(22.dp),
                )
            }

            // AudioFX button maintaining a 48dp minimum interactive touch target
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(bounded = false, radius = 36.dp),
                        onClick = onAudioFxClick,
                    )
                    .padding(horizontal = 2.dp)
                    .testTag("header_audiofx_button"),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(if (stackedAudioFx) 8.dp else 50.dp),
                    color = if (transparentBackground) Color(0x55040A16) else CharcoalSurface,
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (audioFxEnabled) PlayFiBlue else SubtleDivider,
                    ),
                ) {
                    if (stackedAudioFx) {
                        Column(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.GraphicEq,
                                contentDescription = null,
                                tint = if (audioFxEnabled) PlayFiBlue else TextSecondary,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = stringResource(R.string.action_audio_fx),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = PlusJakartaSans,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextPrimary,
                                    fontSize = 10.sp,
                                    lineHeight = 11.sp,
                                ),
                                maxLines = 1,
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.GraphicEq,
                                contentDescription = null,
                                tint = if (audioFxEnabled) PlayFiBlue else TextSecondary,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.action_audio_fx),
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = PlusJakartaSans,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextPrimary,
                                    fontSize = 12.sp,
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.testTag("header_menu_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.action_menu),
                        tint = TextPrimary,
                        modifier = Modifier.size(22.dp),
                    )
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    containerColor = CharcoalSurfaceVariant,
                ) {
                    if (!hideAudioFxInOverflow) {
                        DropdownMenuItem(
                            text = { Text("AudioFX Equalizer", color = TextPrimary) },
                            leadingIcon = {
                                Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = PlayFiBlue)
                            },
                            onClick = {
                                menuExpanded = false
                                onAudioFxClick()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Sort Media", color = TextPrimary) },
                        leadingIcon = {
                            Icon(Icons.Rounded.Sort, contentDescription = null, tint = TextSecondary)
                        },
                        onClick = {
                            menuExpanded = false
                            onSortClick()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Sleep Timer", color = TextPrimary) },
                        leadingIcon = {
                            Icon(Icons.Rounded.Bedtime, contentDescription = null, tint = TextSecondary)
                        },
                        onClick = {
                            menuExpanded = false
                            onSleepTimerClick()
                        },
                    )
                    SubtleHairlineDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_about), color = TextPrimary) },
                        leadingIcon = {
                            Icon(Icons.Outlined.Info, contentDescription = null, tint = TextSecondary)
                        },
                        onClick = {
                            menuExpanded = false
                            onAboutClick()
                        },
                        modifier = Modifier.testTag("menu_item_about"),
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_privacy_policy), color = TextPrimary) },
                        leadingIcon = {
                            Icon(Icons.Outlined.PrivacyTip, contentDescription = null, tint = TextSecondary)
                        },
                        onClick = {
                            menuExpanded = false
                            onPrivacyPolicyClick()
                        },
                        modifier = Modifier.testTag("menu_item_privacy_policy"),
                    )
                    SubtleHairlineDivider()
                    PlayFiMenuAppInfoFooter()
                }
            }
        }
        if (!transparentBackground) {
            SubtleHairlineDivider()
        }
    }
}

/**
 * Compact app information footer rendered at the bottom of PlayFi navigation menus.
 */
@Composable
fun PlayFiMenuAppInfoFooter(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appInfo = remember(context) { PlayFiAppInfo.resolve(context) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag("menu_footer_app_info"),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = appInfo.appDisplayName,
            style = MaterialTheme.typography.labelMedium.copy(
                fontFamily = PlusJakartaSans,
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.5.sp,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = appInfo.brandName,
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = PlusJakartaSans,
                color = PlayFiBlue,
                fontWeight = FontWeight.SemiBold,
                fontSize = 10.5.sp,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = stringResource(
                R.string.menu_footer_version_updated,
                appInfo.versionName,
                appInfo.updatedDate,
            ),
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = PlusJakartaSans,
                color = TextSecondary,
                fontSize = 10.sp,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Reusable section header with optional leading icon (e.g. heart for Favorites) and "See All >" blue link.
 */
@Composable
fun SectionHeaderRow(
    title: String,
    leadingIcon: ImageVector? = null,
    onSeeAllClick: (() -> Unit)? = null,
    seeAllTestTag: String = "see_all_button",
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = TextPrimary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (onSeeAllClick != null) {
            Row(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onSeeAllClick)
                    .padding(horizontal = 10.dp, vertical = 10.dp)
                    .testTag(seeAllTestTag),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.action_see_all),
                    style = MaterialTheme.typography.labelLarge.copy(
                        color = PlayFiBlue,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = PlayFiBlue,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/**
 * Subtle duration pill rendered at bottom-right of video thumbnails.
 */
@Composable
fun DurationBadge(
    duration: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(6.dp),
        color = DurationBadgeBackground,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = null,
                tint = TextPrimary,
                modifier = Modifier.size(12.dp),
            )
            Spacer(modifier = Modifier.width(2.dp))
            Text(
                text = duration,
                style = MaterialTheme.typography.labelSmall.copy(
                    color = TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp,
                ),
            )
        }
    }
}

/**
 * Overflow menu attached to every video and audio row.
 * Delegates to UniversalMediaOverflowButton with exact 8 entries in required order.
 */
@Composable
fun MediaItemOverflowButton(
    item: MediaItem,
    onPlay: (MediaItem) -> Unit = {},
    onToggleFavorite: (String) -> Unit,
    onAddToQueue: (MediaItem) -> Unit = {},
    onShowDetails: (String) -> Unit = {},
    onShare: (MediaItem) -> Unit = {},
    onAddToPlaylist: (MediaItem) -> Unit = {},
    onRequestDelete: (MediaItem) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    UniversalMediaOverflowButton(
        item = item,
        onToggleFavorite = onToggleFavorite,
        onAddToPlaylist = onAddToPlaylist,
        onRequestDelete = onRequestDelete,
        modifier = modifier,
    )
}

/**
 * PlayFi bottom navigation widget with EXACTLY four items:
 * Home, Audio, Video, Library.
 * Supports floating rounded dock styling on the Audio Player screen.
 */
@Composable
fun PlayFiBottomBar(
    currentTab: PlayFiTab,
    onTabSelected: (PlayFiTab) -> Unit,
    floatingDock: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val items = listOf(
        Triple(PlayFiTab.HOME, stringResource(R.string.nav_home), Pair(Icons.Filled.Home, Icons.Outlined.Home)),
        Triple(PlayFiTab.AUDIO_PLAYER, stringResource(R.string.nav_audio_player), Pair(Icons.Rounded.MusicNote, Icons.Outlined.MusicNote)),
        Triple(PlayFiTab.VIDEOS, stringResource(R.string.nav_videos), Pair(Icons.Outlined.OndemandVideo, Icons.Outlined.OndemandVideo)),
        Triple(PlayFiTab.LIBRARY, stringResource(R.string.nav_library), Pair(Icons.Filled.Folder, Icons.Outlined.Folder)),
    )

    if (floatingDock) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 12.dp),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = DockBackground,
                border = BorderStroke(1.dp, DockBorder),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(64.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items.forEach { (tab, label, iconPair) ->
                        val selected = tab == currentTab
                        val tint = if (selected) PlayFiBlue else TextPrimary
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(64.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(bounded = true, color = PlayFiBlue),
                                    onClick = { onTabSelected(tab) },
                                )
                                .testTag("nav_${tab.route}"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    imageVector = if (selected) iconPair.first else iconPair.second,
                                    contentDescription = label,
                                    tint = tint,
                                    modifier = Modifier.size(23.dp),
                                )
                                Spacer(modifier = Modifier.height(3.dp))
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        color = tint,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        fontSize = 11.5.sp,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (selected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .width(52.dp)
                                        .height(3.dp)
                                        .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp))
                                        .background(PlayFiBlue),
                                )
                            }
                        }
                    }
                }
            }
        }
    } else {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .background(DockBackground)
                .windowInsetsPadding(WindowInsets.navigationBars),
        ) {
            SubtleHairlineDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items.forEach { (tab, label, iconPair) ->
                    val selected = tab == currentTab
                    val tint = if (selected) PlayFiBlue else TextSecondary
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .height(64.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = ripple(bounded = true, color = PlayFiBlue),
                                onClick = { onTabSelected(tab) },
                            )
                            .testTag("nav_${tab.route}"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            imageVector = if (selected) iconPair.first else iconPair.second,
                            contentDescription = label,
                            tint = tint,
                            modifier = Modifier.size(24.dp),
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = tint,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 11.5.sp,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

