package com.anod.appwatcher.history

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import androidx.paging.LoadState
import androidx.paging.PagingData
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.PlayAccess
import com.anod.appwatcher.accounts.PlayAccountEvent
import com.anod.appwatcher.accounts.PlayListPrompt
import com.anod.appwatcher.accounts.playAccountViewModel
import com.anod.appwatcher.compose.AppTheme
import com.anod.appwatcher.compose.SearchTopBar
import com.anod.appwatcher.navigation.SceneNavKey
import com.anod.appwatcher.navigation.asNavKey
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.search.ListItem
import com.anod.appwatcher.search.MarketAppItem
import com.anod.appwatcher.search.RetryButton
import com.anod.appwatcher.utils.AppIconLoader
import com.anod.appwatcher.watchlist.AppItemSelection
import info.anodsplace.framework.content.ScreenCommonAction
import info.anodsplace.framework.content.onScreenCommonAction
import kotlinx.coroutines.flow.Flow
import org.koin.java.KoinJavaComponent

@Composable
fun HistoryListScreenScene(prefs: Preferences, navigateBack: () -> Unit, navigateTo: (NavKey) -> Unit) {
    val viewModel: HistoryListViewModel = viewModel(
        factory = HistoryListViewModel.Factory(),
        key = SceneNavKey.PurchaseHistory.toString()
    )
    val screenState by viewModel.viewStates.collectAsState(initial = viewModel.viewState)
    val account = playAccountViewModel()
    val access by account.viewStates.collectAsState()
    LaunchedEffect(account) { account.handleEvent(PlayAccountEvent.Check) }
    val theme by prefs.selectedThemeFlow.collectAsState()
    AppTheme(
        theme = theme,
        transparentSystemUi = true
    ) {
        HistoryListScreen(
            screenState = screenState,
            access = access,
            onAccountEvent = account::handleEvent,
            onEvent = viewModel::handleEvent,
            pagingDataFlow = viewModel.pagingData,
            viewActions = viewModel.viewActions,
            navigateBack = navigateBack,
            navigateTo = navigateTo,
        )
    }
}

@Composable
internal fun HistoryListScreen(
    screenState: HistoryListState,
    access: PlayAccess,
    onAccountEvent: (PlayAccountEvent) -> Unit,
    pagingDataFlow: Flow<PagingData<ListItem>>,
    onEvent: (HistoryListEvent) -> Unit,
    viewActions: Flow<ScreenCommonAction>,
    navigateBack: () -> Unit = {},
    navigateTo: (NavKey) -> Unit = {},
    appIconLoader: AppIconLoader = KoinJavaComponent.getKoin().get(),
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val currentNavigateBack by rememberUpdatedState(navigateBack)
    val currentNavigateTo by rememberUpdatedState(navigateTo)
    var showSearchView by remember { mutableStateOf(false) }
    Scaffold(
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(WindowInsets.navigationBars.asPaddingValues())
            )
        },
        topBar = {
            SearchTopBar(
                title = stringResource(id = R.string.purchase_history),
                searchQuery = screenState.nameFilter,
                hideSearchOnNavigation = false,
                onNavigation = { onEvent(HistoryListEvent.OnBackPress) },
                onValueChange = { onEvent(HistoryListEvent.OnNameFilter(it)) },
                onSearchSubmit = { showSearchView = false },
                showSearch = showSearchView
            )
        },
        contentWindowInsets = WindowInsets.statusBars
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .padding(paddingValues)
                .fillMaxSize(),
        ) {
            if (access != PlayAccess.Ready) {
                PlayListPrompt(access, onAccountEvent, Modifier.align(Alignment.Center))
                return@Box
            }
            val items = pagingDataFlow.collectAsLazyPagingItems()
            when (items.loadState.refresh) {
                is LoadState.Loading -> ListLoadProgress()
                is LoadState.Error -> {
                    RetryButton(onRetryClick = {
                        items.refresh()
                    })
                }
                is LoadState.NotLoading -> {
                    val isEmpty = items.itemCount < 1
                    if (isEmpty) {
                        if (items.loadState.append is LoadState.Loading) {
                            ListLoadProgress()
                        } else {
                            HistoryListEmpty()
                        }
                    } else {
                        HistoryListResults(
                            items = items,
                            onEvent = onEvent,
                            appIconLoader = appIconLoader
                        )
                    }
                }
            }
        }
    }

    LaunchedEffect(key1 = viewActions) {
        viewActions.collect { action ->
            context.onScreenCommonAction(
                action = action,
                navigateBack = currentNavigateBack,
                navigateTo = { currentNavigateTo(it.asNavKey) },
            )
        }
    }
}

@Composable
private fun ListLoadProgress() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
fun HistoryListResults(items: LazyPagingItems<ListItem>, onEvent: (HistoryListEvent) -> Unit, appIconLoader: AppIconLoader = KoinJavaComponent.getKoin().get()) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize(),
        contentPadding = WindowInsets.navigationBars.asPaddingValues()
    ) {
        items(
            count = items.itemCount,
            key = items.itemKey { "history-${it.stableKey}" }
        ) { index ->
            val item = items[index]
            if (item != null) {
                MarketAppItem(
                    app = item.app,
                    onClick = { onEvent(HistoryListEvent.SelectApp(item.app)) },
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
fun HistoryListEmpty() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 32.dp, end = 32.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = stringResource(R.string.wish_list_is_empty),
            textAlign = TextAlign.Center
        )
    }
}