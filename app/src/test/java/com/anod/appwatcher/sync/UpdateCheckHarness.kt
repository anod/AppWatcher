package com.anod.appwatcher.sync

import android.accounts.Account
import android.content.Context
import android.content.Intent
import androidx.room.Room
import com.anod.appwatcher.accounts.AccountAuthTokenProvider
import com.anod.appwatcher.accounts.AuthAccount
import com.anod.appwatcher.accounts.AuthAccountInitializer
import com.anod.appwatcher.accounts.AuthTokenBlocking
import com.anod.appwatcher.accounts.AuthTokenStartIntent
import com.anod.appwatcher.accounts.DeviceRegistrationNotification
import com.anod.appwatcher.accounts.FakeDfeApi
import com.anod.appwatcher.accounts.PlaySessionCoordinator
import com.anod.appwatcher.backup.gdrive.DriveSyncProblems
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.diagnostics.DiagnosticAllowlist
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.preferences.TestNotificationManager
import com.anod.appwatcher.releases.ReleaseFeed
import com.anod.appwatcher.releases.ReleaseWatchList
import com.anod.appwatcher.utils.PackageStateCache
import com.anod.appwatcher.utils.date.UploadDateParserCache
import finsky.api.DfeApi
import info.anodsplace.context.ApplicationContext
import info.anodsplace.framework.net.NetworkConnectivity
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.koin.dsl.koinApplication
import org.koin.dsl.module

/**
 * An [UpdateCheck] for a signed-in account that is not restricted to Wi-Fi, backed by an in-memory
 * database, a fake Play Store and a recording notification manager.
 */
internal class UpdateCheckHarness(val context: Context, feed: ReleaseFeed = ReleaseFeed { error("Unexpected release feed request") }) {
    val dfeApi = FakeDfeApi()
    val notifications = TestNotificationManager()
    val database: AppsDatabase = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    private val appScope = CoroutineScope(Dispatchers.Unconfined)
    val releaseWatchList = ReleaseWatchList(database, feed)
    val coordinator = PlaySessionCoordinator()
    private val koin = koinApplication {
        modules(module { single<DfeApi> { dfeApi } })
    }
    val preferences = Preferences(context, notifications, appScope, DiagnosticAllowlist(emptySet()))
    var requireInteraction = false
    var tokenUnavailable = false
    var tokenRequests = 0
        private set
    val updateCheck: UpdateCheck

    init {
        preferences.account = AuthAccount("account@example.com", AuthTokenBlocking.ACCOUNT_TYPE, "existing-id", "", "")
        preferences.isWifiOnly = false
        preferences.isDriveSyncEnabled = false
        preferences.lastUpdateTime = -1L
        updateCheck = createUpdateCheck(6.minutes)
    }

    fun createUpdateCheck(syncTimeout: Duration): UpdateCheck {
        val deviceRegistrationNotification = DeviceRegistrationNotification(ApplicationContext(context), notifications)
        val tokenProvider = object : AccountAuthTokenProvider {
            override fun getAuthToken(account: Account): String {
                tokenRequests++
                if (requireInteraction) throw AuthTokenStartIntent(Intent())
                if (tokenUnavailable) return ""
                return "token"
            }

            override fun invalidateAuthToken(token: String) = Unit
            override fun isAccessible(account: Account) = true
        }
        return UpdateCheck(
            ApplicationContext(context),
            PackageStateCache(context.packageManager),
            notifications,
            database,
            preferences,
            NetworkConnectivity(context),
            AuthAccountInitializer(
                preferences,
                AuthTokenBlocking.create(tokenProvider, preferences),
                dfeApi,
                coordinator,
                deviceRegistrationNotification
            ),
            UploadDateParserCache(),
            coordinator,
            deviceRegistrationNotification,
            DriveSyncProblems(ApplicationContext(context), notifications, preferences),
            releaseWatchList,
            koin.koin,
            syncTimeout
        )
    }

    fun close() {
        preferences.account = null
        database.close()
        appScope.cancel()
        koin.close()
    }
}