package com.anod.appwatcher

import android.app.Application
import android.system.ErrnoException
import androidx.test.core.app.ApplicationProvider
import info.anodsplace.framework.net.NetworkConnectivity
import java.io.FileNotFoundException
import java.net.ConnectException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class CrashlyticsErrnoFilterTest {
    private val isNetworkException = NetworkConnectivity(ApplicationProvider.getApplicationContext())::isNetworkException

    @Test
    fun ignoresSocketConnectFailureWithErrnoRoot() {
        val refused = ConnectException("failed to connect").apply {
            initCause(ErrnoException("isConnected", ECONNREFUSED))
        }

        assertTrue(CrashlyticsExceptionFilter.shouldIgnore(refused, isNetworkException))
    }

    @Test
    fun reportsFileFailureWithErrnoRoot() {
        val missing = FileNotFoundException("open failed").apply {
            initCause(ErrnoException("open", ENOENT))
        }

        assertFalse(CrashlyticsExceptionFilter.shouldIgnore(missing, isNetworkException))
    }

    private companion object {
        const val ENOENT = 2
        const val ECONNREFUSED = 111
    }
}