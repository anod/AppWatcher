package com.anod.appwatcher.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import info.anodsplace.applog.AppLog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncWorkerTest {

    @Test
    fun failureEscapingUpdateCheckIsReportedWithoutMessageOrCause() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val harness = UpdateCheckHarness(context)
        val reported = mutableListOf<Throwable>()
        val previousListener = AppLog.instance.listener
        AppLog.instance.listener = object : AppLog.Listener {
            override fun onLogException(tr: Throwable) {
                reported.add(tr)
            }
        }
        startKoin {
            modules(module { single { harness.updateCheck } })
        }
        try {
            // Without an account the sync only records its schedule, which fails on the closed database.
            harness.preferences.account = null
            harness.database.close()
            val worker = TestListenableWorkerBuilder<SyncWorker>(context).build()

            val original = try {
                worker.doWork()
                throw AssertionError("Expected the sync failure to be rethrown")
            } catch (e: IllegalStateException) {
                e
            }

            val failure = reported.single() as SyncWorkerFailureException
            val message = checkNotNull(failure.message)
            assertNull(failure.cause)
            assertTrue(
                message,
                message.startsWith(
                    "Sync work ${worker.id} failed: not-stopped(" +
                        "${WorkInfo.STOP_REASON_NOT_STOPPED}); failureKind=unexpected; " +
                        "causeChain=${IllegalStateException::class.java.name}"
                )
            )
            assertFalse(message, message.contains(checkNotNull(original.message)))
        } finally {
            stopKoin()
            AppLog.instance.listener = previousListener
            harness.close()
        }
    }
}