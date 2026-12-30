package com.anod.appwatcher.watchlist

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.widget.Toast
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.anod.appwatcher.AppWatcherActivity
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.AuthAccountInitializer
import com.anod.appwatcher.accounts.AuthTokenBlocking
import com.anod.appwatcher.accounts.CheckTokenError
import com.anod.appwatcher.accounts.CheckTokenResult
import com.anod.appwatcher.accounts.toAndroidAccount
import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.Tag
import com.anod.appwatcher.model.Filters
import com.anod.appwatcher.navigation.SceneNavKey
import com.anod.appwatcher.search.SearchInput
import com.anod.appwatcher.sync.SyncScheduler
import com.anod.appwatcher.utils.BaseFlowViewModel
import com.anod.appwatcher.utils.PackageChangedReceiver
import com.anod.appwatcher.utils.PackageStateCache
import com.anod.appwatcher.utils.SyncProgress
import com.anod.appwatcher.utils.appScope
import com.anod.appwatcher.utils.color.MaterialColors
import com.anod.appwatcher.utils.forMyApps
import com.anod.appwatcher.utils.getInt
import com.anod.appwatcher.utils.networkConnection
import com.anod.appwatcher.utils.prefs
import com.anod.appwatcher.utils.syncProgressFlow
import info.anodsplace.applog.AppLog
import info.anodsplace.framework.content.PinShortcut
import info.anodsplace.framework.content.PinShortcutManager
import info.anodsplace.framework.content.ScreenCommonAction
import info.anodsplace.framework.content.showToastAction
import info.anodsplace.framework.content.startActivityAction
import info.anodsplace.graphics.toIcon
import kotlin.reflect.KClass
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

@Immutable
data class WatchListSharedState(
    val tag: Tag,
    val sortId: Int,
    val filterId: Int,
    val titleFilter: String = "",
    val showSearch: Boolean = false,
    val initialRefreshing: Boolean = false,
    val syncProgress: SyncProgress? = null,
    val showAppTagDialog: Boolean = false,
    val showEditTagDialog: Boolean = false,
    val tagAppsChange: Int = 0,
    val dbAppsChange: Int = 0,
    val listConfigChange: Int = 0,
    val recentlyInstalledApps: ImmutableList<App>? = null,
    val refreshRequest: Int = 0,
    val enablePullToRefresh: Boolean = false,
    val isRequestPinShortcutSupported: Boolean = false
)

@Immutable
data class WatchListPreferences(
    val defaultFilterId: Int = Filters.ALL,
    val showOnDeviceApps: Boolean = false,
    val showRecentlyInstalledApps: Boolean = true,
    val showRecentlyDiscoveredApps: Boolean = true,
    val enablePullToRefresh: Boolean = true,
    val iconShape: String = "",
)

sealed interface WatchListEvent {
    data object OnBackPressed : WatchListEvent
    data object PlayStoreMyApps : WatchListEvent
    data object Refresh : WatchListEvent

    data object SearchSubmit : WatchListEvent
    class ShowSearch(val show: Boolean) : WatchListEvent

    class ChangeSort(val sortId: Int) : WatchListEvent
    class FilterByTitle(val query: String) : WatchListEvent
    class FilterById(val filterId: Int) : WatchListEvent
    class AddAppToTag(val show: Boolean) : WatchListEvent
    class EditTag(val show: Boolean) : WatchListEvent
    class UpdateSyncProgress(val syncProgress: SyncProgress) : WatchListEvent
    data object PinTagShortcut : WatchListEvent

    class AppClick(val app: App, val index: Int) : WatchListEvent
    class EmptyButton(val idx: Int) : WatchListEvent
    class AppLongClick(val app: App, val index: Int) : WatchListEvent
    class SectionHeaderClick(val type: SectionHeader) : WatchListEvent
    class UpdatePreferences(val preferences: WatchListPreferences) : WatchListEvent
}

sealed interface WatchListTagFilter {
    data object None : WatchListTagFilter
    data object Untagged : WatchListTagFilter
    data class Tag(val id: Int) : WatchListTagFilter
}

class WatchListStateViewModel(
    state: SavedStateHandle,
    tag: Tag,
    defaultFilterId: Int,
    private val tagFilter: WatchListTagFilter,
    showOnDeviceApps: Boolean,
    showRecentlyInstalledApps: Boolean,
) : BaseFlowViewModel<WatchListSharedState, WatchListEvent, ScreenCommonAction>(),
    KoinComponent {
    private val authToken: AuthTokenBlocking by inject()
    private val accountInitializer: AuthAccountInitializer by inject()
    private val application: Application by inject()
    private val db: AppsDatabase by inject()
    private val packageChangedReceiver: PackageChangedReceiver by inject()
    private val recentlyInstalledAppsLoader: RecentlyInstalledAppsLoader by inject()
    private val packageStates: PackageStateCache by inject()
    private val shortcutManager: PinShortcutManager by inject()

    private var watchListPreferences = WatchListPreferences(
        defaultFilterId = defaultFilterId,
        showOnDeviceApps = showOnDeviceApps,
        showRecentlyInstalledApps = showRecentlyInstalledApps,
        showRecentlyDiscoveredApps = prefs.showRecentlyDiscovered,
        enablePullToRefresh = prefs.enablePullToRefresh,
        iconShape = prefs.iconShape,
    )
    private val pagerFactories: MutableMap<Int, WatchListPagerFactory> = mutableMapOf()
    fun listPagerFactory(filterId: Int, tag: Tag): WatchListPagerFactory {
        val tagId = when (tagFilter) {
            WatchListTagFilter.None -> null
            WatchListTagFilter.Untagged -> Tag.empty.id
            is WatchListTagFilter.Tag -> tagFilter.id
        }
        val pagingSourceConfig = WatchListPagingSource.Config(
            filterId = filterId,
            tagId = tagId,
            showRecentlyDiscovered = watchListPreferences.showRecentlyDiscoveredApps,
            showOnDevice = filterId == Filters.ALL && watchListPreferences.showOnDeviceApps,
            showRecentlyInstalled = filterId == Filters.ALL && watchListPreferences.showRecentlyInstalledApps,
        )
        val configKey = pagingSourceConfig.hashCode()
        AppLog.d("[Paging] listPagerFactory: $configKey")
        if (pagerFactories.containsKey(configKey)) {
            AppLog.d("[Paging] listPagerFactory: $configKey, return existing ${pagerFactories[configKey].hashCode()}")
            return pagerFactories[configKey]!!
        }
        pagerFactories[configKey] = AppsWatchListPagerFactory(pagingSourceConfig, packageStates, viewModelScope)
        AppLog.d("[Paging] listPagerFactory: $configKey, create new ${pagerFactories[configKey].hashCode()}")
        return pagerFactories[configKey]!!
    }

    class Factory(
        private val defaultFilterId: Int,
        private val initialTag: Tag,
        private val tagFilter: WatchListTagFilter,
        private val showOnDeviceApps: Boolean,
        private val showRecentlyInstalledApps: Boolean,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: KClass<T>, extras: CreationExtras): T {
            val state = extras.createSavedStateHandle()
            return WatchListStateViewModel(
                state = state,
                tag = initialTag,
                defaultFilterId = defaultFilterId,
                tagFilter = tagFilter,
                showOnDeviceApps = showOnDeviceApps,
                showRecentlyInstalledApps = showRecentlyInstalledApps
            ) as T
        }
    }

    init {
        val expandSearch = state.remove("expand_search") ?: false
        val fromNotification = state.remove(AppWatcherActivity.EXTRA_FROM_NOTIFICATION) ?: false
        val filterId = if (fromNotification || expandSearch) defaultFilterId else state.getInt("tab_id", defaultFilterId)
        viewState = WatchListSharedState(
            tag = tag,
            sortId = prefs.sortIndex,
            filterId = filterId,
            showSearch = expandSearch,
            enablePullToRefresh = watchListPreferences.enablePullToRefresh,
            isRequestPinShortcutSupported = if (!tag.isEmpty) shortcutManager.isSupported else false
        )

        AppLog.d("Initial state: viewState")

        viewModelScope.launch {
            syncProgressFlow(application).collect {
                handleEvent(WatchListEvent.UpdateSyncProgress(syncProgress = it))
            }
        }

        // A mixed refresh reaches every retained list, even when sign-in happens in a different pane.
        viewModelScope.launch {
            accountInitializer.successfulInitializations.collect {
                if (viewState.syncProgress == SyncProgress.PlayAccountRequired) {
                    viewState = viewState.copy(syncProgress = SyncProgress.Finished)
                }
            }
        }

        if (viewState.tag.isEmpty) {
            AppLog.d("mark updates as viewed.")
            prefs.isLastUpdatesViewed = true
        }

        if (!viewState.tag.isEmpty) {
            viewModelScope.launch {
                db.tags()
                    .observeTag(viewState.tag.id)
                    .collect { tag ->
                        if (tag == null) {
                            // TODO: emitAction(CommonActivityAction.Finish.toWatchListAction())
                        } else {
                            viewState = viewState.copy(
                                tag = tag,
                                isRequestPinShortcutSupported = if (!tag.isEmpty) shortcutManager.isSupported else false
                            )
                        }
                    }
            }

            viewModelScope.launch {
                db.appTags()
                    .forTag(viewState.tag.id)
                    .drop(1) // skip initial load
                    .collect {
                        viewState = viewState.copy(tagAppsChange = viewState.tagAppsChange + 1)
                    }
            }
        }

        viewModelScope.launch {
            AppListTable.Queries.changes(db.apps())
                .drop(1)
                .map { (System.currentTimeMillis() / 1000).toInt() }
                .filter { it > 0 }
                .flowOn(Dispatchers.Default)
                .onEach {
                    invalidatePagingSources()
                    delay(600)
                }
                .collect {
                    viewState = viewState.copy(dbAppsChange = viewState.dbAppsChange + 1)
                }
        }

        viewModelScope.launch {
            packageChangedReceiver.observer.collect {
                invalidatePagingSources()
            }
        }

        viewModelScope.launch {
            viewStates.map { "${it.refreshRequest}-${it.dbAppsChange}-${it.listConfigChange}" }
                .combine(packageChangedReceiver.observer.onStart { emit("") }) { viewStateChange, packageName -> "$viewStateChange-$packageName" }
                .distinctUntilChanged()
                .map {
                    if (watchListPreferences.showRecentlyInstalledApps) {
                        recentlyInstalledAppsLoader.load(limit = 20)
                    } else {
                        emptyList()
                    }
                }
                .collect {
                    viewState = viewState.copy(
                        recentlyInstalledApps = if (watchListPreferences.showRecentlyInstalledApps) it.toPersistentList() else null
                    )
                }
        }
    }

    override fun handleEvent(event: WatchListEvent) {
        when (event) {
            is WatchListEvent.ChangeSort -> {
                prefs.sortIndex = event.sortId
                viewState = viewState.copy(sortId = event.sortId)
            }

            is WatchListEvent.FilterByTitle -> viewState = viewState.copy(titleFilter = event.query)
            is WatchListEvent.AddAppToTag -> viewState = viewState.copy(showAppTagDialog = event.show)
            is WatchListEvent.FilterById -> viewState = viewState.copy(filterId = event.filterId)
            is WatchListEvent.EditTag -> viewState = viewState.copy(showEditTagDialog = event.show)
            is WatchListEvent.ShowSearch -> viewState = viewState.copy(showSearch = event.show)
            WatchListEvent.OnBackPressed -> emitAction(ScreenCommonAction.NavigateBack)

            is WatchListEvent.SearchSubmit -> {
                val query = viewState.titleFilter
                viewState = viewState.copy(showSearch = false, titleFilter = "")
                viewModelScope.launch {
                    val input = withContext(Dispatchers.Default) { SearchInput.forNavigation(SearchInput.parse(query)) }
                    emitAction(ScreenCommonAction.NavigateTo(SceneNavKey.Search(input)))
                }
            }

            is WatchListEvent.UpdateSyncProgress -> {
                viewState = viewState.copy(syncProgress = event.syncProgress)
                when (event.syncProgress) {
                    SyncProgress.Refreshing -> emitAction(showToastAction(resId = R.string.refresh_scheduled))
                    SyncProgress.NoUpdates -> emitAction(showToastAction(resId = R.string.no_updates_found))
                    SyncProgress.FeedFailed -> emitAction(showToastAction(resId = R.string.release_refresh_failed))
                    SyncProgress.PlayTokenFailed -> showRefreshError()
                    SyncProgress.PlayAccountRequired, SyncProgress.Finished -> Unit
                }
            }
            WatchListEvent.PlayStoreMyApps -> emitAction(startActivityAction(
                intent = Intent().forMyApps(true),
            ))
            WatchListEvent.Refresh -> refresh()
            is WatchListEvent.UpdatePreferences -> updatePreferences(event.preferences)
            is WatchListEvent.AppClick -> {
                emitAction(ScreenCommonAction.NavigateTo(SceneNavKey.AppDetails(event.app)))
            }
            is WatchListEvent.AppLongClick -> {}
            is WatchListEvent.EmptyButton -> {
                when (event.idx) {
                    1 -> emitAction(
                        ScreenCommonAction.NavigateTo(
                            SceneNavKey.Search(SearchInput.Edit(""))
                        )
                    )

                    2 -> emitAction(ScreenCommonAction.NavigateTo(SceneNavKey.Installed(importMode = true)))
                    3 -> emitAction(startActivityAction(
                        intent = Intent.makeMainActivity(ComponentName("com.android.vending", "com.android.vending.AssetBrowserActivity"))
                    ))
                }
            }
            is WatchListEvent.SectionHeaderClick -> {
                when (event.type) {
                    SectionHeader.RecentlyInstalled -> emitAction(
                        ScreenCommonAction.NavigateTo(
                            SceneNavKey.Installed(importMode = false)
                        )
                    )
                    else -> { }
                }
            }

            WatchListEvent.PinTagShortcut -> pinTagShortcut()
        }
    }

    private fun pinTagShortcut() {
        val intent = AppWatcherActivity.tagShortcutIntent(viewState.tag.id, viewState.tag.color, application)
        viewModelScope.launch {
            try {
                val icon = createTagIcon()
                shortcutManager.create(PinShortcut(
                    id = "appwatcher-tag-${viewState.tag.id}",
                    title = viewState.tag.name,
                    intent = intent,
                    icon = icon
                ))
            } catch (e: Exception) {
                AppLog.e(e)
                emitAction(showToastAction(
                    resId = R.string.unable_pin_shortcut,
                    length = Toast.LENGTH_SHORT
                ))
            }
        }
    }

    private suspend fun createTagIcon(): Icon = withContext(Dispatchers.Default) {
        val roles = MaterialColors.getColorRoles(viewState.tag.color, false)
        val background = roles.accent.toDrawable()
        val foreground: Drawable = ContextCompat.getDrawable(application, R.drawable.shortcut_tag)!!
        foreground.setTint(roles.onAccent)
        return@withContext AdaptiveIconDrawable(background, foreground).toIcon(application)
    }

    private fun refresh() {
        val isRefreshing = viewState.syncProgress?.isRefreshing == true
        if (!isRefreshing) {
            appScope.launch {
                try {
                    requestRefresh()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emitAction(showToastAction(resId = if (networkConnection.isNetworkAvailable) R.string.problem_occurred else R.string.check_connection))
                    viewState = viewState.copy(syncProgress = null)
                }
            }
        }
    }

    private fun showRefreshError() {
        val message = if (networkConnection.isNetworkAvailable) R.string.failed_gain_access else R.string.check_connection
        emitAction(showToastAction(resId = message))
    }

    private suspend fun requestRefresh() {
        AppLog.d("Refresh requested")
        if (!db.apps().hasReleaseFeedApps()) {
            val result = authToken.checkToken(prefs.account?.toAndroidAccount())
            if (result is CheckTokenResult.Error) {
                if (result.error == CheckTokenError.NoAccount || result.error is CheckTokenError.RequiresInteraction) {
                    viewState = viewState.copy(syncProgress = SyncProgress.PlayAccountRequired)
                } else {
                    showRefreshError()
                }
                return
            }
        }

        packageStates.clear()
        invalidatePagingSources()
        viewState = viewState.copy(
            syncProgress = SyncProgress.Refreshing,
            refreshRequest = viewState.refreshRequest + 1
        )
        SyncScheduler(application).execute().first()
    }

    private fun invalidatePagingSources() {
        pagerFactories.values.toList().forEach { pagerFactory ->
            pagerFactory.invalidatePagingSource()
        }
    }

    private fun updatePreferences(preferences: WatchListPreferences) {
        if (watchListPreferences == preferences) {
            return
        }
        val currentPreferences = watchListPreferences
        watchListPreferences = preferences
        invalidatePagingSources()
        pagerFactories.clear()
        viewState = watchListStateForPreferencesChange(
            viewState = viewState,
            currentPreferences = currentPreferences,
            newPreferences = preferences
        )
    }
}

internal fun watchListStateForPreferencesChange(
    viewState: WatchListSharedState,
    currentPreferences: WatchListPreferences,
    newPreferences: WatchListPreferences,
): WatchListSharedState {
    val defaultFilterChanged = currentPreferences.defaultFilterId != newPreferences.defaultFilterId
    return viewState.copy(
        filterId = if (defaultFilterChanged) newPreferences.defaultFilterId else viewState.filterId,
        enablePullToRefresh = newPreferences.enablePullToRefresh,
        listConfigChange = viewState.listConfigChange + 1,
        recentlyInstalledApps = if (newPreferences.showRecentlyInstalledApps) viewState.recentlyInstalledApps else null,
    )
}