package com.anod.appwatcher.backup.gdrive

import android.accounts.Account
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.anod.appwatcher.R
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.diagnostics.DiagnosticAllowlist
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.preferences.TestNotificationManager
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.auth.api.signin.internal.Storage
import com.google.android.gms.common.api.CommonStatusCodes
import info.anodsplace.context.ApplicationContext
import info.anodsplace.framework.net.NetworkConnectivity
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class DriveBackupPromptViewModelTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications = TestNotificationManager()
    private val preferences = Preferences(app, notifications, appScope, DiagnosticAllowlist(emptySet()))
    private val viewModelStore = ViewModelStore()
    private val savedState = SavedStateHandle()
    private val legacy = Account("legacy@example.invalid", "com.google")
    private val synced = CopyOnWriteArrayList<Account>()
    private var sync: suspend (Account) -> Unit = { synced += it }
    private lateinit var database: AppsDatabase
    private lateinit var viewModel: DriveBackupPromptViewModel

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        database = Room.inMemoryDatabaseBuilder(app, AppsDatabase::class.java).allowMainThreadQueries().build()
        startKoin {
            modules(module {
                single<Context> { app }
                single { preferences }
                single { database }
                single { NetworkConnectivity(app) }
                single { UploadServiceContentObserver(app, preferences) }
                single { DriveSyncProblems(ApplicationContext(app), notifications, preferences) }
                single { DriveBackupSync { sync(it) } }
            })
        }
        // The account Google Sign-In remembered for Drive backup before the upgrade.
        Storage.getInstance(app).saveDefaultGoogleSignInAccount(GoogleSignInAccount.fromAccount(legacy), GoogleSignInOptions.DEFAULT_SIGN_IN)
        preferences.isDriveSyncEnabled = true
        preferences.lastDriveSyncTime = 123L
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        stopKoin()
        database.close()
        appScope.cancel()
    }

    private fun start() {
        viewModel = DriveBackupPromptViewModel(savedState)
        viewModelStore.put("drive-backup-${System.nanoTime()}", viewModel)
    }

    private fun idle() = Shadows.shadowOf(Looper.getMainLooper()).idle()

    private fun send(event: DriveBackupEvent) {
        viewModel.handleEvent(event)
        idle()
    }

    private val prompt: DriveBackupPrompt
        get() = viewModel.viewStates.value

    private fun request() = (prompt as DriveBackupPrompt.Connecting).request

    private fun connect(account: Account?, result: DriveSignInResult) {
        send(DriveBackupEvent.Connect(account))
        send(DriveBackupEvent.AccountResult(request(), result))
    }

    private fun scheduledUploads() = WorkManager.getInstance(app).getWorkInfosForUniqueWork("GDriveUpload").get()

    @Test
    fun updateAsksToSignInAgainAndConfirmsTheFirstBackupWithTheRememberedAccount() {
        start()
        send(DriveBackupEvent.Check)
        assertEquals(DriveBackupPrompt.Paused(DriveBackupPause.Update, legacy, error = null), prompt)

        send(DriveBackupEvent.Connect(legacy))
        assertEquals(legacy, (prompt as DriveBackupPrompt.Connecting).account)
        send(DriveBackupEvent.AccountResult(request(), DriveSignInResult.Connected(legacy)))

        assertEquals(listOf(legacy), synced)
        val connected = prompt as DriveBackupPrompt.Connected
        assertEquals(legacy, connected.account)
        assertEquals(null, connected.error)
        assertTrue(preferences.lastDriveSyncTime > 123L)
        assertEquals(legacy, preferences.driveAccount)
        assertFalse(preferences.isDriveAccountSignInRequired)
        assertTrue(preferences.isDriveSyncEnabled)
        assertEquals(null, legacyDriveAccount(app))

        send(DriveBackupEvent.Dismiss)
        send(DriveBackupEvent.Check)
        assertEquals(DriveBackupPrompt.Hidden, prompt)
    }

    @Test
    fun failedFirstBackupKeepsBackupOnRetriesInTheBackgroundAndOnRequest() {
        Shadows.shadowOf(app.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        sync = { throw GDriveSync.SyncError(null, IOException("NetworkError")) }
        start()
        send(DriveBackupEvent.Check)

        connect(legacy, DriveSignInResult.Connected(legacy))

        assertEquals(DriveBackupPrompt.Connected(legacy, error = R.string.check_connection), prompt)
        assertEquals(legacy, preferences.driveAccount)
        assertFalse(preferences.isDriveAccountSignInRequired)
        assertEquals(1, scheduledUploads().size)

        sync = { synced += it }
        send(DriveBackupEvent.Retry)

        assertEquals(listOf(legacy), synced)
        assertEquals(null, (prompt as DriveBackupPrompt.Connected).error)
    }

    @Test
    fun accountRemovedDuringTheFirstBackupPausesBackupAgain() {
        sync = { throw GDriveSync.SyncError(null, IOException("AccountNotPresent")) }
        start()
        send(DriveBackupEvent.Check)

        connect(legacy, DriveSignInResult.Connected(legacy))

        assertEquals(
            DriveBackupPrompt.Paused(DriveBackupPause.AccountMissing, legacy, error = R.string.google_drive_account_not_found),
            prompt
        )
        assertTrue(preferences.isDriveAccountSignInRequired)
    }

    @Test
    fun firstBackupAsksForDriveAccessAndBacksUpOnceAllowed() {
        sync = { throw GDriveSync.SyncError(UserRecoverableAuthException("NeedPermission", Intent("consent")), IOException("NeedPermission")) }
        start()
        send(DriveBackupEvent.Check)
        connect(legacy, DriveSignInResult.Connected(legacy))

        val authorize = runBlocking { withTimeout(5_000) { viewModel.viewActions.first() } } as DriveBackupAction.Authorize
        assertEquals("consent", authorize.intent.action)
        assertTrue(viewModel.canAuthorize(authorize))
        assertEquals(DriveBackupPrompt.BackingUp(legacy), prompt)

        send(DriveBackupEvent.AuthorizationResult(authorize.generation, Activity.RESULT_CANCELED))
        assertEquals(DriveBackupPrompt.Connected(legacy, error = R.string.google_drive_sync_failed), prompt)

        sync = { synced += it }
        send(DriveBackupEvent.AuthorizationResult(authorize.generation, Activity.RESULT_OK))
        assertEquals(listOf(legacy), synced)
        assertEquals(DriveBackupPrompt.Connected(legacy, error = null), prompt)
    }

    @Test
    fun rememberedAccountMissingFromTheDeviceIsNotProposedAgain() {
        start()
        send(DriveBackupEvent.Check)

        connect(legacy, DriveSignInResult.Failed(CommonStatusCodes.INVALID_ACCOUNT))

        assertEquals(DriveBackupPrompt.Paused(DriveBackupPause.Update, account = null, error = R.string.no_gdrive_account), prompt)
        start()
        send(DriveBackupEvent.Check)
        assertEquals(DriveBackupPrompt.Paused(DriveBackupPause.Update, account = null, error = null), prompt)
    }

    @Test
    fun cancelledSignInIgnoresItsLateResult() {
        start()
        send(DriveBackupEvent.Check)
        send(DriveBackupEvent.Connect(legacy))
        val request = request()

        send(DriveBackupEvent.Dismiss)
        send(DriveBackupEvent.AccountResult(request, DriveSignInResult.Connected(legacy)))

        assertEquals(DriveBackupPrompt.Paused(DriveBackupPause.Update, legacy, error = null), prompt)
        assertTrue(synced.isEmpty())
        assertTrue(preferences.isDriveAccountSignInRequired)
        start()
        assertEquals(DriveBackupPrompt.Hidden, prompt)
    }

    @Test
    fun firstBackupStaysQueuedWhenTheScreenCloses() {
        sync = { awaitCancellation() }
        start()
        send(DriveBackupEvent.Check)
        connect(legacy, DriveSignInResult.Connected(legacy))
        assertEquals(DriveBackupPrompt.BackingUp(legacy), prompt)

        viewModelStore.clear()
        idle()

        assertEquals(listOf(WorkInfo.State.ENQUEUED), scheduledUploads().map { it.state })
    }

    @Test
    fun missingAccountIsChosenAgainAndStaysPausedUntilSelected() {
        val missing = Account("missing@example.invalid", "com.google")
        preferences.driveAccount = missing
        preferences.isDriveAccountSignInRequired = true
        start()
        send(DriveBackupEvent.Check)
        assertEquals(DriveBackupPrompt.Paused(DriveBackupPause.AccountMissing, missing, error = null), prompt)

        connect(null, DriveSignInResult.Canceled)
        assertEquals(DriveBackupPrompt.Paused(DriveBackupPause.AccountMissing, missing, error = null), prompt)

        connect(null, DriveSignInResult.Failed(CommonStatusCodes.NETWORK_ERROR))
        send(DriveBackupEvent.Check)
        assertEquals(R.string.check_connection, (prompt as DriveBackupPrompt.Paused).error)
        assertTrue(synced.isEmpty())
        assertTrue(preferences.isDriveAccountSignInRequired)
        assertEquals(missing, preferences.driveAccount)

        send(DriveBackupEvent.Dismiss)
        start()
        send(DriveBackupEvent.Check)
        assertEquals(DriveBackupPrompt.Hidden, prompt)
    }

    @Test
    fun recreatedPromptAcceptsThePendingSelectionOnce() {
        start()
        send(DriveBackupEvent.Check)
        send(DriveBackupEvent.Connect(legacy))
        val request = request()

        start()
        assertEquals(DriveBackupPrompt.Connecting(request, legacy), prompt)
        send(DriveBackupEvent.AccountResult(request, DriveSignInResult.Connected(legacy)))
        send(DriveBackupEvent.AccountResult(request, DriveSignInResult.Connected(Account("late@example.invalid", "com.google"))))

        assertEquals(listOf(legacy), synced)
        assertEquals(legacy, preferences.driveAccount)
        start()
        assertEquals(DriveBackupPrompt.Hidden, prompt)
    }

    @Test
    fun hiddenFirstBackupShowsItsResultWhenItFinishes() {
        val finish = CompletableDeferred<Unit>()
        sync = { finish.await() }
        start()
        send(DriveBackupEvent.Check)
        connect(legacy, DriveSignInResult.Connected(legacy))
        assertEquals(DriveBackupPrompt.BackingUp(legacy), prompt)

        send(DriveBackupEvent.Dismiss)
        assertEquals(DriveBackupPrompt.Hidden, prompt)
        finish.complete(Unit)
        idle()

        assertEquals(legacy, (prompt as DriveBackupPrompt.Connected).account)
    }
}