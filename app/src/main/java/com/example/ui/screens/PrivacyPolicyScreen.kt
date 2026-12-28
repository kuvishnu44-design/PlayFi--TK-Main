package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.PrivacyTip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.components.SubtleHairlineDivider
import com.example.ui.theme.CharcoalSurface
import com.example.ui.theme.PlayFiBlue
import com.example.ui.theme.PlusJakartaSans
import com.example.ui.theme.SubtleDivider
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.util.PlayFiAppInfo

private data class PolicySection(
    val title: String,
    val paragraphs: List<String> = emptyList(),
    val bullets: List<String> = emptyList(),
)

/**
 * Dedicated Privacy Policy screen documenting PlayFi's verified on-device storage,
 * declared permissions, media access, backup/sharing behaviour, and Tek Infine contact details.
 */
@Composable
fun PrivacyPolicyScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appInfo = remember(context) { PlayFiAppInfo.resolve(context) }

    val sections = remember(appInfo.appDisplayName, appInfo.brandName) {
        listOf(
            PolicySection(
                title = "1. Overview",
                paragraphs = listOf(
                    "This Privacy Policy explains how ${appInfo.appDisplayName}, developed under the parent brand ${appInfo.brandName}, accesses media, stores preferences, and handles permissions on your Android device (Android 10 and newer).",
                    "PlayFi operates as a local media player. It does not require an account, login, or sign-up to use any feature.",
                ),
            ),
            PolicySection(
                title = "2. Data Collection & Network Access",
                paragraphs = listOf(
                    "PlayFi does not declare the Android INTERNET permission and does not transmit your media files, playlists, AudioFX presets, or listening history to ${appInfo.brandName} or external servers.",
                    "This version of PlayFi does not integrate advertising SDKs, analytics SDKs, or third-party crash-reporting services.",
                ),
                bullets = listOf(
                    "No personal identifiers (name, phone number, contacts, or location) are collected.",
                    "No microphone or camera data is recorded or accessed.",
                    "The in-app Cast panel currently stores only a local device selection state in memory and does not establish network connections or stream data over the internet.",
                ),
            ),
            PolicySection(
                title = "3. On-Device Data Storage",
                paragraphs = listOf(
                    "To preserve your library organization, playback resume position, and AudioFX settings across sessions, PlayFi saves app data locally in private Android SharedPreferences storage (MODE_PRIVATE):",
                ),
                bullets = listOf(
                    "Playback session: last played audio/video IDs, playback resume positions, active queue items and metadata, shuffle/repeat/direction modes, playback speed, and pause/stop state.",
                    "Audio Library: recent audio order, custom audio playlists, and any external audio folder URI and label you select.",
                    "Video Library: recent video order, favorite media IDs, deleted item IDs hidden from library lists, custom video playlists, and any external video folder URI and label you select.",
                    "AudioFX preferences: active audio output destination, EQ, Sub Bass, Reverb, Treble, Channel, and Adjust settings, default destination profiles, and custom saved presets.",
                ),
            ),
            PolicySection(
                title = "4. Media Access & File Management",
                paragraphs = listOf(
                    "PlayFi reads metadata (such as title, duration, format, resolution, folder, and file size) from local audio and video files so they can be listed and played inside the app.",
                ),
                bullets = listOf(
                    "Device media scanning uses Android MediaStore after you grant media access permission.",
                    "Optional file or external folder imports (including SD card or USB folders) use the Android Storage Access Framework (OpenDocument / OpenDocumentTree), which grants access only to the items or folders you explicitly choose.",
                    "When you choose to delete a media item from inside PlayFi, the app invokes Android storage APIs (ContentResolver, DocumentsContract, or local file deletion) in accordance with Android 10+ scoped storage rules.",
                ),
            ),
            PolicySection(
                title = "5. Android Permissions Used",
                paragraphs = listOf(
                    "PlayFi declares only the permissions needed for local media playback and device protection:",
                ),
                bullets = listOf(
                    "READ_MEDIA_AUDIO & READ_MEDIA_VIDEO (Android 13+): discover and play local audio and video files.",
                    "READ_EXTERNAL_STORAGE (Android 12 and below): read local audio and video files on earlier Android versions.",
                    "FOREGROUND_SERVICE & FOREGROUND_SERVICE_MEDIA_PLAYBACK: continue audio playback reliably in the background with media controls.",
                    "POST_NOTIFICATIONS (Android 13+): show playback notification controls while audio plays in the background.",
                    "WAKE_LOCK: prevent audio dropouts when the device screen turns off.",
                    "DETECT_SCREEN_RECORDING (Android 15+ normal permission; local virtual-display check on Android 10\u201314): detect active screen recording so PlayFi can mute its own playback output.",
                ),
            ),
            PolicySection(
                title = "6. Internal Audio Protection During Screen Recording",
                paragraphs = listOf(
                    "PlayFi sets android:allowAudioPlaybackCapture=\"false\" and ALLOW_CAPTURE_BY_NONE to prevent other apps and screen recorders from capturing its internal playback audio on Android 10 and newer.",
                    "When active screen recording is detected, PlayFi locally mutes its own audio and video output without pausing playback and without disabling your microphone or other device audio.",
                ),
            ),
            PolicySection(
                title = "7. Backup & Data Sharing",
                paragraphs = listOf(
                    "${appInfo.brandName} does not sell, rent, or share your data with third parties. However, two standard Android platform behaviors may apply:",
                ),
                bullets = listOf(
                    "Android Auto Backup: android:allowBackup=\"true\" is enabled in the app manifest. If system backup is turned on in your Android device settings, Android may back up PlayFi's local preferences, playlists, and AudioFX settings to your configured device backup account (such as Google Backup).",
                    "System Share Sheet: When you tap Share on a media item, PlayFi launches Android's share sheet (Intent.ACTION_SEND) with read access to that specific item so you can send it to an app of your choice. Any receiving app handles the shared item under its own privacy policy.",
                ),
            ),
            PolicySection(
                title = "8. Your Controls & Data Deletion",
                bullets = listOf(
                    "You can revoke media or notification permissions at any time from Android System Settings.",
                    "You can permanently remove all locally stored playlists, presets, playback history, and settings by clearing PlayFi's app storage in Android Settings or uninstalling the app.",
                ),
            ),
            PolicySection(
                title = "9. Children's Privacy & Policy Updates",
                paragraphs = listOf(
                    "PlayFi does not knowingly collect personal information from children or adults.",
                    "We may update this Privacy Policy when new features or permissions are added. Any update will be reflected by the Last Updated date shown above and included in future app releases.",
                ),
            ),
        )
    }

    BackHandler(onBack = onBack)

    Box(
        modifier = modifier
            .fillMaxSize()
            .playFiCobaltBackdrop()
            .testTag("privacy_policy_screen"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars),
        ) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(62.dp)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("privacy_policy_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = TextPrimary,
                        modifier = Modifier.size(23.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.privacy_policy_title),
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontFamily = PlusJakartaSans,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SubtleHairlineDivider()

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 640.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // Header card
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = CharcoalSurface.copy(alpha = 0.9f),
                        border = BorderStroke(1.dp, SubtleDivider),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = PlayFiBlue.copy(alpha = 0.14f),
                                modifier = Modifier.size(44.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Outlined.PrivacyTip,
                                        contentDescription = null,
                                        tint = PlayFiBlue,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = appInfo.appDisplayName,
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontFamily = PlusJakartaSans,
                                        color = TextPrimary,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                                Text(
                                    text = "${appInfo.brandName} • ${
                                        stringResource(
                                            R.string.privacy_policy_updated_label,
                                            appInfo.updatedDate,
                                        )
                                    }",
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = PlusJakartaSans,
                                        color = TextSecondary,
                                        fontSize = 11.5.sp,
                                    ),
                                    modifier = Modifier.testTag("privacy_policy_updated_date"),
                                )
                            }
                        }
                    }

                    // Policy sections
                    sections.forEach { section ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = CharcoalSurface.copy(alpha = 0.85f),
                            border = BorderStroke(1.dp, SubtleDivider),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = section.title,
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontFamily = PlusJakartaSans,
                                        color = TextPrimary,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.5.sp,
                                    ),
                                )
                                section.paragraphs.forEach { paragraph ->
                                    Text(
                                        text = paragraph,
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = PlusJakartaSans,
                                            color = TextSecondary,
                                            lineHeight = 19.sp,
                                            fontSize = 13.sp,
                                        ),
                                    )
                                }
                                section.bullets.forEach { bullet ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.Top,
                                    ) {
                                        Text(
                                            text = "•",
                                            color = PlayFiBlue,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 14.sp,
                                            modifier = Modifier.padding(end = 8.dp, top = 0.dp),
                                        )
                                        Text(
                                            text = bullet,
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontFamily = PlusJakartaSans,
                                                color = TextSecondary,
                                                lineHeight = 18.5.sp,
                                                fontSize = 12.75.sp,
                                            ),
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Contact card
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { PlayFiAppInfo.openContactEmail(context, appInfo.contactEmail) }
                            .testTag("privacy_policy_contact_email_button"),
                        shape = RoundedCornerShape(16.dp),
                        color = CharcoalSurface.copy(alpha = 0.9f),
                        border = BorderStroke(1.dp, PlayFiBlue.copy(alpha = 0.35f)),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "10. Contact Us",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontFamily = PlusJakartaSans,
                                    color = TextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.5.sp,
                                ),
                            )
                            Text(
                                text = "If you have questions about this Privacy Policy or how ${appInfo.appDisplayName} handles local media and permissions, please contact ${appInfo.brandName}:",
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = PlusJakartaSans,
                                    color = TextSecondary,
                                    lineHeight = 19.sp,
                                    fontSize = 13.sp,
                                ),
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Outlined.Email,
                                    contentDescription = null,
                                    tint = PlayFiBlue,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "${appInfo.brandName} — ${appInfo.contactEmail}",
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = PlusJakartaSans,
                                        color = PlayFiBlue,
                                        fontWeight = FontWeight.SemiBold,
                                        textDecoration = TextDecoration.Underline,
                                        fontSize = 13.sp,
                                    ),
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        }
    }
}
