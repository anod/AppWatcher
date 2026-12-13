package com.anod.appwatcher.backup.gdrive

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import androidx.test.core.app.ApplicationProvider
import com.anod.appwatcher.diagnostics.DiagnosticAllowlist
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.preferences.TestNotificationManager
import com.anod.appwatcher.sync.SyncNotification
import info.anodsplace.context.ApplicationContext
import info.anodsplace.notification.NotificationManager
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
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

        assertTrue(problems.handle(removedAccount, TAG))
        assertTrue(notifications.posted.isEmpty())
        assertEquals(null, preferences.driveSyncProblem)
        assertTrue(preferences.isDriveAccountSignInRequired)

        notifications.areNotificationsEnabled = true
        repeat(2) {
            assertFalse(problems.canSync(TAG))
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

        assertTrue(problems.handle(removedAccount, TAG))

        assertTrue(notifications.posted.isEmpty())
        assertEquals(null, preferences.driveSyncProblem)
        assertTrue(preferences.isDriveAccountSignInRequired)
        assertFalse(problems.canSync(TAG))
    }

    @Test
    fun accountPauseSurvivesRecreationAndClearingUntilAnAccountIsSelected() {
        val notifications = TestNotificationManager()
        val preferences = preferences(notifications)
        DriveSyncProblems(ApplicationContext(app), notifications, preferences).handle(removedAccount, TAG)
        val restoredPreferences = preferences(notifications)
        val restoredProblems = DriveSyncProblems(ApplicationContext(app), notifications, restoredPreferences)

        restoredProblems.clear()
        assertFalse(restoredProblems.canSync(TAG))
        assertTrue(restoredPreferences.isDriveAccountSignInRequired)
        restoredPreferences.lastDriveSyncTime = 123L

        restoredProblems.accountSelected()

        assertTrue(restoredProblems.canSync(TAG))
        assertFalse(restoredPreferences.isDriveAccountSignInRequired)
        assertEquals(null, restoredPreferences.driveSyncProblem)
        assertEquals(-1L, restoredPreferences.lastDriveSyncTime)
    }

    @Test
    fun lateFailureAfterBackupIsDisabledDoesNotNotify() {
        val notifications = TestNotificationManager()
        val preferences = preferences(notifications)
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences)
        preferences.isDriveSyncEnabled = false

        assertTrue(problems.handle(removedAccount, TAG))

        assertTrue(notifications.posted.isEmpty())
        assertEquals(null, preferences.driveSyncProblem)
    }

    @Test
    fun clearWaitsForAnInProgressNotification() {
        val notifyStarted = CountDownLatch(1)
        val releaseNotify = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val notifications = object : NotificationManager {
            override val areNotificationsEnabled = true

            override fun notify(notificationId: Int, notification: Notification) {
                notifyStarted.countDown()
                releaseNotify.await(10, TimeUnit.SECONDS)
                events += "notify"
            }

            override fun cancel(notificationId: Int) {
                events += "cancel"
            }
        }
        val preferences = preferences(notifications)
        val problems = DriveSyncProblems(ApplicationContext(app), notifications, preferences)

        val failure = thread { problems.handle(removedAccount, TAG) }
        assertTrue(notifyStarted.await(10, TimeUnit.SECONDS))
        val success = thread { problems.clear() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (success.state != Thread.State.BLOCKED && success.state != Thread.State.TERMINATED) {
            assertTrue("clear() neither waited nor finished", System.nanoTime() < deadline)
            Thread.sleep(1)
        }
        releaseNotify.countDown()
        failure.join(TimeUnit.SECONDS.toMillis(10))
        success.join(TimeUnit.SECONDS.toMillis(10))

        assertEquals(listOf("notify", "cancel"), events)
        assertEquals(null, preferences.driveSyncProblem)
    }

    private fun preferences(notifications: NotificationManager) = Preferences(app, notifications, scope, DiagnosticAllowlist(emptySet()))
        .apply { isDriveSyncEnabled = true }

    private companion object {
        const val TAG = "DriveSyncProblemsTest"
    }
}