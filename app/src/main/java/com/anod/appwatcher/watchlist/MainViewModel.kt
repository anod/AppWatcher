package com.anod.appwatcher.watchlist

import android.accounts.Account
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import androidx.work.Operation
import com.anod.appwatcher.R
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
import com.anod.appwatcher.github.GitHubWatchList
import com.anod.appwatcher.github.parseRepositories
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
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.buffer
import okio.source
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

typealias TagCountList = List<Pair<Tag, Int>>

@Immutable
data class MainViewState(
    val drawerItems: List<DrawerItem> = com.anod.appwatcher.watchlist.drawerItems,
    val account: AuthAccount? = null,
    val lastUpdate: Long = 0L,
    val watchListPreferences: WatchListPreferences = WatchListPreferences(),
    val tags: TagCountList = emptyList(),
    val showNewTagDialog: Boolean = false,
    val gitHubDialog: GitHubDialogState? = null,
    val isDrawerOpen: Boolean = false,
    val accountInitializedRetries: Int = 2
)

sealed interface MainViewEvent {
    data object ChooseAccount : MainViewEvent
    class AddNewTagDialog(val show: Boolean) : MainViewEvent
    class DrawerItemClick(val id: DrawerItem.Id) : MainViewEvent
    class GitHubInput(val text: String) : MainViewEvent
    class ImportObtainium(val uri: Uri) : MainViewEvent
    data object AddGitHub : MainViewEvent
    data object DismissGitHub : MainViewEvent
    class SetAccount(val result: AccountSelectionResult) : MainViewEvent
    class NavigateToTag(val tag: Tag) : MainViewEvent
    class NotificationPermissionResult(val enabled: Boolean) : MainViewEvent
    data object OnResume : MainViewEvent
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
    class NavigateToTag(val tag: Tag) : MainViewAction
    class DrawerState(val isOpen: Boolean) : MainViewAction
}

private fun startActivityAction(intent: Intent): MainViewAction = MainViewAction.StartActivity(intent)

private fun showToastAction(@StringRes resId: Int = 0, text: String = "", length: Int = Toast.LENGTH_SHORT): MainViewAction = MainViewAction.ShowToast(
    resId = resId,
    text = text,
    length = length
)

class MainViewModel(sharedRepositories: String? = null) : BaseFlowViewModel<MainViewState, MainViewEvent, MainViewAction>(), KoinComponent {
    private val database: AppsDatabase by inject()
    private val gitHubWatchList: GitHubWatchList by inject()
    private val context: Context by inject()
    private val authAccountInitializer: AuthAccountInitializer by inject()
    val authToken: AuthTokenBlocking by inject()

    private var accountInitializationJob: Job? = null
    private var gitHubJob: Job? = null
    private var pendingAccountInitialization: Account? = null

    init {
        viewState = MainViewState(
            gitHubDialog = sharedRepositories?.let {
                GitHubDialogState(text = it, message = if (it.isBlank()) context.getString(R.string.github_invalid) else null)
            },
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

        if (sharedRepositories == null && (viewState.account == null || prefs.isDeviceRegistrationRequired)) {
            viewModelScope.launch {
                if (viewState.account == null && database.apps().hasGitHubApps()) {
                    if (prefs.useAutoSync) scheduleRefresh()
                } else {
                    requestDeviceRegistration()
                }
            }
        }
    }

    override fun handleEvent(event: MainViewEvent) {
        when (event) {
            is MainViewEvent.DrawerItemClick -> if (event.id == DrawerItem.Id.AddGitHub) {
                viewState = viewState.copy(gitHubDialog = GitHubDialogState())
            } else {
                emitAction(MainViewAction.NavigateTo(event.id))
            }
            is MainViewEvent.GitHubInput -> viewState = viewState.copy(gitHubDialog = GitHubDialogState(event.text))
            is MainViewEvent.ImportObtainium -> importObtainium(event.uri)
            MainViewEvent.AddGitHub -> addGitHub()
            MainViewEvent.DismissGitHub -> {
                gitHubJob?.cancel()
                viewState = viewState.copy(gitHubDialog = null)
            }
            is MainViewEvent.SetAccount -> {
                when (event.result) {
                    AccountSelectionResult.Canceled -> if (viewState.account == null) {
                        showAccountErrorToast("")
                    }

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
            MainViewEvent.ChooseAccount -> emitAction(MainViewAction.ChooseAccount(prefs.account?.toAndroidAccount()))
            is MainViewEvent.NotificationPermissionResult -> onNotificationResult(event.enabled)
            is MainViewEvent.OnResume -> onResume()
            is MainViewEvent.DrawerState -> {
                viewState = viewState.copy(isDrawerOpen = event.isOpen)
                emitAction(MainViewAction.DrawerState(isOpen = event.isOpen))
            }
        }
    }

    private fun importObtainium(uri: Uri) {
        val dialog = viewState.gitHubDialog ?: return
        viewState = viewState.copy(gitHubDialog = dialog.copy(busy = true))
        gitHubJob = viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open export")
                    stream.source().buffer().use {
                        if (it.request(8L * 1024 * 1024 + 1)) throw IOException("Export too large")
                        parseRepositories(it.readUtf8())
                    }
                }
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
            val preview = when {
                result == null -> dialog.copy(message = context.getString(R.string.failed_to_read_file))
                result.repositories.isEmpty() -> dialog.copy(message = context.getString(R.string.github_invalid))
                else -> GitHubDialogState(
                    text = result.repositories.joinToString("\n") { it.name },
                    message = context.getString(R.string.github_import_preview, result.skipped)
                )
            }
            viewState = viewState.copy(gitHubDialog = preview)
        }
    }

    private fun addGitHub() {
        val dialog = viewState.gitHubDialog ?: return
        if (dialog.busy) return
        viewState = viewState.copy(gitHubDialog = dialog.copy(busy = true, message = null))
        gitHubJob = viewModelScope.launch {
            val input = withContext(Dispatchers.Default) { parseRepositories(dialog.text) }
            val failed = mutableListOf<String>()
            var added = 0
            var duplicates = 0
            for (repository in input.repositories) {
                try {
                    if (gitHubWatchList.add(repository)) added++ else duplicates++
                } catch (_: IOException) {
                    failed.add(repository.name)
                }
            }
            val message = when {
                input.repositories.isEmpty() -> context.getString(R.string.github_invalid)
                input.repositories.size == 1 && failed.isNotEmpty() -> context.getString(R.string.github_add_failed)
                added == 0 && failed.isEmpty() -> context.getString(R.string.app_already_added)
                else -> context.getString(R.string.github_add_result, added, duplicates, failed.size + input.skipped)
            }
            if (added > 0 && failed.isEmpty()) {
                viewState = viewState.copy(gitHubDialog = null)
                emitAction(showToastAction(text = message))
            } else {
                viewState = viewState.copy(gitHubDialog = dialog.copy(
                    text = if (failed.isEmpty()) dialog.text else failed.joinToString("\n"),
                    message = message
                ))
            }
            if (added > 0) {
                if (prefs.useAutoSync) {
                    scheduleRefresh()
                } else if (!prefs.areNotificationsEnabled && prefs.updatesFrequency > 0) {
                    emitAction(MainViewAction.RequestNotificationPermission)
                }
            }
        }
    }

    private fun onResume() {
        if (viewState.account != prefs.account) {
            viewState = viewState.copy(account = prefs.account)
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
        if (!enabled && prefs.notificationDisabledToastCount < 3) {
            emitAction(showToastAction(
                resId = R.string.notifications_not_enabled,
                length = Toast.LENGTH_LONG
            ))
            prefs.notificationDisabledToastCount = prefs.notificationDisabledToastCount + 1
        }
        if (enabled) {
            if (prefs.useAutoSync) {
                viewModelScope.launch {
                    scheduleRefresh()
                }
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
                if (!prefs.areNotificationsEnabled && prefs.updatesFrequency > 0) {
                    emitAction(MainViewAction.RequestNotificationPermission)
                }
                if (prefs.useAutoSync) {
                    scheduleRefresh()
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
                requestDeviceRegistration()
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

    private fun requestDeviceRegistration() {
        pendingAccountInitialization = null
        viewState = viewState.copy(
            account = prefs.account,
            accountInitializedRetries = 0
        )
        showAccountErrorToast("")
        emitAction(MainViewAction.ChooseAccount(prefs.account?.toAndroidAccount()))
    }

    private suspend fun scheduleRefresh() {
        SyncScheduler(context)
            .schedule(prefs.isRequiresCharging, prefs.isWifiOnly, prefs.updatesFrequency.toLong(), false)
            .first { it !is Operation.State.IN_PROGRESS }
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