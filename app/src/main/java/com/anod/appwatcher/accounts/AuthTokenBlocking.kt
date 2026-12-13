package com.anod.appwatcher.accounts

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AccountManagerFuture
import android.accounts.AuthenticatorException
import android.accounts.OperationCanceledException
import android.content.Intent
import android.os.Bundle
import com.anod.appwatcher.preferences.Preferences
import info.anodsplace.applog.AppLog
import info.anodsplace.context.ApplicationContext
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AuthTokenStartIntent(val intent: Intent) : RuntimeException("getAuthToken finished with intent: $intent")

class AuthTokenTimeoutException(timeoutMillis: Long, cause: Throwable) :
    IOException("AccountManager did not return an auth token within ${timeoutMillis}ms", cause)

/** The account was removed or is no longer visible to the app; only a new account selection restores access. */
class AccountInaccessibleException(cause: AuthenticatorException) :
    AuthenticatorException("Account is not accessible to the app: ${cause.message}", cause)

sealed interface CheckTokenError {
    class Unknown(val e: Exception) : CheckTokenError
    class RequiresInteraction(val intent: Intent) : CheckTokenError
    object NoToken : CheckTokenError
    object NoAccount : CheckTokenError
}

sealed interface CheckTokenResult {
    class Success(val invalidated: Boolean) : CheckTokenResult
    class Error(val error: CheckTokenError) : CheckTokenResult
}

internal interface AccountAuthTokenProvider {
    fun getAuthToken(account: Account): String
    fun invalidateAuthToken(token: String)
    fun isAccessible(account: Account): Boolean
}

private class AccountManagerAuthTokenProvider(private val accountManager: AccountManager) : AccountAuthTokenProvider {
    @Throws(AuthenticatorException::class, OperationCanceledException::class, IOException::class)
    override fun getAuthToken(account: Account): String {
        // A lost AccountManager callback (e.g. while the process is frozen) must not hang the sync forever.
        val bundle = accountManager.getAuthToken(account, AuthTokenBlocking.AUTH_TOKEN_TYPE, null, false, null, null)
            .awaitAuthTokenResult(AuthTokenBlocking.AUTH_TOKEN_TIMEOUT_MILLIS)
        val token = bundle.getString(AccountManager.KEY_AUTHTOKEN) ?: ""

        if (token.isEmpty()) {
            bundle.getParcelable<Intent?>(AccountManager.KEY_INTENT)?.let {
                throw AuthTokenStartIntent(it)
            }
        }

        return token
    }

    override fun invalidateAuthToken(token: String) {
        accountManager.invalidateAuthToken(AuthTokenBlocking.ACCOUNT_TYPE, token)
    }

    // Lists only the accounts that exist and are visible to this app.
    override fun isAccessible(account: Account): Boolean =
        accountManager.getAccountsByType(account.type).contains(account)
}

@Throws(AuthenticatorException::class, OperationCanceledException::class, IOException::class)
internal fun AccountManagerFuture<Bundle>.awaitAuthTokenResult(timeoutMillis: Long): Bundle {
    val startedAt = System.nanoTime()
    return try {
        getResult(timeoutMillis, TimeUnit.MILLISECONDS)
    } catch (e: OperationCanceledException) {
        // AccountManager reports an elapsed timeout, an interrupted wait and a cancelled request alike.
        if (System.nanoTime() - startedAt >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis)) {
            throw AuthTokenTimeoutException(timeoutMillis, e)
        }
        throw e
    }
}

class AuthTokenBlocking private constructor(
    private val tokenProvider: AccountAuthTokenProvider,
    private val preferences: Preferences
) {
    private data class TokenSession(val account: Account, val token: String)

    companion object {
        internal const val AUTH_TOKEN_TYPE = "androidmarket"
        const val ACCOUNT_TYPE = "com.google"
        internal val AUTH_TOKEN_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(60L)
        private val expiration = TimeUnit.MINUTES.toMillis(5L)

        internal fun create(tokenProvider: AccountAuthTokenProvider, preferences: Preferences): AuthTokenBlocking =
            AuthTokenBlocking(tokenProvider, preferences)
    }

    constructor(context: ApplicationContext, preferences: Preferences)
        : this(AccountManagerAuthTokenProvider(AccountManager.get(context.actual)), preferences)

    val tokenState = MutableStateFlow("")
    val token: String
        get() = tokenSession?.token ?: ""

    private val tokenMutex = Mutex()

    @Volatile
    private var tokenSession: TokenSession? = null
    private var lastUpdated = 0L

    suspend fun checkToken(account: Account?): CheckTokenResult {
        val account = account ?: return CheckTokenResult.Error(CheckTokenError.NoAccount)
        return try {
            tokenMutex.withLock {
                if (isFresh(account)) {
                    CheckTokenResult.Success(invalidated = false)
                } else {
                    refreshTokenLocked(account, invalidate = false)
                }
            }
        } catch (e: AuthTokenStartIntent) {
            CheckTokenResult.Error(CheckTokenError.RequiresInteraction(e.intent))
        } catch (_: AccountInaccessibleException) {
            CheckTokenResult.Error(CheckTokenError.NoAccount)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e("onResume", e)
            CheckTokenResult.Error(CheckTokenError.Unknown(e))
        }
    }

    suspend fun refreshToken(account: Account): CheckTokenResult = tokenMutex.withLock {
        refreshTokenLocked(account, invalidate = false)
    }

    suspend fun invalidateAndRefreshToken(account: Account): CheckTokenResult = tokenMutex.withLock {
        refreshTokenLocked(account, invalidate = true)
    }

    suspend fun refreshAfterAuthenticationFailure(
        account: Account,
        rejectedToken: String
    ): CheckTokenResult = tokenMutex.withLock {
        val session = tokenSession
        if (
            session != null &&
            isSameAccount(session.account, account) &&
            session.token.isNotEmpty() &&
            session.token != rejectedToken
        ) {
            return@withLock CheckTokenResult.Success(invalidated = false)
        }
        updateToken(account, invalidateRejectedToken(account, rejectedToken))
    }

    private suspend fun refreshTokenLocked(account: Account, invalidate: Boolean): CheckTokenResult {
        if (tokenSession != null && !isSameAccount(tokenSession?.account, account)) {
            tokenSession = null
            tokenState.value = ""
            lastUpdated = 0L
        }
        return updateToken(account, retrieve(account, invalidate))
    }

    private suspend fun updateToken(account: Account, result: Pair<String, Boolean>): CheckTokenResult {
        val (token, invalidated) = result
        tokenState.value = token
        if (tokenState.value.isEmpty()) {
            tokenSession = null
            lastUpdated = 0L
            AppLog.e("Error retrieving token")
            return CheckTokenResult.Error(CheckTokenError.NoToken)
        }
        tokenSession = TokenSession(account, token)
        lastUpdated = System.currentTimeMillis()
        // Every flow refreshes through here, so access regained anywhere resumes scheduled sync.
        saveAccountSignInRequired(account, required = false)
        return CheckTokenResult.Success(invalidated = invalidated)
    }

    private fun isFresh(account: Account): Boolean {
        val session = tokenSession ?: return false
        return isSameAccount(session.account, account) &&
            session.token.isNotEmpty() &&
            lastUpdated > 0 &&
            (System.currentTimeMillis() - lastUpdated) < expiration
    }

    private fun isSameAccount(first: Account?, second: Account): Boolean =
        first?.name == second.name && first.type == second.type

    internal fun tokenFor(account: AuthAccount?): String {
        val session = tokenSession ?: return ""
        return if (
            account != null &&
            session.account.name == account.name &&
            session.account.type == account.type
        ) {
            session.token
        } else {
            ""
        }
    }

    private suspend fun retrieve(acc: Account, invalidate: Boolean): Pair<String, Boolean> = interruptibleAccountCall(acc) {
        val current = tokenProvider.getAuthToken(acc)
        if (!invalidate || current.isEmpty()) {
            return@interruptibleAccountCall Pair(current, false)
        }

        tokenProvider.invalidateAuthToken(current)
        tokenSession = null
        tokenState.value = ""
        lastUpdated = 0L
        return@interruptibleAccountCall Pair(tokenProvider.getAuthToken(acc), true)
    }

    private suspend fun invalidateRejectedToken(
        account: Account,
        rejectedToken: String
    ): Pair<String, Boolean> = interruptibleAccountCall(account) {
        tokenProvider.invalidateAuthToken(rejectedToken)
        Pair(tokenProvider.getAuthToken(account), true)
    }

    // runInterruptible lets cancellation (WorkManager stop, sync timeout) interrupt a blocked AccountManager wait.
    private suspend fun <T> interruptibleAccountCall(account: Account, block: () -> T): T = try {
        runInterruptible(Dispatchers.IO) {
            try {
                block()
            } catch (e: AuthenticatorException) {
                throw if (isInaccessible(account)) AccountInaccessibleException(e) else e
            }
        }
    } catch (e: AccountInaccessibleException) {
        // Persisted here so lost access found by any flow, including Play authentication recovery, pauses scheduled sync.
        saveAccountSignInRequired(account, required = true)
        throw e
    } catch (e: Exception) {
        // AccountManager reports an interrupted wait as OperationCanceledException; surface it as cancellation.
        currentCoroutineContext().ensureActive()
        throw e
    }

    // Authenticator errors are also transient (e.g. a Play services bind failure); only an account
    // missing from the app's visible accounts needs a new selection. A failed check keeps the original error.
    private fun isInaccessible(account: Account): Boolean = try {
        !tokenProvider.isAccessible(account)
    } catch (_: RuntimeException) {
        false
    }

    // Another account's access must not pause or resume the saved account's scheduled sync.
    private suspend fun saveAccountSignInRequired(account: Account, required: Boolean) {
        val savedAccount = preferences.account ?: return
        if (savedAccount.name != account.name || savedAccount.type != account.type) {
            return
        }
        if (required) {
            AppLog.w("Account is no longer accessible, sign in required", "AuthToken")
        }
        if (!preferences.saveAccountSignInRequired(required)) {
            AppLog.e("Unable to persist account sign-in requirement", "AuthToken")
        }
    }
}