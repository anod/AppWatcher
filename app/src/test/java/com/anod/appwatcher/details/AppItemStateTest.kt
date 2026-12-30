package com.anod.appwatcher.details

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.anod.appwatcher.R
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.Price
import info.anodsplace.framework.content.InstalledApps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppItemStateTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun releaseFeedUpdateShowsTheReleaseTagInsteadOfAnAndroidVersionOrPrice() {
        val state = calcAppItemState(
            app = app(versionNumber = 42, status = App.STATUS_UPDATED).copy(
                appId = "github:owner/project",
                packageName = "github:owner/project",
                versionName = "v3-beta"
            ),
            recentFlag = false,
            textColor = Color.Black,
            primaryColor = Color.Blue,
            packageInfo = InstalledApps.Info(0, ""),
            isPackageEnabled = false,
            context = context
        )

        assertFalse(state.installed)
        assertTrue(state.showRecent)
        assertEquals(Color.Blue, state.color)
        assertEquals(context.getString(R.string.release_version, "GitHub", "v3-beta"), state.text)
    }

    @Test
    fun disabledInstalledAppDoesNotShowAvailableUpgrade() {
        val state = calcAppItemState(
            app = app(versionNumber = 200, status = App.STATUS_UPDATED),
            recentFlag = false,
            textColor = Color.Black,
            primaryColor = Color.Blue,
            packageInfo = InstalledApps.Info(versionCode = 100, versionName = "1.0"),
            isPackageEnabled = false,
            context = context
        )

        assertTrue(state.installed)
        assertTrue(state.showRecent)
        assertEquals(Color.Black, state.color)
        assertEquals(
            context.getString(R.string.installed_disabled_version, "1.0", 100),
            state.text
        )
    }

    @Test
    fun disabledInstalledAppShowsRecentFlagWithoutUpdatedStatus() {
        val state = calcAppItemState(
            app = app(versionNumber = 200, status = App.STATUS_NORMAL),
            recentFlag = true,
            textColor = Color.Black,
            primaryColor = Color.Blue,
            packageInfo = InstalledApps.Info(versionCode = 100, versionName = "1.0"),
            isPackageEnabled = false,
            context = context
        )

        assertTrue(state.installed)
        assertTrue(state.showRecent)
        assertEquals(
            context.getString(R.string.installed_disabled_version, "1.0", 100),
            state.text
        )
    }

    @Test
    fun enabledInstalledAppShowsAvailableUpgrade() {
        val state = calcAppItemState(
            app = app(versionNumber = 200),
            recentFlag = false,
            textColor = Color.Black,
            primaryColor = Color.Blue,
            packageInfo = InstalledApps.Info(versionCode = 100, versionName = "1.0"),
            isPackageEnabled = true,
            context = context
        )

        assertTrue(state.installed)
        assertTrue(state.text.contains("200"))
    }

    private fun app(versionNumber: Int, status: Int = App.STATUS_NORMAL) = App(
        rowId = 1,
        appId = "com.example.app",
        packageName = "com.example.app",
        versionNumber = versionNumber,
        versionName = "2.0",
        title = "Example",
        creator = "Example",
        iconUrl = "",
        status = status,
        uploadDate = "",
        price = Price("", "", 0),
        detailsUrl = null,
        uploadTime = 0,
        appType = "",
        syncTime = 0
    )
}