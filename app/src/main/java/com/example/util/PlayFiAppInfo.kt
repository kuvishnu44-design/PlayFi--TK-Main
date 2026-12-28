package com.example.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.content.pm.PackageInfoCompat
import com.example.BuildConfig
import com.example.R

/**
 * Runtime metadata and contact helpers for PlayFi by Tek Infine.
 * Version and updated date are resolved dynamically from Android package/build metadata.
 */
data class PlayFiAppMetadata(
    val appDisplayName: String,
    val brandName: String,
    val versionName: String,
    val versionCode: Long,
    val updatedDate: String,
    val contactEmail: String,
)

object PlayFiAppInfo {
    const val BRAND_NAME = "Tek Infine"
    const val APP_DISPLAY_NAME = "PlayFi \u2013 Audio & Video Player"
    const val CONTACT_EMAIL = "tekinfine@gmail.com"
    const val EMAIL_SUBJECT = "PlayFi \u2013 Audio & Video Player Support"

    fun resolve(context: Context): PlayFiAppMetadata {
        val packageInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
        }.getOrNull()

        val installedVersionName = packageInfo?.versionName?.takeIf { it.isNotBlank() }
            ?: BuildConfig.VERSION_NAME
        val installedVersionCode = packageInfo?.let {
            PackageInfoCompat.getLongVersionCode(it)
        } ?: BuildConfig.VERSION_CODE.toLong()

        val buildDate = BuildConfig.BUILD_DATE.takeIf { it.isNotBlank() } ?: "Unavailable"

        return PlayFiAppMetadata(
            appDisplayName = context.getString(R.string.brand_full_app_name),
            brandName = context.getString(R.string.brand_parent_name),
            versionName = installedVersionName,
            versionCode = installedVersionCode,
            updatedDate = buildDate,
            contactEmail = context.getString(R.string.brand_contact_email),
        )
    }

    fun openContactEmail(context: Context, email: String = CONTACT_EMAIL): Boolean {
        val safeEmail = email.trim().ifEmpty { CONTACT_EMAIL }
        val emailIntent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("mailto:$safeEmail")
            putExtra(Intent.EXTRA_EMAIL, arrayOf(safeEmail))
            putExtra(Intent.EXTRA_SUBJECT, EMAIL_SUBJECT)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(
                Intent.createChooser(
                    emailIntent,
                    context.getString(R.string.contact_email_chooser_title),
                ),
            )
            true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                context,
                context.getString(R.string.contact_no_email_app, safeEmail),
                Toast.LENGTH_SHORT,
            ).show()
            false
        } catch (_: Throwable) {
            Toast.makeText(
                context,
                context.getString(R.string.contact_no_email_app, safeEmail),
                Toast.LENGTH_SHORT,
            ).show()
            false
        }
    }
}
