package com.anod.appwatcher.backup.gdrive

import android.accounts.Account
import android.app.Application
import android.app.Notification
import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.anod.appwatcher.R
import com.anod.appwatcher.backup.DbJsonReader
import com.anod.appwatcher.backup.DbJsonWriter
import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.TagsTable
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.Price
import com.anod.appwatcher.database.entities.Tag
import com.anod.appwatcher.diagnostics.DiagnosticAllowlist
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.preferences.TestNotificationManager
import com.anod.appwatcher.sync.SyncNotification
import com.anod.appwatcher.sync.UpdateCheckHarness
import com.anod.appwatcher.sync.syncGDriveWithin
import com.google.android.gms.auth.GoogleAuthException
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAccountCredential
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAuthIOException
import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.http.HttpHeaders
import com.google.api.client.http.HttpRequest
import com.google.api.client.http.HttpRequestInitializer
import com.google.api.client.http.HttpResponseException
import com.google.api.client.http.javanet.DefaultConnectionFactory
import info.anodsplace.applog.AppLog
import info.anodsplace.context.ApplicationContext
import info.anodsplace.framework.json.JsonWriter
import info.anodsplace.notification.NotificationManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    application = Application::class,
    shadows = [
        BackupTransportShadow::class,
        BackupCredentialShadow::class,
        BackupJsonWriterShadow::class
    ],
    instrumentedPackages = [
        "com.google.api.client",
        "info.anodsplace.framework.json"
    ]
)
class GDriveFailureTest {

    private lateinit var context: Context
    private lateinit var db: AppsDatabase
    private val account = Account("backup-test@example.invalid", "com.google")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        BackupTransportShadow.reset()
        BackupCredentialShadow.accounts.clear()
        BackupCredentialShadow.stall = false
        BackupJsonWriterShadow.cacheDir = context.cacheDir
        BackupJsonWriterShadow.onSnapshot = null
        BackupJsonWriterShadow.evictCache = false
        BackupJsonWriterShadow.otherEvictionDir = null
        BackupJsonWriterShadow.evictedFiles = 0
    }

    @After
    fun tearDown() {
        BackupTransportShadow.disconnectAll()
        db.close()
        listOf(context.cacheDir, context.noBackupFilesDir, File(context.noBackupFilesDir, "drive-staging")).forEach { dir ->
            dir.listFiles()?.filter { it.name.startsWith(AppListFile.fileName) }?.forEach {
                assertTrue("Staging file could not be removed (possibly still open)", it.delete())
            }
        }
    }

    @Test
    fun networkDownloadPreservesOriginalException() = runBackup {
        val expected = ConnectException("test download connection failure")
        BackupTransportShadow.downloadFailure = expected
        val file = existingFile()

        assertNetworkFailure(expected, failure { file.read(FILE_ID) { } })
    }

    @Test
    fun syncDownloadPreservesNetworkCause() = runBackup {
        val expected = ConnectException("test download connection failure")
        BackupTransportShadow.downloadFailure = expected

        val error = failure { sync().doSync() }

        assertTrue(error is GDriveSync.SyncError)
        assertNetworkFailure(expected, error.cause!!)
    }

    @Test
    fun networkUploadPreservesOriginalException() = runBackup {
        val expected = ConnectException("test upload connection failure")
        BackupTransportShadow.uploadFailure = expected
        val file = existingFile()

        assertNetworkFailure(expected, failure { file.write(FILE_ID, DbJsonWriter(), db) })
    }

    @Test
    fun networkUploadPreservesRecordsInBothCallers() = runBackup {
        insertDeletionRecords()
        val expected = ConnectException("test upload connection failure")
        BackupTransportShadow.uploadFailure = expected

        val syncError = failure { sync().doSync() }
        assertTrue(syncError is GDriveSync.SyncError)
        assertNetworkFailure(expected, syncError.cause!!)
        assertDeletionRecords()
        assertNetworkFailure(expected, failure { upload().doUploadInBackground() })
        assertDeletionRecords()
        assertNoStagingFiles()
    }

    @Test
    fun listingFailurePreservesCauseAndDeletionRecords() = runBackup {
        insertDeletionRecords()
        val expected = ConnectException("test listing connection failure")
        BackupTransportShadow.listFailure = expected

        assertNetworkFailure(expected, failure { sync().doSync() }.cause!!)
        assertNetworkFailure(expected, failure { upload().doUploadInBackground() })
        assertDeletionRecords()
        assertNoStagingFiles()
    }

    @Test
    fun quotaFailurePreservesDeletionRecordsInSync() = runBackup {
        assertQuotaFailurePreservesRecords(sync = true)
    }

    @Test
    fun quotaFailurePreservesDeletionRecordsInUpload() = runBackup {
        assertQuotaFailurePreservesRecords(sync = false)
    }

    @Test
    fun failedWorkerDoesNotReportSuccessOrAdvanceLastSyncTime() = runBackup {
        insertDeletionRecords()
        BackupTransportShadow.uploadDeniedReason = "storageQuotaExceeded"
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = 123L
            repeat(2) {
                assertEquals("Failed backup reported worker success", ListenableWorker.Result.failure(), service.doWork())
            }

            assertEquals("Failed backup advanced last-success time", 123L, service.prefs.lastDriveSyncTime)
            assertDeletionRecords()
            assertEquals("Full Drive must be notified once", listOf(SyncNotification.GMS_NOTIFICATION_ID), service.notifiedIds)
            val notification = service.notifications.posted.single().second
            assertEquals(context.getString(R.string.google_drive_sync_failed), notification.extras.getString(Notification.EXTRA_TITLE))
            assertEquals(context.getString(R.string.google_drive_storage_full), notification.extras.getString(Notification.EXTRA_TEXT))
            assertTrue("Full Drive must not be reported: ${service.reportedErrors}", service.reportedErrors.isEmpty())
            assertTrue(service.notifications.cancelled.isEmpty())

            BackupTransportShadow.uploadDeniedReason = null
            assertEquals(ListenableWorker.Result.success(), service.doWork())
            assertEquals(null, service.prefs.driveSyncProblem)
            assertEquals("Recovered backup must dismiss the notification", listOf(SyncNotification.GMS_NOTIFICATION_ID), service.notifications.cancelled)
        }
    }

    @Test
    fun quotaAlertCanReturnAfterAnAuthorizationAlertReplacesIt() = runBackup {
        BackupTransportShadow.uploadDeniedReason = "storageQuotaExceeded"
        withUploadService { service ->
            service.doWork()
            val problems = service.problems
            problems.notifySignInRequired(checkNotNull(problems.syncSession("test")).generation)
            service.doWork()
            service.doWork()

            val quota = context.getString(R.string.google_drive_storage_full)
            val signIn = context.getString(R.string.google_drive_sync_action)
            assertEquals(listOf(quota, signIn, quota), service.notifications.posted.map { it.second.extras.getString(Notification.EXTRA_TEXT) })
        }
    }

    @Test
    fun removedDriveAccountPausesFurtherUploadsBeforeRequestingCredentials() = runBackup {
        // GoogleAccountCredential wraps auth failures in GoogleAuthIOException, which only sets the cause and has no message.
        val removedAccount = GoogleAuthIOException(GoogleAuthException("AccountNotPresent"))
        assertEquals(null, removedAccount.message)
        BackupTransportShadow.listFailure = removedAccount

        val syncError = failure { sync().doSync() }
        assertEquals(null, (syncError as GDriveSync.SyncError).error)
        assertEquals(DriveSyncProblem.AccountNotPresent, DriveSyncProblem.from(syncError))

        withUploadService { service ->
            BackupCredentialShadow.accounts.clear()
            assertEquals(ListenableWorker.Result.failure(), service.doWork())
            val requests = BackupCredentialShadow.accounts.toList()
            assertEquals(setOf(account), requests.toSet())
            BackupTransportShadow.listFailure = null

            assertEquals(ListenableWorker.Result.failure(), service.doWork())
            assertEquals(requests, BackupCredentialShadow.accounts)
            assertEquals(null, BackupTransportShadow.uploaded)
            assertTrue(service.prefs.isDriveAccountSignInRequired)

            assertEquals(DriveSyncProblem.AccountNotPresent.key, service.prefs.driveSyncProblem)
            assertEquals("Removed account must be notified once", listOf(SyncNotification.GMS_NOTIFICATION_ID), service.notifiedIds)
            val notification = service.notifications.posted.single().second
            assertEquals(context.getString(R.string.google_drive_account_not_found), notification.extras.getString(Notification.EXTRA_TITLE))
            val action = notification.extras.getString(Notification.EXTRA_TEXT)!!
            assertEquals(context.getString(R.string.google_drive_backup_paused_action), action)
            assertTrue("Keep the collapsed notification action short", action.length <= 42)
            assertTrue("Removed account must not be reported: ${service.reportedErrors}", service.reportedErrors.isEmpty())
        }
    }

    @Test
    fun legacyDriveUploadsWaitForConsentThenMergeTheConfirmedAccountsBackup() = runBackup {
        withUploadService { service ->
            service.prefs.driveAccount = null
            service.prefs.lastDriveSyncTime = 123L
            repeat(2) { assertEquals(ListenableWorker.Result.failure(), service.doWork()) }

            assertTrue(service.prefs.isDriveSyncEnabled)
            assertTrue(service.prefs.isDriveAccountSignInRequired)
            assertEquals(123L, service.prefs.lastDriveSyncTime)
            assertEquals(listOf(SyncNotification.GMS_NOTIFICATION_ID), service.notifiedIds)
            assertTrue(service.reportedErrors.isEmpty())
            assertTrue(BackupCredentialShadow.accounts.isEmpty())
            assertEquals(null, BackupTransportShadow.uploaded)

            val chosen = Account("replacement@example.invalid", "com.google")
            service.problems.accountSelected(service.problems.beginAccountSelection(), chosen)
            BackupTransportShadow.remoteJson = """{"apps":[],"tags":[{"id":73,"name":"other-device","color":1}]}"""
            db.tags().insert("local", Tag.DEFAULT_COLOR)
            assertEquals(ListenableWorker.Result.success(), service.doWork())
            assertEquals(setOf(chosen), BackupCredentialShadow.accounts.toSet())
            val payload = String(checkNotNull(BackupTransportShadow.uploaded), Charsets.UTF_8)
            assertEquals(setOf("other-device", "local"), DbJsonReader().read(payload.reader()).tags.map { it.name }.toSet())
            assertTrue(service.prefs.lastDriveSyncTime > 0)

            // Later local edits can use the upload-only path.
            BackupTransportShadow.downloadFailure = ConnectException("unexpected second download")
            assertEquals(ListenableWorker.Result.success(), service.doWork())
        }
    }

    @Test
    fun disablingBackupDuringTheFirstDownloadPreventsImportAndUpload() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            BackupTransportShadow.remoteJson = REMOTE_BACKUP
            BackupTransportShadow.onDownload = service.problems::disable

            val result = service.doWork()

            assertFalse(service.prefs.isDriveSyncEnabled)
            assertEquals(0, db.apps().count(true))
            assertTrue(db.tags().load().isEmpty())
            assertEquals(null, BackupTransportShadow.uploaded)
            assertEquals(ListenableWorker.Result.failure(), result)
            assertTrue(service.reportedErrors.isEmpty())
            assertNoStagingFiles()
        }
    }

    @Test
    fun disablingBackupAfterReadingRemoteAppsRollsBackTheWholeImport() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            BackupTransportShadow.remoteJson = REMOTE_BACKUP
            val previousLogger = AppLog.logger
            AppLog.logger = object : AppLog.Logger {
                override fun println(priority: Int, tag: String, msg: String) {
                    previousLogger.println(priority, tag, msg)
                    if (msg.contains("Read from remote 1 apps")) service.problems.disable()
                }
            }
            try {
                assertEquals(ListenableWorker.Result.failure(), service.doWork())
            } finally {
                AppLog.logger = previousLogger
            }

            assertFalse(service.prefs.isDriveSyncEnabled)
            assertEquals(0, db.apps().count(true))
            assertTrue(db.tags().load().isEmpty())
            assertEquals(null, BackupTransportShadow.uploaded)
            assertTrue(service.reportedErrors.isEmpty())
            assertNoStagingFiles()
        }
    }

    @Test
    fun replacingTheAccountAfterSerializationDoesNotUploadTheOldSnapshot() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            val next = Account("replacement@example.invalid", "com.google")
            BackupJsonWriterShadow.onSnapshot = {
                service.problems.accountSelected(service.problems.beginAccountSelection(), next)
            }

            val result = service.doWork()

            assertEquals(next, service.prefs.driveAccount)
            assertEquals(null, BackupTransportShadow.uploaded)
            assertEquals(-1L, service.prefs.lastDriveSyncTime)
            assertEquals(ListenableWorker.Result.failure(), result)
            assertTrue(service.reportedErrors.isEmpty())
            assertNoStagingFiles()
        }
    }

    @Test
    fun editsAfterTheFirstSnapshotAreUploadedWithoutCancelingTheMerge() = runBackup {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val work = WorkManager.getInstance(context)
        val driver = checkNotNull(WorkManagerTestInitHelper.getTestDriver(context))
        fun pending() = work.getWorkInfosForUniqueWork("GDriveUpload").get().single { !it.state.isFinished }
        suspend fun runUpload(upload: WorkInfo) {
            driver.setInitialDelayMet(upload.id)
            driver.setAllConstraintsMet(upload.id)
            val result = withTimeout(10_000) { work.getWorkInfoByIdFlow(upload.id).first { it?.state?.isFinished == true } }
            assertEquals(WorkInfo.State.SUCCEEDED, result?.state)
        }

        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            service.observer.onInvalidated(setOf(TagsTable.TABLE))
            BackupTransportShadow.onUpload = {
                runBlocking { db.tags().insert("late", Tag.DEFAULT_COLOR) }
                repeat(2) { service.observer.onInvalidated(setOf(TagsTable.TABLE)) }
            }
            runUpload(pending())
            assertFalse(checkNotNull(BackupTransportShadow.uploaded).decodeToString().contains("late"))

            BackupTransportShadow.onUpload = null
            runUpload(pending())
            val payload = checkNotNull(BackupTransportShadow.uploaded).decodeToString()
            assertEquals(listOf("late"), DbJsonReader().read(payload.reader()).tags.map { it.name })
        }
    }

    @Test
    fun removalDuringFirstUploadSurvivesAFullSyncBeforeTheFollowUp() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            BackupTransportShadow.remoteJson = REMOTE_BACKUP
            BackupTransportShadow.onUpload = {
                runBlocking {
                    val app = checkNotNull(db.apps().loadApp("remote"))
                    db.apps().updateStatus(app.rowId, App.STATUS_DELETED)
                }
            }
            assertEquals(ListenableWorker.Result.success(), service.doWork())

            BackupTransportShadow.onUpload = null
            BackupTransportShadow.remoteJson = checkNotNull(BackupTransportShadow.uploaded).decodeToString()
            assertEquals(App.STATUS_NORMAL, DbJsonReader().read(BackupTransportShadow.remoteJson.reader()).apps.single().status)
            sync().doSync()

            val merged = checkNotNull(BackupTransportShadow.uploaded).decodeToString()
            assertEquals(App.STATUS_DELETED, DbJsonReader().read(merged.reader()).apps.single().status)
            assertEquals(0, db.apps().count(true))
        }
    }

    @Test
    fun uploadOnlyKeepsAppsRewatchedOrRemovedAfterSerialization() = runBackup {
        insertDeletionRecords()
        GDriveSync.insertRemoteItems(REMOTE_BACKUP.reader(), db)
        val rewatched = checkNotNull(db.apps().loadApp("deleted"))
        val removed = checkNotNull(db.apps().loadApp("remote"))
        BackupTransportShadow.onUpload = {
            runBlocking {
                db.apps().updateStatus(rewatched.rowId, App.STATUS_NORMAL)
                db.apps().updateStatus(removed.rowId, App.STATUS_DELETED)
            }
        }

        upload().doUploadInBackground()

        assertEquals(App.STATUS_NORMAL, db.apps().loadApp("deleted")?.status)
        assertEquals(App.STATUS_DELETED, db.apps().loadApp("remote")?.status)
    }

    @Test
    fun firstBackupCreatesAFileForActiveTagsWithoutWatchedApps() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            BackupTransportShadow.remoteExists = false
            db.tags().insert("active", Tag.DEFAULT_COLOR)
            db.tags().insertDeleted("removed", Tag.DEFAULT_COLOR)

            assertEquals(ListenableWorker.Result.success(), service.doWork())

            val payload = checkNotNull(BackupTransportShadow.uploaded).decodeToString()
            val backup = DbJsonReader().read(payload.reader())
            assertTrue(backup.apps.isEmpty())
            assertEquals(listOf("active"), backup.tags.map { it.name })
            assertTrue(service.prefs.lastDriveSyncTime > 0)
        }
    }

    @Test
    fun failedFirstUploadDoesNotLeaveAnEmptyFileThatBlocksRetry() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            BackupTransportShadow.remoteExists = false
            db.tags().insert("local", Tag.DEFAULT_COLOR)
            BackupTransportShadow.uploadFailure = SocketTimeoutException("first upload failed")

            assertEquals(ListenableWorker.Result.retry(), service.doWork())
            assertEquals(-1L, service.prefs.lastDriveSyncTime)
            assertFalse(BackupTransportShadow.remoteExists)

            BackupTransportShadow.uploadFailure = null
            assertEquals(ListenableWorker.Result.success(), service.doWork())
            assertTrue(BackupTransportShadow.remoteExists)
            val backup = DbJsonReader().read(BackupTransportShadow.remoteJson.reader())
            assertEquals(listOf("local"), backup.tags.map { it.name })
            assertTrue(service.prefs.lastDriveSyncTime > 0)
            assertNoStagingFiles()
        }
    }

    @Test
    fun interruptedFirstUploadRetriesTheMergeWithLateEdits() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            BackupTransportShadow.onUpload = {
                runBlocking { db.tags().insert("late", Tag.DEFAULT_COLOR) }
                throw SocketTimeoutException("response lost")
            }
            assertEquals(ListenableWorker.Result.retry(), service.doWork())
            assertEquals(-1L, service.prefs.lastDriveSyncTime)

            BackupTransportShadow.onUpload = null
            BackupTransportShadow.remoteJson = """{"apps":[],"tags":[{"id":73,"name":"other-device","color":1}]}"""
            assertEquals(ListenableWorker.Result.success(), service.doWork())
            val payload = checkNotNull(BackupTransportShadow.uploaded).decodeToString()
            assertEquals(setOf("other-device", "late"), DbJsonReader().read(payload.reader()).tags.map { it.name }.toSet())
        }
    }

    @Test
    fun initialMergeRetriesRateLimitsAndServerErrorsButNotDeniedAccess() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            for (status in listOf(429, 503, 403)) {
                BackupTransportShadow.listFailure = HttpResponseException.Builder(status, "Drive failure", HttpHeaders()).build()
                val expected = if (status == 403) ListenableWorker.Result.failure() else ListenableWorker.Result.retry()
                assertEquals("HTTP $status", expected, service.doWork())
                assertEquals(-1L, service.prefs.lastDriveSyncTime)
            }
        }
    }

    @Test
    fun initialMergeRetriesStructuredDriveThrottlingButNotPermissionErrors() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            for (reason in listOf("rateLimitExceeded", "userRateLimitExceeded", "insufficientFilePermissions")) {
                BackupTransportShadow.uploadDeniedReason = reason
                val expected = if (reason == "insufficientFilePermissions") ListenableWorker.Result.failure() else ListenableWorker.Result.retry()
                assertEquals(reason, expected, service.doWork())
                assertEquals(-1L, service.prefs.lastDriveSyncTime)
                assertEquals(null, service.prefs.driveSyncProblem)
            }
        }
    }

    @Test
    fun firstMergeDoesNotRetryFullStorageOrAMissingAccount() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            BackupTransportShadow.uploadDeniedReason = "storageQuotaExceeded"
            assertEquals(ListenableWorker.Result.failure(), service.doWork())
            assertEquals(DriveSyncProblem.StorageQuotaExceeded.key, service.prefs.driveSyncProblem)

            BackupTransportShadow.uploadDeniedReason = null
            BackupTransportShadow.listFailure = GoogleAuthIOException(GoogleAuthException("AccountNotPresent"))
            assertEquals(ListenableWorker.Result.failure(), service.doWork())
            assertTrue(service.prefs.isDriveAccountSignInRequired)
            assertEquals(-1L, service.prefs.lastDriveSyncTime)
            assertTrue(service.reportedErrors.isEmpty())
        }
    }

    @Test
    fun failedFirstMergeCannotFallBackToOverwritingTheBackup() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            BackupTransportShadow.downloadFailure = ConnectException("download failed")
            repeat(2) {
                assertEquals(ListenableWorker.Result.retry(), service.doWork())
                assertEquals(-1L, service.prefs.lastDriveSyncTime)
                assertEquals(null, BackupTransportShadow.uploaded)
            }
            BackupTransportShadow.downloadFailure = null
            assertEquals(ListenableWorker.Result.success(), service.doWork())
            assertTrue(service.prefs.lastDriveSyncTime > 0)
        }
    }

    @Test
    fun truncatedGzipDownloadRetriesTheFirstMerge() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            BackupTransportShadow.truncateGzipDownload = true
            assertEquals(ListenableWorker.Result.retry(), service.doWork())
            assertEquals(-1L, service.prefs.lastDriveSyncTime)
            assertEquals(null, BackupTransportShadow.uploaded)
            assertNoStagingFiles()

            BackupTransportShadow.truncateGzipDownload = false
            BackupTransportShadow.remoteJson = REMOTE_BACKUP
            db.tags().insert("local", Tag.DEFAULT_COLOR)
            assertEquals(ListenableWorker.Result.success(), service.doWork())
            val payload = checkNotNull(BackupTransportShadow.uploaded).decodeToString()
            assertEquals(setOf("remote", "local"), DbJsonReader().read(payload.reader()).tags.map { it.name }.toSet())
        }
    }

    @Test
    fun incompleteStoredJsonDoesNotRetryOrOverwriteTheBackup() = runBackup {
        withUploadService { service ->
            service.prefs.lastDriveSyncTime = -1L
            BackupTransportShadow.remoteJson = REMOTE_BACKUP.dropLast(1)
            assertEquals(ListenableWorker.Result.failure(), service.doWork())
            assertEquals(-1L, service.prefs.lastDriveSyncTime)
            assertEquals(null, BackupTransportShadow.uploaded)
            assertEquals(0, db.apps().count(true))
            assertNoStagingFiles()
        }
    }

    @Test
    fun legacyBackupDoesNotBorrowThePlayAccountOrStopPlayUpdates() = runBackup {
        val harness = UpdateCheckHarness(context)
        try {
            harness.preferences.isDriveSyncEnabled = true

            assertEquals(0, harness.updateCheck.perform(Data.EMPTY))

            assertTrue(BackupCredentialShadow.accounts.isEmpty())
            assertTrue(harness.preferences.isDriveAccountSignInRequired)
            assertNotNull(harness.preferences.account)
            assertEquals(null, harness.preferences.driveAccount)
            assertTrue(harness.preferences.lastUpdateTime > 0)
            assertEquals(-1L, harness.preferences.lastDriveSyncTime)
        } finally {
            harness.close()
        }
    }

    @Test
    fun absentRemoteWithOnlyDeletedAppsDoesNotAcknowledgeDeletion() = runBackup {
        insertDeletionRecords()
        BackupTransportShadow.remoteExists = false

        sync().doSync()

        assertDeletionRecords()
        assertEquals(null, BackupTransportShadow.uploaded)
        assertNoStagingFiles()
    }

    @Test
    fun absentRemoteCreatesAndUploadsNewBackup() = runBackup {
        insertDeletionRecords()
        val app = db.apps().loadPackages(true).single()
        db.apps().updateStatus(app.rowId, App.STATUS_NORMAL)
        BackupTransportShadow.remoteExists = false

        sync().doSync()

        assertNotNull(BackupTransportShadow.uploaded)
        assertEquals(1, db.apps().count(false))
        assertTrue(db.tags().loadDeletedIds().isEmpty())
        assertNoStagingFiles()
    }

    @Test
    fun cacheEvictionAfterSerializationDoesNotLoseUpload() = runBackup {
        BackupJsonWriterShadow.evictCache = true
        val file = existingFile()

        val bytes = file.write(FILE_ID, DbJsonWriter(), db).bytes

        assertTrue("Serialized cache file was lost before upload (${BackupJsonWriterShadow.evictedFiles} files evicted)", bytes > 0)
        assertNotNull(BackupTransportShadow.uploaded)
        assertEquals(0, BackupJsonWriterShadow.evictedFiles)
    }

    @Test
    fun missingStagingFileFailsUploadAndPreservesDeletionRecords() = runBackup {
        insertDeletionRecords()
        BackupJsonWriterShadow.evictCache = true
        BackupJsonWriterShadow.otherEvictionDir = File(context.noBackupFilesDir, "drive-staging")

        assertTrue(failure { upload().doUploadInBackground() } is FileNotFoundException)
        assertEquals(1, BackupJsonWriterShadow.evictedFiles)
        assertDeletionRecords()
        assertNoStagingFiles()
    }

    @Test
    fun stagingIsRemovedAfterSuccessfulUpload() = runBackup {
        existingFile().write(FILE_ID, DbJsonWriter(), db)

        assertNoStagingFiles()
    }

    @Test
    fun abandonedSnapshotsArePurgedBeforeTransfer() = runBackup {
        val dir = File(context.noBackupFilesDir, "drive-staging")
        assertTrue(dir.mkdirs() || dir.isDirectory)
        val abandoned = File(dir, "${AppListFile.fileName}-abandoned.json")
        abandoned.writeText("""{"apps":[],"tags":[]}""")
        try {
            existingFile().write(FILE_ID, DbJsonWriter(), db)

            assertTrue("Abandoned snapshot was retained", !abandoned.exists())
        } finally {
            abandoned.delete()
        }
    }

    @Test
    fun concurrentTransferDoesNotPurgeActiveReader() = runBackup {
        coroutineScope {
            val reading = CompletableDeferred<File>()
            val finishReading = CompletableDeferred<Unit>()
            val first = existingFile()
            val second = existingFile()
            val read = async {
                first.read(FILE_ID) { reader ->
                    val dir = File(context.noBackupFilesDir, "drive-staging")
                    val active = dir.listFiles().orEmpty().single()
                    reading.complete(active)
                    finishReading.await()
                    assertTrue("Concurrent transfer deleted active snapshot", active.exists())
                    assertEquals(emptyList<Tag>(), DbJsonReader().read(reader).tags)
                }
            }
            try {
                val active = reading.await()
                second.write(FILE_ID, DbJsonWriter(), db)
                assertTrue("Concurrent cleanup deleted active snapshot", active.exists())
            } finally {
                finishReading.complete(Unit)
            }
            read.await()
        }
        assertNoStagingFiles()
    }

    @Test
    fun stagingIsRemovedAfterReaderCloses() = runBackup {
        existingFile().read(FILE_ID) { assertEquals(emptyList<Tag>(), DbJsonReader().read(it).tags) }

        assertNoStagingFiles()
    }

    @Test
    fun stagingIsRemovedAfterDownloadFailure() = runBackup {
        BackupTransportShadow.downloadFailure = ConnectException("test download connection failure")
        assertTrue(failure { existingFile().read(FILE_ID) { } } is ConnectException)

        assertNoStagingFiles()
    }

    @Test
    fun readerCancellationClosesStagingAndPropagates() = runBackup {
        val error = failure {
            existingFile().read(FILE_ID) { throw CancellationException("test reader cancellation") }
        }

        assertTrue(error is CancellationException)
        assertEquals("test reader cancellation", error.message)
        assertNoStagingFiles()
    }

    @Test
    fun downloadCancellationClosesStagingAndPropagates() = runBackup {
        BackupTransportShadow.downloadFailure = CancellationException("test download cancellation")

        val error = failure { sync().doSync() }
        assertTrue(error is CancellationException)
        assertEquals("test download cancellation", error.message)
        assertNoStagingFiles()
    }

    @Test
    fun cancellationPropagatesAndPreservesRecordsInSync() = runBackup {
        assertCancellationPreservesRecords(sync = true)
    }

    @Test
    fun cancellationPropagatesAndPreservesRecordsInUpload() = runBackup {
        assertCancellationPreservesRecords(sync = false)
    }

    @Test
    fun stalledCredentialAcquisitionTimesOutDriveSync() = runBackup {
        BackupCredentialShadow.stall = true

        val completed = syncGDriveWithin(STALL_BOUND_MILLIS) { sync().doSync() }

        assertFalse("Pending authentication must time out, not fail the sync", completed)
        assertEquals(listOf(account), BackupCredentialShadow.accounts)
        assertEquals(null, BackupTransportShadow.uploaded)
    }

    @Test
    fun compressedDownloadWithoutOutputIsAbandonedWithinDriveSyncBound() = runBackup {
        assertStalledSyncIsAbandoned(BackupTransportShadow.Stall.COMPRESSED_DOWNLOAD)
    }

    @Test
    fun stalledUploadIsAbandonedWithinDriveSyncBound() = runBackup {
        assertStalledSyncIsAbandoned(BackupTransportShadow.Stall.UPLOAD)
    }

    @Test
    fun slowMetadataResponseIsAbandonedWithinDriveSyncBound() = runBackup {
        assertStalledSyncIsAbandoned(BackupTransportShadow.Stall.METADATA)
    }

    @Test
    fun successfulRoundTripAndUploadCleanup() = runBackup {
        insertDeletionRecords()
        val tagId = db.tags().insert("Kept", Tag.DEFAULT_COLOR).toInt()
        val file = existingFile()
        val bytes = file.write(FILE_ID, DbJsonWriter(), db).bytes
        BackupTransportShadow.remoteJson = String(BackupTransportShadow.uploaded!!, Charsets.UTF_8)
        assertTrue("Unexpected upload payload: ${BackupTransportShadow.remoteJson.take(100)}",
            BackupTransportShadow.remoteJson.startsWith("{\"apps\":"))

        file.read(FILE_ID) { reader ->
            val restored = DbJsonReader().read(reader)
            assertEquals(listOf(tagId), restored.tags.map { it.id })
            assertEquals(listOf("deleted"), restored.apps.map { it.appId })
        }
        assertEquals(BackupTransportShadow.uploaded!!.size.toLong(), bytes)
        upload().doUploadInBackground()
        assertEquals(0, db.apps().count(true))
        assertTrue(db.appTags().load().isEmpty())
        assertTrue(db.tags().loadDeletedIds().isEmpty())
        insertDeletionRecords()
        sync().doSync()
        assertEquals(0, db.apps().count(true))
        assertTrue(db.appTags().load().isEmpty())
        assertTrue(db.tags().loadDeletedIds().isEmpty())
        assertNoStagingFiles()
    }

    private suspend fun assertQuotaFailurePreservesRecords(sync: Boolean) {
        insertDeletionRecords()
        BackupTransportShadow.uploadDeniedReason = "storageQuotaExceeded"
        val error = try {
            if (sync) sync().doSync() else upload().doUploadInBackground()
            null
        } catch (e: Exception) {
            e
        }

        assertDeletionRecords()
        val cause = if (sync) error?.cause else error
        if (sync) assertEquals(null, (error as GDriveSync.SyncError).error)
        assertTrue("Drive quota failure must propagate, not return success", cause is GoogleJsonResponseException)
        assertEquals("storageQuotaExceeded", (cause as GoogleJsonResponseException).details.errors.single().reason)
        assertEquals(DriveSyncProblem.StorageQuotaExceeded, DriveSyncProblem.from(error!!))
        assertNoStagingFiles()
    }

    private suspend fun assertCancellationPreservesRecords(sync: Boolean) {
        insertDeletionRecords()
        val expected = CancellationException("test upload cancellation")
        BackupTransportShadow.uploadFailure = expected

        val error = failure {
            if (sync) sync().doSync() else upload().doUploadInBackground()
        }
        assertTrue(error is CancellationException)
        assertEquals(expected.message, error.message)
        assertDeletionRecords()
        assertNoStagingFiles()
    }

    private suspend fun assertStalledSyncIsAbandoned(stall: BackupTransportShadow.Stall) {
        insertDeletionRecords()
        BackupTransportShadow.stall = stall

        val completed = syncGDriveWithin(STALL_BOUND_MILLIS) { sync().doSync() }
        val stalledMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - BackupTransportShadow.stallStartedAt)

        assertFalse("Stalled Drive sync must time out", completed)
        assertTrue("Stalled transfer was not reached", BackupTransportShadow.stallStartedAt > 0)
        assertTrue("Stalled transfer held Drive sync for ${stalledMillis}ms", stalledMillis < BackupTransportShadow.STALL_MILLIS)
        assertDeletionRecords()
        assertNoStagingFiles()
    }

    private suspend fun insertDeletionRecords() {
        AppListTable.Queries.insert(
            App(
                rowId = 0, appId = "deleted", packageName = "deleted.package",
                versionNumber = 1, versionName = "1.0", title = "Deleted", creator = "test",
                iconUrl = "", status = App.STATUS_DELETED, uploadDate = "", price = Price("", "", 0),
                detailsUrl = null, uploadTime = 0, appType = "", syncTime = 0
            ),
            db
        )
        db.appTags().insert("deleted", 123)
        db.tags().insertDeleted("Deleted tag", Tag.DEFAULT_COLOR)
    }

    private suspend fun assertDeletionRecords() {
        assertEquals("Failed upload removed app tombstone", 1, db.apps().count(true))
        assertEquals("Failed upload removed app/tag link", 1, db.appTags().load().size)
        assertEquals(listOf("Deleted tag"), db.tags().loadDeletedNames())
    }

    private fun assertNoStagingFiles() {
        listOf(context.cacheDir, context.noBackupFilesDir, File(context.noBackupFilesDir, "drive-staging")).forEach { dir ->
            assertTrue("Leaked backup staging file in ${dir.name}",
                dir.listFiles().orEmpty().none { it.name.startsWith(AppListFile.fileName) })
        }
    }

    private suspend fun existingFile(): DriveIdFile {
        val service = DriveService(HttpRequestInitializer { }, "Backup test")
        return DriveIdFile(AppListFile, service, context).also { assertEquals(FILE_ID, it.getId()) }
    }

    private fun sync() = GDriveSync(account, ApplicationContext(context), db)

    private fun upload() = GDriveUpload(account, ApplicationContext(context), db)

    /** Runs [block] with [UploadService] dependencies bound in Koin, recording notifications and errors reported to Crashlytics. */
    private suspend fun withUploadService(block: suspend (UploadServiceRun) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val service = UploadServiceRun(Preferences(context, NotificationManager.NoOp(), scope, DiagnosticAllowlist(emptySet())))
        service.prefs.driveAccount = account
        service.prefs.isDriveSyncEnabled = true
        service.prefs.lastDriveSyncTime = 123L
        val previousListener = AppLog.instance.listener
        AppLog.instance.listener = object : AppLog.Listener {
            override fun onLogException(tr: Throwable) {
                service.reportedErrors.add(tr)
            }
        }
        startKoin {
            modules(module {
                single { service.prefs }
                single { service.problems }
                single { service.observer }
                factory { (selected: Account) -> GDriveSync(selected, ApplicationContext(context), db) }
                factory { (selected: Account) -> GDriveUpload(selected, ApplicationContext(context), db) }
            })
        }
        try {
            block(service)
        } finally {
            stopKoin()
            AppLog.instance.listener = previousListener
            scope.cancel()
        }
    }

    private inner class UploadServiceRun(val prefs: Preferences) {
        val notifications = TestNotificationManager()
        val problems = DriveSyncProblems(ApplicationContext(context), notifications, prefs)
        val observer = UploadServiceContentObserver(context, prefs)
        val reportedErrors = mutableListOf<Throwable>()
        val notifiedIds: List<Int>
            get() = notifications.posted.map { it.first }

        suspend fun doWork() = TestListenableWorkerBuilder<UploadService>(context).build().doWork()
    }

    private fun assertNetworkFailure(expected: ConnectException, actual: Throwable) {
        assertTrue(actual is ConnectException)
        assertEquals(expected.message, actual.message)
        // Coroutine stack-trace recovery may copy exceptions, retaining the original as their cause.
        assertSame(expected, generateSequence(actual) { it.cause }.last())
    }

    private suspend fun failure(block: suspend () -> Unit): Throwable {
        try {
            block()
        } catch (e: Throwable) {
            return e
        }
        fail("Expected backup failure but operation returned successfully")
        error("unreachable")
    }

    private fun runBackup(block: suspend () -> Unit) {
        val task = FutureTask { runBlocking { block() } }
        val thread = Thread(task, "backup-regression").apply { isDaemon = true }
        thread.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!task.isDone && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            thread.join(10)
        }
        try {
            task.get(1, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw e.cause!!
        } finally {
            task.cancel(true)
        }
    }

    private companion object {
        const val FILE_ID = "test-file"
        const val REMOTE_BACKUP = """{"apps":[{"id":"remote","packageName":"remote.package"}],"tags":[{"id":73,"name":"remote","color":1}]}"""

        // Long enough to reach the stalled transfer, far shorter than the stall itself.
        const val STALL_BOUND_MILLIS = 3_000L
    }
}

@Implements(DefaultConnectionFactory::class, isInAndroidSdk = false)
class BackupTransportShadow {
    @Implementation
    fun openConnection(url: URL): HttpURLConnection = connection(url)

    /** A response that never ends; its reads and writes wait like socket I/O until disconnected. */
    enum class Stall { COMPRESSED_DOWNLOAD, UPLOAD, METADATA }

    companion object {
        const val STALL_MILLIS = 20_000L
        private const val DRIP_MILLIS = 10L
        private val GZIP_HEADER = intArrayOf(0x1f, 0x8b, 0x08, 0, 0, 0, 0, 0, 0, 0xff)

        // A non-final stored deflate block without data: inflating it never produces output.
        private val EMPTY_DEFLATE_BLOCK = intArrayOf(0, 0, 0, 0xff, 0xff)
        private val connectionsOpen = CopyOnWriteArrayList<CountDownLatch>()
        var downloadFailure: Exception? = null
        var truncateGzipDownload = false
        var uploadFailure: Exception? = null
        var listFailure: Exception? = null
        var uploadDeniedReason: String? = null
        var remoteExists = true
        var stall: Stall? = null
        var uploaded: ByteArray? = null
        var onDownload: (() -> Unit)? = null
        var onUpload: (() -> Unit)? = null
        var remoteJson = """{"apps":[],"tags":[]}"""

        @Volatile var stallStartedAt = 0L

        fun reset() {
            downloadFailure = null
            truncateGzipDownload = false
            uploadFailure = null
            listFailure = null
            uploadDeniedReason = null
            remoteExists = true
            stall = null
            stallStartedAt = 0L
            connectionsOpen.clear()
            uploaded = null
            onDownload = null
            onUpload = null
            remoteJson = """{"apps":[],"tags":[]}"""
        }

        /** Ends stalls left behind by a failed test. */
        fun disconnectAll() = connectionsOpen.forEach { it.countDown() }

        private fun connection(url: URL): HttpURLConnection = object : HttpURLConnection(url) {
            private val output = ByteArrayOutputStream()
            private val open = CountDownLatch(1).also { connectionsOpen += it }
            private val isUpload = url.path.contains("/upload/") || url.path.contains("upload-session")
            private val isDownload = url.query?.contains("alt=media") == true
            private val compressedDownload = isDownload && (truncateGzipDownload || stall == Stall.COMPRESSED_DOWNLOAD)
            private val isInitiation = url.query?.contains("uploadType=resumable") == true
            private val isStalled: Boolean
                get() = when (stall) {
                    Stall.COMPRESSED_DOWNLOAD -> isDownload
                    Stall.UPLOAD -> isUpload && !isInitiation
                    Stall.METADATA -> !isDownload && !isUpload && requestMethod == "GET"
                    null -> false
                }
            private val stalledInput by lazy {
                if (stall == Stall.COMPRESSED_DOWNLOAD) dripping(open, ::emptyGzipByte) else dripping(open) { ' '.code }
            }
            private val stalledOutput by lazy { stalledUpload(open) }
            private val body: String
                get() = when {
                    isDownload -> remoteJson
                    isUpload && uploadDeniedReason != null ->
                        """{"error":{"code":403,"message":"Forbidden","errors":[{"domain":"usageLimits","reason":"$uploadDeniedReason","message":"Forbidden"}]}}"""
                    isUpload && isInitiation -> ""
                    isUpload -> """{"id":"test-file"}"""
                    requestMethod == "POST" -> """{"id":"test-file"}"""
                    else -> if (remoteExists) """{"files":[{"id":"test-file"}]}""" else """{"files":[]}"""
                }
            private val headers: Map<String, List<String>>
                get() = buildMap {
                    put("Content-Type", listOf("application/json; charset=UTF-8"))
                    if (compressedDownload) {
                        put("Content-Encoding", listOf("gzip"))
                    } else if (!isStalled) {
                        put("Content-Length", listOf(body.toByteArray().size.toString()))
                    }
                    if (isInitiation) {
                        put("Location", listOf("https://backup-test.invalid/upload-session"))
                    }
                }

            override fun connect() {
                if (isDownload) downloadFailure?.let { throw it }
                if (isDownload) onDownload?.invoke()
                if (isUpload) uploadFailure?.let { throw it }
                if (!isDownload && !isUpload) listFailure?.let { throw it }
                if (!isUpload && requestMethod == "POST") {
                    remoteExists = true
                    remoteJson = ""
                }
                if (isUpload && !isInitiation) {
                    val bytes = output.toByteArray()
                    uploaded = if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                        GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
                    } else {
                        bytes
                    }
                    if (!remoteExists && uploadDeniedReason == null) {
                        remoteJson = checkNotNull(uploaded).decodeToString()
                        remoteExists = true
                    }
                    onUpload?.invoke()
                }
            }

            // Like closing the socket: blocked reads and writes fail.
            override fun disconnect() = open.countDown()
            override fun usingProxy(): Boolean = false
            override fun getOutputStream(): OutputStream = if (isStalled) stalledOutput else output
            override fun getInputStream(): InputStream = when {
                isStalled -> stalledInput
                compressedDownload -> ByteArray(GZIP_HEADER.size) { GZIP_HEADER[it].toByte() }.inputStream()
                else -> ByteArrayInputStream(body.toByteArray())
            }
            override fun getErrorStream(): InputStream? = if (isUpload && uploadDeniedReason != null) inputStream else null
            override fun getResponseCode(): Int = when {
                isStalled && stall == Stall.UPLOAD -> throw SocketTimeoutException("test upload got no response")
                isUpload && uploadDeniedReason != null -> 403
                else -> 200
            }
            override fun getResponseMessage(): String = if (responseCode == 200) "OK" else "Forbidden"
            override fun getHeaderFields(): Map<String, List<String>> = headers
            override fun getHeaderField(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.first()
            override fun getHeaderField(index: Int): String? = if (index == 0) "HTTP/1.1 $responseCode" else headers.values.elementAtOrNull(index - 1)?.first()
            override fun getHeaderFieldKey(index: Int): String? = headers.keys.elementAtOrNull(index - 1)
        }

        // One byte per read keeps each socket read under the read timeout while the response never ends.
        private fun dripping(open: CountDownLatch, byteAt: (Long) -> Int): InputStream = object : InputStream() {
            private val deadline = stallStarted()
            private var position = 0L

            override fun read(): Int {
                if (awaitLikeSocket(open, minOf(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRIP_MILLIS)))) {
                    throw SocketException("Socket closed")
                }
                return if (System.nanoTime() < deadline) byteAt(position++) else -1
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val next = read()
                if (next == -1) return -1
                b[off] = next.toByte()
                return 1
            }
        }

        // A peer that stops reading blocks socket writes until the transfer ends.
        private fun stalledUpload(open: CountDownLatch): OutputStream = object : OutputStream() {
            private val deadline = stallStarted()

            override fun write(b: Int) = block()

            override fun write(b: ByteArray, off: Int, len: Int) = block()

            private fun block() {
                if (awaitLikeSocket(open, deadline)) throw SocketException("Socket closed")
            }
        }

        private fun emptyGzipByte(position: Long): Int = if (position < GZIP_HEADER.size) {
            GZIP_HEADER[position.toInt()]
        } else {
            EMPTY_DEFLATE_BLOCK[((position - GZIP_HEADER.size) % EMPTY_DEFLATE_BLOCK.size).toInt()]
        }

        private fun stallStarted(): Long {
            stallStartedAt = System.nanoTime()
            return stallStartedAt + TimeUnit.MILLISECONDS.toNanos(STALL_MILLIS)
        }

        /** Waits like blocking socket I/O, which defers interrupts until it returns. Returns true once disconnected. */
        private fun awaitLikeSocket(open: CountDownLatch, deadlineNanos: Long): Boolean {
            var interrupted = false
            try {
                while (true) {
                    try {
                        return open.await(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS)
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
    }
}

@Implements(GoogleAccountCredential::class, isInAndroidSdk = false)
class BackupCredentialShadow {
    @RealObject
    private lateinit var credential: GoogleAccountCredential

    @Implementation
    fun initialize(request: HttpRequest) {
        accounts += credential.selectedAccount
        if (stall) CountDownLatch(1).await()
    }

    companion object {
        val accounts = CopyOnWriteArrayList<Account>()

        @Volatile var stall = false
    }
}

@Implements(JsonWriter::class, isInAndroidSdk = false)
class BackupJsonWriterShadow {
    @RealObject
    private lateinit var writer: JsonWriter

    @Implementation
    fun close() {
        Shadow.directlyOn<Unit, JsonWriter>(writer, JsonWriter::class.java, "close")
        onSnapshot?.invoke()
        if (evictCache) {
            listOfNotNull(cacheDir, otherEvictionDir).forEach { dir ->
                dir.listFiles()?.filter { it.name.startsWith(AppListFile.fileName) }?.forEach {
                    assertTrue("Could not delete closed staging file", it.delete())
                    evictedFiles++
                }
            }
        }
    }

    companion object {
        lateinit var cacheDir: File
        var onSnapshot: (() -> Unit)? = null
        var evictCache = false
        var otherEvictionDir: File? = null
        var evictedFiles = 0
    }
}