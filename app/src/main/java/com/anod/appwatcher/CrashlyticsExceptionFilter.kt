package com.anod.appwatcher

import com.anod.appwatcher.sync.SyncFailureException
import com.anod.appwatcher.sync.SyncInterruptedException
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.api.client.googleapis.extensions.android.gms.auth.UserRecoverableAuthIOException
import finsky.api.DfeError
import java.io.IOException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException

internal object CrashlyticsExceptionFilter {
    fun shouldIgnore(tr: Throwable, isNetworkException: (Throwable) -> Boolean): Boolean {
        if (tr is SyncFailureException || tr is SyncInterruptedException) {
            return false
        }
        val chain = causeChain(tr)
        val root = chain.last()
        return root is CancellationException ||
            root is UserRecoverableAuthException ||
            root is UserRecoverableAuthIOException ||
            root is DfeError ||
            root.javaClass.name == "android.system.GaiException" ||
            root is UnknownHostException ||
            (root is IOException && root.message?.contains("NetworkError") == true) ||
            isNetworkException(root) ||
            isSocketErrno(chain, isNetworkException)
    }

    // A failed socket call (e.g. ECONNREFUSED) carries its errno as the root cause; other errnos stay reported.
    private fun isSocketErrno(chain: List<Throwable>, isNetworkException: (Throwable) -> Boolean): Boolean =
        chain.size > 1 &&
            chain.last().javaClass.name == "android.system.ErrnoException" &&
            isNetworkException(chain[chain.size - 2])

    private fun causeChain(tr: Throwable): List<Throwable> {
        val chain = mutableListOf(tr)
        val seen = mutableSetOf(tr)
        repeat(MAX_CAUSE_DEPTH) {
            val cause = chain.last().cause
            if (cause == null || !seen.add(cause)) {
                return chain
            }
            chain.add(cause)
        }
        return chain
    }

    private const val MAX_CAUSE_DEPTH = 16
}