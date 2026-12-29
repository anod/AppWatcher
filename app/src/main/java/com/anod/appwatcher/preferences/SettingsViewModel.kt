package com.anod.appwatcher.preferences

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.navigation3.runtime.NavKey
import androidx.work.ExistingWorkPolicy
import androidx.work.Operation
import com.anod.appwatcher.R
import com.anod.appwatcher.backup.ExportBackupTask
import com.anod.appwatcher.backup.ImportBackupTask
import com.anod.appwatcher.backup.gdrive.DriveSignInResult
import com.anod.appwatcher.backup.gdrive.DriveSyncProblems
import com.anod.appwatcher.backup.gdrive.GDriveSync
import com.anod.appwatcher.backup.gdrive.UploadServiceContentObserver
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.Cleanup
import com.anod.appwatcher.diagnostics.DiagnosticRecorder
import com.anod.appwatcher.navigation.SceneNavKey
import com.anod.appwatcher.sync.SyncNotification
import com.anod.appwatcher.sync.SyncScheduler
import com.anod.appwatcher.sync.UpdatedApp
import com.anod.appwatcher.utils.BaseFlowViewModel
import com.anod.appwatcher.utils.prefs
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.oss.licenses.v2.OssLicensesMenuActivity
import info.anodsplace.applog.AppLog
import info.anodsplace.compose.PreferenceItem
import info.anodsplace.context.ApplicationContext
import info.anodsplace.framework.content.ShowToastActionDefaults
import info.anodsplace.framework.content.StartActivityAction
import info.anodsplace.framework.content.forAppInfo
import info.anodsplace.notification.NotificationManager
import info.anodsplace.playservices.GooglePlayServices
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf

@Immutable
data class SettingsViewState(
    val items: List<PreferenceItem>,
    val isProgressVisible: Boolean,
    val areNotificationsEnabled: Boolean,
    val driveAccountRequest: Int?
)

sealed interface SettingsViewEvent {
    class Export(val uri: Uri) : SettingsViewEvent
    class Import(val uri: Uri) : SettingsViewEvent
    class UpdateIconsShape(val newPath: String) : SettingsViewEvent
    class GDriveSyncToggle(val checked: Boolean) : SettingsViewEvent
    object GDriveSyncNow : SettingsViewEvent
    class GDriveAccountResult(val request: Int, val result: DriveSignInResult) : SettingsViewEvent
    class GDriveAuthorizationResult(val generation: Int, val resultCode: Int) : SettingsViewEvent
    class ChangeUpdatePolicy(val frequency: Int, val isWifiOnly: Boolean, val isRequiresCharging: Boolean) : SettingsViewEvent
    class UpdateCrashReports(val checked: Boolean) : SettingsViewEvent
    class UpdateListPreference(val checked: Boolean, val update: (Boolean) -> Unit) : SettingsViewEvent
    class UpdateTheme(val newTheme: Int) : SettingsViewEvent
    object NavigateBack : SettingsViewEvent
    object TestNotification : SettingsViewEvent
    object OssLicenses : SettingsViewEvent
    object OpenUserLog : SettingsViewEvent
    object OpenRefreshHistory : SettingsViewEvent
    object NotificationPermissionRequest : SettingsViewEvent
    class NotificationPermissionResult(val granted: Boolean) : SettingsViewEvent
    object ShowAppSettings : SettingsViewEvent
    object CheckNotificationPermission : SettingsViewEvent
    object DbCleanup : SettingsViewEvent
    data class DiagnosticToggle(val checked: Boolean) : SettingsViewEvent
}

sealed interface SettingsViewAction {
    data object NavigateBack : SettingsViewAction
    data class StartActivity(override val intent: Intent) : SettingsViewAction, StartActivityAction
    class ShowToast(@StringRes resId: Int = 0, text: String = "", length: Int = Toast.LENGTH_SHORT) :
        ShowToastActionDefaults(resId, text, length),
        SettingsViewAction
    class GDriveErrorIntent(val intent: Intent, val generation: Int) : SettingsViewAction
    object RequestNotificationPermission : SettingsViewAction
    class ExportResult(val result: Int) : SettingsViewAction
    class ImportResult(val result: Int) : SettingsViewAction
    data class NavigateTo(val navKey: NavKey) : SettingsViewAction
}

private fun showToastAction(@StringRes resId: Int = 0, text: String = "", length: Int = Toast.LENGTH_SHORT): SettingsViewAction = SettingsViewAction.ShowToast(
    resId = resId,
    text = text,
    length = length
)

private const val DRIVE_ACCOUNT_REQUEST = "driveAccountRequest"

class SettingsViewModel(private val savedState: SavedStateHandle) :
    BaseFlowViewModel<SettingsViewState, SettingsViewEvent, SettingsViewAction>(), KoinComponent {
    private val application: Application by inject()
    private val playServices: GooglePlayServices = GooglePlayServices(application)
    private val appScope: CoroutineScope by inject()
    private val context: Context by inject()
    private val notificationManager: NotificationManager by inject()
    private val diagnostics: DiagnosticRecorder by inject()
    private val driveSyncProblems: DriveSyncProblems by inject()

    init {
        val request = savedState.get<Int>(DRIVE_ACCOUNT_REQUEST)?.takeIf(driveSyncProblems::isCurrentSelection)
        viewState = SettingsViewState(
            items = preferenceItems(prefs, request != null, playServices, application, diagnostics.state.value),
            isProgressVisible = request != null,
            areNotificationsEnabled = notificationManager.areNotificationsEnabled,
            driveAccountRequest = request
        )
        viewModelScope.launch {
            try {
                diagnostics.refresh()
            } catch (_: IOException) {
            }
        }
        viewModelScope.launch {
            merge(diagnostics.state, prefs.changes).collect {
                viewState = viewState.copy(items = preferenceItems(prefs, viewState.isProgressVisible, playServices, application, diagnostics.state.value))
            }
        }
    }

    override fun handleEvent(event: SettingsViewEvent) {
        when (event) {
            is SettingsViewEvent.DiagnosticToggle -> viewModelScope.launch {
                if (!diagnostics.setEnabled(event.checked)) emitAction(showToastAction(R.string.diagnostics_error))
            }
            is SettingsViewEvent.ChangeUpdatePolicy -> changeUpdatePolicy(event.frequency, event.isWifiOnly, event.isRequiresCharging)
            is SettingsViewEvent.Export -> {
                appScope.launch {
                    export(event.uri).collect { result ->
                        viewState = viewState.copy(isProgressVisible = result == -1)
                        emitAction(SettingsViewAction.ExportResult(result))
                    }
                }
            }
            is SettingsViewEvent.Import -> {
                appScope.launch {
                    import(event.uri).collect { result ->
                        viewState = viewState.copy(isProgressVisible = result == -1)
                        emitAction(SettingsViewAction.ImportResult(result))
                    }
                }
            }
            SettingsViewEvent.GDriveSyncNow -> gDriveSyncNow()
            is SettingsViewEvent.GDriveSyncToggle -> gDriveSyncToggle(event.checked)
            SettingsViewEvent.NavigateBack -> emitAction(SettingsViewAction.NavigateBack)
            SettingsViewEvent.OpenRefreshHistory -> emitAction(
                SettingsViewAction.NavigateTo(
                    navKey = SceneNavKey.RefreshHistory
                )
            )

            SettingsViewEvent.OpenUserLog -> emitAction(
                SettingsViewAction.NavigateTo(
                    navKey = SceneNavKey.UserLog
                )
            )

            SettingsViewEvent.OssLicenses -> {
                AppLog.i("Open source licenses selected", "Settings")
                emitAction(
                    SettingsViewAction.StartActivity(
                        Intent(application, OssLicensesMenuActivity::class.java),
                    )
                )
            }
            is SettingsViewEvent.UpdateListPreference -> {
                event.update(event.checked)
                viewState = viewState.copy(
                    items = preferenceItems(prefs, inProgress = viewState.isProgressVisible, playServices, application, diagnostics.state.value)
                )
            }
            SettingsViewEvent.TestNotification -> testNotification()
            is SettingsViewEvent.UpdateCrashReports -> updateCrashReports(event.checked)
            is SettingsViewEvent.UpdateIconsShape -> updateIconsShape(event.newPath)
            is SettingsViewEvent.UpdateTheme -> updateTheme(event.newTheme)
            SettingsViewEvent.NotificationPermissionRequest -> {
                emitAction(SettingsViewAction.RequestNotificationPermission)
            }
            is SettingsViewEvent.NotificationPermissionResult -> {
                viewState = viewState.copy(
                    areNotificationsEnabled = prefs.areNotificationsEnabled,
                    items = preferenceItems(prefs, inProgress = false, playServices, application, diagnostics.state.value)
                )
            }
            SettingsViewEvent.ShowAppSettings -> emitAction(
                SettingsViewAction.StartActivity(
                    intent = Intent().forAppInfo(application.packageName),
                )
            )
            SettingsViewEvent.CheckNotificationPermission -> {
                val areNotificationsEnabled = prefs.areNotificationsEnabled
                if (areNotificationsEnabled != viewState.areNotificationsEnabled) {
                    viewState = viewState.copy(
                        areNotificationsEnabled = prefs.areNotificationsEnabled,
                        items = preferenceItems(prefs, inProgress = false, playServices, application, diagnostics.state.value)
                    )
                }
            }

            SettingsViewEvent.DbCleanup -> {
                viewModelScope.launch {
                    Cleanup(prefs, database = get()).perform(System.currentTimeMillis())
                }
            }
            is SettingsViewEvent.GDriveAccountResult -> onDriveAccountResult(event)
            is SettingsViewEvent.GDriveAuthorizationResult -> if (driveSyncProblems.isSessionActive(event.generation)) {
                if (event.resultCode == Activity.RESULT_OK) {
                    driveSyncProblems.clear()
                    emitAction(showToastAction(resId = R.string.gdrive_connected))
                } else if (event.resultCode != Activity.RESULT_CANCELED) {
                    emitAction(showToastAction(resId = R.string.sync_error))
                }
            }
        }
    }

    private fun import(srcUri: Uri) = flow {
        emit(-1)
        val task = get<ImportBackupTask>()
        emit(task.execute(srcUri))
    }

    private fun export(dstUri: Uri) = flow {
        emit(-1)
        val task = get<ExportBackupTask>()
        emit(task.execute(dstUri))
    }

    private fun gDriveSyncToggle(checked: Boolean) {
        if (checked && viewState.driveAccountRequest != null) return
        if (!checked) {
            driveSyncProblems.disable()
            val observer = get<UploadServiceContentObserver>()
            get<AppsDatabase>().invalidationTracker.removeObserver(observer)
            observer.cancel()
        }
        updateDriveRequest(if (checked) driveSyncProblems.beginAccountSelection() else null)
    }

    private fun updateDriveRequest(request: Int?) {
        savedState[DRIVE_ACCOUNT_REQUEST] = request
        viewState = viewState.copy(
            driveAccountRequest = request,
            isProgressVisible = request != null,
            items = preferenceItems(prefs, request != null, playServices, application, diagnostics.state.value)
        )
    }

    fun canLaunchDriveIntent(action: SettingsViewAction.GDriveErrorIntent): Boolean =
        driveSyncProblems.isSessionActive(action.generation)

    private fun onDriveAccountResult(event: SettingsViewEvent.GDriveAccountResult) {
        if (viewState.driveAccountRequest != event.request) return
        when (val result = event.result) {
            is DriveSignInResult.Connected -> if (driveSyncProblems.accountSelected(event.request, result.account)) {
                val observer = get<UploadServiceContentObserver>()
                val invalidationTracker = get<AppsDatabase>().invalidationTracker
                invalidationTracker.removeObserver(observer)
                invalidationTracker.addObserver(observer)
                observer.schedule(ExistingWorkPolicy.REPLACE)
                emitAction(showToastAction(resId = R.string.gdrive_connected))
            }
            is DriveSignInResult.Failed -> {
                AppLog.w("Google Drive sign-in failed: status=${result.code}", "SettingsViewModel")
                val message = when (result.code) {
                    CommonStatusCodes.INVALID_ACCOUNT -> R.string.no_gdrive_account
                    CommonStatusCodes.NETWORK_ERROR -> R.string.check_connection
                    else -> R.string.google_drive_sync_failed
                }
                emitAction(showToastAction(resId = message))
            }
            DriveSignInResult.Canceled -> Unit
        }
        updateDriveRequest(null)
    }

    private fun gDriveSyncNow() {
        if (!prefs.isDriveSyncEnabled) return
        if (prefs.isDriveAccountSignInRequired) {
            gDriveSyncToggle(true)
            return
        }
        val session = driveSyncProblems.syncSession("SettingsViewModel") ?: return
        appScope.launch {
            try {
                viewState = viewState.copy(isProgressVisible = true)
                emitAction(showToastAction(resId = R.string.sync_start))
                val completed = driveSyncProblems.runSync(session) { account ->
                    get<GDriveSync> { parametersOf(account) }.doSync()
                }
                if (completed) emitAction(showToastAction(resId = R.string.sync_finish))
            } catch (e: CancellationException) {
                throw e
            } catch (e: GDriveSync.SyncError) {
                val resolution = e.error?.intent
                if (!driveSyncProblems.isSessionActive(session.generation)) return@launch
                emitAction(showToastAction(resId = R.string.sync_error))
                if (resolution != null) {
                    AppLog.w("Google Drive sync requires interactive sign in", "SettingsViewModel")
                    emitAction(SettingsViewAction.GDriveErrorIntent(resolution, generation = session.generation))
                } else if (!driveSyncProblems.handle(e, "SettingsViewModel", session.generation)) {
                    AppLog.e(e)
                }
            } catch (e: Exception) {
                AppLog.e(e)
                emitAction(showToastAction(resId = R.string.sync_error))
            } finally {
                viewState = viewState.copy(
                    isProgressVisible = false,
                    items = preferenceItems(prefs, inProgress = false, playServices, application, diagnostics.state.value)
                )
            }
        }
    }

    private fun changeUpdatePolicy(frequency: Int, isWifiOnly: Boolean, isRequiresCharging: Boolean) {
        prefs.updatesFrequency = frequency
        prefs.isWifiOnly = isWifiOnly
        prefs.isRequiresCharging = isRequiresCharging

        val useAutoSync = prefs.useAutoSync

        appScope.launch {
            viewState = viewState.copy(
                items = preferenceItems(prefs, inProgress = viewState.isProgressVisible, playServices, application, diagnostics.state.value)
            )
            if (useAutoSync) {
                SyncScheduler(context).schedule(
                    prefs.isRequiresCharging,
                    prefs.isWifiOnly,
                    prefs.updatesFrequency.toLong(),
                    true
                ).first { it !is Operation.State.IN_PROGRESS }
            } else {
                SyncScheduler(context).cancel().first { it !is Operation.State.IN_PROGRESS }
            }
        }
    }

    private fun updateTheme(newThemeIndex: Int) {
        if (prefs.themeIndex == newThemeIndex) {
            return
        }
        prefs.themeIndex = newThemeIndex
        viewState = viewState.copy(
            items = preferenceItems(prefs, inProgress = viewState.isProgressVisible, playServices, application, diagnostics.state.value)
        )
    }

    private fun updateIconsShape(newIconShape: String) {
        if (prefs.iconShape == newIconShape) {
            return
        }
        prefs.iconShape = newIconShape
    }

    private fun updateCrashReports(checked: Boolean) {
        prefs.collectCrashReports = checked
    }

    private fun testNotification() {
        SyncNotification(ApplicationContext(context), get()).show(listOf(
            UpdatedApp(
                packageName = "com.anod.appwatcher",
                title = "Test",
                installedVersionCode = 25,
                installedEnabled = true,
                isNewUpdate = true,
                recentChanges = "Test notification",
                uploadDate = "Now",
                uploadTime = System.currentTimeMillis(),
                versionNumber = 27,
            )
        ))
    }
}