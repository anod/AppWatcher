package com.anod.appwatcher.backup.gdrive

import android.accounts.Account
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.PendingIntent
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.anod.appwatcher.AppWatcherActivity
import com.anod.appwatcher.R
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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

        assertTrue(problems.handle(removedAccount, TAG, problems.session().generation))
        assertTrue(notifications.posted.isEmpty())
        assertEquals(null, preferences.driveSyncProblem)
        assertTrue(preferences.isDriveAccountSignInRequired)

        notifications.areNotificationsEnabled = true
        repeat(2) {
            assertEquals(null, problems.syncSession(TAG))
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

        assertTrue(problems.handle(removedAccount, TAG, problems.session().generation))

        assertTrue(notifications.posted.isEmpty())
        assertEquals(null, preferences.driveSyncProblem)
        assertTrue(preferences.isDriveAccountSignInRequired)
        assertEquals(null, problems.syncSession(TAG))
    }

    @Test
    fun backupFromBeforeTheSignInUpdateAsksToSignInAgain() {
        val notifications = TestNotificationManager()
        val preferences = preferences(notifications).apply { driveAccount = null }
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences)

        assertEquals(null, problems.syncSession(TAG))

        val notification = notifications.posted.single().second
        assertEquals(app.getString(R.string.google_drive_sign_in_again_title), notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(app.getString(R.string.google_drive_sign_in_again_message), notification.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test
    fun clearingTheNotificationDoesNotLiftTheAccountPause() {
        val notifications = TestNotificationManager()
        val preferences = preferences(notifications)
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences)
        problems.handle(removedAccount, TAG, problems.session().generation)

        problems.clear()

        assertTrue(preferences.isDriveAccountSignInRequired)
        assertEquals(null, problems.syncSession(TAG))
    }

    @Test
    fun oldAuthorizationRequestsCannotReplaceTheMissingAccountAlert() {
        val notifications = TestNotificationManager()
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences(notifications))
        val previous = problems.session().generation
        problems.accountSelected(problems.beginAccountSelection(), Account("replacement@example.invalid", "com.google"))
        val current = problems.session().generation

        problems.notifySignInRequired(previous)
        assertTrue(notifications.posted.isEmpty())
        problems.notifySignInRequired(current)
        assertEquals(1, notifications.posted.size)

        problems.handle(removedAccount, TAG, current)
        problems.notifySignInRequired(previous)
        problems.notifySignInRequired(current)
        assertEquals(2, notifications.posted.size)
    }

    @Test
    fun inFlightSuccessCannotDismissTheMissingAccountAlertOrAdvanceLastSync() {
        val notifications = TestNotificationManager()
        val preferences = preferences(notifications)
        preferences.lastDriveSyncTime = 123L
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences)
        val upload = problems.session().generation
        val maintenance = problems.session().generation

        problems.handle(removedAccount, TAG, maintenance)
        problems.syncSucceeded(upload)

        assertEquals(123L, preferences.lastDriveSyncTime)
        assertTrue(notifications.cancelled.isEmpty())
        assertEquals(DriveSyncProblem.AccountNotPresent.key, preferences.driveSyncProblem)
        assertEquals(null, problems.syncSession(TAG))
        assertEquals(1, notifications.posted.size)
    }

    @Test
    fun missingAccountAlertRelaunchesSettingsWithoutReusingTheSignInIntent() {
        val signIn = PendingIntent.getActivity(
            app, 0, AppWatcherActivity.gDriveSignInIntent(app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE
        )
        val notifications = TestNotificationManager()
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences(notifications))

        problems.handle(removedAccount, TAG, problems.session().generation)

        val recovery = checkNotNull(notifications.posted.single().second.contentIntent)
        assertNotEquals(signIn, recovery)
        assertTrue(recovery.isImmutable)
        val intent = shadowOf(recovery).savedIntent
        assertEquals(AppWatcherActivity::class.java.name, intent.component?.className)
        assertTrue(intent.getBooleanExtra(AppWatcherActivity.EXTRA_GDRIVE_SIGNIN, false))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertEquals(0, intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    @Test
    fun lateResultsFromTheOldAccountCannotPauseOrMarkTheReplacementAsSynced() {
        val notifications = TestNotificationManager()
        val preferences = preferences(notifications)
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences)
        val oldGeneration = problems.session().generation
        problems.handle(removedAccount, TAG, oldGeneration)

        problems.accountSelected(problems.beginAccountSelection(), Account("replacement@example.invalid", "com.google"))
        val replacementGeneration = problems.session().generation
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

    @Test
    fun disabledAndReplacedAccountsRejectStaleConsentAndCredentials() {
        val notifications = TestNotificationManager()
        val preferences = preferences(notifications)
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences)
        val old = problems.session()
        val first = problems.beginAccountSelection()
        problems.disable()
        assertFalse(problems.accountSelected(first, Account("stale@example.invalid", "com.google")))
        assertFalse(preferences.isDriveSyncEnabled)
        assertEquals(null, preferences.driveAccount)

        val chosen = Account("replacement@example.invalid", "com.google")
        assertTrue(problems.accountSelected(problems.beginAccountSelection(), chosen))
        assertFalse(problems.isSessionActive(old.generation))
        assertEquals(chosen, problems.session().account)
    }

    @Test
    fun consentSurvivesProcessRecreationButCannotBeReplayedAfterAChange() {
        val notifications = TestNotificationManager()
        fun restart() = DriveSyncProblems(
            ApplicationContext(app), notifications, Preferences(app, notifications, scope, DiagnosticAllowlist(emptySet()))
        )
        val request = restart().beginAccountSelection()
        val chosen = Account("chosen@example.invalid", "com.google")
        assertTrue(restart().accountSelected(request, chosen))
        assertEquals(chosen, restart().session().account)
        assertFalse(restart().accountSelected(request, chosen))

        val obsolete = restart().beginAccountSelection()
        restart().disable()
        assertFalse(restart().accountSelected(obsolete, chosen))
        assertEquals(null, restart().syncSession(TAG))
    }

    private fun DriveSyncProblems.session() = checkNotNull(syncSession(TAG))

    private fun preferences(notifications: NotificationManager) = Preferences(app, notifications, scope, DiagnosticAllowlist(emptySet())).apply {
        driveAccount = Account("drive@example.invalid", "com.google")
        isDriveSyncEnabled = true
    }

    private companion object {
        const val TAG = "DriveSyncProblemsTest"
    }
}