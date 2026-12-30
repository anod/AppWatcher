package com.anod.appwatcher.details

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.SQLException
import android.graphics.drawable.BitmapDrawable
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.palette.graphics.Palette
import coil3.asDrawable
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.AuthTokenBlocking
import com.anod.appwatcher.accounts.AuthTokenStartIntent
import com.anod.appwatcher.accounts.CheckTokenResult
import com.anod.appwatcher.accounts.toAndroidAccount
import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.AppTagsTable
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.AppChange
import com.anod.appwatcher.database.entities.AppSource
import com.anod.appwatcher.database.entities.Tag
import com.anod.appwatcher.database.entities.fillBlankMetadata
import com.anod.appwatcher.database.entities.source
import com.anod.appwatcher.database.entities.toApp
import com.anod.appwatcher.database.entities.webUrl
import com.anod.appwatcher.releases.ReleaseWatchList
import com.anod.appwatcher.preferences.SelectedTheme
import com.anod.appwatcher.sync.SyncScheduler
import com.anod.appwatcher.tags.TagSnackbarAppInfo
import com.anod.appwatcher.utils.AppIconLoader
import com.anod.appwatcher.utils.BaseFlowViewModel
import com.anod.appwatcher.utils.PackageChangedReceiver
import com.anod.appwatcher.utils.PackageState
import com.anod.appwatcher.utils.androidVersions
import com.anod.appwatcher.utils.date.UploadDateParserCache
import com.anod.appwatcher.utils.forPlayStore
import com.anod.appwatcher.utils.isPackageEnabled
import com.anod.appwatcher.utils.prefs
import finsky.api.DfeApi
import finsky.api.Document
import finsky.api.isItemNotFoundError
import finsky.api.toDocument
import info.anodsplace.applog.AppLog
import info.anodsplace.framework.content.InstalledApps
import info.anodsplace.framework.content.ShowToastActionDefaults
import info.anodsplace.framework.content.StartActivityAction
import info.anodsplace.framework.content.forAppInfo
import info.anodsplace.framework.content.forUninstall
import info.anodsplace.framework.text.Html
import info.anodsplace.graphics.chooseDark
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

typealias TagMenuItem = Pair<Tag, Boolean>

sealed interface ChangelogLoadState {
    object Initial : ChangelogLoadState
    object RemoteError : ChangelogLoadState
    object Complete : ChangelogLoadState
}

sealed interface AppLoadingState {
    object Initial : AppLoadingState
    object Loaded : AppLoadingState
    object NotFound : AppLoadingState
}

sealed interface AppIconState {
    object Initial : AppIconState
    class Loaded(val drawable: BitmapDrawable) : AppIconState
    object Default : AppIconState
}

@Immutable
data class DetailsState(
    val appId: String,
    val rowId: Int,
    val detailsUrl: String,
    val appLoadingState: AppLoadingState = AppLoadingState.Initial,
    val app: App? = null,
    val isLocalApp: Boolean = false,
    val title: String = "",
    val appIconState: AppIconState = AppIconState.Initial,
    val palette: Palette? = null,
    val changelogState: ChangelogLoadState = ChangelogLoadState.Initial,
    val changelogs: List<AppChange> = emptyList(),
    val tagsMenuItems: List<TagMenuItem> = emptyList(),
    val customPrimaryColor: Int? = null,
    val document: Document? = null,
    val remoteVersionInfo: AppVersionInfo? = null,
    val remoteCallFinished: Boolean = false,
    val packageInfo: InstalledApps.Info = InstalledApps.Info(0, ""),
    val isPackageEnabled: Boolean,
    val isSystemInDarkTheme: Boolean = false,
    val theme: SelectedTheme = SelectedTheme()
) {
    val isWatched: Boolean
        get() = app != null && app.status != App.STATUS_DELETED && app.rowId > 0

    internal val source: AppSource get() = AppSource.fromId(appId)

    val canWatch: Boolean
        get() = when (source) {
            AppSource.PlayStore -> document != null
            AppSource.ReleaseFeed -> true
        }
}

private sealed interface DetailsSource {
    data object PlayStore : DetailsSource
    sealed class ReleaseFeed(val app: App) : DetailsSource {
        class Watch(app: App) : ReleaseFeed(app)
        class Preview(app: App) : ReleaseFeed(app)
    }
}

@Immutable
data class AppVersionInfo(val isBeta: Boolean, val installationSize: Long, val targetSdkVersion: Int, val starRating: Float,) {
    val androidVersion: String? = androidVersions[targetSdkVersion]
}

sealed interface DetailsAction {
    class StartActivity(override val intent: Intent) : DetailsAction, StartActivityAction
    class ShowTagSnackbar(val appInfo: TagSnackbarAppInfo) : DetailsAction
    object Dismiss : DetailsAction
    data object RequestNotifications : DetailsAction
    class Share(val app: App, val recentChange: AppChange, val url: String) : DetailsAction
    class ShowToast(@param:StringRes override val resId: Int) :
        ShowToastActionDefaults(resId),
        DetailsAction
}

private fun startActivityAction(intent: Intent): DetailsAction = DetailsAction.StartActivity(intent = intent)

private fun showToastAction(@StringRes resId: Int): DetailsAction = DetailsAction.ShowToast(resId = resId)

sealed interface DetailsEvent {
    class UpdateTag(val tagId: Int, val checked: Boolean) : DetailsEvent
    class OpenUrl(val url: String) : DetailsEvent
    object WatchAppToggle : DetailsEvent
    class NotificationPermission(val granted: Boolean) : DetailsEvent
    object LoadChangelog : DetailsEvent
    object ReloadChangelog : DetailsEvent
    object OnBackPressed : DetailsEvent
    object Share : DetailsEvent
    object Open : DetailsEvent
    object Uninstall : DetailsEvent
    object App : DetailsEvent
    data object OpenSource : DetailsEvent
    object Translate : DetailsEvent
}

class DetailsViewModel(app: App, isSystemInDarkTheme: Boolean): BaseFlowViewModel<DetailsState, DetailsEvent, DetailsAction>(), KoinComponent {

    class Factory(private val argApp: App, private val isSystemInDarkTheme: Boolean,) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T = DetailsViewModel(
            argApp,
            isSystemInDarkTheme,
        ) as T
    }

    private val context: Context by inject()
    private val database: AppsDatabase by inject()
    private val releaseWatchList: ReleaseWatchList by inject()
    private val source = when (app.source) {
        AppSource.PlayStore -> DetailsSource.PlayStore
        AppSource.ReleaseFeed -> if (app.rowId == -1) DetailsSource.ReleaseFeed.Preview(app) else DetailsSource.ReleaseFeed.Watch(app)
    }
    private var changelogJob: Job? = null
    private val authToken: AuthTokenBlocking by inject()
    private val uploadDateParserCache: UploadDateParserCache by inject()
    private val iconLoader: AppIconLoader by inject()
    private val packageManager: PackageManager by inject()
    private val packageChangedReceiver: PackageChangedReceiver by inject()
    private val dfeApi: DfeApi by inject()
    val installedApps: InstalledApps = InstalledApps.PackageManager(packageManager)

    init {
        val packageInfo = when (app.source) {
            AppSource.PlayStore -> installedApps.packageInfo(app.packageName)
            AppSource.ReleaseFeed -> PackageState.NotInstalled.packageInfo
        }
        viewState = DetailsState(
            appId = app.appId,
            rowId = app.rowId,
            detailsUrl = when (app.source) {
                AppSource.PlayStore -> if (app.detailsUrl.isNullOrEmpty()) App.createDetailsUrl(app.packageName) else app.detailsUrl
                AppSource.ReleaseFeed -> app.detailsUrl.orEmpty()
            },
            app = app,
            appIconState = if (app.iconUrl.isEmpty()) AppIconState.Default else AppIconState.Initial,
            title = app.title,
            isLocalApp = source == DetailsSource.PlayStore && app.rowId == -1,
            remoteCallFinished = app.source == AppSource.ReleaseFeed,
            packageInfo = packageInfo,
            isPackageEnabled = !packageInfo.isInstalled || packageManager.isPackageEnabled(app.packageName),
            isSystemInDarkTheme = isSystemInDarkTheme,
            theme = prefs.selectedTheme
        )

        if (app.iconUrl.isNotEmpty()) {
            loadAppIcon(app.iconUrl)
        }
        observeApp()
        viewModelScope.launch {
            prefs.selectedThemeFlow.collect { theme ->
                viewState = viewState.copy(theme = theme)
            }
        }
        if (source == DetailsSource.PlayStore) {
            viewModelScope.launch {
                packageChangedReceiver.observer
                    .filter { it.startsWith("${app.packageName}:") }
                    .collect {
                        refreshPackageState(app.packageName)
                    }
            }
        }
    }

    private fun refreshPackageState(packageName: String) {
        val packageInfo = installedApps.packageInfo(packageName)
        viewState = viewState.copy(
            packageInfo = packageInfo,
            isPackageEnabled = !packageInfo.isInstalled || packageManager.isPackageEnabled(packageName)
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeApp() {
        viewModelScope.launch {
            database.apps().observeApp(viewState.appId).collect { app ->
                if (source is DetailsSource.ReleaseFeed.Preview) {
                    // A search can be newer than the last sync. Only take watch state from Room.
                    val preview = when {
                        app == null || app.status == App.STATUS_DELETED -> source.app
                        else -> source.app.copy(rowId = app.rowId, status = app.status)
                    }
                    viewState = viewState.copy(
                        appLoadingState = AppLoadingState.Loaded,
                        rowId = preview.rowId,
                        app = preview
                    )
                    return@collect
                }
                val previousIconUrl = viewState.app?.iconUrl
                viewState = if (app == null && viewState.rowId == -1) {
                    AppLog.i("Show details for unwatched ${viewState.appId}", "DetailsView")
                    viewState.copy(
                        appLoadingState = AppLoadingState.Loaded,
                    )
                } else {
                    AppLog.i("Show details for watched ${viewState.appId}", "DetailsView")
                    viewState.copy(
                        appLoadingState = if (app == null) AppLoadingState.NotFound else AppLoadingState.Loaded,
                        app = app,
                        rowId = app?.rowId ?: -1
                    )
                }
                if (app != null && app.iconUrl.isNotEmpty() && app.iconUrl != previousIconUrl) {
                    loadAppIcon(app.iconUrl)
                }
            }
        }

        viewModelScope.launch {
            database.tags().observe().flatMapLatest { tags ->
                return@flatMapLatest database.appTags().forApp(viewState.appId).map { appTags ->
                    val appTagsList = appTags.map { it.tagId }
                    tags.map { TagMenuItem(it, appTagsList.contains(it.id)) }
                }
            }.collect { tagsMenuItems ->
                viewState = viewState.copy(tagsMenuItems = tagsMenuItems)
            }
        }
    }

    private fun loadAppIcon(iconUrl: String) {
        viewModelScope.launch {
            val drawable = iconLoader.get(iconUrl)?.asDrawable(context.resources) as? BitmapDrawable
            if (drawable == null) {
                viewState = viewState.copy(appIconState = AppIconState.Default)
                return@launch
            }
            val customPrimaryColor = withContext(Dispatchers.Default) {
                val palette = Palette.from(drawable.bitmap).generate()
                val darkSwatch = palette.chooseDark()
                darkSwatch?.rgb
            }
            viewState = viewState.copy(
                appIconState = AppIconState.Loaded(drawable = drawable),
                customPrimaryColor = customPrimaryColor ?: if (viewState.isSystemInDarkTheme) Color.Black.toArgb() else Color.White.toArgb()
            )
        }
    }

    override fun handleEvent(event: DetailsEvent) {
        when (event) {
            is DetailsEvent.UpdateTag -> changeTag(event.tagId, event.checked)
            DetailsEvent.WatchAppToggle -> {
                if (viewState.isWatched) {
                    viewModelScope.launch {
                        database.apps()
                            .updateStatus(rowId = viewState.rowId, App.STATUS_DELETED)
                    }
                } else {
                    when (source) {
                        DetailsSource.PlayStore -> watchApp()
                        is DetailsSource.ReleaseFeed -> watchReleaseFeed(source.app)
                    }
                }
            }

            is DetailsEvent.NotificationPermission -> {
                if (event.granted && prefs.useAutoSync) {
                    viewModelScope.launch { SyncScheduler(context).ensureScheduled(prefs) }
                } else if (!event.granted && prefs.notificationDisabledToastCount < 3) {
                    prefs.notificationDisabledToastCount++
                    emitAction(showToastAction(R.string.notifications_not_enabled))
                }
            }

            DetailsEvent.LoadChangelog, DetailsEvent.ReloadChangelog -> {
                if (changelogJob?.isActive == true) return
                if (event == DetailsEvent.ReloadChangelog) {
                    viewState = viewState.copy(changelogState = ChangelogLoadState.Initial)
                }
                changelogJob = viewModelScope.launch { loadChangelog() }
            }

            DetailsEvent.App ->
                emitAction(
                    startActivityAction(
                        intent = Intent().forAppInfo(viewState.appId),
                    )
                )

            DetailsEvent.OnBackPressed -> emitAction(DetailsAction.Dismiss)
            DetailsEvent.Open -> {
                if (!viewState.isPackageEnabled) {
                    emitAction(
                        startActivityAction(
                            intent = Intent().forAppInfo(viewState.appId),
                        )
                    )
                } else {
                    val launchIntent = packageManager.getLaunchIntentForPackage(viewState.appId)
                    if (launchIntent != null) {
                        emitAction(
                            startActivityAction(
                                intent = launchIntent,
                            )
                        )
                    }
                }
            }

            DetailsEvent.Share -> withAppUrl { app, url ->
                emitAction(DetailsAction.Share(app, viewState.changelogs.firstOrNull() ?: AppChange.empty, url))
            }

            DetailsEvent.Uninstall -> emitAction(
                startActivityAction(
                    intent = Intent().forUninstall(viewState.appId)
                )
            )

            DetailsEvent.OpenSource -> when (viewState.source) {
                AppSource.PlayStore -> emitAction(startActivityAction(Intent().forPlayStore(viewState.appId)))
                AppSource.ReleaseFeed -> withAppUrl { _, url -> emitAction(startActivityAction(Intent(Intent.ACTION_VIEW, url.toUri()))) }
            }

            DetailsEvent.Translate -> {
                val lang = Locale.getDefault().language
                val text = viewState.changelogs.firstOrNull()?.details ?: ""
                val encoded = URLEncoder.encode(Html.parse(text).toString(), "utf-8")
                emitAction(startActivityAction((Intent(Intent.ACTION_VIEW).apply {
                    data =
                        "https://translate.google.com/?sl=auto&tl=$lang&text=$encoded&op=translate".toUri()
                })))
            }

            is DetailsEvent.OpenUrl -> {
                if (viewState.source == AppSource.ReleaseFeed && event.url.toUri().scheme !in setOf("https", "http")) {
                    emitAction(showToastAction(R.string.problem_occurred))
                    return
                }
                emitAction(
                    action = startActivityAction(
                        Intent(
                            Intent.ACTION_VIEW,
                            event.url.toUri()
                        )
                    )
                )
            }
        }
    }

    private fun withAppUrl(action: (App, String) -> Unit) {
        val app = viewState.app
        val url = app?.webUrl
        if (app == null || url == null) {
            emitAction(showToastAction(R.string.problem_occurred))
        } else {
            action(app, url)
        }
    }

    private suspend fun loadChangelog() {
        when (source) {
            is DetailsSource.ReleaseFeed.Preview -> try {
                val changes = releaseWatchList.previewChanges(source.app)
                viewState = viewState.copy(changelogState = ChangelogLoadState.Complete, changelogs = changes)
            } catch (_: IOException) {
                viewState = viewState.copy(changelogState = ChangelogLoadState.RemoteError)
            }
            is DetailsSource.ReleaseFeed.Watch -> try {
                database.changelog().observeForApp(viewState.appId).distinctUntilChanged().collect { changes ->
                    viewState = viewState.copy(changelogState = ChangelogLoadState.Complete, changelogs = changes)
                }
            } catch (e: SQLException) {
                AppLog.e("loadChangelog", e)
                viewState = viewState.copy(changelogState = ChangelogLoadState.RemoteError)
            }
            DetailsSource.PlayStore -> loadPlayStoreChangelog(localChanges())
        }
    }

    private suspend fun localChanges(): List<AppChange> = try {
        if (viewState.appId.isBlank()) emptyList() else database.changelog().ofApp(viewState.appId)
    } catch (e: SQLException) {
        AppLog.e("loadChangelog", e)
        emptyList()
    }

    private suspend fun loadPlayStoreChangelog(localChanges: List<AppChange>) {
        val account = prefs.account?.toAndroidAccount()
        viewState = viewState.copy(
            changelogState = if (localChanges.isEmpty() || account == null) ChangelogLoadState.Initial else ChangelogLoadState.Complete,
            changelogs = localChanges
        )

        if (account != null) {
            var loadError = false
            try {
                if (authToken.checkToken(account) is CheckTokenResult.Success) {
                    try {
                        val document = dfeApi.details(viewState.detailsUrl).toDocument()
                        onRemoteDetailsFetched(localChanges, document)
                    } catch (e: Exception) {
                        loadError = true
                        AppLog.e("Cannot fetch details for ${viewState.appId} , detailsUrl: ${viewState.detailsUrl}", e)
                        if (e.isItemNotFoundError) {
                            clearStaleUpdateStatus()
                        }
                    }
                } else {
                    loadError = true
                    AppLog.e("Error retrieving token")
                }
            } catch (e: AuthTokenStartIntent) {
                loadError = true
                emitAction(startActivityAction(e.intent))
            } catch (e: Exception) {
                loadError = true
                AppLog.e("loadChangelog", e)
            }

            if (loadError) {
                viewState = viewState.copy(
                    changelogState = if (viewState.changelogState is ChangelogLoadState.Initial) ChangelogLoadState.RemoteError else viewState.changelogState,
                    remoteCallFinished = true
                )
            }
        }
    }

    private fun changeTag(tagId: Int, checked: Boolean) {
        viewModelScope.launch {
            if (checked) {
                database.appTags().delete(tagId, viewState.appId) > 0
            } else {
                AppTagsTable.Queries.insert(tagId, viewState.appId, database)
            }
        }
    }

    private fun watchReleaseFeed(app: App) {
        viewModelScope.launch {
            if (prefs.useAutoSync) SyncScheduler(context).ensureScheduled(prefs)
            val added = try {
                releaseWatchList.add(app)
            } catch (_: IOException) {
                emitAction(showToastAction(R.string.release_add_failed))
                return@launch
            }
            if (!added) {
                emitAction(showToastAction(R.string.app_already_added))
                return@launch
            }
            if (!prefs.areNotificationsEnabled && prefs.updatesFrequency > 0) {
                emitAction(DetailsAction.RequestNotifications)
            }
            emitAction(DetailsAction.ShowTagSnackbar(TagSnackbarAppInfo(app)))
        }
    }

    private fun watchApp() {
        viewModelScope.launch {
            val document = viewState.document
            val result = if (document == null) {
                AppListTable.ERROR_INSERT
            } else {
                val info = document.toApp(uploadDateParserCache)
                AppListTable.Queries.insertSafetly(info, database)
            }
            when (result) {
                AppListTable.ERROR_INSERT -> emitAction(action = showToastAction(resId = R.string.error_insert_app))
                AppListTable.ERROR_ALREADY_ADDED -> emitAction(action = showToastAction(resId = R.string.app_already_added))
                else -> emitAction(
                    DetailsAction.ShowTagSnackbar(
                        appInfo = TagSnackbarAppInfo(
                            app = document!!.toApp(uploadDateParserCache)
                        )
                    )
                )
            }
        }
    }

    private suspend fun onRemoteDetailsFetched(localChanges: List<AppChange>, document: Document?) {
        val appDetails = document?.appDetails

        viewState = if (appDetails != null) {
            val recentChange = AppChange(
                viewState.appId,
                appDetails.versionCode,
                appDetails.versionString,
                appDetails.recentChangesHtml ?: "",
                appDetails.uploadDate,
                false
            )

            repairBlankMetadataIfNeeded(document)

            viewState.copy(
                document = document,
                changelogs = mergeChangelogs(localChanges, recentChange),
                changelogState = ChangelogLoadState.Complete,
                app = if (viewState.rowId == -1) document.toApp(uploadDateParserCache) else viewState.app,
                title = viewState.app?.title ?: viewState.title,
                remoteCallFinished = true,
                remoteVersionInfo = AppVersionInfo(
                    isBeta = when {
                        appDetails.testingProgramInfo.subscribed -> true
                        appDetails.testingProgramInfo.subscribedAndInstalled -> true
                        else -> false
                    },
                    installationSize = appDetails.fileList.sumOf { it.compressedSize },
                    targetSdkVersion = appDetails.targetSdkVersion,
                    starRating = document.rating.starRating
                )
            )
        } else {
            viewState.copy(
                changelogState = ChangelogLoadState.Complete,
                remoteCallFinished = true,
            )
        }

        appDetails?.fileList?.forEachIndexed { index, fileMetadata ->
            AppLog.d("FileList #$index " +
                "compressedSize: ${Formatter.formatShortFileSize(context, fileMetadata.compressedSize)} " +
                "size: ${Formatter.formatShortFileSize(context, fileMetadata.size)} " +
                "metadata: $fileMetadata")
        }

        viewState.remoteVersionInfo?.installationSize?.also {
            AppLog.d("FileList Sum compressedSize: ${Formatter.formatShortFileSize(context, it)}")
        }
    }

    /**
     * Self-heal a watched app row whose cached title/creator/icon/details URL were left blank
     * by an earlier sparse `?au=1` update-check response (see [preserveCachedMetadata], which
     * only prevents *future* clobbering). The details screen fetches full, non-sparse Play
     * details, so use it to fill in any currently-blank fields without touching values that
     * are already present.
     */
    private suspend fun repairBlankMetadataIfNeeded(document: Document) {
        val app = viewState.app ?: return
        if (app.rowId == -1) {
            return
        }
        val hasBlankMetadata = app.title.isBlank() || app.creator.isBlank() ||
            app.iconUrl.isBlank() || app.detailsUrl.isNullOrBlank()
        if (!hasBlankMetadata) {
            return
        }
        val fresh = document.toApp(uploadDateParserCache)
        val repaired = app.fillBlankMetadata(fresh)
        if (repaired == app) {
            return
        }
        database.apps().updateMetadata(
            rowId = app.rowId,
            title = repaired.title,
            creator = repaired.creator,
            iconUrl = repaired.iconUrl,
            detailsUrl = repaired.detailsUrl
        )
    }

    /**
     * Play answered with its definitive `Item not found` error for a watched app, so the app is
     * delisted or otherwise unavailable. Bulk update-check metadata may still have marked it as
     * updated; drop that stale flag so an unavailable app is not shown as having an update.
     */
    private suspend fun clearStaleUpdateStatus() {
        val app = viewState.app ?: return
        if (app.rowId == -1 || app.status != App.STATUS_UPDATED) {
            return
        }
        AppLog.i(
            "Clearing update status for unavailable app ${app.appId}",
            "DetailsView"
        )
        database.apps().clearUpdateStatus(rowId = app.rowId)
    }

    private fun mergeChangelogs(localChanges: List<AppChange>, recentChange: AppChange): List<AppChange> = when {
        localChanges.isEmpty() -> {
            if (!recentChange.isEmpty) {
                listOf(recentChange)
            } else {
                listOf()
            }
        }

        localChanges.first().versionCode == recentChange.versionCode -> {
            listOf(recentChange, *localChanges.subList(1, localChanges.size).toTypedArray())
        }

        else -> {
            if (recentChange.isEmpty) {
                localChanges
            } else {
                listOf(recentChange, *localChanges.toTypedArray())
            }
        }
    }
}