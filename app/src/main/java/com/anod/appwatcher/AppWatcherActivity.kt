package com.anod.appwatcher

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import androidx.activity.compose.setContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.VerticalDragHandle
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.anod.appwatcher.compose.AppTheme
import com.anod.appwatcher.compose.BaseComposeActivity
import com.anod.appwatcher.database.entities.Tag
import com.anod.appwatcher.history.HistoryListScreenScene
import com.anod.appwatcher.installed.InstalledListScreenScene
import com.anod.appwatcher.navigation.ResizableListDetailSceneStrategy
import com.anod.appwatcher.navigation.SceneNavKey
import com.anod.appwatcher.navigation.rememberResizableListDetailSceneStrategy
import com.anod.appwatcher.preferences.SelectedTheme
import com.anod.appwatcher.preferences.SettingsScreenScene
import com.anod.appwatcher.search.SearchInput
import com.anod.appwatcher.search.SearchResultsScreenScene
import com.anod.appwatcher.search.SearchViewState
import com.anod.appwatcher.sync.SchedulesHistoryScreenScene
import com.anod.appwatcher.tags.TagWatchListScreenScene
import com.anod.appwatcher.userLog.UserLogScreenScene
import com.anod.appwatcher.utils.prefs
import com.anod.appwatcher.watchlist.DetailContent
import com.anod.appwatcher.watchlist.DetailPlaceholder
import com.anod.appwatcher.watchlist.MainScreenScene
import com.anod.appwatcher.wishlist.WishListScreenScene
import info.anodsplace.applog.AppLog
import info.anodsplace.framework.app.addMultiWindowFlags
import org.koin.core.component.KoinComponent

internal fun shouldMarkUpdatesViewedFromNotification(fromNotification: Boolean, isRestoredLaunch: Boolean) = fromNotification && !isRestoredLaunch

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
class AppWatcherActivity : BaseComposeActivity(), KoinComponent {

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.AppTheme_Main)
        super.onCreate(savedInstanceState)
        markUpdatesViewedFromNotification(intent, isRestoredLaunch = savedInstanceState != null)

        val elements = createInitialBackstack()
        setContent {
            val theme = prefs.selectedThemeFlow.collectAsState()
            val backStack = rememberNavBackStack(*elements)
            val navigateBack = { backStack.navigateBackOrFinish() }
            val listDetailStrategy = rememberResizableListDetailSceneStrategy<NavKey>(
                sceneContainer = { content ->
                    AppTheme(
                        theme = theme.value,
                        updateSystemBars = false
                    ) {
                        content()
                    }
                },
                paneExpansionDragHandle = { paneExpansionState, modifier ->
                    val interactionSource = remember { MutableInteractionSource() }
                    VerticalDragHandle(
                        modifier = modifier
                            .paneExpansionDraggable(
                                state = paneExpansionState,
                                minTouchTargetSize = 48.dp,
                                interactionSource = interactionSource,
                            ),
                        interactionSource = interactionSource,
                    )
                }
            )
            NavDisplay(
                modifier = Modifier.fillMaxSize(),
                backStack = backStack,
                onBack = navigateBack,
                sceneStrategies = listOf(listDetailStrategy),
                entryProvider = provideNavEntries(backStack, theme),
                entryDecorators = listOf(
                    rememberSaveableStateHolderNavEntryDecorator(),
                    rememberViewModelStoreNavEntryDecorator()
                ),
                transitionSpec = {
                    // Slide in from right when navigating forward
                    slideInHorizontally(
                        initialOffsetX = { it },
                        animationSpec = tween(350)
                    ) togetherWith slideOutHorizontally(
                        targetOffsetX = { -it },
                        animationSpec = tween(350)
                    )
                },
                popTransitionSpec = {
                    // Slide in from left when navigating back
                    slideInHorizontally(
                        initialOffsetX = { -it },
                        animationSpec = tween(350)
                    ) togetherWith slideOutHorizontally(
                        targetOffsetX = { it },
                        animationSpec = tween(350)
                    )
                },
                predictivePopTransitionSpec = {
                    // Slide in from left when navigating back
                    slideInHorizontally(
                        initialOffsetX = { -it },
                        animationSpec = tween(350)
                    ) togetherWith slideOutHorizontally(
                        targetOffsetX = { it },
                        animationSpec = tween(350)
                    )
                }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        markUpdatesViewedFromNotification(intent, isRestoredLaunch = false)
    }

    private fun markUpdatesViewedFromNotification(intent: Intent?, isRestoredLaunch: Boolean) {
        if (!shouldMarkUpdatesViewedFromNotification(intent?.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false) ?: false, isRestoredLaunch)) {
            return
        }
        AppLog.d("mark updates as viewed from notification.")
        prefs.isLastUpdatesViewed = true
    }

    private fun createInitialBackstack(): Array<NavKey> {
        if (intent.action == Intent.ACTION_SEND && intent.type == "application/json") {
            val export = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            val readable = export != null && export.scheme == "content" &&
                checkUriPermission(export, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
            val input = if (readable) SearchInput.ObtainiumExport(export.toString()) else SearchInput.UnreadableExport
            return arrayOf(SceneNavKey.Main, SceneNavKey.Search(input))
        }
        val extras = intent?.extras ?: bundleOf()
        extras.getString(EXTRA_GITHUB_REPOSITORIES)?.let { repositories ->
            return arrayOf(SceneNavKey.Main, SceneNavKey.Search(SearchInput.forNavigation(SearchInput.GitHub(repositories))))
        }
        if (extras.containsKey(EXTRA_SEARCH_KEYWORD)) {
            val text = extras.getString(EXTRA_SEARCH_KEYWORD).orEmpty()
            val input = if (extras.getBoolean(EXTRA_SEARCH_EXACT)) SearchInput.parse(text) else SearchInput.Edit(text)
            return arrayOf(SceneNavKey.Search(SearchInput.forNavigation(input)))
        }
        if (extras.containsKey(EXTRA_LIST_TAG_ID)) {
            val extraTagId = extras.getInt(EXTRA_LIST_TAG_ID)
            val extraTagColor = extras.getInt(EXTRA_LIST_TAG_COLOR, Tag.DEFAULT_COLOR)
            // intent!!.extras!!.remove(EXTRA_DETAILS_TAG_ID)
            return arrayOf(SceneNavKey.TagWatchList(
                tag = Tag(
                    id = extraTagId,
                    name = "",
                    color = extraTagColor,
                    status = Tag.STATUS_NORMAL
                )
            ))
        }
        var elements = arrayOf<NavKey>(SceneNavKey.Main)
        if (extras.containsKey(EXTRA_OPEN_RECENTLY_INSTALLED)) {
            intent!!.extras!!.remove(EXTRA_OPEN_RECENTLY_INSTALLED)
            elements += SceneNavKey.Installed(importMode = false)
        } else if (extras.containsKey(EXTRA_LIST_TAG_ID)) {
            val extraTagId = extras.getInt(EXTRA_LIST_TAG_ID)
            intent!!.extras!!.remove(EXTRA_LIST_TAG_ID)
            elements += SceneNavKey.TagWatchList(
                tag = Tag(
                    id = extraTagId,
                    name = "",
                    color = extras.getInt(EXTRA_LIST_TAG_COLOR),
                    status = Tag.STATUS_NORMAL
                )
            )
        } else if (extras.containsKey(EXTRA_GDRIVE_SIGNIN)) {
            intent!!.extras!!.remove(EXTRA_GDRIVE_SIGNIN)
            elements += SceneNavKey.Settings
        }
        return elements
    }

    private fun provideNavEntries(backStack: NavBackStack<NavKey>, theme: State<SelectedTheme>): (NavKey) -> NavEntry<NavKey> = entryProvider {
        entry<SceneNavKey.Main>(
            metadata = ResizableListDetailSceneStrategy.listPane(
                sceneKey = "list-detail",
                detailPlaceholder = {
                    DetailPlaceholder(theme = theme.value)
                }
            )
        ) {
            MainScreenScene(
                prefs = prefs,
                navigateBack = { backStack.navigateBackOrFinish() },
                navigateTo = { backStack.add(it) }
            )
        }
        entry<SceneNavKey.AppDetails>(
            metadata = ResizableListDetailSceneStrategy.detailPane(sceneKey = "list-detail")
        ) { key ->
            DetailContent(
                app = key.selectedApp,
                theme = theme.value,
                onDismissRequest = { backStack.navigateBackOrFinish() },
            )
        }
        entry<SceneNavKey.Search>(
            metadata = ResizableListDetailSceneStrategy.listPane(
                sceneKey = "list-detail",
                detailPlaceholder = {
                    DetailPlaceholder(theme = theme.value)
                }
            )
        ) { key ->
            SearchResultsScreenScene(
                initialState = SearchViewState(input = key.input),
                prefs = prefs,
                navigateBack = { backStack.navigateBackOrFinish() },
                navigateTo = { backStack.add(it) },
            )
        }
        entry<SceneNavKey.Settings> {
            SettingsScreenScene(
                prefs = prefs,
                navigateBack = { backStack.navigateBackOrFinish() },
                navigateTo = { backStack.add(it) }
            )
        }
        entry<SceneNavKey.PurchaseHistory>(
            metadata = ResizableListDetailSceneStrategy.listPane(
                sceneKey = "list-detail",
                detailPlaceholder = {
                    DetailPlaceholder(theme = theme.value)
                }
            )
        ) {
            HistoryListScreenScene(
                prefs = prefs,
                navigateBack = { backStack.navigateBackOrFinish() },
                navigateTo = { backStack.add(it) }
            )
        }
        entry<SceneNavKey.UserLog> {
            UserLogScreenScene(
                prefs = prefs,
                navigateBack = { backStack.navigateBackOrFinish() }
            )
        }
        entry<SceneNavKey.RefreshHistory> {
            SchedulesHistoryScreenScene(
                navigateBack = { backStack.navigateBackOrFinish() }
            )
        }
        entry<SceneNavKey.TagWatchList>(
            metadata = ResizableListDetailSceneStrategy.listPane(
                sceneKey = "list-detail",
                detailPlaceholder = {
                    DetailPlaceholder(theme = theme.value)
                }
            )
        ) { key ->
            TagWatchListScreenScene(
                tag = key.tag,
                navigateBack = { backStack.navigateBackOrFinish() },
                navigateTo = { backStack.add(it) }
            )
        }
        entry<SceneNavKey.Installed>(
            metadata = ResizableListDetailSceneStrategy.listPane(
                sceneKey = "list-detail",
                detailPlaceholder = {
                    DetailPlaceholder(theme = theme.value)
                }
            )
        ) { key ->
            InstalledListScreenScene(
                prefs = prefs,
                showAction = key.importMode,
                navigateBack = { backStack.navigateBackOrFinish() },
                navigateTo = { backStack.add(it) }
            )
        }
        entry<SceneNavKey.WishList>(
            metadata = ResizableListDetailSceneStrategy.listPane(
                sceneKey = "list-detail",
                detailPlaceholder = {
                    DetailPlaceholder(theme = theme.value)
                }
            )
        ) {
            WishListScreenScene(
                prefs = prefs,
                navigateBack = { backStack.navigateBackOrFinish() },
                navigateTo = { backStack.add(it) }
            )
        }
    }

    private fun NavBackStack<NavKey>.navigateBackOrFinish() {
        if (size > 1) {
            removeLastOrNull()
        } else {
            finish()
        }
    }

    companion object {
        const val EXTRA_SEARCH_KEYWORD = "search.keyword"
        const val EXTRA_SEARCH_EXACT = "search.exact"
        const val EXTRA_GITHUB_REPOSITORIES = "github.repositories"
        const val EXTRA_SEARCH_FOCUS = "search.focus"

        const val EXTRA_LIST_TAG = "extra_tag"
        const val EXTRA_LIST_TAG_ID = "tag_id"
        const val EXTRA_LIST_TAG_COLOR = "tag_color"

        const val EXTRA_FROM_NOTIFICATION = "list.extra_noti"
        const val EXTRA_EXPAND_SEARCH = "list.expand_search"

        const val EXTRA_OPEN_RECENTLY_INSTALLED = "open_recently_installed"
        const val EXTRA_GDRIVE_SIGNIN = "gdrive.signin"

        const val ARG_FILTER = "filter"
        const val ARG_SORT = "sort"
        const val ARG_TAG = "tag"
        const val ARG_SHOW_ACTION = "showAction"

        fun tagShortcutIntent(tagId: Int, initialColor: Int, context: Context) = Intent(context, AppWatcherActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            data = "com.anod.appwatcher://tags/$tagId?color=$initialColor".toUri()
            putExtra(EXTRA_LIST_TAG_ID, tagId)
            putExtra(EXTRA_LIST_TAG_COLOR, initialColor)
        }

        fun searchIntent(
            context: Context,
            keyword: String,
            focus: Boolean,
            initiateSearch: Boolean = false
        ): Intent = Intent(context, AppWatcherActivity::class.java).apply {
            putExtra(EXTRA_SEARCH_KEYWORD, keyword)
            putExtra(EXTRA_SEARCH_FOCUS, focus)
            putExtra(EXTRA_SEARCH_EXACT, initiateSearch)
        }

        fun tagIntent(tag: Tag, context: Context) = Intent(context, AppWatcherActivity::class.java).apply {
            putExtra(EXTRA_LIST_TAG, tag)
            addMultiWindowFlags(context)
        }

        fun gDriveSignInIntent(context: Context) = Intent(context, AppWatcherActivity::class.java).apply {
            putExtra(EXTRA_GDRIVE_SIGNIN, true)
            addMultiWindowFlags(context)
        }

        private fun installedIntent(sortId: Int, showImportAction: Boolean, context: Context): Intent = Intent(context, AppWatcherActivity::class.java).apply {
            putExtra(ARG_SORT, sortId)
            putExtra(ARG_SHOW_ACTION, showImportAction)
        }
    }
}