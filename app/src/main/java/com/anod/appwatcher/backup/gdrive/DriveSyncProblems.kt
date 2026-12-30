package com.anod.appwatcher.backup.gdrive

import android.accounts.Account
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import com.anod.appwatcher.AppWatcherActivity
import com.anod.appwatcher.R
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.sync.SyncNotification
import com.google.android.gms.auth.GoogleAuthException
import com.google.api.client.googleapis.json.GoogleJsonResponseException
import info.anodsplace.applog.AppLog
import info.anodsplace.context.ApplicationContext
import info.anodsplace.notification.NotificationManager
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/** Drive failures caused by the user's Drive storage or device accounts; retrying cannot fix them. */
internal enum class DriveSyncProblem(val key: String) {
    StorageQuotaExceeded("storage-quota-exceeded"),
    SignInRequired("sign-in-required"),
    AccountNotPresent("account-not-present");

    companion object {
        private const val MAX_CAUSE_DEPTH = 8
        private const val STORAGE_QUOTA_EXCEEDED_REASON = "storageQuotaExceeded"
        private const val ACCOUNT_NOT_PRESENT_MESSAGE = "AccountNotPresent"

        fun from(error: Throwable): DriveSyncProblem? = generateSequence(error) { it.cause }
            .take(MAX_CAUSE_DEPTH)
            .firstNotNullOfOrNull { cause ->
                when {
                    cause is GoogleJsonResponseException &&
                        cause.details?.errors?.any { it.reason == STORAGE_QUOTA_EXCEEDED_REASON } == true -> StorageQuotaExceeded
                    // GoogleAuthIOException only sets its cause, so the account error message is on the wrapped GoogleAuthException.
                    (cause is IOException || cause is GoogleAuthException) && cause.message == ACCOUNT_NOT_PRESENT_MESSAGE -> AccountNotPresent
                    else -> null
                }
            }
    }
}

internal data class DriveSyncSession(val account: Account, val generation: Int, val lastSyncTime: Long)

/** Notifies about a Drive user problem once instead of reporting it as an error on every retry. */
class DriveSyncProblems(
    private val context: ApplicationContext,
    private val notificationManager: NotificationManager,
    private val preferences: Preferences
) {
    // UpdateCheck and UploadService can fail or succeed concurrently; keep each preference + notification update atomic.
    private val lock = Any()
    private var accountGeneration by preferences::driveAccountGeneration
    private val transfers = mutableSetOf<Job>()
    private class SessionEnded : CancellationException("Drive account session ended")

    /** Returns false when [error] is not a known user problem and should be reported as usual. */
    fun handle(error: Throwable, tag: String, generation: Int): Boolean {
        val problem = DriveSyncProblem.from(error) ?: return false
        synchronized(lock) {
            if (generation != accountGeneration) {
                AppLog.i("Ignoring Google Drive problem from a previous account session", tag)
                return true
            }
            AppLog.w("Google Drive backup paused: ${problem.key}", tag)
            if (problem == DriveSyncProblem.AccountNotPresent) {
                preferences.isDriveAccountSignInRequired = true
                cancelTransfers()
            }
            notifyProblem(if (preferences.isDriveAccountSignInRequired) DriveSyncProblem.AccountNotPresent else problem)
        }
        return true
    }

    internal fun syncSession(tag: String): DriveSyncSession? = synchronized(lock) {
        if (!preferences.isDriveSyncEnabled) {
            return@synchronized null
        }
        val account = preferences.driveAccount
        if (account == null || preferences.isDriveAccountSignInRequired) {
            AppLog.w("Google Drive backup paused: account selection required", tag)
            notifyProblem(DriveSyncProblem.AccountNotPresent)
            return@synchronized null
        }
        DriveSyncSession(account, accountGeneration, preferences.lastDriveSyncTime)
    }

    // Cancel just the Drive child, not the update check or other work that owns it.
    internal suspend fun runSync(session: DriveSyncSession, transfer: suspend (Account) -> Unit): Boolean = try {
        coroutineScope {
            val job = coroutineContext.job
            synchronized(lock) {
                if (!isSessionActive(session.generation)) return@coroutineScope false
                transfers += job
            }
            try {
                transfer(session.account)
                ensureActive()
                syncSucceeded(session.generation)
            } finally {
                synchronized(lock) { transfers -= job }
            }
        }
    } catch (_: SessionEnded) {
        currentCoroutineContext().ensureActive()
        false
    }

    private fun cancelTransfers() {
        transfers.toList().forEach { it.cancel(SessionEnded()) }
    }

    private fun nextGeneration(): Int {
        val generation = ++accountGeneration
        cancelTransfers()
        return generation
    }

    fun syncSucceeded(generation: Int): Boolean = synchronized(lock) {
        if (!isSessionActive(generation)) return@synchronized false
        preferences.lastDriveSyncTime = System.currentTimeMillis()
        clear()
        true
    }

    fun isCurrentSelection(request: Int): Boolean = synchronized(lock) { request == accountGeneration }

    fun isSessionActive(generation: Int): Boolean = synchronized(lock) {
        generation == accountGeneration && preferences.isDriveSyncEnabled && !preferences.isDriveAccountSignInRequired
    }

    fun notifySignInRequired(generation: Int) {
        synchronized(lock) {
            if (isSessionActive(generation)) notifyProblem(DriveSyncProblem.SignInRequired)
        }
    }

    fun beginAccountSelection(): Int = synchronized(lock) { nextGeneration() }

    fun accountSelected(generation: Int, account: Account): Boolean = synchronized(lock) {
        if (generation != accountGeneration) return@synchronized false
        nextGeneration()
        if (preferences.isDriveAccountSignInRequired || preferences.driveAccount != account) {
            preferences.lastDriveSyncTime = -1L
        }
        preferences.driveAccount = account
        preferences.isDriveAccountSignInRequired = false
        preferences.isDriveSyncEnabled = true
        clearLegacyDriveAccount(context.actual)
        clear()
        true
    }

    fun disable() {
        synchronized(lock) {
            nextGeneration()
            preferences.isDriveSyncEnabled = false
            preferences.driveAccount = null
            clear()
        }
    }

    /**
     * Forgets the last problem and dismisses its notification, e.g. after a successful sync or a backup toggle.
     * When disabling backup, write [Preferences.isDriveSyncEnabled] first so a failure still in flight cannot post again.
     */
    fun clear() {
        synchronized(lock) {
            if (preferences.driveSyncProblem != null) {
                preferences.driveSyncProblem = null
                notificationManager.cancel(SyncNotification.GMS_NOTIFICATION_ID)
            }
        }
    }

    private fun notifyProblem(problem: DriveSyncProblem) {
        if (preferences.isDriveSyncEnabled && preferences.driveSyncProblem != problem.key && canNotify()) {
            val requestCode = if (problem == DriveSyncProblem.SignInRequired) 0 else SyncNotification.GMS_NOTIFICATION_ID
            val notification = notification(problem.title, problem.message, problem.resolution(), requestCode)
            notificationManager.notify(SyncNotification.GMS_NOTIFICATION_ID, notification)
            preferences.driveSyncProblem = problem.key
        }
    }

    private fun canNotify(): Boolean = notificationManager.areNotificationsEnabled &&
        NotificationManagerCompat.from(context.actual)
            .getNotificationChannelCompat(SyncNotification.AUTHENTICATION_ID)?.importance != NotificationManagerCompat.IMPORTANCE_NONE

    private fun notification(title: Int, message: Int, intent: Intent, requestCode: Int) = NotificationCompat.Builder(context.actual, SyncNotification.AUTHENTICATION_ID)
        .setAutoCancel(true)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(context.getString(title))
        .setContentText(context.getString(message))
        .setContentIntent(PendingIntent.getActivity(context.actual, requestCode, intent, PendingIntent.FLAG_IMMUTABLE))
        .build()

    // After the Drive sign-in update the account is not missing; backup needs a new sign-in.
    private val DriveSyncProblem.title: Int
        get() = when (this) {
            DriveSyncProblem.StorageQuotaExceeded, DriveSyncProblem.SignInRequired -> R.string.google_drive_sync_failed
            DriveSyncProblem.AccountNotPresent -> if (preferences.isDriveAccountUpdateRequired) {
                R.string.google_drive_sign_in_again_title
            } else {
                R.string.google_drive_account_not_found
            }
        }

    private val DriveSyncProblem.message: Int
        get() = when (this) {
            DriveSyncProblem.StorageQuotaExceeded -> R.string.google_drive_storage_full
            DriveSyncProblem.SignInRequired -> R.string.google_drive_sync_action
            DriveSyncProblem.AccountNotPresent -> if (preferences.isDriveAccountUpdateRequired) {
                R.string.google_drive_sign_in_again_message
            } else {
                R.string.google_drive_backup_paused_action
            }
        }

    private fun DriveSyncProblem.resolution(): Intent = when (this) {
        DriveSyncProblem.StorageQuotaExceeded -> Intent(Intent.ACTION_VIEW, GOOGLE_STORAGE_URL.toUri())
        DriveSyncProblem.SignInRequired -> AppWatcherActivity.gDriveSignInIntent(context.actual)
        // Settings is selected from the launch extras in onCreate, not onNewIntent.
        DriveSyncProblem.AccountNotPresent -> AppWatcherActivity.gDriveSignInIntent(context.actual).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private companion object {
        const val GOOGLE_STORAGE_URL = "https://one.google.com/storage"
    }
}