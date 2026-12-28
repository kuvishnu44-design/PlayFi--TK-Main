package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PrivacyTip
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.audio.AdjustPosition
import com.example.audio.AdjustState
import com.example.audio.AudioFxConfig
import com.example.audio.AudioFxDestination
import com.example.audio.AudioFxElement
import com.example.audio.AudioFxPreset
import com.example.audio.AudioOutputRoute
import com.example.audio.BuiltInPresets
import com.example.audio.ChannelMode
import com.example.audio.EqualizerState
import com.example.audio.ReverbState
import com.example.ui.components.PlayFiMenuAppInfoFooter
import com.example.ui.components.SubtleHairlineDivider
import com.example.ui.theme.CharcoalBackground
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.CharcoalSurfaceVariant
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.PlusJakartaSans
import com.example.ui.theme.SubtleDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Full-screen PlayFi AudioFX interface matching the supplied reference layout:
 *  - Top bar: Back, PlayFi logo, active AudioFX toggle pill, Overflow menu
 *  - Swipeable top preset capsule (< Normal + Reverb >) + Save button
 *  - 11-column graphic equalizer (GAIN, 42Hz..16KHz, -20..+20 dB) with live DSP values & smooth drag/tap
 *  - Swipeable element navigation capsule (Reverb | Sub | Treble | Channel | Adjust)
 *  - Independent controls for the selected element (NO main bottom nav widget, NO clutter)
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AudioFxScreen(
    config: AudioFxConfig,
    presets: List<AudioFxPreset>,
    activeElement: AudioFxElement,
    activeDestination: AudioFxDestination,
    activeOutputRoute: AudioOutputRoute = AudioOutputRoute.UNKNOWN,
    onBack: () -> Unit,
    onToggleMaster: () -> Unit,
    onSelectPreset: (AudioFxPreset) -> Unit,
    onUpdateCustomPreset: (String) -> Unit,
    onRenameCustomPreset: (String, String) -> Boolean,
    onUpdateEqGain: (Float) -> Unit,
    onUpdateEqBand: (Int, Float) -> Unit,
    onSelectElement: (AudioFxElement) -> Unit,
    onToggleReverb: () -> Unit = {},
    onSelectReverbAlgorithm: (Int) -> Unit = {},
    onUpdateReverbVolume: (Float) -> Unit = {},
    onUpdateReverbDistance: (Float) -> Unit = {},
    onUpdateReverbSpread: (Float) -> Unit = {},
    onToggleSub: () -> Unit,
    onToggleMonoSub: () -> Unit = {},
    onUpdateSubVolume: (Float) -> Unit,
    onUpdateSub32Hz: (Float) -> Unit,
    onUpdateSub42Hz: (Float) -> Unit,
    onUpdateSub52Hz: (Float) -> Unit,
    onToggleTreble: () -> Unit,
    onUpdateTrebleGain: (Float) -> Unit,
    onToggleChannel: () -> Unit,
    onSelectChannelMode: (ChannelMode) -> Unit,
    onToggleAdjust: () -> Unit,
    onSelectAdjustPosition: (AdjustPosition) -> Unit,
    onOpenSaveDialog: () -> Unit,
    onResetAudioFx: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenPrivacyPolicy: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    BackHandler { onBack() }

    val presetListState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var menuExpanded by remember { mutableStateOf(false) }
    var presetMenuTargetId by remember { mutableStateOf<String?>(null) }
    var renameTarget by remember { mutableStateOf<AudioFxPreset?>(null) }

    LaunchedEffect(config.selectedPresetId, activeDestination, activeOutputRoute, presets) {
        val selectedIndex = presets.indexOfFirst { it.id == config.selectedPresetId }
        if (selectedIndex >= 0) {
            if (config.selectedPresetId != BuiltInPresets.FLAT_ID) {
                presetListState.scrollToItem(selectedIndex)
            }
        } else if (presets.isNotEmpty()) {
            presetListState.scrollToItem(0)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .playFiCobaltBackdrop()
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .testTag("audiofx_screen"),
    ) {
        // 1. Top Toolbar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp)
                .padding(start = 4.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.testTag("audiofx_back_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                    tint = TextPrimary,
                    modifier = Modifier.size(24.dp),
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_playfi_mark),
                    contentDescription = stringResource(R.string.cd_playfi_logo),
                    modifier = Modifier.size(24.dp),
                    contentScale = ContentScale.Fit,
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = TextPrimary, fontWeight = FontWeight.Bold)) {
                            append(stringResource(R.string.brand_play))
                        }
                        withStyle(SpanStyle(color = PlayFiBlue, fontWeight = FontWeight.Bold)) {
                            append(stringResource(R.string.brand_fi))
                        }
                    },
                    fontFamily = PlusJakartaSans,
                    fontSize = 21.sp,
                    letterSpacing = (-0.4).sp,
                )
            }

            if (activeOutputRoute != AudioOutputRoute.UNKNOWN) {
                val routeText = when (activeOutputRoute) {
                    AudioOutputRoute.WIRED_OR_USB -> "Wired/USB"
                    AudioOutputRoute.INBUILT_SPEAKER -> "Speaker"
                    AudioOutputRoute.OTHER_EXTERNAL -> "External • Off"
                    AudioOutputRoute.UNKNOWN -> ""
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = Color(0x55040A16),
                    border = BorderStroke(
                        1.dp,
                        if (activeOutputRoute == AudioOutputRoute.OTHER_EXTERNAL) SubtleDivider else PlayFiBlue.copy(alpha = 0.55f),
                    ),
                    modifier = Modifier
                        .padding(end = 6.dp)
                        .testTag("audiofx_output_route_badge"),
                ) {
                    Text(
                        text = routeText,
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = if (activeOutputRoute == AudioOutputRoute.OTHER_EXTERNAL) TextSecondary else TextPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            // Active AudioFX pill toggle (master DSP bypass)
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(bounded = false, radius = 36.dp),
                        onClick = onToggleMaster,
                    )
                    .padding(horizontal = 4.dp)
                    .testTag("audiofx_master_pill"),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = Color(0x55040A16),
                    border = BorderStroke(1.dp, if (config.masterEnabled) PlayFiBlue else SubtleDivider),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.GraphicEq,
                            contentDescription = null,
                            tint = if (config.masterEnabled) TextPrimary else TextSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = stringResource(R.string.action_audio_fx),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = PlusJakartaSans,
                                fontWeight = FontWeight.SemiBold,
                                color = if (config.masterEnabled) TextPrimary else TextSecondary,
                                fontSize = 11.sp,
                                lineHeight = 12.sp,
                            ),
                        )
                    }
                }
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.testTag("audiofx_overflow_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.action_menu),
                        tint = TextPrimary,
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    containerColor = CharcoalSurfaceVariant,
                ) {
                    DropdownMenuItem(
                        text = { Text("Save AudioFX Preset", color = TextPrimary) },
                        leadingIcon = { Icon(Icons.Outlined.Save, contentDescription = null, tint = PlayFiBlue) },
                        onClick = {
                            menuExpanded = false
                            onOpenSaveDialog()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Reset AudioFX", color = TextPrimary) },
                        leadingIcon = { Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = TextSecondary) },
                        onClick = {
                            menuExpanded = false
                            onResetAudioFx()
                        },
                    )
                    SubtleHairlineDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_about), color = TextPrimary) },
                        leadingIcon = { Icon(Icons.Outlined.Info, contentDescription = null, tint = TextSecondary) },
                        onClick = {
                            menuExpanded = false
                            onOpenAbout()
                        },
                        modifier = Modifier.testTag("audiofx_menu_item_about"),
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_privacy_policy), color = TextPrimary) },
                        leadingIcon = { Icon(Icons.Outlined.PrivacyTip, contentDescription = null, tint = TextSecondary) },
                        onClick = {
                            menuExpanded = false
                            onOpenPrivacyPolicy()
                        },
                        modifier = Modifier.testTag("audiofx_menu_item_privacy_policy"),
                    )
                    SubtleHairlineDivider()
                    PlayFiMenuAppInfoFooter()
                }
            }
        }

        // 2. Top Preset Bar: < [ Normal + Reverb ... ] > | Save
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(34.dp)
                    .clip(CircleShape)
                    .clickable {
                        val target = (presetListState.firstVisibleItemIndex - 2).coerceAtLeast(0)
                        scope.launch { presetListState.animateScrollToItem(target) }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                    contentDescription = "Scroll presets left",
                    tint = TextPrimary,
                    modifier = Modifier.size(22.dp),
                )
            }

            Surface(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp),
                shape = RoundedCornerShape(50),
                color = Color(0x55040A16),
                border = BorderStroke(1.dp, Color(0x70FFFFFF)),
            ) {
                LazyRow(
                    state = presetListState,
                    modifier = Modifier.fillMaxSize().testTag("audiofx_preset_bar"),
                    verticalAlignment = Alignment.CenterVertically,
                    contentPadding = PaddingValues(horizontal = 2.dp),
                ) {
                    items(items = presets, key = { it.id }) { preset ->
                        val selected = preset.id == config.selectedPresetId
                        Box {
                            Box(
                                modifier = Modifier
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(if (selected) PlayFiBlue else Color.Transparent)
                                    .then(
                                        if (preset.isCustom) {
                                            Modifier.combinedClickable(
                                                onClick = { onSelectPreset(preset) },
                                                onLongClick = { presetMenuTargetId = preset.id },
                                            )
                                        } else {
                                            Modifier.clickable { onSelectPreset(preset) }
                                        },
                                    )
                                    .padding(horizontal = 12.dp)
                                    .testTag("preset_${preset.id}"),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (preset.showCompatibilityIcons) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    ) {
                                        Text(
                                            text = preset.name,
                                            style = MaterialTheme.typography.labelLarge.copy(
                                                fontFamily = PlusJakartaSans,
                                                color = TextPrimary,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                fontSize = 13.sp,
                                            ),
                                            maxLines = 1,
                                        )
                                        if (preset.supportsAudio) {
                                            Icon(
                                                imageVector = Icons.Rounded.MusicNote,
                                                contentDescription = "Audio playback supported",
                                                tint = TextPrimary.copy(alpha = if (selected) 0.95f else 0.8f),
                                                modifier = Modifier
                                                    .size(13.dp)
                                                    .testTag("preset_${preset.id}_audio_icon"),
                                            )
                                        }
                                        if (preset.supportsVideo) {
                                            Icon(
                                                imageVector = Icons.Rounded.Videocam,
                                                contentDescription = "Video playback supported",
                                                tint = TextPrimary.copy(alpha = if (selected) 0.95f else 0.8f),
                                                modifier = Modifier
                                                    .size(13.dp)
                                                    .testTag("preset_${preset.id}_video_icon"),
                                            )
                                        }
                                        if (preset.supportsSpeaker) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                                                contentDescription = "Inbuilt Speaker supported",
                                                tint = TextPrimary.copy(alpha = if (selected) 0.95f else 0.8f),
                                                modifier = Modifier
                                                    .size(13.dp)
                                                    .testTag("preset_${preset.id}_speaker_icon"),
                                            )
                                        }
                                    }
                                } else {
                                    Text(
                                        text = preset.name,
                                        style = MaterialTheme.typography.labelLarge.copy(
                                            fontFamily = PlusJakartaSans,
                                            color = TextPrimary,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            fontSize = 13.sp,
                                        ),
                                        maxLines = 1,
                                    )
                                }
                            }
                            if (preset.isCustom) {
                                DropdownMenu(
                                    expanded = presetMenuTargetId == preset.id,
                                    onDismissRequest = { presetMenuTargetId = null },
                                    containerColor = CharcoalSurfaceVariant,
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.action_update), color = TextPrimary) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Rounded.Refresh,
                                                contentDescription = null,
                                                tint = PlayFiBlue,
                                            )
                                        },
                                        onClick = {
                                            presetMenuTargetId = null
                                            onUpdateCustomPreset(preset.id)
                                        },
                                        modifier = Modifier.testTag("preset_menu_update_${preset.id}"),
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.action_rename), color = TextPrimary) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.Edit,
                                                contentDescription = null,
                                                tint = TextSecondary,
                                            )
                                        },
                                        onClick = {
                                            presetMenuTargetId = null
                                            renameTarget = preset
                                        },
                                        modifier = Modifier.testTag("preset_menu_rename_${preset.id}"),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(34.dp)
                    .clip(CircleShape)
                    .clickable {
                        if (presets.isNotEmpty()) {
                            val target = (presetListState.firstVisibleItemIndex + 2).coerceAtMost(presets.lastIndex)
                            scope.launch { presetListState.animateScrollToItem(target) }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = "Scroll presets right",
                    tint = TextPrimary,
                    modifier = Modifier.size(22.dp),
                )
            }

            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(22.dp)
                    .background(Color(0x55FFFFFF)),
            )
            Spacer(modifier = Modifier.width(6.dp))

            // Save button on the right side of the preset bar
            Surface(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onOpenSaveDialog)
                    .testTag("audiofx_save_button"),
                shape = CircleShape,
                color = Color(0x55040A16),
                border = BorderStroke(1.dp, Color(0x99FFFFFF)),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Outlined.Save,
                        contentDescription = "Save AudioFX",
                        tint = TextPrimary,
                        modifier = Modifier.size(21.dp),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        renameTarget?.let { target ->
            RenamePresetDialog(
                preset = target,
                existingPresets = presets,
                onConfirmRename = { newName ->
                    val ok = onRenameCustomPreset(target.id, newName)
                    if (ok) renameTarget = null
                    ok
                },
                onDismiss = { renameTarget = null },
            )
        }

        // 3. Graphic Equalizer: 11 columns (GAIN, 42Hz .. 16KHz), range -20 dB .. +20 dB
        // Clean horizontal layout matching reference screenshot (NO left-side dB scale)
        GraphicEqualizerMatrix(
            gainDb = config.equalizer.gainDb,
            bandsDb = config.equalizer.bandsDb,
            enabled = config.masterEnabled && config.equalizer.enabled,
            onGainChange = onUpdateEqGain,
            onBandChange = onUpdateEqBand,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
        )

        Spacer(modifier = Modifier.height(12.dp))

        // 4. AudioFX Element Navigation Bar: Reverb | Sub | Treble | Channel | Adjust
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp)
                .height(44.dp),
            shape = RoundedCornerShape(50),
            color = Color(0x55040A16),
            border = BorderStroke(1.dp, Color(0x88FFFFFF)),
        ) {
            LazyRow(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("audiofx_element_nav"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                contentPadding = PaddingValues(horizontal = 2.dp),
            ) {
                items(items = AudioFxElement.entries, key = { it.name }) { element ->
                    val selected = element == activeElement
                    Box(
                        modifier = Modifier
                            .height(42.dp)
                            .clip(RoundedCornerShape(50))
                            .background(if (selected) PlayFiBlue else Color.Transparent)
                            .clickable { onSelectElement(element) }
                            .padding(horizontal = 11.dp)
                            .testTag("element_${element.name.lowercase()}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = element.label,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontFamily = PlusJakartaSans,
                                color = TextPrimary,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                fontSize = 12.5.sp,
                                letterSpacing = (-0.2).sp,
                            ),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        // 5. Selected Element Controls (scrollable cleanly for small phones, no main bottom nav widget)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when (activeElement) {
                AudioFxElement.REVERB -> ReverbControlsSection(
                    state = config.reverb,
                    masterEnabled = config.masterEnabled,
                    onToggleEnabled = onToggleReverb,
                    onSelectAlgorithm = onSelectReverbAlgorithm,
                    onVolumeChange = onUpdateReverbVolume,
                    onDistanceChange = onUpdateReverbDistance,
                    onSpreadChange = onUpdateReverbSpread,
                )

                AudioFxElement.SUB -> SubControlsSection(
                    state = config.sub,
                    masterEnabled = config.masterEnabled,
                    onToggleEnabled = onToggleSub,
                    onToggleMonoSub = onToggleMonoSub,
                    onVolumeChange = onUpdateSubVolume,
                    on32HzChange = onUpdateSub32Hz,
                    on42HzChange = onUpdateSub42Hz,
                    on52HzChange = onUpdateSub52Hz,
                )

                AudioFxElement.TREBLE -> TrebleControlsSection(
                    state = config.treble,
                    masterEnabled = config.masterEnabled,
                    onToggleEnabled = onToggleTreble,
                    onGainChange = onUpdateTrebleGain,
                )

                AudioFxElement.CHANNEL -> ChannelControlsSection(
                    state = config.channel,
                    masterEnabled = config.masterEnabled,
                    onToggleEnabled = onToggleChannel,
                    onSelectMode = onSelectChannelMode,
                )

                AudioFxElement.ADJUST -> AdjustControlsSection(
                    state = config.adjust,
                    masterEnabled = config.masterEnabled,
                    onToggleEnabled = onToggleAdjust,
                    onSelectPosition = onSelectAdjustPosition,
                )
            }
        }
    }
}

@Composable
private fun GraphicEqualizerMatrix(
    gainDb: Float,
    bandsDb: List<Float>,
    enabled: Boolean,
    onGainChange: (Float) -> Unit,
    onBandChange: (Int, Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val allValues = buildList {
        add(gainDb)
        for (i in 0 until EqualizerState.BAND_COUNT) {
            add(bandsDb.getOrElse(i) { 0f })
        }
    }

    Column(modifier = modifier) {
        // Numerical dB value readout row above each column
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
        ) {
            allValues.forEachIndexed { colIndex, db ->
                val rounded = db.roundToInt()
                val label = EqualizerState.COLUMN_LABELS[colIndex]
                Text(
                    text = "$rounded",
                    style = MaterialTheme.typography.labelLarge.copy(
                        color = if (enabled) TextPrimary else TextSecondary,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier
                        .weight(1f)
                        .clickable {
                            // Tapping numerical value resets band cleanly to 0 dB
                            if (colIndex == 0) onGainChange(0f) else onBandChange(colIndex - 1, 0f)
                        }
                        .semantics {
                            contentDescription = "$label value $rounded dB. Tap to reset."
                        },
                )
            }
        }

        // Precompute static brushes & cobalt segment colors once to avoid 450+ allocations per drag frame
        val dividerBrush = remember {
            Brush.verticalGradient(
                listOf(Color.Transparent, Color(0x380A7AFF), Color.Transparent),
            )
        }
        val activeAlpha = if (enabled) 1f else 0.35f
        val segmentColors = remember(activeAlpha) {
            Array(41) { s ->
                val distFromMid = kotlin.math.abs((s - 20).toFloat() / 20f)
                Color(
                    red = 0.02f,
                    green = 0.16f + (1f - distFromMid) * 0.24f,
                    blue = 0.42f + (1f - distFromMid) * 0.48f,
                    alpha = (0.34f + (1f - distFromMid) * 0.56f) * activeAlpha,
                )
            }
        }
        val activeBarColor = remember(activeAlpha) { Color(0xFFDCEBFF).copy(alpha = 0.94f * activeAlpha) }
        val zeroLineColor = remember(activeAlpha) { Color.White.copy(alpha = 0.92f * activeAlpha) }

        // 11-column segmented cobalt LED bar grid (-20 dB .. +20 dB)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(208.dp)
                .testTag("audiofx_eq_grid"),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            allValues.forEachIndexed { colIndex, db ->
                val label = EqualizerState.COLUMN_LABELS[colIndex]
                val currentRounded = db.roundToInt().coerceIn(-20, 20)
                val latestRounded by rememberUpdatedState(currentRounded)
                val latestOnGainChange by rememberUpdatedState(onGainChange)
                val latestOnBandChange by rememberUpdatedState(onBandChange)
                val updateDb: (Float) -> Unit = { next ->
                    val clampedInt = next.roundToInt().coerceIn(-20, 20)
                    if (clampedInt != latestRounded) {
                        val clamped = clampedInt.toFloat()
                        if (colIndex == 0) latestOnGainChange(clamped) else latestOnBandChange(colIndex - 1, clamped)
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .semantics {
                            contentDescription = "$label band"
                            stateDescription = "${db.roundToInt()} decibels"
                        }
                        .pointerInput(colIndex) {
                            detectTapGestures { offset ->
                                val frac = (offset.y / size.height).coerceIn(0f, 1f)
                                val mapped = EqualizerState.MAX_DB - frac * (EqualizerState.MAX_DB - EqualizerState.MIN_DB)
                                updateDb(mapped)
                            }
                        }
                        .pointerInput(colIndex) {
                            detectVerticalDragGestures { change, _ ->
                                change.consume()
                                val frac = (change.position.y / size.height).coerceIn(0f, 1f)
                                val mapped = EqualizerState.MAX_DB - frac * (EqualizerState.MAX_DB - EqualizerState.MIN_DB)
                                updateDb(mapped)
                            }
                        },
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val totalSegments = 41 // 20 above 0 dB, 1 zero line at 20, 20 below 0 dB
                        val midIndex = 20
                        val gap = 1.6.dp.toPx()
                        val segHeight = (size.height - gap * (totalSegments - 1)) / totalSegments
                        val rounded = currentRounded

                        for (s in 0 until totalSegments) {
                            val top = s * (segHeight + gap)
                            val levelFromCenter = midIndex - s // +20 down to -20
                            val isZeroLine = s == midIndex

                            val isActiveBar = when {
                                rounded > 0 && levelFromCenter in 1..rounded -> true
                                rounded < 0 && s > midIndex && (s - midIndex) <= (-rounded) -> true
                                else -> false
                            }

                            drawRect(
                                color = if (isActiveBar) activeBarColor else segmentColors[s],
                                topLeft = Offset(0f, top),
                                size = Size(size.width, segHeight),
                            )

                            if (isZeroLine) {
                                drawRect(
                                    color = zeroLineColor,
                                    topLeft = Offset(0f, top - gap * 0.2f),
                                    size = Size(size.width, segHeight + gap * 0.4f),
                                )
                            }
                        }

                        // subtle column hairline glow divider
                        drawLine(
                            brush = dividerBrush,
                            start = Offset(size.width, 0f),
                            end = Offset(size.width, size.height),
                            strokeWidth = 0.8.dp.toPx(),
                        )
                    }
                }
            }
        }

        // Frequency labels centered beneath each column
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
        ) {
            EqualizerState.COLUMN_LABELS.forEach { label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = if (enabled) TextPrimary else TextSecondary,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.2).sp,
                    ),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ReverbControlsSection(
    state: ReverbState,
    masterEnabled: Boolean,
    onToggleEnabled: () -> Unit,
    onSelectAlgorithm: (Int) -> Unit,
    onVolumeChange: (Float) -> Unit,
    onDistanceChange: (Float) -> Unit,
    onSpreadChange: (Float) -> Unit,
) {
    val active = masterEnabled && state.enabled
    val selectedAlgorithm = com.example.audio.PlayFiReverbAlgorithm.fromId(state.algorithmId)
    val algorithms = com.example.audio.PlayFiReverbAlgorithm.entries

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.audio_fx_reverb_mechanism),
            style = MaterialTheme.typography.titleMedium.copy(color = TextPrimary),
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = state.enabled,
            onCheckedChange = { onToggleEnabled() },
            colors = SwitchDefaults.colors(
                checkedThumbColor = TextPrimary,
                checkedTrackColor = PlayFiBlue,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = CharcoalSurfaceVariant,
            ),
            modifier = Modifier.testTag("reverb_toggle_switch"),
        )
    }

    Spacer(modifier = Modifier.height(2.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.audio_fx_reverb_preset),
            style = MaterialTheme.typography.labelLarge.copy(color = TextSecondary),
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "${selectedAlgorithm.roomSizePercent.roundToInt()}% · ${String.format(java.util.Locale.US, "%.2f", selectedAlgorithm.decaySeconds)}s · ${selectedAlgorithm.dampingPercent.roundToInt()}%",
            style = MaterialTheme.typography.labelSmall.copy(
                color = if (active) TextPrimary else TextSecondary,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
    Spacer(modifier = Modifier.height(4.dp))
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        algorithms.chunked(3).forEach { rowAlgos ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowAlgos.forEach { algo ->
                    val selected = algo.id == selectedAlgorithm.id
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable(enabled = masterEnabled) { onSelectAlgorithm(algo.id) }
                            .testTag("reverb_algorithm_${algo.id}"),
                        shape = RoundedCornerShape(14.dp),
                        color = if (selected && active) PlayFiBlue else Color(0x55040A16),
                        border = BorderStroke(
                            1.dp,
                            when {
                                selected && active -> Color(0xAAFFFFFF)
                                selected -> TextSecondary
                                else -> SubtleDivider
                            },
                        ),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = algo.displayName,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    color = if (active || selected) TextPrimary else TextSecondary,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    fontSize = 11.sp,
                                ),
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
    Spacer(modifier = Modifier.height(4.dp))

    AudioFxParamSlider(
        label = stringResource(R.string.audio_fx_reverb_volume),
        valueText = "${state.volumePercent.roundToInt()}%",
        value = state.volumePercent,
        valueRange = ReverbState.MIN_PERCENT..ReverbState.MAX_PERCENT,
        enabled = active,
        onValueChange = onVolumeChange,
        testTag = "reverb_volume_slider",
    )
    AudioFxParamSlider(
        label = stringResource(R.string.audio_fx_reverb_distance),
        valueText = "${state.distancePercent.roundToInt()}%",
        value = state.distancePercent,
        valueRange = ReverbState.MIN_PERCENT..ReverbState.MAX_PERCENT,
        enabled = active,
        onValueChange = onDistanceChange,
        testTag = "reverb_distance_slider",
    )
    AudioFxParamSlider(
        label = stringResource(R.string.audio_fx_reverb_spread),
        valueText = "${state.spreadPercent.roundToInt()}%",
        value = state.spreadPercent,
        valueRange = ReverbState.MIN_PERCENT..ReverbState.MAX_PERCENT,
        enabled = active,
        onValueChange = onSpreadChange,
        testTag = "reverb_spread_slider",
    )

    Spacer(modifier = Modifier.height(2.dp))
    Text(
        text = stringResource(
            if (active) R.string.audio_fx_reverb_active_desc else R.string.audio_fx_reverb_bypassed_desc,
        ),
        style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
    )
}

@Composable
private fun SubControlsSection(
    state: com.example.audio.SubState,
    masterEnabled: Boolean,
    onToggleEnabled: () -> Unit,
    onToggleMonoSub: () -> Unit,
    onVolumeChange: (Float) -> Unit,
    on32HzChange: (Float) -> Unit,
    on42HzChange: (Float) -> Unit,
    on52HzChange: (Float) -> Unit,
) {
    val active = masterEnabled && state.enabled

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Sub Bass",
            style = MaterialTheme.typography.titleMedium.copy(color = TextPrimary),
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = state.enabled,
            onCheckedChange = { onToggleEnabled() },
            colors = SwitchDefaults.colors(
                checkedThumbColor = TextPrimary,
                checkedTrackColor = PlayFiBlue,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = CharcoalSurfaceVariant,
            ),
            modifier = Modifier.testTag("sub_toggle_switch"),
        )
    }

    AudioFxParamSlider(
        label = "Volume",
        valueText = formatDb(state.volumeDb),
        value = state.volumeDb,
        valueRange = com.example.audio.SubState.MIN_VOLUME_DB..com.example.audio.SubState.MAX_VOLUME_DB,
        enabled = active,
        onValueChange = onVolumeChange,
        testTag = "sub_volume_slider",
    )
    AudioFxParamSlider(
        label = "32 Hz",
        valueText = formatDb(state.gain32HzDb),
        value = state.gain32HzDb,
        valueRange = com.example.audio.SubState.MIN_GAIN_DB..com.example.audio.SubState.MAX_GAIN_DB,
        enabled = active,
        onValueChange = on32HzChange,
        testTag = "sub_32hz_slider",
    )
    AudioFxParamSlider(
        label = "42 Hz",
        valueText = formatDb(state.gain42HzDb),
        value = state.gain42HzDb,
        valueRange = com.example.audio.SubState.MIN_GAIN_DB..com.example.audio.SubState.MAX_GAIN_DB,
        enabled = active,
        onValueChange = on42HzChange,
        testTag = "sub_42hz_slider",
    )
    AudioFxParamSlider(
        label = "52 Hz",
        valueText = formatDb(state.gain52HzDb),
        value = state.gain52HzDb,
        valueRange = com.example.audio.SubState.MIN_GAIN_DB..com.example.audio.SubState.MAX_GAIN_DB,
        enabled = active,
        onValueChange = on52HzChange,
        testTag = "sub_52hz_slider",
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Mono Sub",
            style = MaterialTheme.typography.titleSmall.copy(
                color = if (active) TextPrimary else TextSecondary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            ),
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = state.monoSubEnabled,
            onCheckedChange = { onToggleMonoSub() },
            enabled = active,
            colors = SwitchDefaults.colors(
                checkedThumbColor = TextPrimary,
                checkedTrackColor = PlayFiBlue,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = CharcoalSurfaceVariant,
                disabledCheckedThumbColor = TextSecondary,
                disabledCheckedTrackColor = PlayFiBlue.copy(alpha = 0.35f),
                disabledUncheckedThumbColor = TextSecondary.copy(alpha = 0.5f),
                disabledUncheckedTrackColor = CharcoalSurfaceVariant.copy(alpha = 0.5f),
            ),
            modifier = Modifier.testTag("sub_mono_toggle_switch"),
        )
    }
}

@Composable
private fun TrebleControlsSection(
    state: com.example.audio.TrebleState,
    masterEnabled: Boolean,
    onToggleEnabled: () -> Unit,
    onGainChange: (Float) -> Unit,
) {
    val active = masterEnabled && state.enabled

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Treble",
            style = MaterialTheme.typography.titleMedium.copy(color = TextPrimary),
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = state.enabled,
            onCheckedChange = { onToggleEnabled() },
            colors = SwitchDefaults.colors(
                checkedThumbColor = TextPrimary,
                checkedTrackColor = PlayFiBlue,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = CharcoalSurfaceVariant,
            ),
            modifier = Modifier.testTag("treble_toggle_switch"),
        )
    }

    AudioFxParamSlider(
        label = "Gain",
        valueText = formatDb(state.gainDb),
        value = state.gainDb,
        valueRange = com.example.audio.TrebleState.MIN_DB..com.example.audio.TrebleState.MAX_DB,
        enabled = active,
        onValueChange = onGainChange,
        testTag = "treble_gain_slider",
    )
}

@Composable
private fun ChannelControlsSection(
    state: com.example.audio.ChannelState,
    masterEnabled: Boolean,
    onToggleEnabled: () -> Unit,
    onSelectMode: (ChannelMode) -> Unit,
) {
    val active = masterEnabled && state.enabled

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Channel Output",
            style = MaterialTheme.typography.titleMedium.copy(color = TextPrimary),
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = state.enabled,
            onCheckedChange = { onToggleEnabled() },
            colors = SwitchDefaults.colors(
                checkedThumbColor = TextPrimary,
                checkedTrackColor = PlayFiBlue,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = CharcoalSurfaceVariant,
            ),
            modifier = Modifier.testTag("channel_toggle_switch"),
        )
    }

    Spacer(modifier = Modifier.height(6.dp))

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp),
        shape = RoundedCornerShape(50),
        color = Color(0x55040A16),
        border = BorderStroke(1.dp, if (active) Color(0x88FFFFFF) else SubtleDivider),
    ) {
        Row(modifier = Modifier.fillMaxSize()) {
            ChannelMode.entries.forEach { mode ->
                val selected = state.mode == mode
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clip(RoundedCornerShape(50))
                        .background(if (selected && active) PlayFiBlue else Color.Transparent)
                        .clickable(enabled = masterEnabled) { onSelectMode(mode) }
                        .testTag("channel_mode_${mode.name.lowercase()}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = mode.label,
                        style = MaterialTheme.typography.labelLarge.copy(
                            color = if (active) TextPrimary else TextSecondary,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                    )
                }
            }
        }
    }
    Spacer(modifier = Modifier.height(6.dp))
    Text(
        text = if (state.mode == ChannelMode.STEREO) {
            "Clean left/right stereo separation with stable imaging."
        } else {
            "Phase-safe equal-energy mono downmix (L + R)."
        },
        style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
    )
}

@Composable
private fun AdjustControlsSection(
    state: AdjustState,
    masterEnabled: Boolean,
    onToggleEnabled: () -> Unit,
    onSelectPosition: (AdjustPosition) -> Unit,
) {
    val active = masterEnabled && state.enabled

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Adjust Balance",
            style = MaterialTheme.typography.titleMedium.copy(color = TextPrimary),
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = state.enabled,
            onCheckedChange = { onToggleEnabled() },
            colors = SwitchDefaults.colors(
                checkedThumbColor = TextPrimary,
                checkedTrackColor = PlayFiBlue,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = CharcoalSurfaceVariant,
            ),
            modifier = Modifier.testTag("adjust_toggle_switch"),
        )
    }

    Spacer(modifier = Modifier.height(6.dp))

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp),
        shape = RoundedCornerShape(50),
        color = Color(0x55040A16),
        border = BorderStroke(1.dp, if (active) Color(0x88FFFFFF) else SubtleDivider),
    ) {
        Row(modifier = Modifier.fillMaxSize().testTag("adjust_position_toggle")) {
            AdjustPosition.entries.forEach { position ->
                val selected = state.position == position
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clip(RoundedCornerShape(50))
                        .background(if (selected && active) PlayFiBlue else Color.Transparent)
                        .clickable(enabled = masterEnabled) { onSelectPosition(position) }
                        .testTag("adjust_position_${position.name.lowercase()}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = position.label,
                        style = MaterialTheme.typography.labelLarge.copy(
                            color = if (active) TextPrimary else TextSecondary,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                    )
                }
            }
        }
    }

    Spacer(modifier = Modifier.height(10.dp))

    // Subtle visual L — C — R position indicator rail
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val indicatorColor = if (active) PlayFiBlue else TextSecondary.copy(alpha = 0.45f)
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(14.dp)
                .padding(horizontal = 24.dp),
        ) {
            val y = size.height / 2f
            drawLine(
                color = Color(0x55C7CFD9),
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 2.dp.toPx(),
            )
            // Tick marks at L, C, R
            val positions = listOf(0f, size.width / 2f, size.width)
            positions.forEach { x ->
                drawCircle(
                    color = Color(0x88FFFFFF),
                    radius = 2.5.dp.toPx(),
                    center = Offset(x, y),
                )
            }
            val activeX = when (state.position) {
                AdjustPosition.LEFT -> 0f
                AdjustPosition.CENTER -> size.width / 2f
                AdjustPosition.RIGHT -> size.width
            }
            drawCircle(
                color = indicatorColor,
                radius = 6.dp.toPx(),
                center = Offset(activeX, y),
            )
            drawCircle(
                color = if (active) TextPrimary else TextSecondary,
                radius = 2.5.dp.toPx(),
                center = Offset(activeX, y),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("L", style = MaterialTheme.typography.labelSmall.copy(color = if (active && state.position == AdjustPosition.LEFT) TextPrimary else TextSecondary))
            Text("C", style = MaterialTheme.typography.labelSmall.copy(color = if (active && state.position == AdjustPosition.CENTER) TextPrimary else TextSecondary))
            Text("R", style = MaterialTheme.typography.labelSmall.copy(color = if (active && state.position == AdjustPosition.RIGHT) TextPrimary else TextSecondary))
        }
    }

    Spacer(modifier = Modifier.height(6.dp))

    Text(
        text = when (state.position) {
            AdjustPosition.LEFT -> "Focuses audio output to the left channel (L)."
            AdjustPosition.CENTER -> "Balanced output centered evenly between left and right."
            AdjustPosition.RIGHT -> "Focuses audio output to the right channel (R)."
        },
        style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
    )
}

@Composable
private fun AudioFxParamSlider(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onValueChange: (Float) -> Unit,
    testTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall.copy(
                color = if (enabled) TextPrimary else TextSecondary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            ),
            modifier = Modifier.width(80.dp),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
        val currentRounded = value.roundToInt()
        Slider(
            value = value,
            onValueChange = { raw ->
                val snapped = raw.roundToInt().toFloat().coerceIn(valueRange.start, valueRange.endInclusive)
                if (snapped.roundToInt() != currentRounded) {
                    onValueChange(snapped)
                }
            },
            valueRange = valueRange,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = TextPrimary,
                activeTrackColor = PlayFiBlue,
                inactiveTrackColor = Color(0x99C7CFD9),
                disabledThumbColor = TextSecondary,
                disabledActiveTrackColor = PlayFiBlue.copy(alpha = 0.35f),
                disabledInactiveTrackColor = Color(0x44C7CFD9),
            ),
            modifier = Modifier
                .weight(1f)
                .testTag(testTag),
        )
        Text(
            text = valueText,
            style = MaterialTheme.typography.titleSmall.copy(
                color = if (enabled) TextPrimary else TextSecondary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            ),
            textAlign = TextAlign.End,
            modifier = Modifier.width(54.dp),
            maxLines = 1,
        )
    }
}

/**
 * Dialog shown when saving AudioFX presets and configurations to Audio, Video,
 * and/or Inbuilt Speaker. Output target choices appear strictly inside this Save dialog.
 */
@Composable
fun AudioFxSaveDialog(
    activeDestination: AudioFxDestination,
    customPresets: List<AudioFxPreset>,
    allPresets: List<AudioFxPreset>,
    selectedPresetId: String,
    customDefaultDestinations: Set<AudioFxDestination> = emptySet(),
    onSaveAudioFx: (rawName: String, destinations: Set<AudioFxDestination>, saveAsDefault: Boolean) -> Unit,
    onSelectPreset: (AudioFxPreset) -> Unit,
    onUpdateCustomPreset: (String) -> Unit,
    onRenameCustomPreset: (String, String) -> Boolean,
    onDismiss: () -> Unit,
) {
    var presetName by remember { mutableStateOf("") }
    val activePreset = remember(selectedPresetId, allPresets) {
        allPresets.firstOrNull { it.id == selectedPresetId }
    }
    var saveAsDefault by remember(selectedPresetId) {
        mutableStateOf(false)
    }
    var selectedDestinations by remember(activeDestination, selectedPresetId, activePreset) {
        mutableStateOf(
            activePreset?.compatibleDestinations?.takeIf { it.isNotEmpty() }
                ?: setOf(activeDestination),
        )
    }
    fun toggleDestinationSelection(dest: AudioFxDestination, checked: Boolean) {
        selectedDestinations = if (!checked) {
            selectedDestinations - dest
        } else if (saveAsDefault) {
            // Save as default applies strictly to one destination at a time.
            setOf(dest)
        } else {
            selectedDestinations + dest
        }
    }
    var renameTarget by remember { mutableStateOf<AudioFxPreset?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        title = {
            Text("Save AudioFX Preset", style = MaterialTheme.typography.titleMedium)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Save current AudioFX preset for:",
                    style = MaterialTheme.typography.labelLarge.copy(color = TextPrimary),
                )

                AudioFxDestination.entries.forEach { dest ->
                    val isChecked = dest in selectedDestinations
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isChecked) Color(0x260A7AFF) else CharcoalBackground,
                        border = BorderStroke(1.dp, if (isChecked) PlayFiBlue else SubtleDivider),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { toggleDestinationSelection(dest, !isChecked) }
                                .padding(start = 4.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = isChecked,
                                onCheckedChange = { checked -> toggleDestinationSelection(dest, checked) },
                                colors = CheckboxDefaults.colors(
                                    checkedColor = PlayFiBlue,
                                    uncheckedColor = TextSecondary,
                                    checkmarkColor = TextPrimary,
                                ),
                                modifier = Modifier.testTag("save_target_checkbox_${dest.key}"),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = dest.label,
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        color = if (isChecked) PlayFiBlue else TextPrimary,
                                    ),
                                )
                                if (dest in customDefaultDestinations) {
                                    Text(
                                        text = stringResource(R.string.audio_fx_default_saved_badge),
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            color = PlayFiBlue,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        modifier = Modifier.testTag("default_badge_${dest.key}"),
                                    )
                                }
                            }
                            TextButton(
                                onClick = { onSaveAudioFx(presetName, setOf(dest), saveAsDefault) },
                                modifier = Modifier.testTag("save_${dest.key}"),
                            ) {
                                Text("Save", color = PlayFiBlue, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                val selectedComboLabel = remember(selectedDestinations) {
                    val hasA = AudioFxDestination.AUDIO in selectedDestinations
                    val hasV = AudioFxDestination.VIDEO in selectedDestinations
                    val hasS = AudioFxDestination.SPEAKER in selectedDestinations
                    when {
                        hasA && hasV && hasS -> "Audio & Video & Inbuilt Speaker"
                        hasA && hasV -> "Audio & Video"
                        hasA && hasS -> "Audio & Inbuilt Speaker"
                        hasV && hasS -> "Video & Inbuilt Speaker"
                        hasA -> "Audio only"
                        hasV -> "Video only"
                        hasS -> "Inbuilt Speaker only"
                        else -> "Select at least one destination"
                    }
                }
                Text(
                    text = "Compatibility: $selectedComboLabel",
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = if (selectedDestinations.isNotEmpty()) PlayFiBlue else TextSecondary,
                        fontWeight = FontWeight.Medium,
                    ),
                    modifier = Modifier.testTag("save_dialog_compatibility_summary"),
                )

                // "Save as default" option applies strictly to a single destination at a time
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (saveAsDefault) Color(0x260A7AFF) else CharcoalBackground,
                    border = BorderStroke(1.dp, if (saveAsDefault) PlayFiBlue else SubtleDivider),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("save_as_default_row"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val next = !saveAsDefault
                                saveAsDefault = next
                                if (next && selectedDestinations.size > 1) {
                                    selectedDestinations = setOf(
                                        if (activeDestination in selectedDestinations) activeDestination
                                        else selectedDestinations.first(),
                                    )
                                }
                            }
                            .padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = saveAsDefault,
                            onCheckedChange = { next ->
                                saveAsDefault = next
                                if (next && selectedDestinations.size > 1) {
                                    selectedDestinations = setOf(
                                        if (activeDestination in selectedDestinations) activeDestination
                                        else selectedDestinations.first(),
                                    )
                                }
                            },
                            colors = CheckboxDefaults.colors(
                                checkedColor = PlayFiBlue,
                                uncheckedColor = TextSecondary,
                                checkmarkColor = TextPrimary,
                            ),
                            modifier = Modifier.testTag("save_as_default_checkbox"),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.audio_fx_save_as_default),
                                style = MaterialTheme.typography.titleSmall.copy(
                                    color = if (saveAsDefault) PlayFiBlue else TextPrimary,
                                    fontWeight = FontWeight.Medium,
                                ),
                            )
                            Text(
                                text = stringResource(R.string.audio_fx_save_as_default_hint),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    color = TextSecondary,
                                ),
                            )
                        }
                    }
                }

                SubtleHairlineDivider()

                Text(
                    text = "Preset Name (optional)",
                    style = MaterialTheme.typography.labelLarge.copy(color = TextPrimary),
                )
                OutlinedTextField(
                    value = presetName,
                    onValueChange = { presetName = it },
                    placeholder = {
                        Text("Custom preset name…", color = TextSecondary, fontSize = 13.sp)
                    },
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
                        .testTag("custom_preset_name_input"),
                )

                if (customPresets.isNotEmpty()) {
                    SubtleHairlineDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.audio_fx_saved_presets),
                            style = MaterialTheme.typography.labelLarge.copy(color = TextPrimary),
                        )
                        Text(
                            text = stringResource(R.string.audio_fx_preset_long_press_hint),
                            style = MaterialTheme.typography.labelSmall.copy(color = TextSecondary),
                        )
                    }

                    customPresets.forEach { preset ->
                        val isSelected = preset.id == selectedPresetId
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (isSelected) Color(0x260A7AFF) else CharcoalBackground,
                            border = BorderStroke(1.dp, if (isSelected) PlayFiBlue else SubtleDivider),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("saved_preset_row_${preset.id}"),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectPreset(preset) }
                                    .padding(start = 12.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = preset.name,
                                        style = MaterialTheme.typography.titleSmall.copy(
                                            color = if (isSelected) PlayFiBlue else TextPrimary,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = if (isSelected) {
                                            "Active • ${preset.playbackCategory.label}"
                                        } else {
                                            preset.playbackCategory.label
                                        },
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            color = if (isSelected) PlayFiBlue else TextSecondary,
                                        ),
                                    )
                                }
                                TextButton(
                                    onClick = { onUpdateCustomPreset(preset.id) },
                                    modifier = Modifier.testTag("update_preset_${preset.id}"),
                                ) {
                                    Text(
                                        text = stringResource(R.string.action_update),
                                        color = PlayFiBlue,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 12.sp,
                                    )
                                }
                                IconButton(
                                    onClick = { renameTarget = preset },
                                    modifier = Modifier.testTag("rename_preset_${preset.id}"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Edit,
                                        contentDescription = "${stringResource(R.string.action_rename)} ${preset.name}",
                                        tint = TextSecondary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_close), color = TextSecondary)
            }
        },
        confirmButton = {
            val canSave = selectedDestinations.isNotEmpty() || presetName.trim().isNotEmpty()
            TextButton(
                enabled = canSave,
                onClick = { onSaveAudioFx(presetName, selectedDestinations, saveAsDefault) },
                modifier = Modifier.testTag("audiofx_save_confirm_button"),
            ) {
                val confirmLabel = if (saveAsDefault) {
                    when {
                        selectedDestinations.size == 1 -> "Save Default (${selectedDestinations.first().shortLabel})"
                        selectedDestinations.size > 1 -> "Save Default (${selectedDestinations.size})"
                        else -> "Save as Default"
                    }
                } else {
                    when {
                        selectedDestinations.size == 1 -> "Save ${selectedDestinations.first().shortLabel}"
                        selectedDestinations.size > 1 -> "Save (${selectedDestinations.size})"
                        else -> "Save Preset"
                    }
                }
                Text(
                    confirmLabel,
                    color = if (canSave) PlayFiBlue else TextSecondary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
    )

    renameTarget?.let { target ->
        RenamePresetDialog(
            preset = target,
            existingPresets = allPresets,
            onConfirmRename = { newName ->
                val ok = onRenameCustomPreset(target.id, newName)
                if (ok) renameTarget = null
                ok
            },
            onDismiss = { renameTarget = null },
        )
    }
}

@Composable
private fun RenamePresetDialog(
    preset: AudioFxPreset,
    existingPresets: List<AudioFxPreset>,
    onConfirmRename: (String) -> Boolean,
    onDismiss: () -> Unit,
) {
    var name by remember(preset.id) { mutableStateOf(preset.name) }
    val trimmed = name.trim()
    val isDuplicate = trimmed.isNotEmpty() && existingPresets.any {
        it.id != preset.id && it.name.equals(trimmed, ignoreCase = true)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CharcoalSurface,
        modifier = Modifier.testTag("rename_preset_dialog"),
        title = {
            Text(stringResource(R.string.audio_fx_rename_preset_title), style = MaterialTheme.typography.titleMedium)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = {
                        Text(stringResource(R.string.audio_fx_rename_preset_hint), color = TextSecondary, fontSize = 13.sp)
                    },
                    isError = isDuplicate,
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
                        .testTag("rename_preset_input"),
                )
                if (isDuplicate) {
                    Text(
                        text = stringResource(R.string.audio_fx_preset_name_exists),
                        style = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.error),
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_close), color = TextSecondary)
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirmRename(trimmed) },
                enabled = trimmed.isNotEmpty() && !isDuplicate,
                modifier = Modifier.testTag("rename_preset_confirm_button"),
            ) {
                Text(
                    stringResource(R.string.action_rename),
                    color = if (trimmed.isNotEmpty() && !isDuplicate) PlayFiBlue else TextSecondary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
    )
}

private fun formatDb(db: Float): String {
    val r = db.roundToInt()
    return when {
        r > 0 -> "+$r dB"
        else -> "$r dB"
    }
}
