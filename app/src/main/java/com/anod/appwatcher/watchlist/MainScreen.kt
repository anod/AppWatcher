package com.anod.appwatcher.watchlist

import android.accounts.Account
import android.content.Context
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.AccountSelectionRequest
import com.anod.appwatcher.accounts.AccountSelectionResult
import com.anod.appwatcher.backup.gdrive.DriveBackupAction
import com.anod.appwatcher.backup.gdrive.DriveBackupDialog
import com.anod.appwatcher.backup.gdrive.DriveBackupEvent
import com.anod.appwatcher.backup.gdrive.DriveBackupPromptViewModel
import com.anod.appwatcher.compose.AppTheme
import com.anod.appwatcher.compose.FilterMenuAction
import com.anod.appwatcher.compose.OpenDrawerIcon
import com.anod.appwatcher.compose.PlayStoreMyAppsIcon
import com.anod.appwatcher.compose.RefreshIcon
import com.anod.appwatcher.compose.SortMenuItem
import com.anod.appwatcher.database.entities.Tag
import com.anod.appwatcher.navigation.SceneNavKey
import com.anod.appwatcher.navigation.asNavKey
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.search.SearchInput
import com.anod.appwatcher.tags.EditTagDialog
import com.anod.appwatcher.utils.POST_NOTIFICATIONS_PERMISSION
import com.anod.appwatcher.utils.isPostNotificationsPermissionRequired
import com.anod.appwatcher.utils.postNotificationsPermissionRequestInput
import info.anodsplace.framework.content.onScreenCommonAction
import info.anodsplace.framework.content.showToast
import info.anodsplace.framework.content.startActivity
import info.anodsplace.permissions.AppPermissions

@Composable
fun MainScreenScene(prefs: Preferences, navigateBack: () -> Unit, navigateTo: (NavKey) -> Unit) {
    val mainViewModel: MainViewModel = viewModel()
    val mainState by mainViewModel.viewStates.collectAsState(initial = mainViewModel.viewState)
    val listViewModel: WatchListStateViewModel = viewModel(
        factory = WatchListStateViewModel.Factory(
            defaultFilterId = mainState.watchListPreferences.defaultFilterId,
            initialTag = Tag.empty,
            tagFilter = WatchListTagFilter.None,
            showOnDeviceApps = mainState.watchListPreferences.showOnDeviceApps,
            showRecentlyInstalledApps = mainState.watchListPreferences.showRecentlyInstalledApps,
        ),
        key = SceneNavKey.Main.toString()
    )

    val listState by listViewModel.viewStates.collectAsState(initial = listViewModel.viewState)
    val driveBackupViewModel = viewModel { DriveBackupPromptViewModel(createSavedStateHandle()) }
    val drivePrompt by driveBackupViewModel.viewStates.collectAsState()
    val drawerValue = if (mainState.isDrawerOpen) DrawerValue.Open else DrawerValue.Closed
    val drawerState = rememberDrawerState(initialValue = drawerValue)
    val context = LocalContext.current
    val currentNavigateBack by rememberUpdatedState(navigateBack)
    val currentNavigateTo by rememberUpdatedState(navigateTo)

    val notificationPermissionRequest = rememberLauncherForActivityResult(AppPermissions.Request()) {
        val enabled = it[POST_NOTIFICATIONS_PERMISSION] ?: false
        mainViewModel.handleEvent(MainViewEvent.NotificationPermissionResult(enabled))
    }

    val accountSelectionRequest = rememberLauncherForActivityResult(AccountSelectionRequest()) {
        mainViewModel.handleEvent(MainViewEvent.SetAccount(it))
    }

    var driveAuthorizationGeneration by rememberSaveable { mutableStateOf<Int?>(null) }
    val driveAuthorizationRequest = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val generation = driveAuthorizationGeneration ?: return@rememberLauncherForActivityResult
        driveAuthorizationGeneration = null
        driveBackupViewModel.handleEvent(DriveBackupEvent.AuthorizationResult(generation, it.resultCode))
    }

    LaunchedEffect(driveBackupViewModel) {
        driveBackupViewModel.viewActions.collect { action ->
            when (action) {
                is DriveBackupAction.Authorize -> if (driveBackupViewModel.canAuthorize(action)) {
                    driveAuthorizationGeneration = action.generation
                    driveAuthorizationRequest.launch(action.intent)
                }
            }
        }
    }

    LaunchedEffect(mainViewModel) {
        mainViewModel.viewActions.collect { action ->
            if (action is MainViewAction.DrawerState) {
                if (action.isOpen) {
                    drawerState.open()
                } else {
                    drawerState.close()
                }
            } else if (action is MainViewAction.Refresh) {
                listViewModel.handleEvent(WatchListEvent.Refresh)
            } else {
                onMainAction(
                    action = action,
                    context = context,
                    accountSelectionRequest = accountSelectionRequest,
                    notificationPermissionRequest = notificationPermissionRequest,
                    navigateTo = currentNavigateTo,
                    onNotificationPermissionResult = { mainViewModel.handleEvent(MainViewEvent.NotificationPermissionResult(it)) }
                )
            }
        }
    }
    LaunchedEffect(listViewModel) {
        listViewModel.viewActions.collect { action ->
            context.onScreenCommonAction(action, navigateBack = currentNavigateBack, navigateTo = { currentNavigateTo(it.asNavKey) })
        }
    }
    LaunchedEffect(mainState.watchListPreferences) {
        listViewModel.handleEvent(WatchListEvent.UpdatePreferences(mainState.watchListPreferences))
    }

    val theme by prefs.selectedThemeFlow.collectAsState()
    AppTheme(
        theme = theme,
        transparentSystemUi = true
    ) {
        MainScreen(
            mainState = mainState,
            drawerState = drawerState,
            onMainEvent = mainViewModel::handleEvent,
            listState = listState,
            listPagerFactory = listViewModel::listPagerFactory,
            onListEvent = { event ->
                // Refresh goes through the main screen, which asks for an account instead of a Play-only refresh while sign-in is required.
                if (event is WatchListEvent.Refresh) {
                    mainViewModel.handleEvent(MainViewEvent.Refresh)
                } else {
                    listViewModel.handleEvent(event)
                }
            },
        )
        if (!mainState.showNewTagDialog) {
            DriveBackupDialog(prompt = drivePrompt, onEvent = driveBackupViewModel::handleEvent)
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        mainViewModel.handleEvent(MainViewEvent.OnResume)
        driveBackupViewModel.handleEvent(DriveBackupEvent.Check)
    }
}

private fun onMainAction(
    action: MainViewAction,
    context: Context,
    accountSelectionRequest: ManagedActivityResultLauncher<Account?, AccountSelectionResult>,
    notificationPermissionRequest: ActivityResultLauncher<AppPermissions.Request.Input>,
    navigateTo: (NavKey) -> Unit,
    onNotificationPermissionResult: (Boolean) -> Unit
) {
    when (action) {
        is MainViewAction.NavigateTo -> {
            when (action.id) {
                DrawerItem.Id.Add -> navigateTo(SceneNavKey.Search(SearchInput.Edit("")))
                DrawerItem.Id.Installed -> navigateTo(SceneNavKey.Installed(importMode = false))
                DrawerItem.Id.Refresh -> {}
                DrawerItem.Id.Settings -> navigateTo(SceneNavKey.Settings)
                DrawerItem.Id.Wishlist -> navigateTo(SceneNavKey.WishList)
                DrawerItem.Id.Purchases -> navigateTo(SceneNavKey.PurchaseHistory)
            }
        }
        is MainViewAction.NavigateToTag -> navigateTo(SceneNavKey.TagWatchList(tag = action.tag))
        MainViewAction.RequestNotificationPermission -> {
            if (isPostNotificationsPermissionRequired()) {
                notificationPermissionRequest.launch(postNotificationsPermissionRequestInput())
            } else {
                onNotificationPermissionResult(true)
            }
        }
        is MainViewAction.ChooseAccount -> accountSelectionRequest.launch(action.currentAccount)
        is MainViewAction.ShowToast -> context.showToast(action)
        is MainViewAction.DrawerState -> { }
        MainViewAction.Refresh -> { }
        is MainViewAction.StartActivity -> context.startActivity(action)
    }
}

@Composable
fun MainScreen(
    mainState: MainViewState,
    onMainEvent: (MainViewEvent) -> Unit,
    listState: WatchListSharedState,
    onListEvent: (WatchListEvent) -> Unit,
    drawerState: DrawerState,
    listPagerFactory: (filterId: Int, tag: Tag) -> WatchListPagerFactory,
) {
    ModalNavigationDrawer(
        drawerContent = {
            MainDrawer(
                mainState = mainState,
                onMainEvent = {
                    if (it !is MainViewEvent.AddNewTagDialog) {
                        onMainEvent(MainViewEvent.DrawerState(isOpen = false))
                    }
                    if (it is MainViewEvent.DrawerItemClick && it.id == DrawerItem.Id.Refresh) {
                        onListEvent(WatchListEvent.Refresh)
                    } else {
                        onMainEvent(it)
                    }
                }
            )
        },
        gesturesEnabled = true,
        drawerState = drawerState
    ) {
        WatchListScreen(
            screenState = listState,
            listPagerFactory = listPagerFactory,
            onEvent = onListEvent,
            onChooseAccount = { onMainEvent(MainViewEvent.ChooseAccount) },
            topBarContent = { subtitle, filterId ->
                MainTopBar(
                    listState = listState,
                    subtitle = subtitle,
                    filterId = filterId,
                    onListEvent = {
                        if (it is WatchListEvent.OnBackPressed) {
                            if (listState.showSearch) {
                                onListEvent(WatchListEvent.ShowSearch(show = false))
                            } else {
                                onMainEvent(MainViewEvent.DrawerState(isOpen = true))
                            }
                        } else {
                            onListEvent(it)
                        }
                    },
                )
            }
        )
    }

    if (mainState.showNewTagDialog) {
        EditTagDialog(
            tag = Tag.empty,
            onDismissRequest = { onMainEvent(MainViewEvent.AddNewTagDialog(show = false)) }
        )
    }
}

@Composable
fun MainTopBar(
    listState: WatchListSharedState,
    subtitle: String?,
    filterId: Int,
    onListEvent: (WatchListEvent) -> Unit
) {
    WatchListTopBar(
        title = stringResource(id = R.string.app_name),
        subtitle = subtitle,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        filterQuery = listState.titleFilter,
        showSearch = listState.showSearch,
        navigationIcon = { OpenDrawerIcon() },
        visibleActions = {
            FilterMenuAction(
                filterId = filterId,
                onFilterChange = { index ->
                    onListEvent(WatchListEvent.FilterById(filterId = index))
                }
            )
        },
        dropdownActions = { dismiss, barBounds ->
            SortMenuItem(
                selectedSortId = listState.sortId,
                onChangeSort = { index ->
                    onListEvent(WatchListEvent.ChangeSort(sortId = index))
                    dismiss()
                },
                barBounds = barBounds
            )

            DropdownMenuItem(
                text = { Text(text = stringResource(id = R.string.menu_refresh)) },
                leadingIcon = { RefreshIcon() },
                onClick = {
                    onListEvent(WatchListEvent.Refresh)
                    dismiss()
                }
            )

            DropdownMenuItem(
                text = { Text(text = stringResource(id = R.string.play_store_my_apps)) },
                leadingIcon = { PlayStoreMyAppsIcon() },
                onClick = {
                    onListEvent(WatchListEvent.PlayStoreMyApps)
                    dismiss()
                }
            )
        },
        onEvent = onListEvent
    )
}