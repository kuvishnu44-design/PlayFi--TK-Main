package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Business
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.PrivacyTip
import androidx.compose.material.icons.outlined.Verified
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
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

/**
 * Dedicated About screen displaying PlayFi branding, parent brand Tek Infine,
 * dynamic version and build update date, clickable contact email, and Privacy Policy link.
 */
@Composable
fun AboutScreen(
    onBack: () -> Unit,
    onOpenPrivacyPolicy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appInfo = remember(context) { PlayFiAppInfo.resolve(context) }
    val copyrightYear = remember(appInfo.updatedDate) {
        Regex("""\b(20\d{2})\b""").find(appInfo.updatedDate)?.value ?: "2026"
    }

    BackHandler(onBack = onBack)

    Box(
        modifier = modifier
            .fillMaxSize()
            .playFiCobaltBackdrop()
            .testTag("about_screen"),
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
                    modifier = Modifier.testTag("about_back_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = TextPrimary,
                        modifier = Modifier.size(23.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.about_screen_title),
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

            // Scrollable content
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 600.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    // Hero brand card
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        color = Color(0x88141A24),
                        border = BorderStroke(1.dp, SubtleDivider),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            PlayFiBlue.copy(alpha = 0.16f),
                                            Color.Transparent,
                                        ),
                                    ),
                                )
                                .padding(horizontal = 20.dp, vertical = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = Color(0xCC060C18),
                                border = BorderStroke(1.dp, PlayFiBlue.copy(alpha = 0.4f)),
                                modifier = Modifier.size(76.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Image(
                                        painter = painterResource(id = R.drawable.ic_playfi_mark),
                                        contentDescription = stringResource(R.string.cd_playfi_logo),
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.size(48.dp),
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(14.dp))

                            Text(
                                text = buildAnnotatedString {
                                    withStyle(
                                        SpanStyle(
                                            color = TextPrimary,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                    ) {
                                        append(stringResource(R.string.brand_play))
                                    }
                                    withStyle(
                                        SpanStyle(
                                            color = PlayFiBlue,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                    ) {
                                        append(stringResource(R.string.brand_fi))
                                    }
                                },
                                fontFamily = PlusJakartaSans,
                                fontSize = 26.sp,
                                letterSpacing = (-0.5).sp,
                            )

                            Spacer(modifier = Modifier.height(4.dp))

                            Text(
                                text = appInfo.appDisplayName,
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontFamily = PlusJakartaSans,
                                    color = TextPrimary,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.testTag("about_app_name"),
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            Surface(
                                shape = RoundedCornerShape(50.dp),
                                color = PlayFiBlue.copy(alpha = 0.14f),
                                border = BorderStroke(1.dp, PlayFiBlue.copy(alpha = 0.35f)),
                            ) {
                                Text(
                                    text = stringResource(R.string.brand_by_parent),
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontFamily = PlusJakartaSans,
                                        color = PlayFiBlue,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    modifier = Modifier
                                        .padding(horizontal = 12.dp, vertical = 5.dp)
                                        .testTag("about_brand_badge"),
                                )
                            }

                            Spacer(modifier = Modifier.height(14.dp))

                            Text(
                                text = stringResource(R.string.about_app_summary),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = PlusJakartaSans,
                                    color = TextSecondary,
                                    lineHeight = 19.sp,
                                ),
                                textAlign = TextAlign.Center,
                            )
                        }
                    }

                    // App Information Card
                    AboutSectionCard(title = stringResource(R.string.about_section_app_info)) {
                        AboutInfoRow(
                            icon = Icons.Outlined.Info,
                            label = stringResource(R.string.about_label_app_name),
                            value = appInfo.appDisplayName,
                        )
                        SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 14.dp))
                        AboutInfoRow(
                            icon = Icons.Outlined.Business,
                            label = stringResource(R.string.about_label_parent_brand),
                            value = appInfo.brandName,
                            valueTestTag = "about_parent_brand_value",
                        )
                        SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 14.dp))
                        AboutInfoRow(
                            icon = Icons.Outlined.Verified,
                            label = stringResource(R.string.about_label_version),
                            value = stringResource(
                                R.string.about_value_version_format,
                                appInfo.versionName,
                                appInfo.versionCode,
                            ),
                            valueTestTag = "about_version_value",
                        )
                        SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 14.dp))
                        AboutInfoRow(
                            icon = Icons.Outlined.CalendarToday,
                            label = stringResource(R.string.about_label_updated_date),
                            value = appInfo.updatedDate,
                            valueTestTag = "about_updated_date_value",
                        )
                        SubtleHairlineDivider(modifier = Modifier.padding(horizontal = 14.dp))
                        AboutInfoRow(
                            icon = Icons.Outlined.PhoneAndroid,
                            label = stringResource(R.string.about_label_compatibility),
                            value = stringResource(R.string.about_value_compatibility),
                        )
                    }

                    // Contact Card
                    AboutSectionCard(title = stringResource(R.string.about_section_contact)) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { PlayFiAppInfo.openContactEmail(context, appInfo.contactEmail) }
                                .padding(horizontal = 14.dp, vertical = 14.dp)
                                .testTag("about_contact_email_button"),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = PlayFiBlue.copy(alpha = 0.14f),
                                    modifier = Modifier.size(40.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Outlined.Email,
                                            contentDescription = null,
                                            tint = PlayFiBlue,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = appInfo.brandName,
                                        style = MaterialTheme.typography.titleSmall.copy(
                                            fontFamily = PlusJakartaSans,
                                            color = TextPrimary,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = appInfo.contactEmail,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontFamily = PlusJakartaSans,
                                            color = PlayFiBlue,
                                            fontWeight = FontWeight.Medium,
                                            textDecoration = TextDecoration.Underline,
                                        ),
                                        modifier = Modifier.testTag("about_contact_email_text"),
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = stringResource(R.string.about_contact_hint),
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = PlusJakartaSans,
                                            color = TextSecondary,
                                            fontSize = 11.5.sp,
                                        ),
                                    )
                                }
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = TextSecondary,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }

                    // Privacy Policy entry link
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable(onClick = onOpenPrivacyPolicy)
                            .testTag("about_open_privacy_policy_button"),
                        shape = RoundedCornerShape(16.dp),
                        color = CharcoalSurface.copy(alpha = 0.88f),
                        border = BorderStroke(1.dp, SubtleDivider),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = PlayFiBlue.copy(alpha = 0.14f),
                                modifier = Modifier.size(40.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Outlined.PrivacyTip,
                                        contentDescription = null,
                                        tint = PlayFiBlue,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.about_open_privacy_policy),
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontFamily = PlusJakartaSans,
                                        color = TextPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(R.string.about_privacy_policy_subtitle),
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontFamily = PlusJakartaSans,
                                        color = TextSecondary,
                                        fontSize = 11.5.sp,
                                    ),
                                )
                            }
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = TextSecondary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    Text(
                        text = stringResource(R.string.brand_copyright, copyrightYear),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = PlusJakartaSans,
                            color = TextSecondary,
                            fontSize = 11.5.sp,
                        ),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        }
    }
}

@Composable
private fun AboutSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge.copy(
                fontFamily = PlusJakartaSans,
                color = TextSecondary,
                fontWeight = FontWeight.SemiBold,
            ),
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = CharcoalSurface.copy(alpha = 0.88f),
            border = BorderStroke(1.dp, SubtleDivider),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                content()
            }
        }
    }
}

@Composable
private fun AboutInfoRow(
    icon: ImageVector,
    label: String,
    value: String,
    valueTestTag: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = TextSecondary,
            modifier = Modifier.size(19.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontFamily = PlusJakartaSans,
                color = TextSecondary,
                fontSize = 13.sp,
            ),
            modifier = Modifier.weight(0.9f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontFamily = PlusJakartaSans,
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
            ),
            textAlign = TextAlign.End,
            modifier = Modifier
                .weight(1.2f)
                .let { mod -> if (valueTestTag != null) mod.testTag(valueTestTag) else mod },
        )
    }
}
