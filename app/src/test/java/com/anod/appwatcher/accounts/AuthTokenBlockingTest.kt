package com.anod.appwatcher.accounts

import android.accounts.Account
import android.accounts.AccountManagerFuture
import android.accounts.OperationCanceledException
import android.os.Bundle
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AuthTokenBlockingTest {

    @Test
    fun routineRefreshDoesNotInvalidateToken() = runBlocking {
        val provider = RecordingTokenProvider("cached-token")
        val authToken = AuthTokenBlocking.create(provider)

        val result = authToken.refreshToken(account())

        assertTrue(result is CheckTokenResult.Success)
        assertFalse((result as CheckTokenResult.Success).invalidated)
        assertEquals(emptyList<String>(), provider.invalidatedTokens)
        assertEquals("cached-token", authToken.token)
    }

    @Test
    fun explicitAuthenticationRecoveryInvalidatesTokenOnce() = runBlocking {
        val provider = RecordingTokenProvider("expired-token", "fresh-token")
        val authToken = AuthTokenBlocking.create(provider)

        val result = authToken.invalidateAndRefreshToken(account())

        assertTrue(result is CheckTokenResult.Success)
        assertTrue((result as CheckTokenResult.Success).invalidated)
        assertEquals(listOf("expired-token"), provider.invalidatedTokens)
        assertEquals("fresh-token", authToken.token)
    }

    @Test
    fun concurrentRecoveryDoesNotInvalidateReplacementToken() = runBlocking {
        val provider = RecordingTokenProvider("expired-token", "fresh-token")
        val authToken = AuthTokenBlocking.create(provider)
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
        val provider = BlockingReplacementTokenProvider(interruptAsOperationCanceled = false, blockedRequest = 2)
        val authToken = AuthTokenBlocking.create(provider)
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
        val authToken = AuthTokenBlocking.create(provider)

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
        for (interruptAsOperationCanceled in listOf(false, true)) {
            val provider = BlockingReplacementTokenProvider(interruptAsOperationCanceled, blockedRequest = 2)
            val authToken = AuthTokenBlocking.create(provider)
            val account = account()
            authToken.refreshToken(account)

            val recovery = async(Dispatchers.Default) {
                authToken.refreshAfterAuthenticationFailure(account, "expired-token")
            }
            assertTrue(provider.replacementRequested.await(5, TimeUnit.SECONDS))

            val cancelled = withTimeoutOrNull(5_000L) { recovery.cancelAndJoin() }

            assertTrue("Blocked AccountManager wait must be interruptible", cancelled != null)
            assertTrue(provider.interrupted)
            assertTrue(recovery.isCancelled)
            assertTrue(runCatching { recovery.await() }.exceptionOrNull() is CancellationException)
            provider.releaseReplacement.countDown()
            assertTrue(authToken.refreshToken(account) is CheckTokenResult.Success)
        }
    }

    @Test
    fun cancelledTokenCheckIsNotReportedAsError() = runBlocking {
        for (interruptAsOperationCanceled in listOf(false, true)) {
            val provider = BlockingReplacementTokenProvider(interruptAsOperationCanceled, blockedRequest = 1)
            val authToken = AuthTokenBlocking.create(provider)
            var result: CheckTokenResult? = null

            val check = launch(Dispatchers.Default) { result = authToken.checkToken(account()) }
            assertTrue(provider.replacementRequested.await(5, TimeUnit.SECONDS))
            val cancelled = withTimeoutOrNull(5_000L) { check.cancelAndJoin() }

            assertTrue("Blocked AccountManager wait must be interruptible", cancelled != null)
            assertTrue(provider.interrupted)
            assertNull("interruptAsOperationCanceled=$interruptAsOperationCanceled", result)
        }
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
    }

    private class BlockingReplacementTokenProvider(
        private val interruptAsOperationCanceled: Boolean,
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
                if (interruptAsOperationCanceled) {
                    throw OperationCanceledException(e)
                }
                throw e
            }
            return "fresh-token"
        }

        override fun invalidateAuthToken(token: String) = Unit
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