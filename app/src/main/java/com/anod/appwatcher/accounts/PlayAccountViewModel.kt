package com.anod.appwatcher.accounts

import android.accounts.Account
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.lifecycle.viewModelScope
import com.anod.appwatcher.R
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.sync.SyncScheduler
import com.anod.appwatcher.utils.BaseFlowViewModel
import com.anod.appwatcher.utils.networkConnection
import com.anod.appwatcher.utils.prefs
import info.anodsplace.applog.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

internal enum class PlayAccess { Required, Checking, Ready, Failed }

internal val Preferences.needsPlayAccount: Boolean
    get() = account == null || isAccountSignInRequired || isDeviceRegistrationRequired

internal sealed interface PlayAccountEvent {
    data object Check : PlayAccountEvent
    data object Retry : PlayAccountEvent
    data object Choose : PlayAccountEvent
    class Selected(val result: AccountSelectionResult) : PlayAccountEvent
    data object ResumeAuthorization : PlayAccountEvent
    class NotificationPermissionResult(val enabled: Boolean) : PlayAccountEvent
}

internal sealed interface PlayAccountAction {
    class Choose(val account: Account?) : PlayAccountAction
    class Authorize(val intent: Intent) : PlayAccountAction
    class Error(@StringRes val message: Int) : PlayAccountAction
    data object Initialized : PlayAccountAction
    data object RequestNotificationPermission : PlayAccountAction
}

internal class PlayAccountViewModel : BaseFlowViewModel<PlayAccess, PlayAccountEvent, PlayAccountAction>(), KoinComponent {
    private val initializer: AuthAccountInitializer by inject()
    private val authToken: AuthTokenBlocking by inject()
    private val context: Context by inject()
    private var retryAccount: Account? = null
    private var initializationAttempt = 0

    init {
        viewState = PlayAccess.Required
    }

    override fun handleEvent(event: PlayAccountEvent) {
        when (event) {
            PlayAccountEvent.Check -> if (retryAccount == null) checkAccess()
            PlayAccountEvent.Retry -> {
                if (viewState != PlayAccess.Failed) return
                val account = retryAccount
                retryAccount = null
                if (account != null && account == prefs.account?.toAndroidAccount() && !prefs.needsPlayAccount) {
                    initialize(account, userInitiated = true)
                } else {
                    checkAccess()
                }
            }
            PlayAccountEvent.Choose -> emitAction(PlayAccountAction.Choose(prefs.account?.toAndroidAccount()))
            is PlayAccountEvent.Selected -> when (val result = event.result) {
                AccountSelectionResult.Canceled -> Unit
                is AccountSelectionResult.Error -> emitAction(PlayAccountAction.Error(R.string.failed_gain_access))
                is AccountSelectionResult.Success -> initialize(result.account, userInitiated = true)
            }
            PlayAccountEvent.ResumeAuthorization -> {
                val account = prefs.account?.toAndroidAccount()
                if (account == null) viewState = PlayAccess.Required else initialize(account, userInitiated = false)
            }
            is PlayAccountEvent.NotificationPermissionResult -> viewModelScope.launch {
                SyncScheduler(context).onNotificationResult(prefs, event.enabled) {
                    emitAction(PlayAccountAction.Error(R.string.notifications_not_enabled))
                }
            }
        }
    }

    private fun checkAccess() {
        if (viewState == PlayAccess.Checking) return
        if (prefs.needsPlayAccount) {
            viewState = PlayAccess.Required
            return
        }
        viewState = PlayAccess.Checking
        viewModelScope.launch {
            when (val result = authToken.checkToken(prefs.account?.toAndroidAccount())) {
                is CheckTokenResult.Success -> viewState = PlayAccess.Ready
                is CheckTokenResult.Error -> when (val error = result.error) {
                    CheckTokenError.NoAccount -> viewState = PlayAccess.Required
                    is CheckTokenError.RequiresInteraction -> emitAction(PlayAccountAction.Authorize(error.intent))
                    else -> viewState = PlayAccess.Failed
                }
            }
        }
    }

    private fun initialize(account: Account, userInitiated: Boolean) {
        val attempt = ++initializationAttempt
        retryAccount = null
        viewState = PlayAccess.Checking
        viewModelScope.launch {
            try {
                initializer.initialize(account, userInitiated)
                currentCoroutineContext().ensureActive()
            } catch (e: AuthTokenStartIntent) {
                currentCoroutineContext().ensureActive()
                if (userInitiated) {
                    emitAction(PlayAccountAction.Authorize(e.intent))
                } else {
                    initializer.clearDeviceRegistrationAuthorization()
                    showError(R.string.failed_gain_access)
                }
                return@launch
            } catch (e: CancellationException) {
                // Another screen can supersede sign-in without clearing this view model.
                if (attempt == initializationAttempt) viewState = PlayAccess.Required
                throw e
            } catch (_: AccountSessionBusyException) {
                showError(R.string.sync_in_progress_retry, account)
                return@launch
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                AppLog.d("Play account initialization failed: ${e.javaClass.simpleName}")
                showError(if (networkConnection.isNetworkAvailable) R.string.failed_gain_access else R.string.check_connection, account)
                return@launch
            }
            viewState = PlayAccess.Ready
            emitAction(PlayAccountAction.Initialized)
            SyncScheduler(context).afterPlaySignIn(prefs) {
                emitAction(PlayAccountAction.RequestNotificationPermission)
            }
        }
    }

    private fun showError(@StringRes message: Int, account: Account? = null) {
        retryAccount = account?.takeIf { !prefs.needsPlayAccount && it == prefs.account?.toAndroidAccount() }
        viewState = if (retryAccount != null) PlayAccess.Failed else PlayAccess.Required
        emitAction(PlayAccountAction.Error(message))
    }
}