package com.anod.appwatcher.watchlist

import android.accounts.Account
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.AccountInaccessibleException
import com.anod.appwatcher.accounts.AccountSelectionResult
import com.anod.appwatcher.accounts.AccountSessionBusyException
import com.anod.appwatcher.accounts.AuthAccount
import com.anod.appwatcher.accounts.AuthAccountInitializer
import com.anod.appwatcher.accounts.AuthTokenBlocking
import com.anod.appwatcher.accounts.AuthTokenStartIntent
import com.anod.appwatcher.accounts.DeviceRegistrationException
import com.anod.appwatcher.accounts.toAndroidAccount
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.entities.Tag
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.sync.SyncScheduler
import com.anod.appwatcher.upgrade.UpgradeCheck
import com.anod.appwatcher.utils.BaseFlowViewModel
import com.anod.appwatcher.utils.networkConnection
import com.anod.appwatcher.utils.prefs
import com.google.firebase.crashlytics.FirebaseCrashlytics
import info.anodsplace.applog.AppLog
import info.anodsplace.framework.content.ShowToastActionDefaults
import info.anodsplace.framework.content.StartActivityAction
import info.anodsplace.ktx.Hash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

typealias TagCountList = List<Pair<Tag, Int>>

@Immutable
data class MainViewState(
    val showDriveBackupPrompt: Boolean,
    val drawerItems: List<DrawerItem> = com.anod.appwatcher.watchlist.drawerItems,
    val account: AuthAccount? = null,
    val lastUpdate: Long = 0L,
    val watchListPreferences: WatchListPreferences = WatchListPreferences(),
    val tags: TagCountList = emptyList(),
    val showNewTagDialog: Boolean = false,
    val isDrawerOpen: Boolean = false,
    val accountInitializedRetries: Int = 2
)

sealed interface MainViewEvent {
    data object ChooseAccount : MainViewEvent
    class DriveBackupPromptResult(val openSettings: Boolean) : MainViewEvent
    class AddNewTagDialog(val show: Boolean) : MainViewEvent
    class DrawerItemClick(val id: DrawerItem.Id) : MainViewEvent
    class SetAccount(val result: AccountSelectionResult) : MainViewEvent
    class NavigateToTag(val tag: Tag) : MainViewEvent
    class NotificationPermissionResult(val enabled: Boolean) : MainViewEvent
    data object OnResume : MainViewEvent
    data object Refresh : MainViewEvent
    class DrawerState(val isOpen: Boolean) : MainViewEvent
}

sealed interface MainViewAction {
    class StartActivity(override val intent: Intent) : MainViewAction, StartActivityAction
    class ShowToast(@StringRes resId: Int = 0, text: String = "", length: Int = Toast.LENGTH_SHORT) :
        ShowToastActionDefaults(resId, text, length),
        MainViewAction
    data class ChooseAccount(val currentAccount: Account?) : MainViewAction
    class NavigateTo(val id: DrawerItem.Id) : MainViewAction
    data object RequestNotificationPermission : MainViewAction
    data object Refresh : MainViewAction
    class NavigateToTag(val tag: Tag) : MainViewAction
    class DrawerState(val isOpen: Boolean) : MainViewAction
}

private fun startActivityAction(intent: Intent): MainViewAction = MainViewAction.StartActivity(intent)

private fun showToastAction(@StringRes resId: Int = 0, text: String = "", length: Int = Toast.LENGTH_SHORT): MainViewAction = MainViewAction.ShowToast(
    resId = resId,
    text = text,
    length = length
)

class MainViewModel : BaseFlowViewModel<MainViewState, MainViewEvent, MainViewAction>(), KoinComponent {
    private val database: AppsDatabase by inject()
    private val context: Context by inject()
    private val authAccountInitializer: AuthAccountInitializer by inject()
    val authToken: AuthTokenBlocking by inject()

    private var accountInitializationJob: Job? = null
    private var pendingAccountInitialization: Account? = null
    private var promptedSignInLoss = -1

    init {
        viewState = MainViewState(
            showDriveBackupPrompt = false,
            account = prefs.account,
            accountInitializedRetries = if (prefs.isDeviceRegistrationRequired) 0 else 2,
            lastUpdate = prefs.lastUpdateTime,
            watchListPreferences = watchListPreferences(prefs)
        )

        viewModelScope.launch {
            database.appTags().queryCounts()
                .combine(
                    flow = database.tags().observe()
                ) { counts, tags ->
                    val tagCounts: Map<Int, Int> = counts.associate { Pair(it.tagId, it.count) }
                    val emptyCount = tagCounts[Tag.empty.id] ?: 0
                    val result: TagCountList = tags.map { Pair(it, tagCounts[it.id] ?: 0) }
                    if (tags.isNotEmpty() && emptyCount > 0) {
                        result.toMutableList().also {
                            it.add(0, Pair(Tag.empty, emptyCount))
                        }
                    } else {
                        result
                    }
                }.collect { tags ->
                    viewState = viewState.copy(tags = tags)
                }
        }

        viewModelScope.launch {
            prefs.changes
                .filter { it == Preferences.LAST_UPDATE_TIME }
                .distinctUntilChanged()
                .collect {
                    viewState = viewState.copy(lastUpdate = prefs.lastUpdateTime)
                }
        }

        viewModelScope.launch {
            prefs.changes
                .filter { it in watchListPreferenceKeys }
                .map { watchListPreferences(prefs) }
                .distinctUntilChanged()
                .collect {
                    viewState = viewState.copy(watchListPreferences = it)
                }
        }

        if (viewState.account == null) {
            viewModelScope.launch {
                if (database.apps().hasReleaseFeedApps()) {
                    if (prefs.useAutoSync) scheduleRefresh()
                }
            }
        } else if (prefs.isDeviceRegistrationRequired || prefs.isAccountSignInRequired) {
            requestAccountSelection()
        }
    }

    override fun handleEvent(event: MainViewEvent) {
        when (event) {
            is MainViewEvent.DrawerItemClick -> emitAction(MainViewAction.NavigateTo(event.id))
            is MainViewEvent.DriveBackupPromptResult -> {
                prefs.isDriveAccountPromptDismissed = true
                viewState = viewState.copy(showDriveBackupPrompt = false)
                if (event.openSettings) emitAction(MainViewAction.NavigateTo(DrawerItem.Id.Settings))
            }
            is MainViewEvent.SetAccount -> {
                when (event.result) {
                    AccountSelectionResult.Canceled -> Unit
                    is AccountSelectionResult.Error -> showAccountErrorToast(event.result.errorMessage)
                    is AccountSelectionResult.Success -> {
                        onAccountSelect(
                            account = event.result.account,
                            userInitiated = true,
                            resumingInteractiveAuth = false
                        )
                    }
                }
            }

            is MainViewEvent.AddNewTagDialog -> {
                viewState = viewState.copy(showNewTagDialog = event.show)
            }

            is MainViewEvent.NavigateToTag -> emitAction(MainViewAction.NavigateToTag(tag = event.tag))
            MainViewEvent.ChooseAccount -> {
                markSignInPrompted()
                emitAction(MainViewAction.ChooseAccount(prefs.account?.toAndroidAccount()))
            }
            is MainViewEvent.NotificationPermissionResult -> onNotificationResult(event.enabled)
            is MainViewEvent.OnResume -> onResume()
            MainViewEvent.Refresh -> refresh()
            is MainViewEvent.DrawerState -> {
                viewState = viewState.copy(isDrawerOpen = event.isOpen)
                emitAction(MainViewAction.DrawerState(isOpen = event.isOpen))
            }
        }
    }

    private fun onResume() {
        viewState = viewState.copy(
            account = prefs.account,
            showDriveBackupPrompt = prefs.isDriveSyncEnabled && prefs.isDriveAccountSignInRequired && !prefs.isDriveAccountPromptDismissed
        )
        // Sync may have lost account access while this screen stayed in memory; prompt once per loss.
        if (prefs.isAccountSignInRequired && !isCurrentLossPrompted) {
            requestAccountSelection()
        }
        initAccount()
        AppLog.d("mark updates as viewed.")
        prefs.isLastUpdatesViewed = true
    }

    private fun initAccount() {
        val resumingInteractiveAuth = pendingAccountInitialization != null ||
            prefs.isDeviceRegistrationAuthorized
        if (
            (!resumingInteractiveAuth && viewState.accountInitializedRetries < 1) ||
            accountInitializationJob?.isActive == true
        ) {
            return
        }
        val account = pendingAccountInitialization
            ?: prefs.account?.toAndroidAccount()
            ?: return
        onAccountSelect(
            account,
            userInitiated = false,
            resumingInteractiveAuth = resumingInteractiveAuth
        )
    }

    private fun onNotificationResult(enabled: Boolean) {
        viewModelScope.launch {
            SyncScheduler(context).onNotificationResult(prefs, enabled) {
                emitAction(showToastAction(resId = R.string.notifications_not_enabled, length = Toast.LENGTH_LONG))
            }
        }
    }

    private fun onAccountSelect(
        account: Account,
        userInitiated: Boolean,
        resumingInteractiveAuth: Boolean
    ) {
        if (userInitiated) {
            pendingAccountInitialization = null
            accountInitializationJob?.cancel()
        }
        val collectReports = prefs.collectCrashReports
        val initializer = authAccountInitializer
        accountInitializationJob = viewModelScope.launch {
            try {
                val authAccount = initializer.initialize(account, userInitiated)
                pendingAccountInitialization = null
                viewState = viewState.copy(account = authAccount, accountInitializedRetries = 0)
                if (collectReports) {
                    FirebaseCrashlytics.getInstance().setUserId(Hash.sha256(account.name).encoded)
                }
                SyncScheduler(context).afterPlaySignIn(prefs) {
                    emitAction(MainViewAction.RequestNotificationPermission)
                }
                upgradeCheck()
            } catch (e: AuthTokenStartIntent) {
                currentCoroutineContext().ensureActive()
                viewState = viewState.copy(account = prefs.account, accountInitializedRetries = viewState.accountInitializedRetries - 1)
                if (resumingInteractiveAuth) {
                    pendingAccountInitialization = null
                    initializer.clearDeviceRegistrationAuthorization()
                    showAccountErrorToast("")
                } else {
                    pendingAccountInitialization = account
                    emitAction(startActivityAction(e.intent))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: DeviceRegistrationException) {
                currentCoroutineContext().ensureActive()
                requestAccountSelection()
            } catch (_: AccountInaccessibleException) {
                currentCoroutineContext().ensureActive()
                if (userInitiated) {
                    // Re-opening the chooser for the account just picked would loop.
                    pendingAccountInitialization = null
                    markSignInPrompted()
                    viewState = viewState.copy(account = prefs.account, accountInitializedRetries = 0)
                    showAccountErrorToast("")
                } else if (!isCurrentLossPrompted) {
                    // A resume may already have prompted for this loss while initialization was finishing.
                    requestAccountSelection()
                }
            } catch (_: AccountSessionBusyException) {
                currentCoroutineContext().ensureActive()
                emitAction(showToastAction(
                    resId = R.string.sync_in_progress_retry,
                    length = Toast.LENGTH_LONG
                ))
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                pendingAccountInitialization = null
                viewState = viewState.copy(account = prefs.account, accountInitializedRetries = viewState.accountInitializedRetries - 1)
                AppLog.e("Error retrieving authentication token ${e.message}")
                showAccountErrorToast("")
            }
        }
    }

    // Lost Play access blocks only a Play-only refresh; Release feeds refresh without Play while the sync
    // skips the Play check on its own.
    private fun refresh() {
        if (!prefs.isAccountSignInRequired) {
            emitAction(MainViewAction.Refresh)
            return
        }
        viewModelScope.launch {
            if (database.apps().hasReleaseFeedApps()) {
                emitAction(MainViewAction.Refresh)
            } else {
                requestAccountSelection()
            }
        }
    }

    private fun requestAccountSelection() {
        pendingAccountInitialization = null
        markSignInPrompted()
        viewState = viewState.copy(
            account = prefs.account,
            accountInitializedRetries = 0
        )
        showAccountErrorToast("")
        emitAction(MainViewAction.ChooseAccount(prefs.account?.toAndroidAccount()))
    }

    // Only a chooser shown while sign-in is required answers the current loss; a later loss prompts again.
    private fun markSignInPrompted() {
        if (prefs.isAccountSignInRequired) {
            promptedSignInLoss = prefs.accountSignInLoss
        }
    }

    private val isCurrentLossPrompted: Boolean
        get() = prefs.isAccountSignInRequired && prefs.accountSignInLoss == promptedSignInLoss

    private suspend fun scheduleRefresh() {
        SyncScheduler(context).ensureScheduled(prefs)
    }

    private fun showAccountErrorToast(errorMessage: String) {
        if (networkConnection.isNetworkAvailable) {
            if (errorMessage.isNotBlank()) {
                emitAction(showToastAction(
                    text = errorMessage,
                    length = Toast.LENGTH_LONG
                ))
            } else {
                emitAction(showToastAction(
                    resId = R.string.failed_gain_access,
                    length = Toast.LENGTH_LONG
                ))
            }
        } else {
            emitAction(showToastAction(resId = R.string.check_connection))
        }
    }

    private fun upgradeCheck() {
        val result = UpgradeCheck(prefs).result
        if (!result.isNewVersion) {
            return
        }

        UpgradeCheck.upgrades.forEach { upgrade ->
            upgrade.onUpgrade(result)
        }
    }
}

internal val watchListPreferenceKeys = setOf(
    Preferences.DEFAULT_MAIN_FILTER_ID,
    Preferences.SHOW_ON_DEVICE,
    Preferences.SHOW_RECENT,
    Preferences.SHOW_RECENTLY_DISCOVERED,
    Preferences.PULL_TO_REFRESH,
    Preferences.ICON_SHAPE
)

internal fun watchListPreferences(prefs: Preferences) = WatchListPreferences(
    defaultFilterId = prefs.defaultMainFilterId,
    showOnDeviceApps = prefs.showOnDevice,
    showRecentlyInstalledApps = prefs.showRecent,
    showRecentlyDiscoveredApps = prefs.showRecentlyDiscovered,
    enablePullToRefresh = prefs.enablePullToRefresh,
    iconShape = prefs.iconShape,
)