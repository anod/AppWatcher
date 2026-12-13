package com.anod.appwatcher.backup.gdrive

import android.app.Application
import android.app.NotificationChannel
import androidx.test.core.app.ApplicationProvider
import com.anod.appwatcher.diagnostics.DiagnosticAllowlist
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.preferences.TestNotificationManager
import com.anod.appwatcher.sync.SyncNotification
import info.anodsplace.context.ApplicationContext
import info.anodsplace.notification.NotificationManager
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DriveSyncProblemsTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val removedAccount = IOException("AccountNotPresent")

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun problemIsRememberedOnlyOnceItsNotificationIsShown() {
        val notifications = TestNotificationManager(areNotificationsEnabled = false)
        val preferences = preferences(notifications)
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences)

        assertTrue(problems.handle(removedAccount, TAG, checkNotNull(problems.syncGeneration(TAG))))
        assertTrue(notifications.posted.isEmpty())
        assertEquals(null, preferences.driveSyncProblem)
        assertTrue(preferences.isDriveAccountSignInRequired)

        notifications.areNotificationsEnabled = true
        repeat(2) {
            assertEquals(null, problems.syncGeneration(TAG))
        }

        assertEquals(listOf(SyncNotification.GMS_NOTIFICATION_ID), notifications.posted.map { it.first })
        assertEquals(DriveSyncProblem.AccountNotPresent.key, preferences.driveSyncProblem)
    }

    @Test
    fun problemIsNotRememberedWhileItsChannelIsBlocked() {
        app.getSystemService(android.app.NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(SyncNotification.AUTHENTICATION_ID, "Authentication", android.app.NotificationManager.IMPORTANCE_NONE)
        )
        val notifications = TestNotificationManager()
        val preferences = preferences(notifications)
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences)

        assertTrue(problems.handle(removedAccount, TAG, checkNotNull(problems.syncGeneration(TAG))))

        assertTrue(notifications.posted.isEmpty())
        assertEquals(null, preferences.driveSyncProblem)
        assertTrue(preferences.isDriveAccountSignInRequired)
        assertEquals(null, problems.syncGeneration(TAG))
    }

    @Test
    fun clearingTheNotificationDoesNotLiftTheAccountPause() {
        val notifications = TestNotificationManager()
        val preferences = preferences(notifications)
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences)
        problems.handle(removedAccount, TAG, checkNotNull(problems.syncGeneration(TAG)))

        problems.clear()

        assertTrue(preferences.isDriveAccountSignInRequired)
        assertEquals(null, problems.syncGeneration(TAG))
    }

    @Test
    fun lateResultsFromTheOldAccountCannotPauseOrMarkTheReplacementAsSynced() {
        val notifications = TestNotificationManager()
        val preferences = preferences(notifications)
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences)
        val oldGeneration = checkNotNull(problems.syncGeneration(TAG))
        problems.handle(removedAccount, TAG, oldGeneration)

        problems.accountSelected()
        val replacementGeneration = checkNotNull(problems.syncGeneration(TAG))
        val notificationCount = notifications.posted.size
        problems.handle(removedAccount, TAG, oldGeneration)
        problems.syncSucceeded(oldGeneration)

        assertFalse(preferences.isDriveAccountSignInRequired)
        assertEquals(null, preferences.driveSyncProblem)
        assertEquals(-1L, preferences.lastDriveSyncTime)
        assertEquals(notificationCount, notifications.posted.size)

        problems.handle(removedAccount, TAG, replacementGeneration)
        assertTrue(preferences.isDriveAccountSignInRequired)
        assertEquals(notificationCount + 1, notifications.posted.size)
    }

    private fun preferences(notifications: NotificationManager) = Preferences(app, notifications, scope, DiagnosticAllowlist(emptySet()))
        .apply { isDriveSyncEnabled = true }

    private companion object {
        const val TAG = "DriveSyncProblemsTest"
    }
}