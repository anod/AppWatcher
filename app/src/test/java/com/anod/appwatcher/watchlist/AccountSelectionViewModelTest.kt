package com.anod.appwatcher.watchlist

import android.accounts.Account
import android.accounts.AuthenticatorException
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.paging.LoadState
import androidx.paging.PagingData
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.anod.appwatcher.BuildConfig
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.AccountAuthTokenProvider
import com.anod.appwatcher.accounts.AccountSelectionDialogData
import com.anod.appwatcher.accounts.AccountSelectionResult
import com.anod.appwatcher.accounts.AuthAccount
import com.anod.appwatcher.accounts.AuthAccountInitializer
import com.anod.appwatcher.accounts.AuthTokenBlocking
import com.anod.appwatcher.accounts.AuthTokenStartIntent
import com.anod.appwatcher.accounts.CheckTokenResult
import com.anod.appwatcher.accounts.DeviceRegistration
import com.anod.appwatcher.accounts.DeviceRegistrationNotification
import com.anod.appwatcher.accounts.FakeDfeApi
import com.anod.appwatcher.accounts.PlayAccess
import com.anod.appwatcher.accounts.PlayAccountAction
import com.anod.appwatcher.accounts.PlayAccountEvent
import com.anod.appwatcher.accounts.PlayAccountViewModel
import com.anod.appwatcher.accounts.PlaySessionCoordinator
import com.anod.appwatcher.accounts.toAndroidAccount
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.details.ChangelogLoadState
import com.anod.appwatcher.details.DetailsEvent
import com.anod.appwatcher.details.DetailsViewModel
import com.anod.appwatcher.diagnostics.DiagnosticAllowlist
import com.anod.appwatcher.history.HistoryListViewModel
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.preferences.TestNotificationManager
import com.anod.appwatcher.releases.FeedRelease
import com.anod.appwatcher.releases.ReleaseRepository
import com.anod.appwatcher.releases.ReleaseWatchList
import com.anod.appwatcher.releases.parseRepositories
import com.anod.appwatcher.search.ListItem
import com.anod.appwatcher.search.RepositoryDialogEvent
import com.anod.appwatcher.search.RepositoryDialogState
import com.anod.appwatcher.search.RepositoryDialogViewModel
import com.anod.appwatcher.search.SearchInput
import com.anod.appwatcher.search.SearchNotificationPermission
import com.anod.appwatcher.search.SearchStatus
import com.anod.appwatcher.search.SearchViewEvent
import com.anod.appwatcher.search.SearchViewModel
import com.anod.appwatcher.search.SearchViewState
import com.anod.appwatcher.search.importPreview
import com.anod.appwatcher.sync.SyncScheduler
import com.anod.appwatcher.utils.date.UploadDateParserCache
import com.anod.appwatcher.wishlist.WishListViewModel
import finsky.api.DfeApi
import finsky.protos.ResponseWrapper
import info.anodsplace.context.ApplicationContext
import info.anodsplace.framework.content.ScreenCommonAction
import info.anodsplace.framework.net.NetworkConnectivity
import info.anodsplace.notification.NotificationManager
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.reflect.KClass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
    private val pendingFeed = CompletableDeferred<List<FeedRelease>>()
    private val feedStarted = CompletableDeferred<Unit>()
    private val dfeApi = FakeDfeApi()
    private val playListRequests = mutableListOf<Triple<String, String?, String>>()
    private val notifications = TestNotificationManager()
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
        preferences = Preferences(context, notifications, appScope, DiagnosticAllowlist(emptySet()))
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
                single { context.packageManager }
                single { preferences }
                single { database }
                single {
                    ReleaseWatchList(database) { repo ->
                        when (repo.id) {
                            "github:slow/feed" -> {
                                feedStarted.complete(Unit)
                                pendingFeed.await()
                            }
                            "github:missing/repo" -> throw IOException("Not found")
                            else -> listOf(FeedRelease("v1-beta", Instant.EPOCH, "Preview"))
                        }
                    }
                }
                single { authToken }
                single { initializer }
                single { UploadDateParserCache() }
                single<DfeApi> {
                    object : DfeApi by dfeApi {
                        override suspend fun wishlist(nextPageUrl: String): ResponseWrapper {
                            playListRequests += Triple("wishlist", preferences.account?.name, nextPageUrl)
                            return ResponseWrapper.getDefaultInstance()
                        }

                        override suspend fun purchaseHistory(nextPageUrl: String): ResponseWrapper {
                            playListRequests += Triple("history", preferences.account?.name, nextPageUrl)
                            return ResponseWrapper.getDefaultInstance()
                        }
                    }
                }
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
    fun addRoutesPlayLinksAndResetsPackageLookupForKeywords() = runBlocking {
        preferences.account = null
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        for (input in listOf("https://play.google.com/store/apps/details?hl=en&id=org.example", "market://details?id=org.example", "org.example", "example app")) {
            search.handleEvent(SearchViewEvent.OnSearchEnter(input))
            val exact = input != "example app"
            assertEquals(if (exact) "org.example" else input, search.viewState.searchQuery)
            assertEquals(exact, search.viewState.input is SearchInput.PlayStore.Package)
        }
    }

    @Test
    fun signedOutPlayListsWaitForExplicitSelectionAndRegistration() = runBlocking {
        preferences.account = null
        val model = PlayAccountViewModel()
        viewModelStore.put("play", model)
        model.handleEvent(PlayAccountEvent.Check)
        assertEquals(PlayAccess.Required, model.viewState)
        assertTrue(tokenProvider.requestedAccounts.isEmpty())

        model.handleEvent(PlayAccountEvent.Choose)
        val picker = withTimeout(5_000) { model.viewActions.first() } as PlayAccountAction.Choose
        assertEquals(null, picker.account)
        model.handleEvent(PlayAccountEvent.Selected(AccountSelectionResult.Canceled))
        assertEquals(PlayAccess.Required, model.viewState)
        assertEquals(null, preferences.account)

        model.selectPlayAccount(firstAccount)
        assertEquals(PlayAccess.Checking, model.viewState)
        tokenProvider.releaseFirst.countDown()
        assertEquals(PlayAccess.Ready, model.awaitAccess())
        assertEquals(firstAccount, preferences.account?.name)
        assertEquals(1, dfeApi.checkInCalls)
        assertEquals(1, dfeApi.uploadCalls)
    }

    @Test
    fun retainedPlayListsStartAtTheFirstPageForEachSelectedAccount() = runBlocking {
        val model = PlayAccountViewModel()
        val wishlist = WishListViewModel()
        val history = HistoryListViewModel()
        viewModelStore.put("play", model)
        viewModelStore.put("wishlist", wishlist)
        viewModelStore.put("history", history)
        tokenProvider.releaseFirst.countDown()
        model.handleEvent(PlayAccountEvent.Check)
        assertEquals(PlayAccess.Ready, model.awaitAccess())
        repeat(2) {
            loadPlayList(wishlist.pagingData)
            loadPlayList(history.pagingData)
        }
        assertTrue(preferences.saveAccountSignInRequired(Account(firstAccount, AuthTokenBlocking.ACCOUNT_TYPE), required = true))
        model.handleEvent(PlayAccountEvent.Check)
        assertEquals(PlayAccess.Required, model.viewState)
        model.selectPlayAccount(secondAccount)
        assertEquals(PlayAccess.Ready, model.awaitAccess())
        loadPlayList(wishlist.pagingData)
        loadPlayList(history.pagingData)
        assertEquals(
            listOf(
                Triple("wishlist", firstAccount, ""),
                Triple("history", firstAccount, ""),
                Triple("wishlist", secondAccount, ""),
                Triple("history", secondAccount, "")
            ),
            playListRequests
        )
    }

    private suspend fun loadPlayList(flow: Flow<PagingData<ListItem>>) = coroutineScope {
        val presenter = object : PagingDataPresenter<ListItem>() {
            override suspend fun presentPagingDataEvent(event: PagingDataEvent<ListItem>) = Unit
        }
        val collection = launch(Dispatchers.Main.immediate) { presenter.collectFrom(flow.first()) }
        try {
            withTimeout(5_000) {
                while (presenter.loadStateFlow.value?.refresh !is LoadState.NotLoading) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
        } finally {
            collection.cancelAndJoin()
        }
    }

    @Test
    fun retainedPlayListCanCheckAccessAfterMainReplacesItsSignIn() = runBlocking {
        val model = PlayAccountViewModel()
        viewModelStore.put("play", model)
        model.selectPlayAccount(firstAccount)
        awaitFirstToken()
        assertEquals(PlayAccess.Checking, model.viewState)

        selectAccount(secondAccount)
        awaitAccount(secondAccount)
        assertEquals(PlayAccess.Required, model.viewState)
        model.handleEvent(PlayAccountEvent.Check)
        assertEquals(PlayAccess.Ready, model.awaitAccess())
        assertEquals(listOf(firstAccount, secondAccount), tokenProvider.requestedAccounts)
    }

    @Test
    fun cancelledPlaySelectionDoesNotResetItsReplacement() = runBlocking {
        val model = PlayAccountViewModel()
        viewModelStore.put("play", model)
        model.selectPlayAccount(firstAccount)
        awaitFirstToken()
        val nextAccess = async(Dispatchers.Unconfined) { model.viewStates.first { it != PlayAccess.Checking } }

        model.selectPlayAccount(secondAccount)
        assertEquals(PlayAccess.Ready, model.awaitAccess())
        assertEquals(PlayAccess.Ready, nextAccess.await())
        assertEquals(secondAccount, preferences.account?.name)
    }

    @Test
    fun playSignInRequestsNotificationsAndSchedulesChecksOnGrant() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        preferences.account = null
        preferences.updatesFrequency = 3600
        notifications.areNotificationsEnabled = false
        val model = PlayAccountViewModel()
        viewModelStore.put("play", model)
        model.selectPlayAccount(secondAccount)
        assertEquals(PlayAccess.Ready, model.awaitAccess())
        assertEquals(PlayAccountAction.Initialized, withTimeout(5_000) { model.viewActions.first() })
        assertEquals(PlayAccountAction.RequestNotificationPermission, withTimeout(5_000) { model.viewActions.first() })
        val workManager = WorkManager.getInstance(context)
        assertTrue(workManager.getWorkInfosForUniqueWork(SyncScheduler.TAG).get().isEmpty())
        notifications.areNotificationsEnabled = true
        model.handleEvent(PlayAccountEvent.NotificationPermissionResult(true))
        awaitPeriodicSync(workManager)
    }

    @Test
    fun retryAfterSelectedAccountTokenFailureFinishesInitializationWithoutAnotherPicker() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        preferences.updatesFrequency = 3600
        tokenProvider.tokenUnavailable = true
        val model = PlayAccountViewModel()
        viewModelStore.put("play", model)
        model.selectPlayAccount(secondAccount)
        assertEquals(PlayAccess.Failed, model.awaitAccess())
        tokenProvider.tokenUnavailable = false
        model.handleEvent(PlayAccountEvent.Retry)
        assertEquals(PlayAccess.Ready, model.awaitAccess())
        assertEquals(listOf(secondAccount, secondAccount), tokenProvider.requestedAccounts)
        assertEquals(0, dfeApi.checkInCalls)
        assertEquals(1, dfeApi.uploadCalls)
        awaitPeriodicSync(WorkManager.getInstance(context))
    }

    private suspend fun awaitPeriodicSync(workManager: WorkManager) {
        withTimeout(5_000) {
            while (workManager.getWorkInfosForUniqueWork(SyncScheduler.TAG).get().isEmpty()) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
    }

    @Test
    fun temporaryPlayTokenFailureCanRetryWithoutChoosingAnAccount() = runBlocking {
        tokenProvider.releaseFirst.countDown()
        tokenProvider.tokenUnavailable = true
        val model = PlayAccountViewModel()
        viewModelStore.put("play", model)
        model.handleEvent(PlayAccountEvent.Check)
        assertEquals(PlayAccess.Failed, model.awaitAccess())
        tokenProvider.tokenUnavailable = false
        model.handleEvent(PlayAccountEvent.Retry)
        assertEquals(PlayAccess.Ready, model.awaitAccess())
        assertEquals(listOf(firstAccount, firstAccount), tokenProvider.requestedAccounts)
    }

    private fun PlayAccountViewModel.selectPlayAccount(name: String) {
        handleEvent(PlayAccountEvent.Selected(AccountSelectionResult.Success(Account(name, AuthTokenBlocking.ACCOUNT_TYPE))))
    }

    private suspend fun PlayAccountViewModel.awaitAccess() = withTimeout(10_000) {
        while (viewState == PlayAccess.Checking) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            delay(10)
        }
        viewState
    }

    @Test
    fun playSearchRequestsSignInAndResumesTheQuery() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        preferences.account = null
        preferences.updatesFrequency = 3600
        notifications.areNotificationsEnabled = false
        tokenProvider.releaseFirst.countDown()
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        assertEquals(SearchStatus.Add, search.viewState.searchStatus)
        val action = async { search.viewActions.first() }

        search.handleEvent(SearchViewEvent.SearchPlayStore("example app"))
        withTimeout(5_000) {
            while (!action.isCompleted) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        assertTrue((action.await() as ScreenCommonAction.ShowDialog).data is AccountSelectionDialogData)
        selectSearchAccount(search, firstAccount)
        awaitSearchAccount(search, firstAccount, timeoutMillis = 10_000)
        withTimeout(5_000) {
            while (search.viewState.searchStatus !is SearchStatus.SearchList) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        assertEquals("example app", (search.viewState.searchStatus as SearchStatus.SearchList).query)
        assertEquals(ScreenCommonAction.ShowDialog(SearchNotificationPermission), withTimeout(5_000) { search.viewActions.first() })
        val workManager = WorkManager.getInstance(context)
        assertTrue(workManager.getWorkInfosForUniqueWork(SyncScheduler.TAG).get().isEmpty())
        notifications.areNotificationsEnabled = true
        search.handleEvent(SearchViewEvent.NotificationPermissionResult(true))
        awaitPeriodicSync(workManager)
    }

    @Test
    fun playSearchPromptsOnLostAccessAndSkipsTheInaccessibleAccountOnRetry() = runBlocking {
        tokenProvider.inaccessibleAccount = firstAccount
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        repeat(2) { attempt ->
            val action = async { search.viewActions.first() }
            search.handleEvent(SearchViewEvent.OnSearchEnter("example app"))
            withTimeout(5_000) {
                while (!action.isCompleted) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertEquals(AccountSelectionDialogData(preferences.account!!.toAndroidAccount()), (action.await() as ScreenCommonAction.ShowDialog).data)
            if (attempt == 0) search.handleEvent(SearchViewEvent.SetAccount(AccountSelectionResult.Canceled))
            search.handleEvent(SearchViewEvent.OnResume)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(listOf(firstAccount), tokenProvider.requestedAccounts)
        selectSearchAccount(search, secondAccount)
        awaitSearchAccount(search, secondAccount, timeoutMillis = 10_000)
        assertEquals("example app", (search.viewState.searchStatus as SearchStatus.SearchList).query)
        assertEquals(listOf(firstAccount, secondAccount), tokenProvider.requestedAccounts)
    }

    @Test
    fun explicitPlayAcceptsAnAmbiguousNameButNeverAnImportOrLink() = runBlocking {
        preferences.account = null
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        search.handleEvent(SearchViewEvent.OnSearchEnter("AC/DC"))
        search.awaitSearch()
        assertTrue(search.viewState.searchStatus is SearchStatus.RepositoryResult)
        search.handleEvent(SearchViewEvent.SearchPlayStore("AC/DC"))
        assertEquals(SearchInput.PlayStore.Keywords("AC/DC"), search.viewState.input)
        for (input in listOf(
            "https://github.com/AC/DC", "AC/DC/releases.atom", "AC/DC\nOwner/Repo",
            "obtainium://add/AC/DC", """{"url":"https://github.com/AC/DC","settings":"private"}"""
        )) {
            assertTrue(SearchInput.explicitPlay(input) is SearchInput.Repositories)
        }
    }

    @Test
    fun openDetailsRebuildsRestoredNotesAndRewatchStartsAtTheCurrentRelease() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        preferences.account = null
        preferences.updatesFrequency = 3600
        val repo = requireNotNull(ReleaseRepository.parse("Slow/Feed"))
        val baseline = ReleaseWatchList(database) { listOf(FeedRelease("v1", Instant.EPOCH, "Original")) }
        baseline.add(repo)
        val app = database.apps().releaseFeedApps().single().copy(iconUrl = "")
        database.apps().update(app)
        database.changelog().deleteForApp(app.appId)
        val details = DetailsViewModel(app, isSystemInDarkTheme = false)
        viewModelStore.put("details", details)
        suspend fun awaitState(condition: () -> Boolean) = withTimeout(5_000) {
            while (!condition()) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        details.handleEvent(DetailsEvent.LoadChangelog)
        awaitState { details.viewState.changelogState == ChangelogLoadState.Complete }
        assertTrue(details.viewState.changelogs.isEmpty())
        baseline.refresh(listOf(app), lastUpdatesViewed = true) { assertTrue(it.updates.isEmpty()) }
        awaitState { details.viewState.changelogs.singleOrNull()?.details == "Original" }
        details.handleEvent(DetailsEvent.WatchAppToggle)
        awaitState { !details.viewState.isWatched }
        details.handleEvent(DetailsEvent.WatchAppToggle)
        awaitState { feedStarted.isCompleted }
        assertEquals(1, WorkManager.getInstance(context).getWorkInfosForUniqueWork(SyncScheduler.TAG).get().size)
        pendingFeed.complete(listOf(FeedRelease("v2", Instant.ofEpochSecond(10), "While unwatched")))
        awaitState { details.viewState.isWatched && details.viewState.changelogs.singleOrNull()?.versionName == "v2" }
        val watched = database.apps().releaseFeedApps().single()
        assertEquals(app.rowId, watched.rowId)
        assertEquals("v2", watched.versionName)
        assertEquals(App.STATUS_NORMAL, watched.status)
    }

    @Test
    fun repositorySubmissionsShowAnInlineResultWithoutWatchingOrSigningIn() = runBlocking {
        preferences.account = null
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        for (input in listOf(
            "Owner/Repo",
            "https://github.com/Owner/Repo",
            "https://github.com/Owner/Repo.git",
            "https://github.com/Owner/Repo/releases/latest",
            "https://github.com/Owner/Repo/releases/tag/v1#notes",
            "https://github.com/Owner/Repo/releases.atom?source=share"
        )) {
            search.handleEvent(SearchViewEvent.OnSearchEnter(input))
            search.awaitSearch()
            val result = search.viewState.searchStatus as SearchStatus.RepositoryResult
            assertEquals("Owner/Repo", result.app.title)
            assertEquals("v1-beta", result.app.versionName)
            assertEquals(SearchInput.Repositories("Owner/Repo"), search.viewState.input)
        }
        assertTrue(database.apps().releaseFeedApps().isEmpty())
        assertTrue(tokenProvider.requestedAccounts.isEmpty())
    }

    @Test
    fun searchingWatchedRepositoryShowsLiveTagWithoutConsumingTheUpdate() = runBlocking {
        val repo = requireNotNull(ReleaseRepository.parse("Owner/Repo"))
        val baseline = ReleaseWatchList(database) { listOf(FeedRelease("old", Instant.EPOCH, "")) }
        assertTrue(baseline.add(repo))
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        search.handleEvent(SearchViewEvent.OnSearchEnter(repo.name))
        search.awaitSearch()
        val result = search.viewState.searchStatus as SearchStatus.RepositoryResult
        assertTrue(result.isWatched)
        assertEquals("v1-beta", result.app.versionName)
        assertEquals("old", database.apps().loadApp(repo.id)?.versionName)
    }

    @Test
    fun failedRepositorySearchCanBeReplacedWithoutShowingAnOlderResult() = runBlocking {
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        search.handleEvent(SearchViewEvent.OnSearchEnter("Missing/Repo"))
        search.awaitSearch()
        assertEquals(SearchStatus.RepositoryError("Missing/Repo"), search.viewState.searchStatus)
        search.handleEvent(SearchViewEvent.OnSearchEnter("Slow/Feed"))
        withTimeout(5_000) {
            while (search.viewState.searchQuery != "Slow/Feed") {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        search.handleEvent(SearchViewEvent.SearchQueryChange("New input"))
        pendingFeed.complete(emptyList())
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SearchStatus.Add, search.viewState.searchStatus)
        assertEquals("New input", search.viewState.searchQuery)
    }

    private suspend fun SearchViewModel.awaitSearch() {
        withTimeout(5_000) {
            while (viewState.searchStatus == SearchStatus.Loading) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
    }

    @Test
    fun dismissingAnImportDuringTheSecondBatchLeavesPeriodicChecksScheduled() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        preferences.account = null
        preferences.updatesFrequency = 3600
        val preview = parseRepositories("Owner/A\nOwner/B\nOwner/C\nOwner/D\nSlow/Feed").importPreview(context, database, fileName = null)
        val dialog = RepositoryDialogViewModel(preview)
        val store = ViewModelStore()
        store.put("import", dialog)
        try {
            dialog.handleEvent(RepositoryDialogEvent.SelectAll(true))
            dialog.handleEvent(RepositoryDialogEvent.Add)
            withTimeout(5_000) {
                while (database.apps().releaseFeedApps().size < 4) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
        } finally {
            store.clear()
        }
        assertEquals(4, database.apps().releaseFeedApps().size)
        assertEquals(1, WorkManager.getInstance(context).getWorkInfosForUniqueWork(SyncScheduler.TAG).get().size)
    }

    @Test
    fun importSelectionDropsRepositoriesWatchedElsewhereAndForgetsTagsOnExit() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val import = parseRepositories("Owner/A\nOwner/B")
        val dialog = RepositoryDialogViewModel(import.importPreview(context, database, fileName = null))
        val store = ViewModelStore()
        store.put("import", dialog)
        val tagId = database.tags().insert("Imported", 0).toInt()
        suspend fun awaitReview(predicate: (RepositoryDialogState.Review) -> Boolean): RepositoryDialogState.Review = withTimeout(5_000) {
            var review = dialog.viewState as RepositoryDialogState.Review
            while (!predicate(review)) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
                review = dialog.viewState as RepositoryDialogState.Review
            }
            review
        }
        try {
            dialog.handleEvent(RepositoryDialogEvent.SelectAll(true))
            awaitReview { review -> review.tags.any { it.id == tagId } }
            dialog.handleEvent(RepositoryDialogEvent.ToggleTag(tagId))
            assertEquals(setOf(tagId), (dialog.viewState as RepositoryDialogState.Review).selectedTags)

            val watched = import.repositories.first()
            assertTrue(ReleaseWatchList(database) { emptyList() }.add(watched))
            val review = awaitReview { watched.id in it.watched }
            assertEquals(setOf(import.repositories.last().id), review.selected)

            dialog.handleEvent(RepositoryDialogEvent.SelectionMode(false))
            val exited = dialog.viewState as RepositoryDialogState.Review
            assertTrue(exited.selected.isEmpty())
            assertTrue(exited.selectedTags.isEmpty())
        } finally {
            store.clear()
        }
    }

    @Test
    fun importAddsObtainiumCategoriesAsMatchingOrNewTagsOnlyWhenEnabled() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val import = parseRepositories(
            """{"apps":[{"url":"https://github.com/owner/a","categories":["media","Dev"]},{"url":"https://github.com/owner/b","categories":["Dev"]},
               {"url":"https://github.com/missing/repo","categories":["Lost"]}],
               "settings":{"categories":"{\"Dev\":4294940672}"}}"""
        )
        val media = database.tags().insert("Media", 1).toInt()
        val dialog = RepositoryDialogViewModel(import.importPreview(context, database, fileName = null))
        val store = ViewModelStore()
        store.put("import", dialog)
        suspend fun awaitReview(predicate: (RepositoryDialogState.Review) -> Boolean): RepositoryDialogState.Review = withTimeout(5_000) {
            var review = dialog.viewState as RepositoryDialogState.Review
            while (!predicate(review)) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
                review = dialog.viewState as RepositoryDialogState.Review
            }
            review
        }
        try {
            assertEquals(setOf("media", "dev", "lost"), (dialog.viewState as RepositoryDialogState.Review).selectedCategories)
            dialog.handleEvent(RepositoryDialogEvent.Toggle("github:missing/repo"))
            assertEquals(1, (dialog.viewState as RepositoryDialogState.Review).appliedCategoryCount)
            dialog.handleEvent(RepositoryDialogEvent.Add)
            awaitReview { !it.busy && it.message.isNotEmpty() }
            assertTrue(database.tags().load().none { it.name == "Lost" })
            dialog.handleEvent(RepositoryDialogEvent.Toggle("github:missing/repo"))

            dialog.handleEvent(RepositoryDialogEvent.Toggle("github:owner/a"))
            dialog.handleEvent(RepositoryDialogEvent.ToggleCategory("Media"))
            dialog.handleEvent(RepositoryDialogEvent.ToggleCategory("Dev"))
            assertEquals(0, (dialog.viewState as RepositoryDialogState.Review).appliedCategoryCount)
            dialog.handleEvent(RepositoryDialogEvent.Add)
            awaitReview { !it.busy && "github:owner/a" in it.watched }
            assertTrue(database.appTags().load().isEmpty())
            assertEquals(setOf("media", "dev", "lost"), (dialog.viewState as RepositoryDialogState.Review).selectedCategories)

            dialog.handleEvent(RepositoryDialogEvent.Toggle("github:owner/b"))
            dialog.handleEvent(RepositoryDialogEvent.Add)
            awaitReview { !it.busy && "github:owner/b" in it.watched }
            val dev = database.tags().load().single { it.name == "Dev" }
            assertEquals(0xFFFF9800.toInt(), dev.color)
            assertEquals(listOf("Dev", "Media"), database.tags().load().map { it.name })
            assertEquals(listOf("github:owner/b" to dev.id), database.appTags().load().map { it.appId to it.tagId })
            assertTrue(database.appTags().load().none { it.tagId == media })
        } finally {
            store.clear()
        }
    }

    @Test
    fun savedPlayAccountResumesSubmittedSearchAfterInteractiveSignIn() = runBlocking {
        tokenProvider.requireInteraction = true
        tokenProvider.releaseFirst.countDown()
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        val action = async { search.viewActions.first() }
        search.handleEvent(SearchViewEvent.OnSearchEnter("example app"))
        withTimeout(5_000) {
            while (!action.isCompleted) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        assertTrue(action.await() is ScreenCommonAction.StartActivity)
        tokenProvider.requireInteraction = false
        search.handleEvent(SearchViewEvent.OnResume)
        awaitSearchAccount(search, firstAccount, timeoutMillis = 5_000)
        assertEquals("example app", (search.viewState.searchStatus as SearchStatus.SearchList).query)
        assertEquals(listOf(firstAccount, firstAccount), tokenProvider.requestedAccounts)
    }

    @Test
    fun cancelledSearchCannotRestoreItsQueryWhenTheTokenProviderReportsLostAccess() = runBlocking {
        tokenProvider.inaccessibleAccount = firstAccount
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        val action = async(Dispatchers.Unconfined) { search.viewActions.first() }
        try {
            val mainLooper = Shadows.shadowOf(Looper.getMainLooper())
            mainLooper.idle()
            search.handleEvent(SearchViewEvent.OnSearchEnter("old query"))
            // Leave the token failure queued on the main thread while another caller records the loss.
            withTimeout(5_000) {
                while (tokenProvider.requestedAccounts.isEmpty() || mainLooper.isIdle) delay(1)
            }
            assertTrue(preferences.saveAccountSignInRequired(preferences.account!!.toAndroidAccount(), true))
            search.handleEvent(SearchViewEvent.SearchQueryChange("new query"))
            mainLooper.idle()

            selectSearchAccount(search, secondAccount)
            awaitSearchAccount(search, secondAccount, timeoutMillis = 10_000)
            assertTrue("Cancelled search must not open the chooser", !action.isCompleted)
            assertEquals(SearchInput.Edit("new query"), search.viewState.input)
        } finally {
            action.cancel()
        }
    }

    @Test
    fun openingRepositoryImportCancelsThePendingPlaySearch() = runBlocking {
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        search.handleEvent(SearchViewEvent.OnSearchEnter("example app"))
        awaitFirstToken()

        search.handleEvent(SearchViewEvent.OpenRepositories)
        assertTrue(tokenProvider.firstInterrupted.await(2, TimeUnit.SECONDS))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(RepositoryDialogState.Entry("", ""), (search.viewState.searchStatus as SearchStatus.RepositoryDialog).state)
        search.handleEvent(SearchViewEvent.DismissRepositories)
        assertEquals("example app", search.viewState.searchQuery)
    }

    @Test
    fun submittingRepositoriesCancelsAccountInitializationAndIgnoresLatePickerResults() = runBlocking {
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        selectSearchAccount(search, firstAccount)
        awaitFirstToken()

        search.handleEvent(SearchViewEvent.OnSearchEnter("Owner/Repo"))
        assertTrue(tokenProvider.firstInterrupted.await(2, TimeUnit.SECONDS))
        selectSearchAccount(search, secondAccount)
        search.handleEvent(SearchViewEvent.OnResume)
        search.awaitSearch()
        assertTrue(search.viewState.searchStatus is SearchStatus.RepositoryResult)
        assertEquals(firstAccount, preferences.account?.name)
        assertEquals(listOf(firstAccount), tokenProvider.requestedAccounts)
    }

    @Test
    fun editingDuringPlaySignInDoesNotSubmitTheNewInput() = runBlocking {
        preferences.account = null
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        search.handleEvent(SearchViewEvent.OnSearchEnter("example app"))
        selectSearchAccount(search, firstAccount)
        awaitFirstToken()
        search.handleEvent(SearchViewEvent.SearchQueryChange("Other/Repo"))
        tokenProvider.releaseFirst.countDown()
        awaitSearchAccount(search, firstAccount, timeoutMillis = 10_000)
        assertEquals(SearchStatus.Add, search.viewState.searchStatus)
        assertEquals("Other/Repo", search.viewState.searchQuery)
    }

    @Test
    fun invalidObtainiumInputOpensValidationWithoutSendingConfigurationToPlay() = runBlocking {
        preferences.account = null
        val search = SearchViewModel(SearchViewState())
        viewModelStore.put("search", search)
        search.handleEvent(SearchViewEvent.OnSearchEnter("""{"apps":[{"url":"unsupported"}]}"""))
        withTimeout(5_000) {
            while (search.viewState.searchStatus !is SearchStatus.RepositoryDialog) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dialog = search.viewState.searchStatus as SearchStatus.RepositoryDialog
        assertEquals(RepositoryDialogState.Entry("", context.getString(R.string.release_invalid)), dialog.state)
        assertEquals("", search.viewState.searchQuery)
        assertTrue(tokenProvider.requestedAccounts.isEmpty())

        search.handleEvent(SearchViewEvent.OnSearchEnter("""{"apps":[{"url":"unsupported"}]}"""))
        withTimeout(5_000) {
            while ((search.viewState.searchStatus as? SearchStatus.RepositoryDialog)?.generation in setOf(null, dialog.generation)) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        assertEquals(dialog.state, (search.viewState.searchStatus as SearchStatus.RepositoryDialog).state)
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
    fun firstLossAfterExplicitSignInRequestsAccountSelection() = runBlocking {
        preferences.account = null
        preferences.versionCode = 0
        tokenProvider.releaseFirst.countDown()
        val reopened = MainViewModel()
        viewModelStore.put("reopened", reopened)
        reopened.handleEvent(MainViewEvent.ChooseAccount)
        assertNotNull("Signing in from a signed-out launch opens the chooser", awaitAccountSelectionRequest(reopened))

        reopened.handleEvent(
            MainViewEvent.SetAccount(AccountSelectionResult.Success(Account(firstAccount, AuthTokenBlocking.ACCOUNT_TYPE)))
        )
        awaitUpgradeCheck()
        assertTrue(preferences.saveAccountSignInRequired(preferences.account!!.toAndroidAccount(), true))
        reopened.handleEvent(MainViewEvent.OnResume)

        assertEquals("The sign-in chooser must not consume a later loss", firstAccount, awaitAccountSelectionRequest(reopened)?.currentAccount?.name)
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

        // Release feeds refresh without Play; the sync skips the Play check itself.
        assertTrue(ReleaseWatchList(database) { emptyList() }.add(requireNotNull(ReleaseRepository.parse("Owner/Project"))))
        viewModel.handleEvent(MainViewEvent.Refresh)
        assertEquals(MainViewAction.Refresh, awaitAction(viewModel, MainViewAction.Refresh::class))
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
        val firstInterrupted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val requestedAccounts = CopyOnWriteArrayList<String>()
        var requireInteraction = false
        var tokenUnavailable = false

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
                try {
                    check(releaseFirst.await(5, TimeUnit.SECONDS))
                } catch (e: InterruptedException) {
                    firstInterrupted.countDown()
                    throw e
                }
            }
            if (requireInteraction) throw AuthTokenStartIntent(Intent())
            if (tokenUnavailable) return ""
            return "token-${account.name}"
        }

        override fun invalidateAuthToken(token: String) = Unit

        override fun isAccessible(account: Account): Boolean = account.name != inaccessibleAccount
    }
}