package com.anod.appwatcher.details

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.anod.appwatcher.R
import com.anod.appwatcher.compose.Amber800
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.AppSource
import com.anod.appwatcher.database.entities.source
import com.anod.appwatcher.releases.ReleaseRepository
import com.anod.appwatcher.releases.ReleaseHost
import info.anodsplace.framework.content.InstalledApps

private fun formatVersionText(
    versionName: String,
    versionNumber: Int,
    newVersionNumber: Int,
    context: Context
): String {
    if (newVersionNumber > 0) {
        return context.getString(R.string.version_updated_text, versionName, versionNumber, newVersionNumber)
    }
    return context.getString(R.string.version_text, versionName, versionNumber)
}

data class AppItemState(val color: Color, val text: String, val installed: Boolean, val showRecent: Boolean)

internal fun Context.releaseVersion(appId: String, tag: String): String {
    val host = (ReleaseRepository.fromId(appId)?.host ?: ReleaseHost.GitHub).label
    return if (tag.isBlank()) getString(R.string.release_none, host) else getString(R.string.release_version, host, tag)
}

@Composable
fun rememberAppItemState(
    app: App,
    recentFlag: Boolean,
    packageInfo: InstalledApps.Info,
    isPackageEnabled: Boolean,
    textColor: Color = MaterialTheme.colorScheme.onSurface,
    primaryColor: Color = MaterialTheme.colorScheme.primary
): AppItemState {
    val context = LocalContext.current
    return remember(app, recentFlag, packageInfo, isPackageEnabled, textColor, primaryColor, context) {
        calcAppItemState(
            app, recentFlag, textColor, primaryColor, packageInfo, isPackageEnabled, context
        )
    }
}

internal fun calcAppItemState(
    app: App,
    recentFlag: Boolean,
    textColor: Color,
    primaryColor: Color,
    packageInfo: InstalledApps.Info,
    isPackageEnabled: Boolean,
    context: Context
): AppItemState {
    var color = textColor
    var installed = false
    val text = when {
        app.source == AppSource.ReleaseFeed -> {
            if (app.status == App.STATUS_UPDATED || recentFlag) color = primaryColor
            context.releaseVersion(app.appId, app.versionName)
        }

        packageInfo.isInstalled && !isPackageEnabled -> {
            installed = true
            context.getString(
                R.string.installed_disabled_version,
                packageInfo.versionName,
                packageInfo.versionCode
            )
        }

        app.versionNumber == 0 -> {
            color = Amber800
            context.getString(R.string.updates_not_available)
        }

        packageInfo.isInstalled -> {
            installed = true
            when {
                app.versionNumber > packageInfo.versionCode -> {
                    color = Amber800
                    formatVersionText(
                        packageInfo.versionName, packageInfo.versionCode, app.versionNumber, context
                    )
                }

                app.status == App.STATUS_UPDATED || recentFlag -> {
                    color = primaryColor
                    formatVersionText(packageInfo.versionName, packageInfo.versionCode, 0, context)
                }

                else -> {
                    formatVersionText(packageInfo.versionName, packageInfo.versionCode, 0, context)
                }
            }
        } else -> {
            if (app.status == App.STATUS_UPDATED || recentFlag) {
                color = primaryColor
            }
            if (app.price.isFree) {
                context.getString(R.string.free)
            } else {
                app.price.text
            }
        }
    }

    val showRecent = when {
        app.status == App.STATUS_UPDATED || recentFlag -> true
        else -> false
    }

    return AppItemState(color, text, installed, showRecent)
}