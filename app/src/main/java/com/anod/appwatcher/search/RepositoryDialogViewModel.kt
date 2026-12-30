package com.anod.appwatcher.search

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import com.anod.appwatcher.R
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.releases.ReleaseRepository
import com.anod.appwatcher.releases.ReleaseWatchList
import com.anod.appwatcher.releases.RepositoryImport
import com.anod.appwatcher.releases.parseRepositories
import com.anod.appwatcher.sync.SyncScheduler
import com.anod.appwatcher.utils.BaseFlowViewModel
import com.anod.appwatcher.utils.prefs
import java.io.IOException
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.buffer
import okio.source
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

sealed class RepositoryDialogState {
    data class Entry(val text: String, val message: String) : RepositoryDialogState()
    data class Reading(val uri: String) : RepositoryDialogState()
    internal data class Review(
        val repositories: ImmutableList<ReleaseRepository>,
        val watched: ImmutableSet<String>,
        val selected: PersistentSet<String>,
        val message: String,
        val busy: Boolean
    ) : RepositoryDialogState() {
        val allWatched: Boolean get() = watched.size == repositories.size
    }
}

internal suspend fun RepositoryImport.importPreview(context: Context, database: AppsDatabase): RepositoryDialogState {
    if (repositories.isEmpty()) return RepositoryDialogState.Entry("", context.getString(R.string.release_invalid))
    val ids = repositories.map { it.id }
    val watched = database.apps().loadRowIds(ids).map { it.packageName }.toPersistentSet()
    return RepositoryDialogState.Review(
        repositories = repositories.toPersistentList(),
        watched = watched,
        selected = (ids - watched).toPersistentSet(),
        message = if (skipped > 0) context.getString(R.string.release_import_preview, skipped) else "",
        busy = false
    )
}

internal sealed interface RepositoryDialogEvent {
    class Input(val text: String) : RepositoryDialogEvent
    class Toggle(val id: String) : RepositoryDialogEvent
    class ImportObtainium(val uri: Uri) : RepositoryDialogEvent
    data object Add : RepositoryDialogEvent
    class NotificationPermission(val granted: Boolean) : RepositoryDialogEvent
}

internal sealed interface RepositoryDialogAction {
    data object RequestNotifications : RepositoryDialogAction
    class Message(val text: String) : RepositoryDialogAction
    data object Added : RepositoryDialogAction
}

internal class RepositoryDialogViewModel(initialState: RepositoryDialogState) : BaseFlowViewModel<RepositoryDialogState, RepositoryDialogEvent, RepositoryDialogAction>(), KoinComponent {
    private val context: Context by inject()
    private val database: AppsDatabase by inject()
    private val releaseWatchList: ReleaseWatchList by inject()

    init {
        viewState = initialState
        if (initialState is RepositoryDialogState.Reading) importObtainium(initialState.uri.toUri())
    }

    override fun handleEvent(event: RepositoryDialogEvent) {
        when (event) {
            is RepositoryDialogEvent.Input -> viewState = RepositoryDialogState.Entry(event.text, "")
            is RepositoryDialogEvent.Toggle -> {
                val review = viewState
                if (review !is RepositoryDialogState.Review || review.busy || event.id in review.watched) return
                val selected = review.selected
                viewState = review.copy(selected = if (event.id in selected) selected.remove(event.id) else selected.add(event.id))
            }
            is RepositoryDialogEvent.ImportObtainium -> importObtainium(event.uri)
            RepositoryDialogEvent.Add -> addRepositories()
            is RepositoryDialogEvent.NotificationPermission -> viewModelScope.launch {
                if (!event.granted && prefs.notificationDisabledToastCount < 3) {
                    emitAction(RepositoryDialogAction.Message(context.getString(R.string.notifications_not_enabled)))
                    prefs.notificationDisabledToastCount++
                }
                if (prefs.useAutoSync) SyncScheduler(context).ensureScheduled(prefs)
                finishAddition()
            }
        }
    }

    private fun importObtainium(uri: Uri) {
        viewState = RepositoryDialogState.Reading(uri.toString())
        viewModelScope.launch {
            viewState = try {
                withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open export")
                    stream.source().buffer().use {
                        if (it.request(8L * 1024 * 1024 + 1)) throw IOException("Export too large")
                        parseRepositories(it.readUtf8())
                    }
                }.importPreview(context, database)
            } catch (_: IOException) {
                RepositoryDialogState.Entry("", context.getString(R.string.failed_to_read_file))
            } catch (_: SecurityException) {
                RepositoryDialogState.Entry("", context.getString(R.string.failed_to_read_file))
            }
        }
    }

    private fun addRepositories() {
        val dialog = viewState
        if (dialog !is RepositoryDialogState.Review || dialog.busy || dialog.selected.isEmpty()) return
        viewState = dialog.copy(busy = true, message = "")
        viewModelScope.launch {
            if (prefs.useAutoSync) SyncScheduler(context).ensureScheduled(prefs)
            val (added, duplicates, failed) = releaseWatchList.addAll(dialog.repositories.filter { it.id in dialog.selected })
            val message = when {
                dialog.selected.size == 1 && failed.isNotEmpty() -> context.getString(R.string.release_add_failed)
                added == 0 && failed.isEmpty() -> context.getString(R.string.app_already_added)
                else -> context.getString(R.string.release_add_result, added, duplicates, failed.size)
            }
            if (added > 0 && failed.isEmpty()) {
                emitAction(RepositoryDialogAction.Message(message))
            } else {
                viewState = dialog.copy(
                    selected = failed.toPersistentSet(),
                    watched = (dialog.watched + (dialog.selected - failed)).toPersistentSet(),
                    message = message
                )
            }
            if (added > 0) {
                if (!prefs.areNotificationsEnabled && prefs.updatesFrequency > 0) {
                    emitAction(RepositoryDialogAction.RequestNotifications)
                } else {
                    finishAddition()
                }
            }
        }
    }

    private fun finishAddition() {
        val review = viewState
        if (review is RepositoryDialogState.Review && review.busy) emitAction(RepositoryDialogAction.Added)
    }
}