package com.anod.appwatcher.watchlist

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.paging.compose.collectAsLazyPagingItems
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.PlayRefreshDialog
import com.anod.appwatcher.database.entities.Tag
import com.anod.appwatcher.model.Filters
import com.anod.appwatcher.utils.SyncProgress

@Composable
fun WatchListScreen(
    screenState: WatchListSharedState,
    listPagerFactory: (filterId: Int, tag: Tag) -> WatchListPagerFactory,
    onEvent: (WatchListEvent) -> Unit,
    onChooseAccount: () -> Unit,
    topBarContent: @Composable (subtitle: String?, filterId: Int) -> Unit,
) {
    var subtitle: String? by remember { mutableStateOf(null) }
    val filterPagesTitles = listOf(
        stringResource(id = R.string.tab_all),
        stringResource(id = R.string.tab_installed),
        stringResource(id = R.string.tab_not_installed),
        stringResource(id = R.string.tab_updatable),
    )

    val filterIds = listOf(
        Filters.ALL,
        Filters.INSTALLED,
        Filters.UNINSTALLED,
        Filters.UPDATABLE
    )

    val pagerState = rememberPagerState(
        initialPage = screenState.filterId,
        initialPageOffsetFraction = 0f,
        pageCount = { filterPagesTitles.size }
    )
    subtitle = if (pagerState.currentPage > 0) {
        filterPagesTitles[pagerState.currentPage]
    } else {
        null
    }

    Scaffold(
        topBar = { topBarContent(subtitle, filterIds[pagerState.currentPage]) },
        contentWindowInsets = WindowInsets.statusBars.union(WindowInsets.displayCutout.only(WindowInsetsSides.Start))
    ) { paddingValues ->
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .padding(paddingValues)
                .padding(start = 1.dp, end = 1.dp),
            key = { filterIds[it] }
        ) { pageIndex ->
            val filterId = remember(pageIndex) { filterIds[pageIndex] }
            val pagerFactory = remember(listPagerFactory, filterId, screenState.tag, screenState.listConfigChange) { listPagerFactory(filterId, screenState.tag) }
            pagerFactory.filterQuery = screenState.titleFilter
            val items = pagerFactory.pagingData.collectAsLazyPagingItems()

            val refreshKey = remember(screenState) {
                RefreshKey(
                    titleFilter = screenState.titleFilter,
                    tagAppsChange = screenState.tagAppsChange,
                    sortId = screenState.sortId,
                    listConfigChange = screenState.listConfigChange,
                )
            }

            val refreshKeyToken = refreshKey.toString()
            var appliedRefreshKey by rememberSaveable(filterId) { mutableStateOf<String?>(null) }
            LaunchedEffect(refreshKeyToken) {
                if (appliedRefreshKey == null) {
                    appliedRefreshKey = refreshKeyToken
                } else if (appliedRefreshKey != refreshKeyToken) {
                    appliedRefreshKey = refreshKeyToken
                    items.refresh()
                }
            }

            WatchListPage(
                items = items,
                isRefreshing = screenState.syncProgress?.isRefreshing == true,
                enablePullToRefresh = screenState.enablePullToRefresh,
                onEvent = onEvent,
                recentlyInstalledApps = screenState.recentlyInstalledApps
            )
        }
    }

    if (screenState.syncProgress == SyncProgress.PlayAccountRequired) {
        val dismiss = { onEvent(WatchListEvent.UpdateSyncProgress(SyncProgress.Finished)) }
        PlayRefreshDialog(
            onChoose = {
                dismiss()
                onChooseAccount()
            },
            onDismiss = dismiss
        )
    }

    val latestOnEvent by rememberUpdatedState(onEvent)
    LaunchedEffect(pagerState.currentPage) {
        if (screenState.filterId != pagerState.currentPage) {
            latestOnEvent(WatchListEvent.FilterById(filterId = pagerState.currentPage))
        }
    }

    LaunchedEffect(screenState.filterId) {
        if (screenState.filterId != pagerState.currentPage) {
            pagerState.scrollToPage(screenState.filterId)
        }
    }
}

data class RefreshKey(val titleFilter: String, val sortId: Int, val tagAppsChange: Int, val listConfigChange: Int) {
    override fun toString() = "$titleFilter-$sortId-$tagAppsChange-$listConfigChange"
}