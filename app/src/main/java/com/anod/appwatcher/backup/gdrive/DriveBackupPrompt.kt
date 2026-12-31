package com.anod.appwatcher.backup.gdrive

import android.accounts.Account
import android.app.Activity
import android.content.Context
import android.content.Intent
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
import com.google.android.gms.common.api.CommonStatusCodes
import info.anodsplace.applog.AppLog
import info.anodsplace.framework.net.NetworkConnectivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/** Why Drive backup is switched on but paused until the user confirms an account. */
internal enum class DriveBackupPause { Update, AccountMissing }

/** Backs up the watch list to Google Drive with [account]. */
internal fun interface DriveBackupSync {
    suspend fun sync(account: Account)
}

@Immutable
internal sealed interface DriveBackupPrompt {
    data object Hidden : DriveBackupPrompt

    /** Asks to sign in again to resume backup, proposing [account] when known. */
    data class Paused(val pause: DriveBackupPause, val account: Account?, @StringRes val error: Int?) : DriveBackupPrompt

    data class Connecting(val request: Int, val account: Account?) : DriveBackupPrompt

    data class BackingUp(val account: Account) : DriveBackupPrompt

    /** Backup is on for [account]; [error] tells why the first backup has not finished yet. */
    data class Connected(val account: Account, @StringRes val error: Int?) : DriveBackupPrompt
}

internal sealed interface DriveBackupEvent {
    data object Check : DriveBackupEvent

    /** Authorizes [account], or lets the user pick one when it is null. */
    class Connect(val account: Account?) : DriveBackupEvent
    class AccountResult(val request: Int, val result: DriveSignInResult) : DriveBackupEvent
    class AuthorizationResult(val generation: Int, val resultCode: Int) : DriveBackupEvent
    data object Retry : DriveBackupEvent
    data object Dismiss : DriveBackupEvent
}

internal sealed interface DriveBackupAction {
    /** Asks the user to allow Drive access for the first backup; the result is matched to [generation]. */
    class Authorize(val intent: Intent, val generation: Int) : DriveBackupAction
}

private const val TAG = "DriveBackupPrompt"
private const val REQUEST = "driveBackupRequest"
private const val REQUEST_ACCOUNT = "driveBackupRequestAccount"

/** Resumes paused Drive backup in place: proposes the account, connects it and confirms with a first backup. */
internal class DriveBackupPromptViewModel(private val savedState: SavedStateHandle) :
    BaseFlowViewModel<DriveBackupPrompt, DriveBackupEvent, DriveBackupAction>(), KoinComponent {
    private val context: Context by inject()
    private val prefs: Preferences by inject()
    private val driveSyncProblems: DriveSyncProblems by inject()
    private val driveBackupSync: DriveBackupSync by inject()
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
            is DriveBackupEvent.AuthorizationResult -> onAuthorizationResult(event.generation, event.resultCode)
            DriveBackupEvent.Retry -> if (viewState is DriveBackupPrompt.Connected) backUp()
            DriveBackupEvent.Dismiss -> dismiss()
        }
    }

    private fun check() {
        when (viewState) {
            DriveBackupPrompt.Hidden -> if (isPaused && !prefs.isDriveAccountPromptDismissed) viewState = paused(null)
            // Keep an error shown after the chooser returns; hide only once backup was resumed or turned off elsewhere.
            is DriveBackupPrompt.Paused -> if (!isPaused) viewState = DriveBackupPrompt.Hidden
            else -> Unit
        }
    }

    private fun paused(@StringRes error: Int?): DriveBackupPrompt = if (!isPaused) {
        DriveBackupPrompt.Hidden
    } else if (prefs.isDriveAccountUpdateRequired) {
        DriveBackupPrompt.Paused(DriveBackupPause.Update, legacyDriveAccount(context), error)
    } else {
        DriveBackupPrompt.Paused(DriveBackupPause.AccountMissing, prefs.driveAccount, error)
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
        val connecting = viewState as? DriveBackupPrompt.Connecting
        if (connecting?.request != request) return
        updateRequest(null, null)
        viewState = when (result) {
            is DriveSignInResult.Connected -> if (driveSyncProblems.accountSelected(request, result.account)) {
                observer.observe(database.invalidationTracker)
                // Queued so the first backup still happens if this screen or process goes away before it finishes.
                observer.schedule(ExistingWorkPolicy.REPLACE)
                backUp()
                return
            } else {
                paused(null)
            }
            is DriveSignInResult.Failed -> {
                AppLog.w("Google Drive sign-in failed: status=${result.code}", TAG)
                // The remembered account is not on this device, so ask to choose one instead of proposing it again.
                if (result.code == CommonStatusCodes.INVALID_ACCOUNT && connecting.account == legacyDriveAccount(context)) {
                    clearLegacyDriveAccount(context)
                }
                paused(result.message)
            }
            DriveSignInResult.Canceled -> paused(null)
        }
    }

    private fun backUp() {
        val session = driveSyncProblems.syncSession(TAG)
        if (session == null) {
            viewState = paused(null)
            return
        }
        viewState = DriveBackupPrompt.BackingUp(session.account)
        viewModelScope.launch {
            viewState = try {
                if (driveSyncProblems.runSync(session, driveBackupSync::sync)) {
                    DriveBackupPrompt.Connected(session.account, null)
                } else {
                    paused(null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                backUpFailed(session, e)
            }
        }
    }

    private fun backUpFailed(session: DriveSyncSession, error: Exception): DriveBackupPrompt {
        val problem = DriveSyncProblem.from(error)
        val resolution = (error as? GDriveSync.SyncError)?.error?.intent
        if (resolution != null) {
            AppLog.w("First Google Drive backup requires interactive sign in", TAG)
        } else if (!driveSyncProblems.handle(error, TAG, session.generation)) {
            AppLog.e(error)
        }
        if (!driveSyncProblems.isSessionActive(session.generation)) {
            return paused(if (problem == DriveSyncProblem.AccountNotPresent) R.string.google_drive_account_not_found else null)
        }
        if (resolution != null) {
            emitAction(DriveBackupAction.Authorize(resolution, session.generation))
            return DriveBackupPrompt.BackingUp(session.account)
        }
        observer.schedule(ExistingWorkPolicy.KEEP)
        val message = when {
            problem == DriveSyncProblem.StorageQuotaExceeded -> R.string.google_drive_storage_full
            !network.isNetworkAvailable -> R.string.check_connection
            else -> R.string.google_drive_sync_failed
        }
        return DriveBackupPrompt.Connected(session.account, message)
    }

    fun canAuthorize(action: DriveBackupAction.Authorize): Boolean = driveSyncProblems.isSessionActive(action.generation)

    private fun onAuthorizationResult(generation: Int, resultCode: Int) {
        val account = prefs.driveAccount
        when {
            account == null || !driveSyncProblems.isSessionActive(generation) -> viewState = paused(null)
            resultCode == Activity.RESULT_OK -> backUp()
            else -> viewState = DriveBackupPrompt.Connected(account, R.string.google_drive_sync_failed)
        }
    }

    private fun dismiss() {
        when (viewState) {
            is DriveBackupPrompt.Paused -> {
                prefs.isDriveAccountPromptDismissed = true
                viewState = DriveBackupPrompt.Hidden
            }
            // A late chooser result no longer matches a request and is ignored.
            is DriveBackupPrompt.Connecting -> {
                updateRequest(null, null)
                viewState = paused(null)
            }
            // The first backup keeps running and shows its result when it finishes.
            is DriveBackupPrompt.BackingUp, is DriveBackupPrompt.Connected -> viewState = DriveBackupPrompt.Hidden
            DriveBackupPrompt.Hidden -> Unit
        }
    }
}