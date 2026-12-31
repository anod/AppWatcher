package com.anod.appwatcher.sync

import android.accounts.Account
import android.accounts.AuthenticatorException
import android.app.Application
import android.app.Notification
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import com.anod.appwatcher.AppWatcherActivity
import com.anod.appwatcher.CrashlyticsExceptionFilter
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.AccountAuthTokenProvider
import com.anod.appwatcher.accounts.AuthAccount
import com.anod.appwatcher.accounts.AuthAccountInitializer
import com.anod.appwatcher.accounts.AuthRecoveringDfeApi
import com.anod.appwatcher.accounts.AuthTokenBlocking
import com.anod.appwatcher.accounts.DeviceRegistrationNotification
import com.anod.appwatcher.accounts.FakeDfeApi
import com.anod.appwatcher.accounts.PlaySessionCoordinator
import com.anod.appwatcher.accounts.toAndroidAccount
import com.anod.appwatcher.backup.gdrive.DriveSyncProblems
import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.SchedulesTable
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.Schedule
import com.anod.appwatcher.database.entities.Skipped
import com.anod.appwatcher.diagnostics.DiagnosticAllowlist
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.releases.ReleaseWatchList
import com.anod.appwatcher.utils.PackageStateCache
import com.anod.appwatcher.utils.date.UploadDateParserCache
import finsky.api.DfeApi
import finsky.api.DfeServerError
import info.anodsplace.applog.AppLog
import info.anodsplace.context.ApplicationContext
import info.anodsplace.framework.net.NetworkConnectivity
import info.anodsplace.notification.NotificationManager
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class UpdateCheckRegistrationTest {
    private val appScope = CoroutineScope(Dispatchers.Unconfined)
    private val notifications = mutableListOf<Notification>()
    private val notificationIds = mutableListOf<Int>()
    private val canceledIds = mutableListOf<Int>()
    private val reportedErrors = mutableListOf<Throwable>()
    private val dfeApi = FakeDfeApi()
    private val koin = koinApplication {
        // Mirrors the production wiring, which recovers rejected Play tokens through AuthTokenBlocking.
        modules(module { single<DfeApi> { AuthRecoveringDfeApi(dfeApi, authToken, preferences) } })
    }
    private lateinit var preferences: Preferences
    private lateinit var database: AppsDatabase
    private lateinit var updateCheck: UpdateCheck
    private lateinit var authToken: AuthTokenBlocking
    private lateinit var initializer: AuthAccountInitializer
    private lateinit var deviceRegistrationNotification: DeviceRegistrationNotification
    private lateinit var coordinator: PlaySessionCoordinator
    private lateinit var notificationManager: NotificationManager
    private var previousListener: AppLog.Listener? = null
    private val tokenRequested = CountDownLatch(1)
    private var tokenRelease: CountDownLatch? = null
    private var tokenRequests = 0
    private var tokenFailure: Exception? = null
    private var accountAccessible = true

    @Volatile
    private var afterInsert: (table: String) -> Unit = {}

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        notificationManager = object : NotificationManager {
            override val areNotificationsEnabled = true

            override fun notify(notificationId: Int, notification: Notification) {
                notificationIds.add(notificationId)
                notifications.add(notification)
            }

            override fun cancel(notificationId: Int) {
                canceledIds.add(notificationId)
            }
        }
        preferences = Preferences(context, notificationManager, appScope, DiagnosticAllowlist(emptySet()))
        preferences.account = AuthAccount("account@example.com", AuthTokenBlocking.ACCOUNT_TYPE, "", "", "")
        preferences.isWifiOnly = false
        preferences.isDriveSyncEnabled = false
        preferences.lastUpdateTime = -1L
        deviceRegistrationNotification = DeviceRegistrationNotification(
            ApplicationContext(context),
            notificationManager
        )
        database = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java)
            .openHelperFactory(InsertHookOpenHelperFactory { table -> afterInsert(table) })
            .allowMainThreadQueries()
            .build()
        coordinator = PlaySessionCoordinator()
        val tokenProvider = object : AccountAuthTokenProvider {
            override fun getAuthToken(account: Account): String {
                tokenRequests++
                tokenRequested.countDown()
                tokenFailure?.let { throw it }
                // Blocks like a lost AccountManager callback until interrupted.
                tokenRelease?.await()
                return "token"
            }
            override fun invalidateAuthToken(token: String) = Unit
            override fun isAccessible(account: Account): Boolean = accountAccessible
        }
        authToken = AuthTokenBlocking.create(tokenProvider, preferences)
        initializer = AuthAccountInitializer(
            preferences,
            authToken,
            dfeApi,
            coordinator,
            deviceRegistrationNotification
        )
        updateCheck = createUpdateCheck(6.minutes)
        previousListener = AppLog.instance.listener
        AppLog.instance.listener = object : AppLog.Listener {
            override fun onLogException(tr: Throwable) {
                reportedErrors.add(tr)
            }
        }
    }

    @After
    fun tearDown() {
        tokenRelease?.countDown()
        AppLog.instance.listener = previousListener
        preferences.account = null
        database.close()
        appScope.cancel()
        koin.close()
    }

    private fun createUpdateCheck(syncTimeout: Duration): UpdateCheck {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return UpdateCheck(
            ApplicationContext(context),
            PackageStateCache(context.packageManager),
            notificationManager,
            database,
            preferences,
            NetworkConnectivity(context),
            initializer,
            UploadDateParserCache(),
            coordinator,
            deviceRegistrationNotification,
            DriveSyncProblems(ApplicationContext(context), notificationManager, preferences),
            ReleaseWatchList(database) { error("Unexpected release feed request") },
            koin.koin,
            syncTimeout
        )
    }

    @Test
    fun stalledAuthTokenTimesOutAndRecordsInterruptedSync() = runBlocking {
        preferences.account = preferences.account!!.copy(gfsId = "existing-id")
        tokenRelease = CountDownLatch(1)
        val stalledUpdateCheck = createUpdateCheck(300.milliseconds)

        assertEquals(-1, stalledUpdateCheck.perform(Data.EMPTY))

        val schedule = database.schedules().load().first().single()
        assertEquals(Schedule.STATUS_INTERRUPTED, schedule.result)
        val diagnostic = reportedErrors.single()
        assertTrue(diagnostic is SyncInterruptedException)
        assertTrue(diagnostic.message!!, diagnostic.message!!.contains("interrupted by timeout"))
        assertTrue(diagnostic.message!!, diagnostic.message!!.contains("failureKind=unexpected"))
    }

    @Test
    fun stoppedSyncRecordsInterruptedRun() = runBlocking {
        preferences.account = preferences.account!!.copy(gfsId = "existing-id")
        tokenRelease = CountDownLatch(1)

        val sync = launch(Dispatchers.Default) {
            updateCheck.perform(Data.EMPTY)
        }
        assertTrue(tokenRequested.await(5, TimeUnit.SECONDS))
        sync.cancelAndJoin()

        assertEquals(Schedule.STATUS_INTERRUPTED, database.schedules().load().first().single().result)
        val message = reportedErrors.single().message!!
        assertTrue(message, message.contains("interrupted by cancellation"))
        assertTrue(message, message.contains("failureKind=expected-transient"))
    }

    @Test
    fun cancelledSessionWaitWritesNoHistory() = runBlocking {
        val holderStarted = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            coordinator.withSession {
                holderStarted.complete(Unit)
                awaitCancellation()
            }
        }
        holderStarted.await()
        val sync = launch(start = CoroutineStart.UNDISPATCHED) {
            updateCheck.perform(Data.EMPTY)
        }
        sync.cancelAndJoin()
        holder.cancelAndJoin()

        assertTrue(database.schedules().load().first().isEmpty())
    }

    @Test
    fun cancellationWhileSavingTheStartedSyncMarksThatRowInterrupted() = runBlocking {
        val sync = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            updateCheck.perform(Data.EMPTY)
        }
        // Cancels while the run's history INSERT commits, before the insert returns its id.
        afterInsert = { table ->
            if (table == SchedulesTable.TABLE) {
                afterInsert = {}
                sync.cancel()
            }
        }
        sync.join()
        assertTrue(sync.isCancelled)

        val schedule = database.schedules().load().first().single()
        assertEquals(Schedule.STATUS_INTERRUPTED, schedule.result)
        val message = reportedErrors.single().message!!
        assertTrue(message, message.contains("sync #${schedule.id} interrupted by cancellation"))
    }

    @Test
    fun repeatedScheduledSyncRequestsConfirmationInsteadOfReportingRegistrationFailure() = runBlocking {
        repeat(2) {
            assertEquals(-1, updateCheck.perform(Data.EMPTY))
        }

        val schedules = database.schedules().load().first()
        assertEquals(2, schedules.size)
        assertTrue(schedules.all { it.result == Schedule.STATUS_SKIPPED_DEVICE_REGISTRATION && it.result() is Skipped })
        assertEquals(0, dfeApi.checkInCalls)
        assertEquals("", preferences.account?.gfsId)
        assertTrue("Expected registration state must not be reported: $reportedErrors", reportedErrors.isEmpty())
        assertTrue("Registration must offer an actionable notification", notifications.isNotEmpty())
        assertEquals(List(2) { DeviceRegistrationNotification.NOTIFICATION_ID }, notificationIds)
        val notification = notifications.last()
        assertEquals(SyncNotification.AUTHENTICATION_ID, notification.channelId)
        assertEquals(
            ApplicationProvider.getApplicationContext<Context>().getString(R.string.device_registration_required_description),
            notification.extras.getString(Notification.EXTRA_TEXT)
        )
        assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        val intent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(AppWatcherActivity::class.java.name, intent.component?.className)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals(false, intent.getBooleanExtra(AppWatcherActivity.EXTRA_FROM_NOTIFICATION, false))
    }

    @Test
    fun pendingRegistrationAlsoRequiresConfirmationWithoutAnotherCheckIn() = runBlocking {
        assertTrue(preferences.saveDeviceRegistrationPending(true))

        assertEquals(-1, updateCheck.perform(Data.EMPTY))

        assertEquals(Schedule.STATUS_SKIPPED_DEVICE_REGISTRATION, database.schedules().load().first().single().result)
        assertTrue(preferences.isDeviceRegistrationPending)
        assertEquals(0, dfeApi.checkInCalls)
        assertEquals(1, notifications.size)
        assertTrue(reportedErrors.isEmpty())
    }

    @Test
    fun manualSyncAlsoOffersRegistrationResolution() = runBlocking {
        assertEquals(-1, updateCheck.perform(Data.Builder().putBoolean(UpdateCheck.EXTRAS_MANUAL, true).build()))

        val schedule = database.schedules().load().first().single()
        assertEquals(Schedule.REASON_MANUAL, schedule.reason)
        assertEquals(Schedule.STATUS_SKIPPED_DEVICE_REGISTRATION, schedule.result)
        assertEquals(1, notifications.size)
        assertTrue(reportedErrors.isEmpty())
    }

    @Test
    fun explicitConfirmationRegistersOnceAndScheduledSyncResumes() = runBlocking {
        assertEquals(-1, updateCheck.perform(Data.EMPTY))

        initializer.initialize(
            Account("account@example.com", AuthTokenBlocking.ACCOUNT_TYPE),
            userInitiated = true
        )
        assertTrue(canceledIds.contains(DeviceRegistrationNotification.NOTIFICATION_ID))
        assertEquals(0, updateCheck.perform(Data.EMPTY))

        assertEquals(1, dfeApi.checkInCalls)
        assertEquals(1, dfeApi.uploadCalls)
        assertEquals("4d2", preferences.account?.gfsId)
        assertEquals(Schedule.STATUS_SUCCESS, database.schedules().load().first().first().result)
        assertTrue(canceledIds.contains(DeviceRegistrationNotification.NOTIFICATION_ID))
        assertTrue(reportedErrors.isEmpty())
    }

    @Test
    fun staleAutomaticInitializationDoesNotClearRequiredRegistrationNotification() = runBlocking {
        assertEquals(-1, updateCheck.perform(Data.EMPTY))

        initializer.initialize(
            Account("old@example.com", AuthTokenBlocking.ACCOUNT_TYPE),
            userInitiated = false
        )

        assertTrue(canceledIds.none { it == DeviceRegistrationNotification.NOTIFICATION_ID })
        assertTrue(preferences.isDeviceRegistrationRequired)
        assertEquals(0, dfeApi.checkInCalls)
        assertTrue(reportedErrors.isEmpty())
    }

    @Test
    fun unexpectedRegistrationUploadFailureStillReportsDiagnostics() = runBlocking {
        preferences.account = preferences.account!!.copy(gfsId = "existing-id")
        dfeApi.uploadFailure = IOException("offline")

        assertEquals(-1, updateCheck.perform(Data.EMPTY))

        assertEquals(Schedule.STATUS_FAILED, database.schedules().load().first().single().result)
        assertTrue(reportedErrors.single() is SyncFailureException)
        assertTrue(reportedErrors.single().message!!.contains("java.io.IOException"))
        assertEquals(false, CrashlyticsExceptionFilter.shouldIgnore(reportedErrors.single()) { false })
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun scheduledNetworkFailureKeepsFailedHistoryWithoutNotificationsAndRecovers() = runBlocking {
        preferences.account = preferences.account!!.copy(gfsId = "existing-id")
        dfeApi.uploadFailure = UnknownHostException("offline")

        repeat(2) {
            assertEquals(-1, updateCheck.perform(Data.EMPTY))
        }

        val schedules = database.schedules().load().first()
        assertEquals(2, schedules.size)
        assertTrue(schedules.all { it.result == Schedule.STATUS_FAILED && it.finish >= it.start && it.notified == 0 })
        assertEquals(-1L, preferences.lastUpdateTime)
        assertTrue(notifications.isEmpty())
        assertEquals(2, reportedErrors.size)
        assertTrue(reportedErrors.all { !CrashlyticsExceptionFilter.shouldIgnore(it) { true } })
        assertTrue(reportedErrors.all { it.message!!.contains("failureKind=expected-transient") })

        dfeApi.uploadFailure = null
        assertEquals(0, updateCheck.perform(Data.EMPTY))
        assertEquals(Schedule.STATUS_SUCCESS, database.schedules().load().first().first().result)
        assertTrue(preferences.lastUpdateTime > 0)
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun scheduledPlayStoreFailuresExhaustChunkRetriesWithLabeledReportsWithoutChangingApps() = runBlocking {
        preferences.account = preferences.account!!.copy(gfsId = "existing-id")
        val app = App.fromLocalPackage(1, "com.example.app", 0, 1, "1", "App", null)
            .copy(status = App.STATUS_NORMAL)
        AppListTable.Queries.insert(app, database)
        val savedApp = database.apps().loadApp(app.appId)

        for (failure in listOf(
            UnknownHostException("offline"),
            DfeServerError("server failure", 500, DfeServerError("display error", null, null))
        )) {
            val callsBefore = dfeApi.bulkDetailsCalls
            dfeApi.bulkDetailsFailure = failure

            assertEquals(-1, updateCheck.perform(Data.EMPTY))

            assertEquals(UpdateCheck.MAX_CHUNK_ATTEMPTS, dfeApi.bulkDetailsCalls - callsBefore)
            val schedule = database.schedules().load().first().first()
            assertEquals(Schedule.STATUS_FAILED, schedule.result)
            assertEquals(0, schedule.notified)
            assertEquals(savedApp, database.apps().loadApp(app.appId))
            assertEquals(-1L, preferences.lastUpdateTime)
            val diagnostic = reportedErrors.last()
            assertTrue(diagnostic.message!!.contains("play-store-update-check"))
            assertEquals(false, CrashlyticsExceptionFilter.shouldIgnore(diagnostic) { true })
            assertTrue(diagnostic.message!!.contains("failureKind=expected-transient"))
            assertTrue(notifications.isEmpty())
        }
    }

    @Test
    fun inaccessibleAccountStopsSyncWithoutReportsUntilSelectedAgain() = runBlocking {
        preferences.account = preferences.account!!.copy(gfsId = "existing-id")
        tokenFailure = AuthenticatorException("The requested account is not visible to com.anod.appwatcher")
        accountAccessible = false

        assertEquals(-1, updateCheck.perform(Data.EMPTY))
        assertTrue(preferences.isAccountSignInRequired)
        val tokenRequestsBefore = tokenRequests
        assertEquals(-1, updateCheck.perform(Data.EMPTY))

        assertEquals("Skipped sync must not request a token", tokenRequestsBefore, tokenRequests)
        val schedules = database.schedules().load().first()
        assertEquals(2, schedules.size)
        assertTrue(schedules.all { it.result == Schedule.STATUS_SKIPPED_SIGN_IN_REQUIRED && it.result() is Skipped })
        assertTrue("Inaccessible account must not be reported: $reportedErrors", reportedErrors.isEmpty())
        assertTrue(notifications.isEmpty())
        assertEquals("Device registration must survive re-selection", "existing-id", preferences.account?.gfsId)

        tokenFailure = null
        accountAccessible = true
        initializer.initialize(Account("account@example.com", AuthTokenBlocking.ACCOUNT_TYPE), userInitiated = true)

        assertFalse(preferences.isAccountSignInRequired)
        assertEquals(0, updateCheck.perform(Data.EMPTY))
        assertEquals(1, database.schedules().load().first().count { it.result == Schedule.STATUS_SUCCESS })
    }

    @Test
    fun manualSyncResumesOnceAccountIsAccessibleAgain() = runBlocking {
        preferences.account = preferences.account!!.copy(gfsId = "existing-id")
        assertTrue(preferences.saveAccountSignInRequired(preferences.account!!.toAndroidAccount(), true))
        val manual = Data.Builder().putBoolean(UpdateCheck.EXTRAS_MANUAL, true).build()

        assertEquals(-1, updateCheck.perform(Data.EMPTY))
        assertEquals("Scheduled sync must not request a token", 0, tokenRequests)

        assertEquals(0, updateCheck.perform(manual))
        assertFalse(preferences.isAccountSignInRequired)
        assertEquals(1, database.schedules().load().first().count { it.result == Schedule.STATUS_SUCCESS })
        assertTrue(reportedErrors.isEmpty())
    }

    @Test
    fun authenticatorFailureForVisibleAccountStaysReported() = runBlocking {
        preferences.account = preferences.account!!.copy(gfsId = "existing-id")
        tokenFailure = AuthenticatorException("bind failure")

        assertEquals(-1, updateCheck.perform(Data.EMPTY))

        assertEquals(Schedule.STATUS_FAILED, database.schedules().load().first().single().result)
        assertFalse(preferences.isAccountSignInRequired)
        assertTrue(reportedErrors.single() is SyncFailureException)
    }

    @Test
    fun lostAccessDuringPlayAuthenticationRecoveryPausesScheduledSync() = runBlocking {
        preferences.account = preferences.account!!.copy(gfsId = "existing-id")
        AppListTable.Queries.insert(
            App.fromLocalPackage(1, "com.example.app", 0, 1, "1", "App", null).copy(status = App.STATUS_NORMAL),
            database
        )
        dfeApi.bulkDetailsResponse = { _, _ ->
            // The account is removed while the sync runs, so Play rejects the token it was given.
            tokenFailure = AuthenticatorException("The requested account is not visible to com.anod.appwatcher")
            accountAccessible = false
            throw DfeServerError("Unauthorized", 401, null)
        }

        assertEquals(-1, updateCheck.perform(Data.EMPTY))

        assertTrue(preferences.isAccountSignInRequired)
        assertEquals(Schedule.STATUS_SKIPPED_SIGN_IN_REQUIRED, database.schedules().load().first().single().result)
        assertEquals(1, dfeApi.bulkDetailsCalls)
        assertTrue("Lost access must not be reported as a sync failure: $reportedErrors", reportedErrors.isEmpty())

        val tokenRequestsBefore = tokenRequests
        assertEquals(-1, updateCheck.perform(Data.EMPTY))
        assertEquals("Next scheduled sync must not request a token", tokenRequestsBefore, tokenRequests)
    }

    @Test
    @Config(sdk = [34])
    fun olderAndroidSyncDoesNotRequireRegistration() = runBlocking {
        assertEquals(0, updateCheck.perform(Data.EMPTY))

        assertEquals(Schedule.STATUS_SUCCESS, database.schedules().load().first().single().result)
        assertEquals(0, dfeApi.checkInCalls)
        assertTrue(notifications.isEmpty())
        assertTrue(reportedErrors.isEmpty())
    }
}

/** Calls [afterInsert] once a row is inserted, while its transaction is still committing. */
private class InsertHookOpenHelperFactory(
    private val afterInsert: (table: String) -> Unit
) : SupportSQLiteOpenHelper.Factory {
    private val delegate = FrameworkSQLiteOpenHelperFactory()

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val helper = delegate.create(configuration)
        return object : SupportSQLiteOpenHelper by helper {
            override val writableDatabase: SupportSQLiteDatabase
                get() = object : SupportSQLiteDatabase by helper.writableDatabase {
                    override fun insert(table: String, conflictAlgorithm: Int, values: ContentValues): Long =
                        helper.writableDatabase.insert(table, conflictAlgorithm, values).also { afterInsert(table) }
                }
        }
    }
}