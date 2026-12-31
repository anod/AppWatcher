package com.anod.appwatcher.installed

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.anod.appwatcher.utils.PackageChangedReceiver
import com.anod.appwatcher.utils.PackageStateCache
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PackageRemovedReceiverTest {

    @Test
    fun registeredReceiverRefreshesCachedVersionWhenPackageIsReplaced() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val packageName = "replaced.package.test"
        installPackage(context, packageName, versionCode = 1)
        val packageStates = PackageStateCache(context.packageManager)
        packageStates.load(listOf(packageName))
        val packageChanged = PackageChangedReceiver()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            PackageRemovedReceiver(packageStates, packageChanged, scope).register(context)
            val change = async(start = CoroutineStart.UNDISPATCHED) { packageChanged.observer.first() }

            installPackage(context, packageName, versionCode = 2)
            context.sendBroadcast(packageIntent(Intent.ACTION_PACKAGE_REPLACED, packageName))
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(withTimeout(5_000) { change.await() }.startsWith("$packageName:"))
            assertEquals(2, packageStates.load(listOf(packageName)).getValue(packageName).packageInfo.versionCode)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun replacingPackageAddedIsLeftToReplacedBroadcast() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val updatingPackageName = "updating.package.test"
        val replacedPackageName = "replaced.package.test"
        installPackage(context, updatingPackageName, versionCode = 2)
        installPackage(context, replacedPackageName, versionCode = 2)
        val packageChanged = PackageChangedReceiver()
        // A single thread handles the broadcasts in the order they arrive.
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            PackageRemovedReceiver(PackageStateCache(context.packageManager), packageChanged, scope).register(context)
            val change = async(start = CoroutineStart.UNDISPATCHED) { packageChanged.observer.first() }

            context.sendBroadcast(packageIntent(Intent.ACTION_PACKAGE_ADDED, updatingPackageName).putExtra(Intent.EXTRA_REPLACING, true))
            context.sendBroadcast(packageIntent(Intent.ACTION_PACKAGE_REPLACED, replacedPackageName))
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(withTimeout(5_000) { change.await() }.startsWith("$replacedPackageName:"))
        } finally {
            scope.cancel()
            dispatcher.close()
        }
    }

    @Test
    fun applicationPackageChangeIsRelevant() {
        assertTrue(
            isApplicationPackageChange(
                packageName = "com.example",
                changedComponents = arrayOf("com.example")
            )
        )
    }

    @Test
    fun componentOnlyPackageChangeIsIgnored() {
        assertFalse(
            isApplicationPackageChange(
                packageName = "com.example",
                changedComponents = arrayOf("com.example.SyncReceiver")
            )
        )
    }

    @Test
    fun packageChangeWithoutComponentListIsRelevant() {
        assertTrue(
            isApplicationPackageChange(
                packageName = "com.example",
                changedComponents = null
            )
        )
    }

    private fun packageIntent(action: String, packageName: String): Intent =
        Intent(action, Uri.fromParts("package", packageName, null))

    private fun installPackage(context: Context, packageName: String, versionCode: Long) {
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                this.packageName = packageName
                longVersionCode = versionCode
                applicationInfo = ApplicationInfo().apply {
                    this.packageName = packageName
                    enabled = true
                }
            }
        )
    }
}