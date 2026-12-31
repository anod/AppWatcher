package com.anod.appwatcher.search

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.RssFeed
import androidx.compose.material.icons.filled.Shop2
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import androidx.paging.LoadState
import androidx.paging.PagingData
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import coil3.ImageLoader
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.AccountSelectionDialogData
import com.anod.appwatcher.accounts.AccountSelectionRequest
import com.anod.appwatcher.compose.AppTheme
import com.anod.appwatcher.compose.SearchTopBar
import com.anod.appwatcher.compose.SearchTopBarEvent
import com.anod.appwatcher.compose.SearchTopBarState
import com.anod.appwatcher.database.entities.toApp
import com.anod.appwatcher.navigation.SceneNavKey
import com.anod.appwatcher.navigation.asNavKey
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.utils.AppIconLoader
import com.anod.appwatcher.utils.POST_NOTIFICATIONS_PERMISSION
import com.anod.appwatcher.utils.PlainShowSnackbarData
import com.anod.appwatcher.utils.date.UploadDateParserCache
import com.anod.appwatcher.utils.isPostNotificationsPermissionRequired
import com.anod.appwatcher.utils.postNotificationsPermissionRequestInput
import com.anod.appwatcher.watchlist.AppItemSelection
import finsky.api.Document
import finsky.protos.AppDetails
import finsky.protos.DocDetails
import finsky.protos.DocV2
import info.anodsplace.framework.content.InstalledApps
import info.anodsplace.framework.content.ScreenCommonAction
import info.anodsplace.framework.content.ShowDialogData
import info.anodsplace.framework.content.onScreenCommonAction
import info.anodsplace.permissions.AppPermissions
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent

@Composable
fun SearchResultsScreenScene(
    initialState: SearchViewState,
    prefs: Preferences,
    navigateBack: () -> Unit = {},
    navigateTo: (NavKey) -> Unit = {}
) {
    val viewModel: SearchViewModel = viewModel(factory = SearchViewModel.Factory(initialState))
    val screenState by viewModel.viewStates.collectAsState(initial = viewModel.viewState)
    val accountSelectionRequest = rememberLauncherForActivityResult(AccountSelectionRequest()) {
        viewModel.handleEvent(SearchViewEvent.SetAccount(it))
    }
    val permission = rememberLauncherForActivityResult(AppPermissions.Request()) {
        viewModel.handleEvent(SearchViewEvent.NotificationPermissionResult(it[POST_NOTIFICATIONS_PERMISSION] == true))
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.handleEvent(SearchViewEvent.OnResume)
    }
    val theme by prefs.selectedThemeFlow.collectAsState()
    val appIconLoader = remember { KoinJavaComponent.getKoin().get<AppIconLoader>() }
    AppTheme(
        theme = theme,
        transparentSystemUi = true
    ) {
        val searchContent: @Composable () -> Unit = {
            SearchResultsScreen(
                screenState = screenState,
                pagingDataFlow = viewModel::pagingData,
                onEvent = viewModel::handleEvent,
                viewActions = viewModel.viewActions,
                onShowDialog = { dialog ->
                    when (dialog) {
                        is AccountSelectionDialogData -> accountSelectionRequest.launch(dialog.currentAccount)
                        SearchNotificationPermission -> if (isPostNotificationsPermissionRequired()) {
                            permission.launch(postNotificationsPermissionRequestInput())
                        } else {
                            viewModel.handleEvent(SearchViewEvent.NotificationPermissionResult(prefs.areNotificationsEnabled))
                        }
                    }
                },
                navigateBack = navigateBack,
                navigateTo = navigateTo
            )
        }
        val status = screenState.searchStatus
        if (status is SearchStatus.RepositoryDialog) {
            key(status) {
                RepositoryDialog(
                    initialState = status.state,
                    generation = status.generation,
                    viewModelStoreOwner = viewModel.repositoryImportOwner,
                    appIconLoader = appIconLoader,
                    onDismiss = { viewModel.handleEvent(SearchViewEvent.DismissRepositories) },
                    onSearch = { viewModel.handleEvent(SearchViewEvent.SearchRepositories(it)) },
                    onOpenRepository = { navigateTo(SceneNavKey.AppDetails(it)) },
                    searchContent = searchContent
                )
            }
        } else {
            searchContent()
        }
    }
}

@Composable
fun SearchResultsScreen(
    screenState: SearchViewState,
    pagingDataFlow: (String) -> Flow<PagingData<ListItem>>,
    onEvent: (SearchViewEvent) -> Unit,
    viewActions: Flow<ScreenCommonAction>,
    onShowDialog: (ShowDialogData) -> Unit,
    navigateBack: () -> Unit = {},
    navigateTo: (NavKey) -> Unit = {},
    appIconLoader: AppIconLoader = KoinJavaComponent.getKoin().get(),
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val submit = {
        focusManager.clearFocus()
        onEvent(SearchViewEvent.OnSearchEnter(screenState.searchQuery))
    }
    val playSearch: () -> Unit = {
        if (screenState.searchQuery.isBlank()) {
            focusRequester.requestFocus()
            keyboard?.show()
        } else {
            focusManager.clearFocus()
            onEvent(SearchViewEvent.SearchPlayStore(screenState.searchQuery))
        }
    }

    Scaffold(
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(WindowInsets.navigationBars.asPaddingValues())
            )
        },
        topBar = {
            SearchTopBar(
                state = SearchTopBarState(
                    title = stringResource(R.string.add_apps),
                    showSearch = true,
                    initialSearchFocus = screenState.input is SearchInput.Edit,
                    searchQuery = screenState.searchQuery
                ),
                searchFocusRequester = focusRequester,
                actions = {
                    if (screenState.searchQuery.isNotBlank()) {
                        IconButton(onClick = submit) {
                            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = stringResource(R.string.add_submit))
                        }
                    }
                },
                onEvent = { event ->
                    when (event) {
                        is SearchTopBarEvent.SearchChange -> onEvent(SearchViewEvent.SearchQueryChange(event.value))
                        SearchTopBarEvent.SearchSubmit, SearchTopBarEvent.SearchAction -> submit()
                        SearchTopBarEvent.NavigationAction -> onEvent(SearchViewEvent.OnBackPressed)
                    }
                }
            )
        },
        contentWindowInsets = WindowInsets.statusBars
    ) { paddingValues ->
        val searchStatus = screenState.searchStatus
        Box(
            modifier = Modifier
                .padding(paddingValues)
                .fillMaxSize(),
            contentAlignment = when (searchStatus) {
                is SearchStatus.DetailsAvailable, is SearchStatus.RepositoryResult, is SearchStatus.SearchList -> Alignment.TopStart
                else -> Alignment.Center
            }
        ) {
            when (searchStatus) {
                SearchStatus.Loading -> {
                    CircularProgressIndicator()
                }
                is SearchStatus.DetailsAvailable -> {
                    SearchSingleResult(searchStatus.listItem, onEvent = onEvent, appIconLoader = appIconLoader)
                }
                is SearchStatus.RepositoryResult -> MarketAppItem(
                    app = searchStatus.app,
                    onClick = { onEvent(SearchViewEvent.SelectApp(searchStatus.app)) },
                    isWatched = searchStatus.isWatched,
                    isInstalled = false,
                    appIconLoader = appIconLoader,
                    showReleaseInfo = true,
                    enabled = true,
                    onLongClick = null,
                    selection = AppItemSelection.None
                )
                is SearchStatus.RepositoryError -> Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(stringResource(R.string.release_add_failed), textAlign = TextAlign.Center)
                    Button(onClick = { onEvent(SearchViewEvent.SearchRepositories(searchStatus.query)) }) {
                        Text(stringResource(R.string.retry))
                    }
                }
                is SearchStatus.Error -> RetryButton(onRetryClick = playSearch)
                is SearchStatus.NoNetwork -> RetryButton(onRetryClick = playSearch)
                SearchStatus.Add, is SearchStatus.RepositoryDialog -> AddSources(screenState.searchQuery, playSearch, onEvent, noResults = false)
                is SearchStatus.SearchList -> {
                    val pagingData = remember(searchStatus.query, searchStatus.generation) { pagingDataFlow(searchStatus.query) }
                    val items = pagingData.collectAsLazyPagingItems()
                    val isError = items.loadState.source.refresh is LoadState.Error
                    val isEmpty = (items.loadState.source.refresh is LoadState.NotLoading && items.itemCount < 1)
                    if (isError) {
                        RetryButton(onRetryClick = playSearch, fillMaxSize = true)
                    } else if (isEmpty) {
                        AddSources(screenState.searchQuery, playSearch, onEvent, noResults = true)
                    } else {
                        SearchResultsPage(items = items, onEvent = onEvent, appIconLoader = appIconLoader)
                    }
                }
            }
        }
    }

    val scope = rememberCoroutineScope()
    val currentOnShowDialog by rememberUpdatedState(onShowDialog)
    val currentNavigateBack by rememberUpdatedState(navigateBack)
    val currentNavigateTo by rememberUpdatedState(navigateTo)
    LaunchedEffect(key1 = viewActions) {
        viewActions.collect { action ->
            context.onScreenCommonAction(
                action,
                navigateBack = currentNavigateBack,
                navigateTo = { currentNavigateTo(it.asNavKey) },
                showSnackbar = {
                    if (it is PlainShowSnackbarData) {
                        scope.launch {
                            snackbarHostState.showSnackbar(
                                message = it.message,
                                duration = it.duration
                            )
                            if (it.exitScreen) {
                                currentNavigateBack()
                            }
                        }
                    }
                },
                showDialog = currentOnShowDialog
            )
        }
    }
}

@Composable
private fun AddSources(query: String, onPlaySearch: () -> Unit, onEvent: (SearchViewEvent) -> Unit, noResults: Boolean) {
    val focusManager = LocalFocusManager.current
    Column(
        modifier = Modifier
            .widthIn(max = 520.dp)
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(stringResource(R.string.add_apps), style = MaterialTheme.typography.headlineSmall)
        if (noResults) Text(stringResource(R.string.no_result_found, query))
        SourceButton(
            icon = Icons.Default.Shop2,
            title = stringResource(R.string.add_play_store),
            hint = stringResource(R.string.add_play_hint),
            enabled = remember(query) { SearchInput.explicitPlay(query) !is SearchInput.Repositories },
            onClick = onPlaySearch
        )
        SourceButton(
            icon = Icons.Default.RssFeed,
            title = stringResource(R.string.add_release),
            hint = stringResource(R.string.add_release_hint),
            enabled = true
        ) {
            focusManager.clearFocus()
            onEvent(SearchViewEvent.OpenRepositories)
        }
    }
}

@Composable
private fun SourceButton(icon: ImageVector, title: String, hint: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        contentPadding = PaddingValues(16.dp)
    ) {
        Icon(icon, contentDescription = null)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(hint, style = MaterialTheme.typography.bodySmall)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
    }
}

@Composable
fun RetryButton(onRetryClick: () -> Unit, fillMaxSize: Boolean = false) {
    Column(
        modifier = Modifier
            .apply {
                if (fillMaxSize) fillMaxSize()
            }
            .padding(start = 32.dp, end = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(id = R.string.problem_occurred),
            textAlign = TextAlign.Center
        )
        Button(onClick = onRetryClick) {
            Text(text = stringResource(id = R.string.retry))
        }
    }
}

@Composable
fun SearchSingleResult(listItem: ListItem, onEvent: (SearchViewEvent) -> Unit, appIconLoader: AppIconLoader = KoinJavaComponent.getKoin().get()) {
    MarketAppItem(
        app = listItem.app,
        onClick = { onEvent(SearchViewEvent.SelectApp(listItem.app)) },
        isWatched = listItem.isWatched,
        isInstalled = listItem.isInstalled,
        appIconLoader = appIconLoader,
        showReleaseInfo = true,
        enabled = true,
        onLongClick = null,
        selection = AppItemSelection.None
    )
}

@Composable
fun SearchResultsPage(items: LazyPagingItems<ListItem>, onEvent: (SearchViewEvent) -> Unit, appIconLoader: AppIconLoader = KoinJavaComponent.getKoin().get()) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 16.dp),
        contentPadding = WindowInsets.navigationBars.asPaddingValues()
    ) {
        items(
            count = items.itemCount,
            key = items.itemKey { "search-${it.stableKey}" }
        ) { index ->
            val item = items[index]
            if (item != null) { // TODO: Preload?
                MarketAppItem(
                    app = item.app,
                    onClick = { onEvent(SearchViewEvent.SelectApp(app = item.app)) },
                    isWatched = item.isWatched,
                    isInstalled = item.isInstalled,
                    appIconLoader = appIconLoader,
                    showReleaseInfo = true,
                    enabled = true,
                    onLongClick = null,
                    selection = AppItemSelection.None
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .background(MaterialTheme.colorScheme.inverseOnSurface)
                )
            }
        }
    }
}

@Composable
@Preview
private fun LoadingStatePreview() {
    val appIconLoader = AppIconLoader.Simple(
        LocalContext.current,
        ImageLoader.Builder(LocalContext.current).build()
    )
    AppTheme {
        SearchResultsScreen(
            screenState = SearchViewState(searchStatus = SearchStatus.Loading),
            onShowDialog = { },
            pagingDataFlow = { flowOf() },
            onEvent = { },
            viewActions = flowOf(),
            appIconLoader = appIconLoader,
        )
    }
}

@Composable
@Preview
private fun EmptyStatePreview() {
    val appIconLoader = AppIconLoader.Simple(
        LocalContext.current,
        ImageLoader.Builder(LocalContext.current).build()
    )
    AppTheme {
        SearchResultsScreen(
            screenState = SearchViewState(),
            onShowDialog = { },
            pagingDataFlow = { flowOf() },
            onEvent = { },
            viewActions = flowOf(),
            appIconLoader = appIconLoader,
        )
    }
}

@Composable
@Preview
private fun RetryStatePreview() {
    val appIconLoader = AppIconLoader.Simple(
        LocalContext.current,
        ImageLoader.Builder(LocalContext.current).build()
    )
    AppTheme {
        SearchResultsScreen(
            screenState = SearchViewState(searchStatus = SearchStatus.Error("")),
            onShowDialog = { },
            pagingDataFlow = { flowOf() },
            onEvent = { },
            viewActions = flowOf(),
            appIconLoader = appIconLoader,
        )
    }
}

@Composable
@Preview
private fun SearchSingleResultPreview() {
    val appIconLoader = AppIconLoader.Simple(
        LocalContext.current,
        ImageLoader.Builder(LocalContext.current).build()
    )
    val doc = Document(
        doc = DocV2.newBuilder().run {
            title = "App Watcher"
            creator = "Me"
            details = DocDetails.newBuilder().run {
                appDetails = AppDetails.newBuilder().run {
                    uploadDate = "25 Aug 2022"
                    packageName = "info.anodsplace.appwatcher"
                    build()
                }
                build()
            }
            build()
        }
    )
    val app = doc.toApp(UploadDateParserCache())
    AppTheme {
        SearchResultsScreen(
            screenState = SearchViewState(
                input = SearchInput.PlayStore.Package("info.anodsplace.appwatcher"), searchStatus = SearchStatus.DetailsAvailable(
                    listItem = ListItem(
                        document = doc,
                        app = app,
                        installedInfo = InstalledApps.Info(versionCode = 15000, versionName = "1.5.0")
                    )
                )
            ),
            onShowDialog = { },
            pagingDataFlow = { flowOf() },
            onEvent = { },
            viewActions = flowOf(),
            appIconLoader = appIconLoader,
        )
    }
}