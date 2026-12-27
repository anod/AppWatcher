package com.anod.appwatcher.search

import android.accounts.Account
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.material3.SnackbarDuration
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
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
import com.anod.appwatcher.accounts.showAccountSelectionAction
import com.anod.appwatcher.accounts.toAndroidAccount
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.toApp
import com.anod.appwatcher.database.observePackages
import com.anod.appwatcher.github.isRepositoryInput
import com.anod.appwatcher.github.parseRepositories
import com.anod.appwatcher.navigation.SceneNavKey
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.utils.BaseFlowViewModel
import com.anod.appwatcher.utils.date.UploadDateParserCache
import com.anod.appwatcher.utils.networkConnection
import com.anod.appwatcher.utils.playStorePackage
import com.anod.appwatcher.utils.showSnackbarAction
import finsky.api.DfeApi
import finsky.api.toDocument
import info.anodsplace.framework.content.InstalledApps
import info.anodsplace.framework.content.ScreenCommonAction
import info.anodsplace.framework.content.showToastAction
import info.anodsplace.framework.content.startActivityAction
import info.anodsplace.playstore.AppDetailsFilter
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
    data object Add : SearchStatus
    data class NoNetwork(val query: String) : SearchStatus
    data class Error(val query: String) : SearchStatus
    data class SearchList(val query: String, val generation: Int) : SearchStatus
}

sealed interface SearchViewEvent {
    data object OpenGitHub : SearchViewEvent
    data object DismissGitHub : SearchViewEvent
    data object OnResume : SearchViewEvent
    data object OnBackPressed : SearchViewEvent
    class SearchQueryChange(val query: String) : SearchViewEvent
    class OnSearchEnter(val query: String) : SearchViewEvent
    class SetAccount(val result: AccountSelectionResult) : SearchViewEvent
    class SelectApp(val app: App) : SearchViewEvent
}

@Immutable
data class SearchViewState(
    val searchQuery: String = "",
    val isShareSource: Boolean = false,
    val hasFocus: Boolean = false,
    val initiateSearch: Boolean = false,
    val isPackageSearch: Boolean = false,
    val authenticated: Boolean = false,
    val gitHubDialog: GitHubDialogState? = null,
    val searchStatus: SearchStatus = SearchStatus.Add
)

class SearchViewModel(initialState: SearchViewState) : BaseFlowViewModel<SearchViewState, SearchViewEvent, ScreenCommonAction>(), KoinComponent {

    class Factory(private val initialState: SearchViewState) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T = SearchViewModel(initialState) as T
    }

    private val context: Context by inject()
    private val database: AppsDatabase by inject()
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
    private var pendingPlayQuery: String? = null

    override fun onCleared() {
        searchJob?.cancel()
        accountInitializationJob?.cancel()
    }

    init {
        viewState = initialState
        if (initialState.initiateSearch) {
            if (initialState.isShareSource && initialState.searchQuery.isBlank()) {
                viewState = viewState.copy(gitHubDialog = GitHubDialogState("", message = context.getString(R.string.github_invalid)))
            } else if (initialState.searchQuery.isNotBlank()) {
                onSearchRequest(initialState.searchQuery)
            }
        }
    }

    override fun handleEvent(event: SearchViewEvent) {
        when (event) {
            SearchViewEvent.OpenGitHub -> openGitHub(viewState.searchQuery.trim().takeIf(::isRepositoryInput))
            SearchViewEvent.DismissGitHub -> viewState = viewState.copy(gitHubDialog = null)
            SearchViewEvent.OnResume -> if (viewState.gitHubDialog == null) resumeAccountInitialization()
            is SearchViewEvent.SearchQueryChange -> {
                searchJob?.cancel()
                pendingPlayQuery = null
                viewState = viewState.copy(searchQuery = event.query, isPackageSearch = false, searchStatus = SearchStatus.Add)
            }
            is SearchViewEvent.OnSearchEnter -> onSearchRequest(event.query)
            is SearchViewEvent.SetAccount -> {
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

    private fun openGitHub(input: String?) {
        searchJob?.cancel()
        pendingPlayQuery = null
        if (input == null) {
            viewState = viewState.copy(gitHubDialog = GitHubDialogState(""))
            return
        }
        searchJob = viewModelScope.launch {
            val result = withContext(Dispatchers.Default) { parseRepositories(input) }
            val text = result.repositories.joinToString("\n") { it.name }
            val message = when {
                text.isEmpty() -> context.getString(R.string.github_invalid)
                result.skipped > 0 -> context.getString(R.string.github_import_preview, result.skipped)
                else -> null
            }
            viewState = viewState.copy(
                searchQuery = text,
                gitHubDialog = GitHubDialogState(text, message = message),
                isPackageSearch = false,
                searchStatus = SearchStatus.Add
            )
        }
    }

    private fun onSearchRequest(input: String) {
        val text = input.trim()
        if (text.isEmpty()) return
        if (isRepositoryInput(text)) {
            openGitHub(text)
            return
        }
        searchJob?.cancel()
        val packageId = playStorePackage(text)
        val query = packageId ?: text
        viewState = viewState.copy(searchQuery = query, isPackageSearch = packageId != null)
        if (prefs.account == null || prefs.isDeviceRegistrationRequired) {
            pendingPlayQuery = query
            viewState = viewState.copy(searchStatus = SearchStatus.Add)
            emitAction(showAccountSelectionAction(prefs.account?.toAndroidAccount()))
            return
        }
        searchJob = viewModelScope.launch {
            search(query).collect { searchStatus ->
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

    private fun search(query: String): Flow<SearchStatus> = flow {
        val account = prefs.account?.toAndroidAccount()
        if (account == null) {
            emit(SearchStatus.Error(query = query))
            return@flow
        }
        val checkTokenResult = authToken.checkToken(account)
        if (checkTokenResult is CheckTokenResult.Error) {
            if (checkTokenResult.error is CheckTokenError.RequiresInteraction) {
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
        if (viewState.isPackageSearch) {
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
        val account = pendingAccountInitialization
            ?: if (prefs.isDeviceRegistrationAuthorized) prefs.account?.toAndroidAccount() else null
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
                pendingAccountInitialization = null
                viewState = viewState.copy(authenticated = true)
                pendingPlayQuery?.let { query ->
                    pendingPlayQuery = null
                    onSearchRequest(query)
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