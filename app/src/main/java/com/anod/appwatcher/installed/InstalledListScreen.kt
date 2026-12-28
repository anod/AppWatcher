package com.anod.appwatcher.installed

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.PlayAccess
import com.anod.appwatcher.accounts.PlayAccountEvent
import com.anod.appwatcher.accounts.PlayAccountPrompt
import com.anod.appwatcher.accounts.playAccountViewModel
import com.anod.appwatcher.compose.AppTheme
import com.anod.appwatcher.model.Filters
import com.anod.appwatcher.navigation.SceneNavKey
import com.anod.appwatcher.navigation.asNavKey
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.search.RetryButton
import com.anod.appwatcher.utils.PackageStateProvider
import com.anod.appwatcher.watchlist.WatchListPage
import com.anod.appwatcher.watchlist.WatchListPagingSource
import info.anodsplace.applog.AppLog
import info.anodsplace.framework.content.onScreenCommonAction
import kotlinx.coroutines.CoroutineScope

@Composable
fun InstalledListScreenScene(
    prefs: Preferences,
    showAction: Boolean,
    navigateBack: () -> Unit,
    navigateTo: (NavKey) -> Unit
) {
    val context = LocalContext.current
    val currentNavigateBack by rememberUpdatedState(navigateBack)
    val currentNavigateTo by rememberUpdatedState(navigateTo)
    val viewModel: InstalledListViewModel = viewModel(
        factory = InstalledListViewModel.Factory(
            showAction = showAction,
            sortId = if (showAction) Preferences.SORT_NAME_ASC else Preferences.SORT_DATE_DESC
        ),
        key = SceneNavKey.Installed.toString()
    )
    val screenState by viewModel.viewStates.collectAsState(initial = viewModel.viewState)
    val account = playAccountViewModel { viewModel.handleEvent(InstalledListEvent.AccountInitialized) }
    val access by account.viewStates.collectAsState()

    val pagingSourceConfig = WatchListPagingSource.Config(
        filterId = Filters.ALL,
        tagId = null,
        showRecentlyDiscovered = false,
        showOnDevice = true,
        showRecentlyInstalled = false
    )

    val theme by prefs.selectedThemeFlow.collectAsState()
    AppTheme(
        theme = theme,
        transparentSystemUi = true
    ) {
        InstalledListScreen(
            screenState = screenState,
            access = access,
            onAccountEvent = account::handleEvent,
            pagingSourceConfig = pagingSourceConfig,
            onEvent = viewModel::handleEvent,
            packageStates = viewModel.packageStates,
            listCacheScope = viewModel.viewModelScope
        )
    }

    LaunchedEffect(true) {
        viewModel.viewActions.collect { action ->
            context.onScreenCommonAction(action, currentNavigateBack, navigateTo = { currentNavigateTo(it.asNavKey) })
        }
    }
}

@Composable
internal fun InstalledListScreen(
    screenState: InstalledListState,
    access: PlayAccess,
    onAccountEvent: (PlayAccountEvent) -> Unit,
    pagingSourceConfig: WatchListPagingSource.Config,
    onEvent: (InstalledListEvent) -> Unit,
    packageStates: PackageStateProvider,
    listCacheScope: CoroutineScope
) {
    Scaffold(
        topBar = {
            InstalledTopBar(
                title = if (screenState.selectionMode) {
                    if (screenState.selection.defaultSelected) {
                        stringResource(id = R.string.all_selected, screenState.selection.selectedCount)
                    } else {
                        stringResource(id = R.string.number_selected, screenState.selection.selectedCount)
                    }
                } else {
                    stringResource(id = R.string.installed)
                },
                selectionMode = screenState.selectionMode,
                filterQuery = screenState.titleFilter,
                sortId = screenState.sortId,
                onEvent = onEvent
            )
        },
        floatingActionButton = {
            if (screenState.selectionMode && !screenState.showPlayAccountPrompt) {
                val enabled = screenState.importStatus is ImportStatus.NotStarted || screenState.importStatus is ImportStatus.Finished
                ExtendedFloatingActionButton(
                    modifier = Modifier.padding(WindowInsets.navigationBars.asPaddingValues()),
                    text = {
                        if (enabled) {
                            Text(text = stringResource(id = R.string.import_action))
                        }
                    },
                    icon = {
                        if (!enabled) {
                            CircularProgressIndicator()
                        }
                    },
                    onClick = {
                        if (enabled) {
                            onEvent(InstalledListEvent.Import)
                        }
                    }
                )
            }
        },
        contentWindowInsets = WindowInsets.statusBars
    ) { paddingValues ->
        Column(modifier = Modifier.padding(paddingValues)) {
            if (screenState.showPlayAccountPrompt) {
                when (access) {
                    PlayAccess.Checking -> CircularProgressIndicator()
                    PlayAccess.Failed -> RetryButton(onRetryClick = { onAccountEvent(PlayAccountEvent.Retry) })
                    PlayAccess.Required, PlayAccess.Ready -> PlayAccountPrompt(
                        message = stringResource(if (screenState.selectionMode) R.string.play_account_import else R.string.play_account_refresh),
                        onChoose = { onAccountEvent(PlayAccountEvent.Choose) }
                    )
                }
            }
            val scope = rememberCoroutineScope()
            val pagerFactory: InstalledListPagerFactory = remember(pagingSourceConfig, scope) {
                InstalledListPagerFactory(pagingSourceConfig, scope, packageStates, listCacheScope)
            }
            pagerFactory.sortId = screenState.sortId
            pagerFactory.selectionMode = screenState.selectionMode
            pagerFactory.filterQuery = screenState.titleFilter

            val items = pagerFactory.pagingData.collectAsLazyPagingItems()
            val changelogUpdated by pagerFactory.changelogAdapter.updated.collectAsState(initial = false)
            val refreshKey = remember(screenState, changelogUpdated) {
                RefreshKey(
                    changelogUpdated = changelogUpdated,
                    refreshRequest = screenState.refreshRequest,
                    packageChanged = screenState.packageChanged,
                    titleFilter = screenState.titleFilter,
                    selectionMode = screenState.selectionMode,
                    sortId = screenState.sortId
                )
            }

            LaunchedEffect(key1 = refreshKey) {
                AppLog.d("Refresh $refreshKey")
                items.refresh()
            }

            WatchListPage(
                items = items,
                isRefreshing = items.loadState.refresh is LoadState.Loading && (screenState.refreshRequest > 0 || items.itemCount < 1),
                enablePullToRefresh = screenState.enablePullToRefresh,
                selection = screenState.selection,
                selectionMode = screenState.selectionMode,
                onEvent = { event -> onEvent(InstalledListEvent.ListEvent(event)) }
            )
        }
    }
}

private data class RefreshKey(val changelogUpdated: Boolean, val refreshRequest: Int, val packageChanged: String, val titleFilter: String, val selectionMode: Boolean, val sortId: Int)