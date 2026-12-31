package com.anod.appwatcher.search

import android.accounts.Account
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.material3.SnackbarDuration
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.map
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.AccountSelectionResult
import com.anod.appwatcher.accounts.AccountSessionBusyException
import com.anod.appwatcher.accounts.AuthAccountInitializer
import com.anod.appwatcher.accounts.AuthTokenBlocking
import com.anod.appwatcher.accounts.AuthTokenStartIntent
import com.anod.appwatcher.accounts.CheckTokenError
import com.anod.appwatcher.accounts.CheckTokenResult
import com.anod.appwatcher.accounts.DeviceRegistrationException
import com.anod.appwatcher.accounts.needsPlayAccount
import com.anod.appwatcher.accounts.showAccountSelectionAction
import com.anod.appwatcher.accounts.toAndroidAccount
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.toApp
import com.anod.appwatcher.database.observePackages
import com.anod.appwatcher.navigation.SceneNavKey
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.releases.ReleaseRepository
import com.anod.appwatcher.releases.ReleaseWatchList
import com.anod.appwatcher.releases.isRepositoryInput
import com.anod.appwatcher.releases.parseRepositories
import com.anod.appwatcher.sync.SyncScheduler
import com.anod.appwatcher.utils.BaseFlowViewModel
import com.anod.appwatcher.utils.date.UploadDateParserCache
import com.anod.appwatcher.utils.networkConnection
import com.anod.appwatcher.utils.showSnackbarAction
import finsky.api.DfeApi
import finsky.api.toDocument
import info.anodsplace.framework.content.InstalledApps
import info.anodsplace.framework.content.ScreenCommonAction
import info.anodsplace.framework.content.ShowDialogData
import info.anodsplace.framework.content.showToastAction
import info.anodsplace.framework.content.startActivityAction
import info.anodsplace.playstore.AppDetailsFilter
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

sealed interface SearchStatus {
    data object Loading : SearchStatus
    data class DetailsAvailable(val listItem: ListItem) : SearchStatus
    data class RepositoryResult(val app: App, val isWatched: Boolean) : SearchStatus
    data class RepositoryError(val query: String) : SearchStatus
    data class RepositoryDialog(val state: RepositoryDialogState, val generation: Int) : SearchStatus
    data object Add : SearchStatus
    data class NoNetwork(val query: String) : SearchStatus
    data class Error(val query: String) : SearchStatus
    data class SearchList(val query: String, val generation: Int) : SearchStatus
}

internal data object SearchNotificationPermission : ShowDialogData

sealed interface SearchViewEvent {
    data object OpenRepositories : SearchViewEvent
    data object DismissRepositories : SearchViewEvent
    data object OnResume : SearchViewEvent
    data object OnBackPressed : SearchViewEvent
    class SearchQueryChange(val query: String) : SearchViewEvent
    class OnSearchEnter(val query: String) : SearchViewEvent
    class SearchPlayStore(val query: String) : SearchViewEvent
    class SearchRepositories(val query: String) : SearchViewEvent
    class SetAccount(val result: AccountSelectionResult) : SearchViewEvent
    class NotificationPermissionResult(val enabled: Boolean) : SearchViewEvent
    class SelectApp(val app: App) : SearchViewEvent
}

@Immutable
data class SearchViewState(
    val input: SearchInput = SearchInput.Edit(""),
    val authenticated: Boolean = false,
    val searchStatus: SearchStatus = SearchStatus.Add
) {
    val acceptsPlayAccount: Boolean
        get() = when (input) {
            is SearchInput.Edit, is SearchInput.PlayStore -> searchStatus !is SearchStatus.RepositoryDialog
            is SearchInput.Repositories, is SearchInput.ObtainiumExport, SearchInput.UnreadableExport -> false
        }

    val searchQuery: String
        get() = when (input) {
            is SearchInput.Edit -> input.text
            is SearchInput.PlayStore -> input.query
            is SearchInput.Repositories -> input.text
            is SearchInput.ObtainiumExport, SearchInput.UnreadableExport -> ""
        }
}

class SearchViewModel(initialState: SearchViewState) : BaseFlowViewModel<SearchViewState, SearchViewEvent, ScreenCommonAction>(), KoinComponent {

    class Factory(private val initialState: SearchViewState) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T = SearchViewModel(initialState) as T
    }

    private val context: Context by inject()
    private val database: AppsDatabase by inject()
    private val releaseWatchList: ReleaseWatchList by inject()
    private val authToken: AuthTokenBlocking by inject()
    private val uploadDateParserCache: UploadDateParserCache by inject()
    private val packageManager: PackageManager by inject()
    private val installedApps by lazy { InstalledApps.MemoryCache(InstalledApps.PackageManager(packageManager)) }
    private val accountInitializer: AuthAccountInitializer by inject()
    val prefs: Preferences by inject()

    private val dfeApi: DfeApi by inject()

    private var searchJob: Job? = null
    private var accountInitializationJob: Job? = null
    private var pendingAccountInitialization: Account? = null
    private var pendingPlayQuery: SearchInput.PlayStore? = null
    private var repositoryDialogGeneration = 0
    internal val repositoryImportOwner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    override fun onCleared() {
        repositoryImportOwner.viewModelStore.clear()
        searchJob?.cancel()
        accountInitializationJob?.cancel()
    }

    init {
        viewState = initialState
        onSearchRequest(initialState.input)
    }

    override fun handleEvent(event: SearchViewEvent) {
        when (event) {
            SearchViewEvent.OpenRepositories -> {
                val text = viewState.searchQuery.trim()
                if (isRepositoryInput(text)) {
                    onSearchRequest(SearchInput.Repositories(text))
                } else {
                    beginSearch(viewState.input, SearchStatus.RepositoryDialog(RepositoryDialogState.Entry("", ""), ++repositoryDialogGeneration))
                }
            }
            is SearchViewEvent.SearchRepositories -> onSearchRequest(SearchInput.Repositories(event.query))
            SearchViewEvent.DismissRepositories -> {
                repositoryImportOwner.viewModelStore.clear()
                onSearchRequest(SearchInput.Edit(viewState.searchQuery))
            }
            SearchViewEvent.OnResume -> if (viewState.acceptsPlayAccount) resumeAccountInitialization()
            is SearchViewEvent.SearchQueryChange -> onSearchRequest(SearchInput.Edit(event.query))
            is SearchViewEvent.OnSearchEnter -> onSearchRequest(SearchInput.parse(event.query))
            is SearchViewEvent.SearchPlayStore -> onSearchRequest(SearchInput.explicitPlay(event.query))
            is SearchViewEvent.NotificationPermissionResult -> viewModelScope.launch {
                SyncScheduler(context).onNotificationResult(prefs, event.enabled) {
                    emitAction(showToastAction(resId = R.string.notifications_not_enabled))
                }
            }
            is SearchViewEvent.SetAccount -> {
                if (!viewState.acceptsPlayAccount) return
                if (event.result is AccountSelectionResult.Error) {
                    pendingPlayQuery = null
                    onAccountSelectError(event.result.errorMessage)
                } else if (event.result is AccountSelectionResult.Success) {
                    onAccountSelected(
                        account = event.result.account,
                        userInitiated = true,
                        resumingInteractiveAuth = false
                    )
                } else {
                    pendingPlayQuery = null
                }
            }

            SearchViewEvent.OnBackPressed -> emitAction(ScreenCommonAction.NavigateBack)
            is SearchViewEvent.SelectApp -> emitAction(ScreenCommonAction.NavigateTo(SceneNavKey.AppDetails(event.app)))
        }
    }

    private fun onAccountSelectError(errorMessage: String) {
        if (networkConnection.isNetworkAvailable) {
            if (errorMessage.isNotBlank()) {
                emitAction(showToastAction(text = errorMessage, length = Toast.LENGTH_LONG))
                emitAction(ScreenCommonAction.NavigateBack)
            } else {
                emitAction(showToastAction(text = context.getString(R.string.failed_gain_access), length = Toast.LENGTH_LONG))
                emitAction(ScreenCommonAction.NavigateBack)
            }
        } else {
            emitAction(showToastAction(text = context.getString(R.string.check_connection), length = Toast.LENGTH_LONG))
            emitAction(ScreenCommonAction.NavigateBack)
        }
    }

    private fun beginSearch(input: SearchInput, status: SearchStatus) {
        repositoryImportOwner.viewModelStore.clear()
        searchJob?.cancel()
        pendingPlayQuery = null
        viewState = viewState.copy(input = input, searchStatus = status)
        if (!viewState.acceptsPlayAccount) {
            accountInitializationJob?.cancel()
            pendingAccountInitialization = null
        }
    }

    private fun onSearchRequest(input: SearchInput) {
        beginSearch(input, SearchStatus.Add)
        when (input) {
            is SearchInput.Edit -> Unit
            is SearchInput.PlayStore -> searchPlayStore(input)
            is SearchInput.Repositories -> searchRepositories(input.text)
            is SearchInput.ObtainiumExport -> showRepositoryDialog(RepositoryDialogState.Reading(input.uri))
            SearchInput.UnreadableExport -> showRepositoryDialog(RepositoryDialogState.Entry("", context.getString(R.string.failed_to_read_file)))
        }
    }

    private fun showRepositoryDialog(state: RepositoryDialogState) {
        viewState = viewState.copy(searchStatus = SearchStatus.RepositoryDialog(state, ++repositoryDialogGeneration))
    }

    private fun searchRepositories(input: String) {
        viewState = viewState.copy(input = SearchInput.Repositories(""), searchStatus = SearchStatus.Loading)
        searchJob = viewModelScope.launch {
            val result = withContext(Dispatchers.Default) { parseRepositories(input) }
            if (result.repositories.size != 1 || result.skipped.isNotEmpty() || ReleaseRepository.parse(input) == null) {
                showRepositoryDialog(result.importPreview(context, database, fileName = null))
                return@launch
            }
            val repository = result.repositories.single()
            viewState = viewState.copy(input = SearchInput.Repositories(repository.reference))
            val preview = try {
                releaseWatchList.search(repository)
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                viewState = viewState.copy(searchStatus = SearchStatus.RepositoryError(repository.reference))
                return@launch
            }
            database.apps().observeApp(repository.id).distinctUntilChanged().collect { saved ->
                val watched = saved != null && saved.status != App.STATUS_DELETED
                viewState = viewState.copy(searchStatus = SearchStatus.RepositoryResult(preview, watched))
            }
        }
    }

    private fun requestPlayAccount(input: SearchInput.PlayStore) {
        pendingPlayQuery = input
        emitAction(showAccountSelectionAction(prefs.account?.toAndroidAccount()))
    }

    private fun searchPlayStore(input: SearchInput.PlayStore) {
        if (prefs.needsPlayAccount) {
            requestPlayAccount(input)
            return
        }
        searchJob = viewModelScope.launch {
            search(input).collect { searchStatus ->
                viewState = viewState.copy(searchStatus = searchStatus)
                if (searchStatus is SearchStatus.NoNetwork) {
                    emitAction(
                        showSnackbarAction(
                            message = context.getString(R.string.check_connection),
                            duration = SnackbarDuration.Short,
                            exitScreen = false
                        )
                    )
                } else if (searchStatus is SearchStatus.Error) {
                    emitAction(
                        showSnackbarAction(
                            message = context.getString(R.string.error_fetching_info),
                            duration = SnackbarDuration.Short,
                            exitScreen = false
                        )
                    )
                }
            }
        }
    }

    private fun search(input: SearchInput.PlayStore): Flow<SearchStatus> = flow {
        val query = input.query
        val account = prefs.account?.toAndroidAccount()
        val checkTokenResult = authToken.checkToken(account)
        currentCoroutineContext().ensureActive()
        if (checkTokenResult is CheckTokenResult.Error) {
            if (checkTokenResult.error == CheckTokenError.NoAccount) {
                requestPlayAccount(input)
            } else if (checkTokenResult.error is CheckTokenError.RequiresInteraction) {
                pendingPlayQuery = input
                emitAction(startActivityAction(checkTokenResult.error.intent))
            } else if (!networkConnection.isNetworkAvailable) {
                emit(SearchStatus.NoNetwork(query = query))
            } else {
                emit(SearchStatus.Error(query = query))
            }
            return@flow
        } else {
            emit(SearchStatus.Loading)
        }
        if (input is SearchInput.PlayStore.Package) {
            try {
                val detailsUrl = App.createDetailsUrl(query)
                val document = dfeApi.details(detailsUrl).toDocument()
                if (document != null) {
                    emit(
                        SearchStatus.DetailsAvailable(
                            listItem = ListItem(
                                document = document,
                                installedInfo = installedApps.packageInfo(document.docId),
                                app = document.toApp(uploadDateParserCache)
                            )
                        )
                    )
                } else {
                    emit(SearchStatus.SearchList(query = query, generation = resetPager()))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!networkConnection.isNetworkAvailable) {
                    emit(SearchStatus.NoNetwork(query = query))
                } else {
                    emit(SearchStatus.SearchList(query = query, generation = resetPager()))
                }
            }
        } else {
            emit(SearchStatus.SearchList(query = query, generation = resetPager()))
        }
    }

    private var cachedPagingData: Flow<PagingData<ListItem>>? = null
    private var pagerGeneration = 0
    fun pagingData(query: String): Flow<PagingData<ListItem>> =
        cachedPagingData ?: createPager(query).also { cachedPagingData = it }

    private fun resetPager(): Int {
        // Trigger new pager creation
        cachedPagingData = null
        pagerGeneration++
        return pagerGeneration
    }

    private fun createPager(query: String) = Pager(
        PagingConfig(
            pageSize = 10,
            enablePlaceholders = false,
            initialLoadSize = 10,
            prefetchDistance = 10 * 2
        )
    ) {
        SearchEndpointPagingSource(
            dfeApi = dfeApi,
            searchQuery = query,
            installedApps = installedApps,
            uploadDateParserCache = uploadDateParserCache,
        )
    }
        .flow
        .cachedIn(viewModelScope)
        .map { it.filter { li -> AppDetailsFilter.hasAppDetails(li.document) } }
        .combine(
            flow = database.apps().observePackages().distinctUntilChanged()
        ) { pageData, watchingPackages -> pageData.updateRowId(watchingPackages) }

    private fun resumeAccountInitialization() {
        if (accountInitializationJob?.isActive == true) {
            return
        }
        val resumePlaySearch = pendingPlayQuery != null && !prefs.needsPlayAccount
        val account = pendingAccountInitialization
            ?: if (resumePlaySearch || prefs.isDeviceRegistrationAuthorized) prefs.account?.toAndroidAccount() else null
        if (account != null) {
            onAccountSelected(
                account,
                userInitiated = false,
                resumingInteractiveAuth = true
            )
        }
    }

    private fun onAccountSelected(
        account: Account,
        userInitiated: Boolean,
        resumingInteractiveAuth: Boolean
    ) {
        if (userInitiated) {
            pendingAccountInitialization = null
            accountInitializationJob?.cancel()
        }
        accountInitializationJob = viewModelScope.launch {
            try {
                accountInitializer.initialize(account, userInitiated)
                currentCoroutineContext().ensureActive()
                pendingAccountInitialization = null
                viewState = viewState.copy(authenticated = true)
                pendingPlayQuery?.let { query ->
                    pendingPlayQuery = null
                    onSearchRequest(query)
                }
                SyncScheduler(context).afterPlaySignIn(prefs) {
                    emitAction(ScreenCommonAction.ShowDialog(SearchNotificationPermission))
                }
            } catch (e: AuthTokenStartIntent) {
                currentCoroutineContext().ensureActive()
                if (resumingInteractiveAuth) {
                    pendingAccountInitialization = null
                    accountInitializer.clearDeviceRegistrationAuthorization()
                    onAccountSelectError("")
                } else {
                    pendingAccountInitialization = account
                    emitAction(startActivityAction(intent = e.intent)) //  TODO: finish = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: DeviceRegistrationException) {
                currentCoroutineContext().ensureActive()
                pendingAccountInitialization = null
                emitAction(showToastAction(
                    text = context.getString(R.string.failed_gain_access),
                    length = Toast.LENGTH_LONG
                ))
                emitAction(showAccountSelectionAction(prefs.account?.toAndroidAccount()))
            } catch (_: AccountSessionBusyException) {
                currentCoroutineContext().ensureActive()
                emitAction(showToastAction(
                    text = context.getString(R.string.sync_in_progress_retry),
                    length = Toast.LENGTH_LONG
                ))
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                pendingAccountInitialization = null
                if (networkConnection.isNetworkAvailable) {
                    emitAction(showToastAction(text = context.getString(R.string.failed_gain_access), length = Toast.LENGTH_LONG))
                    emitAction(ScreenCommonAction.NavigateBack)
                } else {
                    emitAction(showToastAction(text = context.getString(R.string.check_connection), length = Toast.LENGTH_LONG))
                    emitAction(ScreenCommonAction.NavigateBack)
                }
            }
        }
    }
}

fun PagingData<ListItem>.updateRowId(watchingPackages: Map<String, Int>): PagingData<ListItem> = map { listItem ->
    val watchingPackageRowId = watchingPackages[listItem.app.packageName]
    if (watchingPackageRowId != null && listItem.app.rowId != watchingPackageRowId) {
        listItem.copy(app = listItem.app.copy(rowId = watchingPackageRowId))
    } else {
        listItem
    }
}