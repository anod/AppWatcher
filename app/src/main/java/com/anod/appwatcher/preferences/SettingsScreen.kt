package com.anod.appwatcher.preferences

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import com.anod.appwatcher.R
import com.anod.appwatcher.backup.DbBackupManager
import com.anod.appwatcher.backup.ExportBackupTask
import com.anod.appwatcher.backup.ImportBackupTask
import com.anod.appwatcher.backup.gdrive.DriveAccountPicker
import com.anod.appwatcher.compose.AppTheme
import com.anod.appwatcher.diagnostics.DiagnosticAllowlist
import com.anod.appwatcher.utils.POST_NOTIFICATIONS_PERMISSION
import com.anod.appwatcher.utils.isPostNotificationsPermissionRequired
import com.anod.appwatcher.utils.postNotificationsPermissionRequestInput
import info.anodsplace.applog.AppLog
import info.anodsplace.compose.IconShapeSelector
import info.anodsplace.compose.Preference
import info.anodsplace.compose.PreferenceItem
import info.anodsplace.compose.PreferencesScreen
import info.anodsplace.compose.key
import info.anodsplace.framework.content.CreateDocument
import info.anodsplace.framework.content.ShowToastActionDefaults
import info.anodsplace.framework.content.showToast
import info.anodsplace.framework.content.startActivity
import info.anodsplace.permissions.AppPermissions
import org.koin.java.KoinJavaComponent

@Composable
fun SettingsScreenScene(prefs: Preferences, navigateBack: () -> Unit, navigateTo: (NavKey) -> Unit) {
    val viewModel = viewModel { SettingsViewModel(createSavedStateHandle()) }
    val screenState by viewModel.viewStates.collectAsState(initial = viewModel.viewState)
    val context = LocalContext.current
    val currentNavigateBack by rememberUpdatedState(navigateBack)
    val currentNavigateTo by rememberUpdatedState(navigateTo)
    val notificationPermissionRequest = rememberLauncherForActivityResult(AppPermissions.Request()) {
        val enabled = it[POST_NOTIFICATIONS_PERMISSION] ?: false
        viewModel.handleEvent(SettingsViewEvent.NotificationPermissionResult(enabled))
        if (!enabled) {
            viewModel.handleEvent(SettingsViewEvent.ShowAppSettings)
        }
    }
    screenState.driveAccountRequest?.let { request ->
        key(request) {
            DriveAccountPicker(account = null) { result -> viewModel.handleEvent(SettingsViewEvent.GDriveAccountResult(request, result)) }
        }
    }
    var authorizationGeneration by rememberSaveable { mutableStateOf<Int?>(null) }
    val gDriveErrorIntentRequest = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val generation = authorizationGeneration ?: return@rememberLauncherForActivityResult
        authorizationGeneration = null
        viewModel.handleEvent(SettingsViewEvent.GDriveAuthorizationResult(generation, it.resultCode))
    }
    val theme by prefs.selectedThemeFlow.collectAsState()
    AppTheme(
        theme = theme,
        transparentSystemUi = true
    ) {
        SettingsScreen(
            screenState = screenState,
            onEvent = viewModel::handleEvent
        )
    }
    LaunchedEffect(viewModel) {
        viewModel.viewActions.collect { action ->
            when (action) {
                is SettingsViewAction.ExportResult -> onExportResult(action.result, context)
                is SettingsViewAction.ImportResult -> onImportResult(action.result, context)
                is SettingsViewAction.GDriveErrorIntent -> if (viewModel.canLaunchDriveIntent(action)) {
                    authorizationGeneration = action.generation
                    gDriveErrorIntentRequest.launch(action.intent)
                }
                SettingsViewAction.RequestNotificationPermission -> {
                    if (isPostNotificationsPermissionRequired()) {
                        notificationPermissionRequest.launch(postNotificationsPermissionRequestInput())
                    } else {
                        viewModel.handleEvent(SettingsViewEvent.NotificationPermissionResult(granted = true))
                    }
                }
                SettingsViewAction.NavigateBack -> currentNavigateBack()
                is SettingsViewAction.NavigateTo -> currentNavigateTo(action.navKey)
                is SettingsViewAction.ShowToast -> context.showToast(action)
                is SettingsViewAction.StartActivity -> context.startActivity(action)
            }
        }
    }
}

private fun onImportResult(result: Int, context: Context) {
    when (result) {
        -1 -> {
            AppLog.d("Importing...")
        }
        else -> {
            AppLog.d("Import finished with code: $result")
            ImportBackupTask.showImportFinishToast(context, result)
        }
    }
}

private fun onExportResult(result: Int, context: Context) {
    when (result) {
        -1 -> {
            AppLog.d("Exporting...")
        }
        else -> {
            AppLog.d("Export finished with code: $result")
            ExportBackupTask.showFinishToast(context, result)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(screenState: SettingsViewState, onEvent: (SettingsViewEvent) -> Unit, prefs: Preferences = KoinJavaComponent.getKoin().get()) {
    val context = LocalContext.current
    val exportDocumentRequest = rememberLauncherForActivityResult(contract = CreateDocument("application/json")) { uri ->
        if (uri == null) {
            AppLog.d("Create document cancelled")
        } else {
            onEvent(SettingsViewEvent.Export(uri))
        }
    }

    val importDocumentRequest = rememberLauncherForActivityResult(contract = ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            AppLog.d("Open document cancelled")
        } else {
            onEvent(SettingsViewEvent.Import(uri))
        }
    }

    Surface {
        Scaffold(
            topBar = {
                CenterAlignedTopAppBar(
                    title = { Text(text = stringResource(id = R.string.navdrawer_item_settings)) },
                    navigationIcon = {
                        IconButton(onClick = { onEvent(SettingsViewEvent.NavigateBack) }) {
                            Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(id = R.string.back))
                        }
                    },
                    actions = {
                        if (screenState.isProgressVisible) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .size(32.dp),
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                    },
                )
            },
        ) { contentPadding ->
            PreferencesScreen(
                modifier = Modifier.padding(contentPadding),
                preferences = screenState.items,
                placeholder = { item, _ ->
                    when (item.key) {
                        "icon-style" -> Preference(
                            item,
                            secondary = {
                                IconShapeSelector(
                                    pathMasks = stringArrayResource(id = R.array.adaptive_icon_style_paths_values),
                                    names = stringArrayResource(id = R.array.adaptive_icon_style_names),
                                    selected = prefs.iconShape,
                                    defaultSystemMask = prefs.defaultSystemMask,
                                    systemMaskName = stringResource(id = R.string.system),
                                    modifier = Modifier
                                        .padding(top = 8.dp)
                                        .fillMaxWidth(),
                                    onPathChange = { newPath -> onEvent(SettingsViewEvent.UpdateIconsShape(newPath)) }
                                )
                            },
                            onClick = { })
                        "update_frequency" -> {
                            if (!screenState.areNotificationsEnabled) {
                                Column(modifier = Modifier
                                    .padding(top = 16.dp)
                                    .border(width = 1.dp, color = MaterialTheme.colorScheme.primary, shape = MaterialTheme.shapes.medium)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                        text = stringResource(R.string.notifications_not_enabled),
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        textAlign = TextAlign.Center,
                                        style = MaterialTheme.typography.bodyLarge
                                    )
                                    Button(
                                        modifier = Modifier.padding(all = 4.dp),
                                        onClick = { onEvent(SettingsViewEvent.NotificationPermissionRequest) }
                                    ) {
                                        Text(text = stringResource(R.string.allow))
                                    }
                                }
                            }
                        }
                        else -> {}
                    }
                },
                onClick = { item ->
                    when (item.key) {
                        "export" -> exportDocumentRequest.launchOrToast(
                            context,
                            CreateDocument.Args(
                                "appwatcher-" + DbBackupManager.generateFileName(),
                                Uri.parse(DbBackupManager.defaultBackupDir.absolutePath),
                            )
                        )
                        "import" -> importDocumentRequest.launchOrToast(context, arrayOf("application/json", "text/plain", "*/*"))
                        "licenses" -> onEvent(SettingsViewEvent.OssLicenses)
                        "user-log" -> onEvent(SettingsViewEvent.OpenUserLog)
                        "refresh-history" -> onEvent(SettingsViewEvent.OpenRefreshHistory)
                        else -> onSettingsItemClick(prefs, item, onEvent)
                    }
                }
            )
        }
    }
}

/**
 * Some devices ship without a Storage Access Framework provider, so launching a document
 * picker throws instead of opening one. Tell the user rather than crashing.
 */
private fun <I> ActivityResultLauncher<I>.launchOrToast(context: Context, input: I) {
    try {
        launch(input)
    } catch (e: ActivityNotFoundException) {
        AppLog.e(e)
        context.showToast(ShowToastActionDefaults(resId = R.string.no_document_provider))
    }
}

fun onSettingsItemClick(prefs: Preferences, item: PreferenceItem, onEvent: (SettingsViewEvent) -> Unit) {
    fun updateListPreference(update: (Boolean) -> Unit) {
        val checked = (item as PreferenceItem.Switch).checked
        onEvent(SettingsViewEvent.UpdateListPreference(checked, update))
    }

    when (item.key) {
        "diagnostics-enabled" -> onEvent(SettingsViewEvent.DiagnosticToggle((item as PreferenceItem.Switch).checked))
        "drive_sync" -> onEvent(SettingsViewEvent.GDriveSyncToggle((item as PreferenceItem.Switch).checked))
        "drive-sync-now" -> onEvent(SettingsViewEvent.GDriveSyncNow)
        "update_frequency" -> onEvent(SettingsViewEvent.ChangeUpdatePolicy(
            frequency = (item as PreferenceItem.Pick).value.toInt(),
            isWifiOnly = prefs.isWifiOnly,
            isRequiresCharging = prefs.isRequiresCharging
        ))
        "wifi_only" -> {
            val useWifiOnly = (item as PreferenceItem.Switch).checked
            onEvent(SettingsViewEvent.ChangeUpdatePolicy(prefs.updatesFrequency, useWifiOnly, prefs.isRequiresCharging))
        }
        "requires-charging" -> {
            val requiresCharging = (item as PreferenceItem.Switch).checked
            onEvent(SettingsViewEvent.ChangeUpdatePolicy(prefs.updatesFrequency, prefs.isWifiOnly, requiresCharging))
        }
        Preferences.NOTIFY_INSTALLED_UPTODATE -> {
            prefs.isNotifyInstalledUpToDate = (item as PreferenceItem.Switch).checked
        }
        "notify-installed" -> {
            prefs.isNotifyInstalled = (item as PreferenceItem.Switch).checked
        }
        "notify-no-changes" -> {
            prefs.isNotifyNoChanges = (item as PreferenceItem.Switch).checked
        }
        "crash-reports" -> {
            onEvent(SettingsViewEvent.UpdateCrashReports((item as PreferenceItem.Switch).checked))
        }
        Preferences.PULL_TO_REFRESH -> {
            updateListPreference { prefs.enablePullToRefresh = it }
        }
        Preferences.SHOW_RECENT -> {
            updateListPreference { prefs.showRecent = it }
        }
        Preferences.SHOW_ON_DEVICE -> {
            updateListPreference { prefs.showOnDevice = it }
        }
        Preferences.SHOW_RECENTLY_DISCOVERED -> {
            updateListPreference { prefs.showRecentlyDiscovered = it }
        }
        "default-filter" -> {
            prefs.defaultMainFilterId = (item as PreferenceItem.Pick).value.toInt()
        }
        "icon-style" -> {
            onEvent(SettingsViewEvent.UpdateIconsShape((item as PreferenceItem.Pick).value))
        }
        "theme" -> {
            onEvent(SettingsViewEvent.UpdateTheme((item as PreferenceItem.Pick).value.toInt()))
        }
        "test-notification" -> {
            onEvent(SettingsViewEvent.TestNotification)
        }
        "db-cleanup" -> {
            onEvent(SettingsViewEvent.DbCleanup)
        }
    }
}

@Preview(showSystemUi = true, locale = "ru")
@Composable
private fun PreferencesScreenPreview() {
    val scope = rememberCoroutineScope()
    val items = listOf(
        PreferenceItem.Category(titleRes = R.string.category_updates),
        PreferenceItem.Pick(
            entriesRes = R.array.updates_frequency,
            entryValuesRes = R.array.updates_frequency_values,
            value = "3600",
            titleRes = R.string.pref_title_updates_frequency,
            summary = "Every 3600 minutes",
            key = "update_frequency",
            enabled = false
        ),
        PreferenceItem.Switch(
            checked = true,
            enabled = true,
            titleRes = R.string.menu_wifi_only,
            key = "wifi_only"
        ),
        PreferenceItem.Switch(
            checked = true,
            enabled = false,
            titleRes = R.string.menu_requires_charging,
            key = "requires-charging"
        ),

        PreferenceItem.Category(titleRes = R.string.pref_header_drive_sync),
        PreferenceItem.Switch(
            checked = false,
            enabled = true,
            titleRes = R.string.pref_title_drive_sync_enabled,
            summaryRes = R.string.pref_descr_drive_sync_enabled,
            summary = "",
            key = "drive_sync"
        ),
        PreferenceItem.Text(
            enabled = false,
            titleRes = R.string.pref_title_drive_sync_now,
            summary = "",
            key = "drive-sync-now"
        ),

        PreferenceItem.Category(titleRes = R.string.pref_header_backup),
        PreferenceItem.Text(
            titleRes = R.string.pref_title_export,
            summaryRes = R.string.pref_descr_export,
            key = "export"
        ),
        PreferenceItem.Text(
            titleRes = R.string.pref_title_import,
            summaryRes = R.string.pref_descr_import,
            key = "import"
        ),

        PreferenceItem.Category(titleRes = R.string.pref_header_interface),
        PreferenceItem.List(
            entries = R.array.themes,
            entryValues = 0,
            value = "0",
            titleRes = R.string.pref_title_theme,
            summaryRes = R.string.pref_descr_theme,
            key = "theme"
        ),
        PreferenceItem.Switch(
            checked = false,
            titleRes = R.string.pref_show_recent_title,
            summaryRes = R.string.pref_show_recent_descr,
            key = "show-recent"
        ),
        PreferenceItem.Switch(
            checked = true,
            titleRes = R.string.pref_show_ondevice_title,
            summaryRes = R.string.pref_show_ondevice_descr,
            key = "show-on-device"
        ),
        PreferenceItem.List(
            entries = R.array.filter_titles,
            entryValues = 0,
            value = "1",
            titleRes = R.string.pref_default_filter,
            summaryRes = R.string.pref_default_filter_summary,
            key = "default-filter"
        ),
        PreferenceItem.Switch(
            checked = false,
            titleRes = R.string.pref_pull_to_refresh,
            key = "pull-to-refresh"
        ),
        PreferenceItem.Placeholder(
            titleRes = R.string.adaptive_icon_style,
            summaryRes = R.string.adaptive_icon_style_summary,
            key = "icon-style"
        ),

        PreferenceItem.Category(titleRes = R.string.pref_privacy),
        PreferenceItem.Switch(
            checked = false,
            titleRes = R.string.crash_reports_title,
            summaryRes = R.string.crash_reports_descr,
            key = "crash-reports"
        ),

        PreferenceItem.Category(titleRes = R.string.pref_header_about),
        PreferenceItem.Text(
            titleRes = R.string.pref_title_about,
            summary = "12345566",
            key = "about"
        ),
        PreferenceItem.Text(
            titleRes = R.string.pref_title_opensource,
            summaryRes = R.string.pref_descr_opensource,
            key = "licenses"
        ),
        PreferenceItem.Text(
            titleRes = R.string.user_log,
            key = "user-log"
        )
    )
    val context = LocalContext.current
    AppTheme {
        Surface {
            SettingsScreen(
                screenState = SettingsViewState(
                    items = items,
                    areNotificationsEnabled = false,
                    isProgressVisible = true,
                    driveAccountRequest = null
                ),
                onEvent = { },
                prefs = Preferences(context, info.anodsplace.notification.NotificationManager.NoOp(), scope, DiagnosticAllowlist(emptySet()))
            )
        }
    }
}