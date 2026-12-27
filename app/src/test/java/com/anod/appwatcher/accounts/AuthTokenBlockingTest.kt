package com.anod.appwatcher.accounts

import android.accounts.Account
import android.accounts.AccountManagerFuture
import android.accounts.AuthenticatorException
import android.accounts.OperationCanceledException
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.anod.appwatcher.diagnostics.DiagnosticAllowlist
import com.anod.appwatcher.preferences.Preferences
import info.anodsplace.notification.NotificationManager
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AuthTokenBlockingTest {
    private val preferences = Preferences(
        context = ApplicationProvider.getApplicationContext(),
        notificationManager = NotificationManager.NoOp(),
        appScope = CoroutineScope(Dispatchers.Unconfined),
        diagnosticAllowlist = DiagnosticAllowlist(emptySet())
    )

    @After
    fun tearDown() {
        preferences.account = null
    }

    @Test
    fun inaccessibleSavedAccountRequiresSignInUntilDirectRefreshSucceeds() = runBlocking {
        preferences.account = authAccount()
        val provider = AccessTogglingTokenProvider()
        val authToken = AuthTokenBlocking.create(provider, preferences)
        provider.accessible = false

        val otherAccount = authToken.checkToken(account("other@example.com"))
        assertTrue((otherAccount as CheckTokenResult.Error).error is CheckTokenError.NoAccount)
        assertFalse("Another account must not pause the saved account", preferences.isAccountSignInRequired)

        val savedAccount = authToken.checkToken(account())
        assertTrue((savedAccount as CheckTokenResult.Error).error is CheckTokenError.NoAccount)
        assertTrue(preferences.isAccountSignInRequired)

        provider.accessible = true
        assertTrue(authToken.checkToken(account()) is CheckTokenResult.Success)

        assertFalse("A direct refresh must resume scheduled sync", preferences.isAccountSignInRequired)
    }

    @Test
    fun lostAccessOfReplacedAccountDoesNotPauseNewAccount() = runBlocking {
        preferences.account = authAccount()
        val replacement = authAccount().copy(name = "b@example.com")
        val authToken = AuthTokenBlocking.create(object : AccountAuthTokenProvider {
            override fun getAuthToken(account: Account): String {
                // Account selection saves another account while this request is in flight.
                preferences.account = replacement
                throw AuthenticatorException("The requested account is not visible")
            }

            override fun invalidateAuthToken(token: String) = Unit

            override fun isAccessible(account: Account) = false
        }, preferences)

        val result = authToken.checkToken(account())

        assertTrue((result as CheckTokenResult.Error).error is CheckTokenError.NoAccount)
        assertEquals(replacement, preferences.account)
        assertFalse("The replaced account's lost access must not pause the new account", preferences.isAccountSignInRequired)
    }

    @Test
    fun lateResultsForReplacedAccountKeepSavedAccountPaused() = runBlocking {
        val saved = authAccount().copy(name = "b@example.com")
        preferences.account = saved
        val provider = AccessTogglingTokenProvider()
        val authToken = AuthTokenBlocking.create(provider, preferences)
        provider.accessible = false
        authToken.checkToken(account(saved.name))
        assertTrue(preferences.isAccountSignInRequired)

        val lostAccess = authToken.checkToken(account())
        assertTrue((lostAccess as CheckTokenResult.Error).error is CheckTokenError.NoAccount)
        assertTrue("A replaced account's lost access must not replace the saved account's pause", preferences.isAccountSignInRequired)

        provider.accessible = true
        assertTrue(authToken.refreshToken(account()) is CheckTokenResult.Success)
        assertTrue("A replaced account's refresh must not resume the saved account", preferences.isAccountSignInRequired)
    }

    @Test
    fun failedVisibilityCheckKeepsOriginalAuthenticatorError() = runBlocking {
        preferences.account = authAccount()
        val failure = AuthenticatorException("bind failure")
        val authToken = AuthTokenBlocking.create(object : AccountAuthTokenProvider {
            override fun getAuthToken(account: Account): String = throw failure

            override fun invalidateAuthToken(token: String) = Unit

            override fun isAccessible(account: Account): Boolean = throw SecurityException("dead binder")
        }, preferences)

        val error = (authToken.checkToken(account()) as CheckTokenResult.Error).error

        assertEquals(failure, (error as CheckTokenError.Unknown).e)
        assertFalse(preferences.isAccountSignInRequired)
    }

    @Test
    fun routineRefreshDoesNotInvalidateToken() = runBlocking {
        val provider = RecordingTokenProvider("cached-token")
        val authToken = AuthTokenBlocking.create(provider, preferences)

        val result = authToken.refreshToken(account())

        assertTrue(result is CheckTokenResult.Success)
        assertFalse((result as CheckTokenResult.Success).invalidated)
        assertEquals(emptyList<String>(), provider.invalidatedTokens)
        assertEquals("cached-token", authToken.token)
    }

    @Test
    fun explicitAuthenticationRecoveryInvalidatesTokenOnce() = runBlocking {
        val provider = RecordingTokenProvider("expired-token", "fresh-token")
        val authToken = AuthTokenBlocking.create(provider, preferences)

        val result = authToken.invalidateAndRefreshToken(account())

        assertTrue(result is CheckTokenResult.Success)
        assertTrue((result as CheckTokenResult.Success).invalidated)
        assertEquals(listOf("expired-token"), provider.invalidatedTokens)
        assertEquals("fresh-token", authToken.token)
    }

    @Test
    fun concurrentRecoveryDoesNotInvalidateReplacementToken() = runBlocking {
        val provider = RecordingTokenProvider("expired-token", "fresh-token")
        val authToken = AuthTokenBlocking.create(provider, preferences)
        val account = account()
        authToken.refreshToken(account)

        val first = authToken.refreshAfterAuthenticationFailure(account, "expired-token")
        val second = authToken.refreshAfterAuthenticationFailure(account, "expired-token")

        assertTrue((first as CheckTokenResult.Success).invalidated)
        assertFalse((second as CheckTokenResult.Success).invalidated)
        assertEquals(listOf("expired-token"), provider.invalidatedTokens)
        assertEquals("fresh-token", authToken.token)
    }

    @Test
    fun rejectedTokenRemainsAvailableWhileReplacementIsLoading() = runBlocking {
        val provider = BlockingReplacementTokenProvider(blockedRequest = 2)
        val authToken = AuthTokenBlocking.create(provider, preferences)
        val account = account()
        authToken.refreshToken(account)

        val recovery = async(Dispatchers.Default) {
            authToken.refreshAfterAuthenticationFailure(account, "expired-token")
        }
        try {
            assertTrue(provider.replacementRequested.await(5, TimeUnit.SECONDS))
            assertEquals("expired-token", authToken.tokenFor(authAccount()))
        } finally {
            provider.releaseReplacement.countDown()
        }

        assertTrue((recovery.await() as CheckTokenResult.Success).invalidated)
        assertEquals("fresh-token", authToken.tokenFor(authAccount()))
    }

    @Test
    fun freshTokenIsNotReusedForAnotherAccount() = runBlocking {
        val provider = RecordingTokenProvider("first-token", "second-token")
        val authToken = AuthTokenBlocking.create(provider, preferences)

        authToken.refreshToken(account("first@example.com"))
        authToken.checkToken(account("second@example.com"))

        assertEquals("second-token", authToken.token)
        assertEquals(
            listOf("first@example.com", "second@example.com"),
            provider.requestedAccounts
        )
        assertEquals(
            "",
            authToken.tokenFor(
                AuthAccount(
                    name = "first@example.com",
                    type = AuthTokenBlocking.ACCOUNT_TYPE,
                    gfsId = "device",
                    gfsIdToken = "checkin",
                    deviceConfig = "config"
                )
            )
        )
    }

    @Test
    fun cancellationInterruptsBlockedTokenRequest() = runBlocking {
        val provider = BlockingReplacementTokenProvider(blockedRequest = 2)
        val authToken = AuthTokenBlocking.create(provider, preferences)
        val account = account()
        authToken.refreshToken(account)

        val recovery = async(Dispatchers.Default) {
            authToken.refreshAfterAuthenticationFailure(account, "expired-token")
        }
        assertTrue(provider.replacementRequested.await(5, TimeUnit.SECONDS))

        val cancelled = withTimeoutOrNull(5_000L) { recovery.cancelAndJoin() }

        assertTrue("Blocked AccountManager wait must be interruptible", cancelled != null)
        assertTrue(provider.interrupted)
        assertTrue(runCatching { recovery.await() }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun cancelledTokenCheckIsNotReportedAsError() = runBlocking {
        val provider = BlockingReplacementTokenProvider(blockedRequest = 1)
        val authToken = AuthTokenBlocking.create(provider, preferences)
        var result: CheckTokenResult? = null

        val check = launch(Dispatchers.Default) { result = authToken.checkToken(account()) }
        assertTrue(provider.replacementRequested.await(5, TimeUnit.SECONDS))
        val cancelled = withTimeoutOrNull(5_000L) { check.cancelAndJoin() }

        assertTrue("Blocked AccountManager wait must be interruptible", cancelled != null)
        assertTrue(provider.interrupted)
        assertNull(result)
    }

    @Test
    fun stalledAccountManagerRequestTimesOut() {
        val error = runCatching { PendingAccountManagerFuture().awaitAuthTokenResult(timeoutMillis = 50L) }
            .exceptionOrNull()

        assertTrue(error.toString(), error is AuthTokenTimeoutException)
        assertTrue(error!!.cause is OperationCanceledException)
    }

    @Test
    fun cancelledAccountManagerRequestIsNotReportedAsTimeout() {
        val future = PendingAccountManagerFuture().apply { cancel(true) }

        val error = runCatching { future.awaitAuthTokenResult(AuthTokenBlocking.AUTH_TOKEN_TIMEOUT_MILLIS) }
            .exceptionOrNull()

        assertTrue(error.toString(), error is OperationCanceledException)
    }

    private fun account(name: String = "account@example.com") = Account(name, AuthTokenBlocking.ACCOUNT_TYPE)

    private fun authAccount() = AuthAccount(
        name = "account@example.com",
        type = AuthTokenBlocking.ACCOUNT_TYPE,
        gfsId = "device",
        gfsIdToken = "checkin",
        deviceConfig = "config"
    )

    private class RecordingTokenProvider(vararg tokens: String) : AccountAuthTokenProvider {
        private val tokens = ArrayDeque(tokens.toList())
        val invalidatedTokens = mutableListOf<String>()
        val requestedAccounts = mutableListOf<String>()

        override fun getAuthToken(account: Account): String {
            requestedAccounts.add(account.name)
            return tokens.removeFirst()
        }

        override fun invalidateAuthToken(token: String) {
            invalidatedTokens.add(token)
        }

        override fun isAccessible(account: Account) = true
    }

    private class AccessTogglingTokenProvider : AccountAuthTokenProvider {
        @Volatile
        var accessible = true

        override fun getAuthToken(account: Account): String =
            if (accessible) "token" else throw AuthenticatorException("The requested account is not visible")

        override fun invalidateAuthToken(token: String) = Unit

        override fun isAccessible(account: Account) = accessible
    }

    private class BlockingReplacementTokenProvider(
        private val blockedRequest: Int
    ) : AccountAuthTokenProvider {
        val replacementRequested = CountDownLatch(1)
        val releaseReplacement = CountDownLatch(1)

        @Volatile
        var interrupted = false
        private var requests = 0

        override fun getAuthToken(account: Account): String {
            requests++
            if (requests < blockedRequest) {
                return "expired-token"
            }
            replacementRequested.countDown()
            try {
                check(releaseReplacement.await(5, TimeUnit.SECONDS))
            } catch (e: InterruptedException) {
                interrupted = true
                // AccountManager reports an interrupted wait as OperationCanceledException.
                throw OperationCanceledException(e)
            }
            return "fresh-token"
        }

        override fun invalidateAuthToken(token: String) = Unit

        override fun isAccessible(account: Account) = true
    }

    private class PendingAccountManagerFuture : AccountManagerFuture<Bundle> {
        private val task = FutureTask<Bundle> { Bundle() }

        // Mirrors AccountManager.AmsTask, which reports both a timeout and cancellation as OperationCanceledException.
        override fun getResult(timeout: Long, unit: TimeUnit): Bundle = try {
            task.get(timeout, unit)
        } catch (_: TimeoutException) {
            throw OperationCanceledException()
        } catch (_: CancellationException) {
            throw OperationCanceledException()
        }

        override fun getResult(): Bundle = task.get()

        override fun cancel(mayInterruptIfRunning: Boolean) = task.cancel(mayInterruptIfRunning)

        override fun isCancelled() = task.isCancelled

        override fun isDone() = task.isDone
    }
}