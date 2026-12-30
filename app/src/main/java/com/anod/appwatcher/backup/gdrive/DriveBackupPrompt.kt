package com.anod.appwatcher.backup.gdrive

import android.accounts.Account
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import com.anod.appwatcher.R
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.utils.BaseFlowViewModel
import com.google.android.gms.auth.GoogleAuthUtil
import info.anodsplace.applog.AppLog
import info.anodsplace.framework.net.NetworkConnectivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import org.koin.java.KoinJavaComponent

/** Why Drive backup is switched on but paused until the user confirms an account. */
internal enum class DriveBackupPause { Update, AccountMissing }

@Immutable
internal sealed interface DriveBackupPrompt {
    data object Hidden : DriveBackupPrompt

    /** Shows the current setting and proposes [account], when known, to resume backup. */
    data class Paused(val pause: DriveBackupPause, val account: Account?, val lastBackup: Long, @StringRes val error: Int? = null) : DriveBackupPrompt

    data class Connecting(val request: Int, val account: Account?) : DriveBackupPrompt

    data class BackingUp(val account: Account) : DriveBackupPrompt

    /** Backup is on for [account]; [error] tells why the first backup has not finished yet. */
    data class Connected(val account: Account, val lastBackup: Long, @StringRes val error: Int? = null) : DriveBackupPrompt
}

internal sealed interface DriveBackupEvent {
    data object Check : DriveBackupEvent

    /** Authorizes [account], or lets the user pick one when it is null. */
    class Connect(val account: Account?) : DriveBackupEvent
    class AccountResult(val request: Int, val result: DriveSignInResult) : DriveBackupEvent
    data object Retry : DriveBackupEvent
    data object Dismiss : DriveBackupEvent
}

private const val TAG = "DriveBackupPrompt"
private const val REQUEST = "driveBackupRequest"
private const val REQUEST_ACCOUNT = "driveBackupRequestAccount"

/** Resumes paused Drive backup in place: proposes the account, connects it and confirms with a first backup. */
internal class DriveBackupPromptViewModel(
    private val savedState: SavedStateHandle,
    private val legacyAccount: () -> Account? = { legacyDriveAccount(KoinJavaComponent.getKoin().get()) },
    private val sync: suspend (Account) -> Unit = { account -> KoinJavaComponent.getKoin().get<GDriveSync> { parametersOf(account) }.doSync() }
) : BaseFlowViewModel<DriveBackupPrompt, DriveBackupEvent, Nothing>(), KoinComponent {
    private val prefs: Preferences by inject()
    private val driveSyncProblems: DriveSyncProblems by inject()
    private val observer: UploadServiceContentObserver by inject()
    private val database: AppsDatabase by inject()
    private val network: NetworkConnectivity by inject()

    private val isPaused: Boolean
        get() = prefs.isDriveSyncEnabled && prefs.isDriveAccountSignInRequired

    init {
        // The account chooser or consent result can arrive after the process was recreated.
        val request = savedState.get<Int>(REQUEST)?.takeIf(driveSyncProblems::isCurrentSelection)
        viewState = if (request == null) {
            DriveBackupPrompt.Hidden
        } else {
            DriveBackupPrompt.Connecting(request, savedState.get<String>(REQUEST_ACCOUNT)?.let { Account(it, GoogleAuthUtil.GOOGLE_ACCOUNT_TYPE) })
        }
    }

    override fun handleEvent(event: DriveBackupEvent) {
        when (event) {
            DriveBackupEvent.Check -> check()
            is DriveBackupEvent.Connect -> connect(event.account)
            is DriveBackupEvent.AccountResult -> onAccountResult(event.request, event.result)
            DriveBackupEvent.Retry -> (viewState as? DriveBackupPrompt.Connected)?.let { backUp(it.account) }
            DriveBackupEvent.Dismiss -> dismiss()
        }
    }

    private fun check() {
        when (viewState) {
            DriveBackupPrompt.Hidden -> if (isPaused && !prefs.isDriveAccountPromptDismissed) viewState = paused()
            // Keep an error shown after the chooser returns; hide only once backup was resumed or turned off elsewhere.
            is DriveBackupPrompt.Paused -> if (!isPaused) viewState = DriveBackupPrompt.Hidden
            else -> Unit
        }
    }

    private fun paused(@StringRes error: Int? = null): DriveBackupPrompt = if (!isPaused) {
        DriveBackupPrompt.Hidden
    } else if (prefs.isDriveAccountUpdateRequired) {
        DriveBackupPrompt.Paused(DriveBackupPause.Update, legacyAccount(), prefs.lastDriveSyncTime, error)
    } else {
        DriveBackupPrompt.Paused(DriveBackupPause.AccountMissing, prefs.driveAccount, prefs.lastDriveSyncTime, error)
    }

    private fun connect(account: Account?) {
        if (viewState !is DriveBackupPrompt.Paused) return
        if (!isPaused) {
            viewState = DriveBackupPrompt.Hidden
            return
        }
        val request = driveSyncProblems.beginAccountSelection()
        updateRequest(request, account)
        viewState = DriveBackupPrompt.Connecting(request, account)
    }

    private fun updateRequest(request: Int?, account: Account?) {
        savedState[REQUEST] = request
        savedState[REQUEST_ACCOUNT] = account?.name
    }

    private fun onAccountResult(request: Int, result: DriveSignInResult) {
        if ((viewState as? DriveBackupPrompt.Connecting)?.request != request) return
        updateRequest(null, null)
        viewState = when (result) {
            is DriveSignInResult.Connected -> if (driveSyncProblems.accountSelected(request, result.account)) {
                observer.observe(database.invalidationTracker)
                backUp(result.account)
                return
            } else {
                paused()
            }
            is DriveSignInResult.Failed -> {
                AppLog.w("Google Drive sign-in failed: status=${result.code}", TAG)
                paused(result.message)
            }
            DriveSignInResult.Canceled -> paused()
        }
    }

    private fun backUp(account: Account) {
        val session = driveSyncProblems.syncSession(TAG)
        if (session == null) {
            viewState = paused()
            return
        }
        viewState = DriveBackupPrompt.BackingUp(account)
        viewModelScope.launch {
            viewState = try {
                if (driveSyncProblems.runSync(session, sync)) {
                    DriveBackupPrompt.Connected(account, prefs.lastDriveSyncTime)
                } else {
                    paused()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                backUpFailed(account, session, e)
            }
        }
    }

    private fun backUpFailed(account: Account, session: DriveSyncSession, error: Exception): DriveBackupPrompt {
        val problem = DriveSyncProblem.from(error)
        if (error is GDriveSync.SyncError && error.error != null) {
            AppLog.w("First Google Drive backup requires interactive sign in", TAG)
        } else if (!driveSyncProblems.handle(error, TAG, session.generation)) {
            AppLog.e(error)
        }
        if (!driveSyncProblems.isSessionActive(session.generation)) {
            return paused(if (problem == DriveSyncProblem.AccountNotPresent) R.string.google_drive_account_not_found else null)
        }
        observer.schedule(ExistingWorkPolicy.KEEP)
        val message = when {
            problem == DriveSyncProblem.StorageQuotaExceeded -> R.string.google_drive_storage_full
            !network.isNetworkAvailable -> R.string.check_connection
            else -> R.string.google_drive_sync_failed
        }
        return DriveBackupPrompt.Connected(account, prefs.lastDriveSyncTime, message)
    }

    private fun dismiss() {
        when (viewState) {
            is DriveBackupPrompt.Paused -> {
                prefs.isDriveAccountPromptDismissed = true
                viewState = DriveBackupPrompt.Hidden
            }
            // The first backup keeps running and shows its result when it finishes.
            is DriveBackupPrompt.BackingUp, is DriveBackupPrompt.Connected -> viewState = DriveBackupPrompt.Hidden
            DriveBackupPrompt.Hidden, is DriveBackupPrompt.Connecting -> Unit
        }
    }
}