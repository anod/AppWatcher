package com.anod.appwatcher.accounts

import android.accounts.Account
import android.os.Build
import com.anod.appwatcher.preferences.Preferences
import finsky.api.DfeApi
import info.anodsplace.applog.AppLog
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AuthTokenUnavailableException : IllegalStateException("Unable to retrieve authentication token")
class AccountSessionBusyException : IllegalStateException("A Play Store synchronization is in progress")

class PlaySessionCoordinator {
    private val sessionMutex = Mutex()

    suspend fun <T> withSession(action: suspend () -> T): T = sessionMutex.withLock {
        action()
    }

    // A mixed sync starts its deadline after acquiring Play, but releases Play before fetching feeds.
    internal suspend fun <T> withSyncSession(required: Boolean, action: suspend (release: () -> Unit) -> T): T {
        if (!required) return action {}
        sessionMutex.lock()
        var held = true
        fun release() {
            if (held) {
                held = false
                sessionMutex.unlock()
            }
        }
        return try {
            action(::release)
        } finally {
            release()
        }
    }

    suspend fun <T> withUserInitiatedSession(action: suspend () -> T): T {
        if (!sessionMutex.tryLock()) {
            throw AccountSessionBusyException()
        }
        return try {
            action()
        } finally {
            sessionMutex.unlock()
        }
    }
}

class AuthAccountInitializer(
    private val preferences: Preferences,
    private val authToken: AuthTokenBlocking,
    private val dfeApi: DfeApi,
    private val playSessionCoordinator: PlaySessionCoordinator,
    private val deviceRegistrationNotification: DeviceRegistrationNotification
) {
    private val initializations = mutableSetOf<Job>()
    private val initialized = MutableSharedFlow<Unit>()
    internal val successfulInitializations = initialized.asSharedFlow()

    private val deviceRegistration = DeviceRegistration(
        preferences = preferences,
        dfeApi = dfeApi,
        sdkInt = Build.VERSION.SDK_INT
    )

    suspend fun initialize(
        account: Account,
        userInitiated: Boolean
    ): AuthAccount {
        val context = currentCoroutineContext()
        context.ensureActive()
        val job = checkNotNull(context[Job]) {
            "Account initialization requires an active coroutine job"
        }
        val previousJobs = synchronized(this) {
            val previous = initializations.toList()
            if (userInitiated) {
                previous.forEach { it.cancel() }
            }
            initializations.add(job)
            previous
        }
        return try {
            // Canceled initializations may still be finishing device registration.
            withContext(NonCancellable) {
                previousJobs.joinAll()
            }
            context.ensureActive()
            val initializedAccount = if (userInitiated) {
                playSessionCoordinator.withUserInitiatedSession {
                    initializeInSession(account, userInitiated = true)
                }
            } else {
                playSessionCoordinator.withSession {
                    initializeInSession(account, userInitiated = false)
                }
            }
            if (!preferences.isDeviceRegistrationRequired) {
                deviceRegistrationNotification.cancel()
            }
            if (initializedAccount.name == account.name && initializedAccount.type == account.type) {
                initialized.emit(Unit)
            }
            initializedAccount
        } finally {
            synchronized(this) {
                initializations.remove(job)
            }
        }
    }

    private suspend fun initializeInSession(
        account: Account,
        userInitiated: Boolean
    ): AuthAccount {
        val activeAccount = preferences.account
        if (
            !userInitiated &&
            activeAccount != null &&
            (activeAccount.name != account.name || activeAccount.type != account.type)
        ) {
            return activeAccount
        }
        val existingAccount = activeAccount
        val selectedAccount = if (
            existingAccount?.name == account.name &&
            existingAccount.type == account.type
        ) {
            existingAccount
        } else {
            AuthAccount(account, preferences.deviceIdentity, "")
        }
        val authorizeRegistration = userInitiated && selectedAccount.gfsId.isEmpty()
        check(
            preferences.saveAccount(
                selectedAccount,
                deviceRegistrationPending = null,
                deviceRegistrationAuthorized = if (userInitiated) authorizeRegistration else null,
                deviceConfigRevision = null
            )
        ) {
            "Unable to persist selected account"
        }
        val allowCheckIn = userInitiated || preferences.isDeviceRegistrationAuthorized

        try {
            requireToken(authToken.refreshToken(account))
        } catch (e: AuthTokenStartIntent) {
            throw e
        } catch (e: Exception) {
            clearDeviceRegistrationAuthorization()
            AppLog.d("Exception during token refresh. Persisting account anyway, ${e.message}")
            throw e
        }

        clearDeviceRegistrationAuthorization()
        val authAccount = deviceRegistration.ensure(
            selectedAccount,
            allowCheckIn = allowCheckIn
        )
        return authAccount
    }

    suspend fun refresh() {
        playSessionCoordinator.withSession {
            refreshInSession()
        }
    }

    internal suspend fun refreshInSession(): AuthAccount {
        val account = preferences.account ?: throw IllegalStateException("Account should not be null")
        val androidAccount = account.toAndroidAccount()
        requireToken(authToken.refreshToken(androidAccount))
        return deviceRegistration.ensure(account, allowCheckIn = false)
    }

    private fun requireToken(result: CheckTokenResult) {
        if (result !is CheckTokenResult.Success) {
            throw AuthTokenUnavailableException()
        }
    }

    internal suspend fun clearDeviceRegistrationAuthorization() {
        if (preferences.isDeviceRegistrationAuthorized) {
            check(preferences.saveDeviceRegistrationAuthorization(false)) {
                "Unable to persist device registration authorization"
            }
        }
    }
}