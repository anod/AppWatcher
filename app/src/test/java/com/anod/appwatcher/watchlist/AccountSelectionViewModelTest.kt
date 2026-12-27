package com.anod.appwatcher.watchlist

import android.accounts.Account
import android.accounts.AuthenticatorException
import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.anod.appwatcher.BuildConfig
import com.anod.appwatcher.accounts.AccountAuthTokenProvider
import com.anod.appwatcher.accounts.AccountSelectionResult
import com.anod.appwatcher.accounts.AuthAccount
import com.anod.appwatcher.accounts.AuthAccountInitializer
import com.anod.appwatcher.accounts.AuthTokenBlocking
import com.anod.appwatcher.accounts.CheckTokenResult
import com.anod.appwatcher.accounts.DeviceRegistration
import com.anod.appwatcher.accounts.DeviceRegistrationNotification
import com.anod.appwatcher.accounts.FakeDfeApi
import com.anod.appwatcher.accounts.PlaySessionCoordinator
import com.anod.appwatcher.accounts.toAndroidAccount
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.diagnostics.DiagnosticAllowlist
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.search.SearchViewEvent
import com.anod.appwatcher.search.SearchViewModel
import com.anod.appwatcher.search.SearchViewState
import info.anodsplace.context.ApplicationContext
import info.anodsplace.framework.net.NetworkConnectivity
import info.anodsplace.notification.NotificationManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class AccountSelectionViewModelTest {
    private val firstAccount = "first@example.com"
    private val secondAccount = "second@example.com"
    private val thirdAccount = "third@example.com"
    private val tokenProvider = BlockingTokenProvider(firstAccount)
    private val dfeApi = FakeDfeApi()
    private val appScope = CoroutineScope(Dispatchers.Unconfined)
    private val viewModelStore = ViewModelStore()
    private lateinit var preferences: Preferences
    private lateinit var database: AppsDatabase
    private lateinit var authToken: AuthTokenBlocking
    private lateinit var viewModel: MainViewModel
    private var originalCrashReports = false
    private var originalUpdateFrequency = 0
    private var originalVersionCode = 0

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        preferences = Preferences(context, NotificationManager.NoOp(areNotificationsEnabled = true), appScope, DiagnosticAllowlist(emptySet()))
        originalCrashReports = preferences.collectCrashReports
        originalUpdateFrequency = preferences.updatesFrequency
        originalVersionCode = preferences.versionCode
        preferences.collectCrashReports = false
        preferences.updatesFrequency = 0
        runBlocking {
            assertTrue(
                preferences.saveAccount(
                    AuthAccount(firstAccount, AuthTokenBlocking.ACCOUNT_TYPE, "4d2", "checkin", "config"),
                    deviceRegistrationPending = false,
                    deviceRegistrationAuthorized = false,
                    deviceConfigRevision = DeviceRegistration.DEVICE_CONFIG_REVISION
                )
            )
        }
        database = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        authToken = AuthTokenBlocking.create(tokenProvider, preferences)
        val initializer = AuthAccountInitializer(
            preferences,
            authToken,
            dfeApi,
            PlaySessionCoordinator(),
            DeviceRegistrationNotification(ApplicationContext(context), NotificationManager.NoOp())
        )
        startKoin {
            modules(module {
                single<Context> { context }
                single { preferences }
                single { database }
                single { authToken }
                single { initializer }
                single { NetworkConnectivity(context) }
            })
        }
        viewModel = MainViewModel()
        viewModelStore.put("main", viewModel)
    }

    @After
    fun tearDown() {
        tokenProvider.releaseFirst.countDown()
        viewModelStore.clear()
        database.close()
        preferences.account = null
        preferences.collectCrashReports = originalCrashReports
        preferences.updatesFrequency = originalUpdateFrequency
        preferences.versionCode = originalVersionCode
        stopKoin()
        appScope.cancel()
    }

    @Test
    fun choosingAnotherAccountWhileResumingOldOneSwitchesInBothDirections() = runBlocking {
        preferences.versionCode = 0
        viewModel.handleEvent(MainViewEvent.OnResume)
        awaitFirstToken()

        selectAccount(secondAccount)
        tokenProvider.releaseFirst.countDown()

        awaitAccount(secondAccount)
        assertEquals(secondAccount, preferences.account?.name)
        awaitUpgradeCheck()

        selectAccount(firstAccount)
        awaitAccount(firstAccount)
        assertEquals(firstAccount, preferences.account?.name)
        assertEquals(listOf(firstAccount, secondAccount, firstAccount), tokenProvider.requestedAccounts)
    }

    @Test
    fun latestExplicitAccountSelectionIsNotDropped() = runBlocking {
        selectAccount(firstAccount)
        awaitFirstToken()

        selectAccount(secondAccount)
        selectAccount(thirdAccount)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        tokenProvider.releaseFirst.countDown()

        awaitAccount(thirdAccount)
        assertEquals(thirdAccount, preferences.account?.name)
        assertEquals(listOf(firstAccount, thirdAccount), tokenProvider.requestedAccounts)
    }

    @Test
    fun autoSyncSchedulingFinishesBeforeSwitchingAccounts() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext())
        preferences.updatesFrequency = 3600
        preferences.versionCode = 0

        viewModel.handleEvent(MainViewEvent.OnResume)
        awaitFirstToken()
        tokenProvider.releaseFirst.countDown()

        awaitUpgradeCheck()
        selectAccount(secondAccount)
        awaitAccount(secondAccount)
        assertEquals(secondAccount, preferences.account?.name)
    }

    @Test
    fun searchAccountPickerResultOverridesInFlightAuthentication() = runBlocking {
        val searchViewModel = SearchViewModel(SearchViewState())
        viewModelStore.put("search", searchViewModel)
        selectSearchAccount(searchViewModel, firstAccount)
        awaitFirstToken()

        selectSearchAccount(searchViewModel, secondAccount)
        selectSearchAccount(searchViewModel, thirdAccount)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        tokenProvider.releaseFirst.countDown()

        awaitSearchAccount(searchViewModel, thirdAccount, timeoutMillis = 5_000)
        assertEquals(listOf(firstAccount, thirdAccount), tokenProvider.requestedAccounts)
    }

    @Test
    fun searchPickerSwitchesAccountWhileMainRegistrationIsRunning() = runBlocking {
        preferences.account = AuthAccount(firstAccount, AuthTokenBlocking.ACCOUNT_TYPE, "", "", "")
        selectAccount(firstAccount)
        awaitFirstToken()

        assertTrue(preferences.isDeviceRegistrationRequired)
        val searchViewModel = SearchViewModel(SearchViewState())
        viewModelStore.put("search", searchViewModel)
        selectSearchAccount(searchViewModel, secondAccount)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        tokenProvider.releaseFirst.countDown()

        awaitSearchAccount(searchViewModel, secondAccount, timeoutMillis = 10_000)
        assertEquals(listOf(firstAccount, secondAccount), tokenProvider.requestedAccounts)
    }

    @Test
    fun searchSelectionCancelsMainRegistrationBehindAutomaticResume() = runBlocking {
        preferences.account = AuthAccount(firstAccount, AuthTokenBlocking.ACCOUNT_TYPE, "", "", "")
        preferences.versionCode = 0
        selectAccount(firstAccount)
        awaitFirstToken()

        assertTrue(preferences.isDeviceRegistrationAuthorized)
        val searchViewModel = SearchViewModel(SearchViewState())
        viewModelStore.put("search", searchViewModel)
        searchViewModel.handleEvent(SearchViewEvent.OnResume)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        selectSearchAccount(searchViewModel, secondAccount)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        tokenProvider.releaseFirst.countDown()

        awaitSearchAccount(searchViewModel, secondAccount, timeoutMillis = 10_000)
        assertEquals(0, preferences.versionCode)
        assertEquals(listOf(firstAccount, secondAccount), tokenProvider.requestedAccounts)
    }

    @Test
    fun searchSelectionWinsOverQueuedMainSelection() = runBlocking {
        preferences.account = AuthAccount(firstAccount, AuthTokenBlocking.ACCOUNT_TYPE, "", "", "")
        selectAccount(firstAccount)
        awaitFirstToken()

        selectAccount(secondAccount)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue(preferences.isDeviceRegistrationRequired)
        val searchViewModel = SearchViewModel(SearchViewState())
        viewModelStore.put("search", searchViewModel)
        selectSearchAccount(searchViewModel, thirdAccount)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        tokenProvider.releaseFirst.countDown()

        awaitSearchAccount(searchViewModel, thirdAccount, timeoutMillis = 10_000)
        assertEquals(listOf(firstAccount, thirdAccount), tokenProvider.requestedAccounts)
    }

    @Test
    fun mainShowsAccountSelectedFromSearchPickerOnReturn() = runBlocking {
        preferences.account = AuthAccount(firstAccount, AuthTokenBlocking.ACCOUNT_TYPE, "", "", "")
        preferences.versionCode = 0
        selectAccount(firstAccount)
        awaitFirstToken()

        assertTrue(preferences.isDeviceRegistrationRequired)
        val searchViewModel = SearchViewModel(SearchViewState())
        viewModelStore.put("search", searchViewModel)
        tokenProvider.releaseFirst.countDown()
        awaitUpgradeCheck()

        selectSearchAccount(searchViewModel, secondAccount)
        awaitSearchAccount(searchViewModel, secondAccount, timeoutMillis = 10_000)

        viewModel.handleEvent(MainViewEvent.OnResume)
        assertEquals(secondAccount, viewModel.viewState.account?.name)
    }

    @Test
    fun appOpenAfterLostAccountAccessRequestsAccountSelection() = runBlocking {
        assertTrue(preferences.saveAccountSignInRequired(preferences.account!!.toAndroidAccount(), true))
        val reopened = MainViewModel()
        viewModelStore.put("reopened", reopened)

        assertEquals(firstAccount, awaitAccountSelectionRequest(reopened)?.currentAccount?.name)
        reopened.handleEvent(MainViewEvent.OnResume)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Sign-in must wait for the user's selection", tokenProvider.requestedAccounts.isEmpty())
    }

    @Test
    fun resumeRequestsAccountSelectionOnceUntilAccessReturns() = runBlocking {
        preferences.versionCode = 0
        tokenProvider.releaseFirst.countDown()
        viewModel.handleEvent(MainViewEvent.OnResume)
        awaitFirstToken()
        awaitUpgradeCheck()
        val account = preferences.account!!.toAndroidAccount()

        assertTrue(preferences.saveAccountSignInRequired(account, true))
        viewModel.handleEvent(MainViewEvent.OnResume)
        assertEquals(firstAccount, awaitAccountSelectionRequest(viewModel)?.currentAccount?.name)

        viewModel.handleEvent(MainViewEvent.OnResume)
        assertEquals("Returning from the chooser must not reopen it", null, awaitAccountSelectionRequest(viewModel, timeoutMillis = 500))

        // Another screen's token refresh restores access while this screen stays resumed, and sync loses it again
        // before any preference callback reaches this screen.
        assertTrue(authToken.refreshToken(account) is CheckTokenResult.Success)
        assertTrue(preferences.saveAccountSignInRequired(account, true))
        viewModel.handleEvent(MainViewEvent.OnResume)
        assertEquals("Access lost again must prompt again", firstAccount, awaitAccountSelectionRequest(viewModel)?.currentAccount?.name)
        viewModel.handleEvent(MainViewEvent.OnResume)
        assertEquals("The new loss prompts only once", null, awaitAccountSelectionRequest(viewModel, timeoutMillis = 500))
    }

    @Test
    fun firstLossAfterStartupAccountSelectionRequestsAccountSelection() = runBlocking {
        preferences.account = null
        preferences.versionCode = 0
        tokenProvider.releaseFirst.countDown()
        val reopened = MainViewModel()
        viewModelStore.put("reopened", reopened)
        assertNotNull("A missing account requests selection", awaitAccountSelectionRequest(reopened))

        reopened.handleEvent(
            MainViewEvent.SetAccount(AccountSelectionResult.Success(Account(firstAccount, AuthTokenBlocking.ACCOUNT_TYPE)))
        )
        awaitUpgradeCheck()
        assertTrue(preferences.saveAccountSignInRequired(preferences.account!!.toAndroidAccount(), true))
        reopened.handleEvent(MainViewEvent.OnResume)

        assertEquals("The startup prompt must not consume a later loss", firstAccount, awaitAccountSelectionRequest(reopened)?.currentAccount?.name)
    }

    @Test
    fun canceledDrawerChooserAfterLostAccessDoesNotReopenOnResume() = runBlocking {
        preferences.versionCode = 0
        tokenProvider.releaseFirst.countDown()
        viewModel.handleEvent(MainViewEvent.OnResume)
        awaitFirstToken()
        awaitUpgradeCheck()

        assertTrue(preferences.saveAccountSignInRequired(preferences.account!!.toAndroidAccount(), true))
        viewModel.handleEvent(MainViewEvent.ChooseAccount)
        assertEquals(firstAccount, awaitAccountSelectionRequest(viewModel)?.currentAccount?.name)
        viewModel.handleEvent(MainViewEvent.SetAccount(AccountSelectionResult.Canceled))
        viewModel.handleEvent(MainViewEvent.OnResume)
        assertEquals("Resume must not open a second chooser", null, awaitAccountSelectionRequest(viewModel, timeoutMillis = 500))

        viewModel.handleEvent(MainViewEvent.ChooseAccount)
        assertEquals("The drawer must still open the chooser", firstAccount, awaitAccountSelectionRequest(viewModel)?.currentAccount?.name)
    }

    @Test
    fun refreshRequestsAccountSelectionWhileSignInIsRequired() = runBlocking {
        viewModel.handleEvent(MainViewEvent.Refresh)
        assertEquals(MainViewAction.Refresh, awaitAction(viewModel, MainViewAction.Refresh::class))

        assertTrue(preferences.saveAccountSignInRequired(preferences.account!!.toAndroidAccount(), true))
        viewModel.handleEvent(MainViewEvent.Refresh)

        assertEquals(firstAccount, awaitAccountSelectionRequest(viewModel)?.currentAccount?.name)
    }

    @Test
    fun startupInitializationOfInaccessibleAccountRequestsSelectionAndKeepsRegistration() = runBlocking {
        tokenProvider.inaccessibleAccount = firstAccount
        viewModel.handleEvent(MainViewEvent.OnResume)

        assertEquals(firstAccount, awaitAccountSelectionRequest(viewModel)?.currentAccount?.name)
        assertTrue(preferences.isAccountSignInRequired)
        assertEquals("4d2", preferences.account?.gfsId)

        tokenProvider.inaccessibleAccount = null
        tokenProvider.releaseFirst.countDown()
        selectAccount(firstAccount)
        withTimeout(10_000) {
            while (preferences.isAccountSignInRequired) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        assertEquals("4d2", preferences.account?.gfsId)
    }

    @Test
    fun resumeWhileStartupInitializationLosesAccessOpensOneChooser() = runBlocking {
        tokenProvider.inaccessibleAccount = firstAccount
        viewModel.handleEvent(MainViewEvent.OnResume)
        // Step the main thread until the loss commits, before initialization resumes to handle it.
        val mainLooper = Shadows.shadowOf(Looper.getMainLooper())
        withTimeout(5_000) {
            while (!preferences.isAccountSignInRequired) {
                if (mainLooper.isIdle) delay(1) else mainLooper.runOneTask()
            }
        }
        viewModel.handleEvent(MainViewEvent.OnResume)

        assertEquals(firstAccount, awaitAccountSelectionRequest(viewModel)?.currentAccount?.name)
        assertEquals("One loss opens one chooser", null, awaitAccountSelectionRequest(viewModel, timeoutMillis = 500))
    }

    @Test
    fun selectingStillInaccessibleAccountDoesNotReopenChooser() = runBlocking {
        tokenProvider.inaccessibleAccount = firstAccount
        assertTrue(preferences.saveAccountSignInRequired(preferences.account!!.toAndroidAccount(), true))
        val reopened = MainViewModel()
        viewModelStore.put("reopened", reopened)
        assertEquals(firstAccount, awaitAccountSelectionRequest(reopened)?.currentAccount?.name)

        reopened.handleEvent(
            MainViewEvent.SetAccount(AccountSelectionResult.Success(Account(firstAccount, AuthTokenBlocking.ACCOUNT_TYPE)))
        )
        withTimeout(5_000) {
            while (tokenProvider.requestedAccounts.isEmpty()) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        assertEquals("Selection must not loop the chooser", null, awaitAccountSelectionRequest(reopened, timeoutMillis = 500))
        assertEquals(listOf(firstAccount), tokenProvider.requestedAccounts)
        reopened.handleEvent(MainViewEvent.OnResume)

        assertEquals("Returning to the screen must not reopen it", null, awaitAccountSelectionRequest(reopened, timeoutMillis = 500))
        assertTrue(preferences.isAccountSignInRequired)
    }

    private fun selectAccount(name: String) {
        viewModel.handleEvent(
            MainViewEvent.SetAccount(
                AccountSelectionResult.Success(Account(name, AuthTokenBlocking.ACCOUNT_TYPE))
            )
        )
    }

    private fun selectSearchAccount(searchViewModel: SearchViewModel, name: String) {
        searchViewModel.handleEvent(
            SearchViewEvent.SetAccount(
                AccountSelectionResult.Success(Account(name, AuthTokenBlocking.ACCOUNT_TYPE))
            )
        )
    }

    private suspend fun awaitAccount(name: String) {
        val observed = withTimeoutOrNull(10_000) {
            while (viewModel.viewState.account?.name != name) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
            true
        }
        assertTrue(
            "Expected $name; shown=${viewModel.viewState.account?.name}, saved=${preferences.account?.name}, " +
                "configReady=${!preferences.account?.deviceConfig.isNullOrEmpty()}, uploads=${dfeApi.uploadCalls}, " +
                "requests=${tokenProvider.requestedAccounts}",
            observed == true
        )
    }

    private suspend fun awaitSearchAccount(searchViewModel: SearchViewModel, name: String, timeoutMillis: Long) {
        withTimeout(timeoutMillis) {
            while (!searchViewModel.viewState.authenticated || preferences.account?.name != name) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
    }

    private suspend fun awaitAccountSelectionRequest(
        mainViewModel: MainViewModel,
        timeoutMillis: Long = 5_000
    ): MainViewAction.ChooseAccount? = awaitAction(mainViewModel, MainViewAction.ChooseAccount::class, timeoutMillis)

    private suspend fun <T : MainViewAction> awaitAction(
        mainViewModel: MainViewModel,
        type: KClass<T>,
        timeoutMillis: Long = 5_000
    ): T? = coroutineScope {
        val request = async(Dispatchers.Unconfined) {
            mainViewModel.viewActions.filterIsInstance(type).first()
        }
        withTimeoutOrNull(timeoutMillis) {
            while (!request.isCompleted) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        if (request.isCompleted) {
            request.await()
        } else {
            request.cancel()
            null
        }
    }

    private suspend fun awaitFirstToken() {
        withTimeout(5_000) {
            while (!tokenProvider.firstRequested.await(0, TimeUnit.MILLISECONDS)) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
    }

    private suspend fun awaitUpgradeCheck() {
        withTimeout(10_000) {
            while (preferences.versionCode != BuildConfig.VERSION_CODE) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
    }

    private class BlockingTokenProvider(private val blockedAccount: String) : AccountAuthTokenProvider {
        val firstRequested = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val requestedAccounts = CopyOnWriteArrayList<String>()

        @Volatile
        var inaccessibleAccount: String? = null
        private var blocked = false

        override fun getAuthToken(account: Account): String {
            requestedAccounts.add(account.name)
            if (account.name == inaccessibleAccount) {
                throw AuthenticatorException("The requested account is not visible to com.anod.appwatcher")
            }
            if (account.name == blockedAccount && !blocked) {
                blocked = true
                firstRequested.countDown()
                check(releaseFirst.await(5, TimeUnit.SECONDS))
            }
            return "token-${account.name}"
        }

        override fun invalidateAuthToken(token: String) = Unit

        override fun isAccessible(account: Account): Boolean = account.name != inaccessibleAccount
    }
}