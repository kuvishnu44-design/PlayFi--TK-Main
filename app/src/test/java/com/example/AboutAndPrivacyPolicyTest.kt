package com.example

import android.app.Application
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.ui.PlayFiViewModel
import com.example.ui.components.PlayFiTopBar
import com.example.ui.screens.AboutScreen
import com.example.ui.screens.PrivacyPolicyScreen
import com.example.ui.theme.PlayFiTheme
import com.example.util.PlayFiAppInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AboutAndPrivacyPolicyTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun appMetadataUsesBuildConfigAndTekInfineBranding() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val info = PlayFiAppInfo.resolve(context)

        assertEquals("PlayFi \u2013 Audio & Video Player", info.appDisplayName)
        assertEquals("Tek Infine", info.brandName)
        assertEquals("tekinfine@gmail.com", info.contactEmail)
        assertEquals(BuildConfig.VERSION_NAME, info.versionName)
        assertTrue(info.updatedDate.isNotBlank())
        assertEquals(BuildConfig.BUILD_DATE, info.updatedDate)
    }

    @Test
    fun topBarMenuShowsAboutPrivacyPolicyAndCompactFooter() {
        var aboutClicks = 0
        var privacyClicks = 0

        composeRule.setContent {
            PlayFiTheme(darkTheme = true) {
                PlayFiTopBar(
                    isCastConnected = false,
                    audioFxEnabled = true,
                    onSearchClick = {},
                    onCastClick = {},
                    onAudioFxClick = {},
                    onSleepTimerClick = {},
                    onSortClick = {},
                    onAboutClick = { aboutClicks++ },
                    onPrivacyPolicyClick = { privacyClicks++ },
                )
            }
        }

        composeRule.onNodeWithTag("header_menu_button").performClick()
        composeRule.onNodeWithTag("menu_item_about").assertIsDisplayed()
        composeRule.onNodeWithTag("menu_item_privacy_policy").assertIsDisplayed()
        composeRule.onNodeWithTag("menu_footer_app_info").assertIsDisplayed()
        composeRule.onNodeWithText("PlayFi \u2013 Audio & Video Player", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Tek Infine", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText(BuildConfig.BUILD_DATE, substring = true).assertIsDisplayed()

        composeRule.onNodeWithTag("menu_item_about").performClick()
        assertEquals(1, aboutClicks)

        composeRule.onNodeWithTag("header_menu_button").performClick()
        composeRule.onNodeWithTag("menu_item_privacy_policy").performClick()
        assertEquals(1, privacyClicks)
    }

    @Test
    fun aboutScreenDisplaysBrandMetadataLaunchesEmailAndNavigates() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        var backClicks = 0
        var privacyClicks = 0

        composeRule.setContent {
            PlayFiTheme(darkTheme = true) {
                AboutScreen(
                    onBack = { backClicks++ },
                    onOpenPrivacyPolicy = { privacyClicks++ },
                )
            }
        }

        composeRule.onNodeWithTag("about_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("about_app_name").assertIsDisplayed()
        composeRule.onNodeWithTag("about_brand_badge").assertIsDisplayed()
        composeRule.onNodeWithTag("about_parent_brand_value").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("about_version_value").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("about_updated_date_value").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("about_contact_email_button").performScrollTo().performClick()
        val launched = shadowOf(context).nextStartedActivity
        assertNotNull(launched)
        assertEquals(Intent.ACTION_CHOOSER, launched.action)
        val innerIntent = launched.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(innerIntent)
        assertEquals(Intent.ACTION_SENDTO, innerIntent?.action)
        assertEquals("mailto:tekinfine@gmail.com", innerIntent?.dataString)

        composeRule.onNodeWithTag("about_open_privacy_policy_button").performScrollTo().performClick()
        assertEquals(1, privacyClicks)

        composeRule.onNodeWithTag("about_back_button").performClick()
        assertEquals(1, backClicks)
    }

    @Test
    fun privacyPolicyScreenDisplaysAccurateDisclosuresAndHandlesBack() {
        var backClicks = 0

        composeRule.setContent {
            PlayFiTheme(darkTheme = true) {
                PrivacyPolicyScreen(onBack = { backClicks++ })
            }
        }

        composeRule.onNodeWithTag("privacy_policy_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("privacy_policy_updated_date").assertIsDisplayed()
        composeRule.onNodeWithText("does not declare the Android INTERNET permission", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("allowBackup", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("9. Contact Us", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("privacy_policy_contact_email_button")
            .performScrollTo()
            .assertIsDisplayed()

        // Ensure internal screen-recording security details are not disclosed publicly
        composeRule.onNodeWithText("DETECT_SCREEN_RECORDING", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("allowAudioPlaybackCapture", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("ALLOW_CAPTURE_BY_NONE", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("screen recording", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule.onNodeWithText("virtual-display", substring = true, ignoreCase = true).assertDoesNotExist()
        composeRule.onNodeWithText("mutes its own", substring = true, ignoreCase = true).assertDoesNotExist()

        composeRule.onNodeWithTag("privacy_policy_back_button").performClick()
        assertEquals(1, backClicks)
    }

    @Test
    fun viewModelNavigationPreservesReturnToAboutOrPreviousScreen() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val vm = PlayFiViewModel(context)

        assertFalse(vm.uiState.value.isAboutScreenVisible)
        assertFalse(vm.uiState.value.isPrivacyPolicyScreenVisible)

        vm.setAboutScreenVisible(true)
        assertTrue(vm.uiState.value.isAboutScreenVisible)
        assertFalse(vm.uiState.value.isPrivacyPolicyScreenVisible)

        vm.setPrivacyPolicyScreenVisible(true)
        assertTrue(vm.uiState.value.isAboutScreenVisible)
        assertTrue(vm.uiState.value.isPrivacyPolicyScreenVisible)

        // Closing Privacy Policy returns to About screen
        vm.setPrivacyPolicyScreenVisible(false)
        assertTrue(vm.uiState.value.isAboutScreenVisible)
        assertFalse(vm.uiState.value.isPrivacyPolicyScreenVisible)

        vm.setAboutScreenVisible(false)
        assertFalse(vm.uiState.value.isAboutScreenVisible)
    }
}
