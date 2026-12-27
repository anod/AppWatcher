package com.anod.appwatcher.search

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import com.anod.appwatcher.R
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.github.GitHubRepository
import com.anod.appwatcher.github.GitHubWatchList
import com.anod.appwatcher.github.RepositoryImport
import com.anod.appwatcher.github.parseRepositories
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

sealed class GitHubDialogState {
    data class Entry(val text: String, val message: String) : GitHubDialogState()
    data class Reading(val uri: String) : GitHubDialogState()
    internal data class Review(
        val repositories: ImmutableList<GitHubRepository>,
        val watched: ImmutableSet<String>,
        val selected: PersistentSet<String>,
        val message: String,
        val busy: Boolean
    ) : GitHubDialogState() {
        val allWatched: Boolean get() = watched.size == repositories.size
    }
}

internal suspend fun RepositoryImport.importPreview(context: Context, database: AppsDatabase): GitHubDialogState {
    if (repositories.isEmpty()) return GitHubDialogState.Entry("", context.getString(R.string.github_invalid))
    val ids = repositories.map { it.id }
    val watched = database.apps().loadRowIds(ids).map { it.packageName }.toPersistentSet()
    return GitHubDialogState.Review(
        repositories = repositories.toPersistentList(),
        watched = watched,
        selected = (ids - watched).toPersistentSet(),
        message = if (skipped > 0) context.getString(R.string.github_import_preview, skipped) else "",
        busy = false
    )
}

internal sealed interface GitHubDialogEvent {
    class Input(val text: String) : GitHubDialogEvent
    class Toggle(val id: String) : GitHubDialogEvent
    class ImportObtainium(val uri: Uri) : GitHubDialogEvent
    data object Add : GitHubDialogEvent
    class NotificationPermission(val granted: Boolean) : GitHubDialogEvent
}

internal sealed interface GitHubDialogAction {
    data object RequestNotifications : GitHubDialogAction
    class Message(val text: String) : GitHubDialogAction
    data object Added : GitHubDialogAction
}

internal class GitHubDialogViewModel(initialState: GitHubDialogState) : BaseFlowViewModel<GitHubDialogState, GitHubDialogEvent, GitHubDialogAction>(), KoinComponent {
    private val context: Context by inject()
    private val database: AppsDatabase by inject()
    private val gitHubWatchList: GitHubWatchList by inject()

    init {
        viewState = initialState
        if (initialState is GitHubDialogState.Reading) importObtainium(initialState.uri.toUri())
    }

    override fun handleEvent(event: GitHubDialogEvent) {
        when (event) {
            is GitHubDialogEvent.Input -> viewState = GitHubDialogState.Entry(event.text, "")
            is GitHubDialogEvent.Toggle -> {
                val review = viewState
                if (review !is GitHubDialogState.Review || review.busy || event.id in review.watched) return
                val selected = review.selected
                viewState = review.copy(selected = if (event.id in selected) selected.remove(event.id) else selected.add(event.id))
            }
            is GitHubDialogEvent.ImportObtainium -> importObtainium(event.uri)
            GitHubDialogEvent.Add -> addGitHub()
            is GitHubDialogEvent.NotificationPermission -> viewModelScope.launch {
                if (!event.granted && prefs.notificationDisabledToastCount < 3) {
                    emitAction(GitHubDialogAction.Message(context.getString(R.string.notifications_not_enabled)))
                    prefs.notificationDisabledToastCount++
                }
                finishAddition()
            }
        }
    }

    private fun importObtainium(uri: Uri) {
        viewState = GitHubDialogState.Reading(uri.toString())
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
                GitHubDialogState.Entry("", context.getString(R.string.failed_to_read_file))
            } catch (_: SecurityException) {
                GitHubDialogState.Entry("", context.getString(R.string.failed_to_read_file))
            }
        }
    }

    private fun addGitHub() {
        val dialog = viewState
        if (dialog !is GitHubDialogState.Review || dialog.busy || dialog.selected.isEmpty()) return
        viewState = dialog.copy(busy = true, message = "")
        viewModelScope.launch {
            val failed = mutableListOf<String>()
            var added = 0
            var duplicates = 0
            for (repository in dialog.repositories) {
                if (repository.id !in dialog.selected) continue
                try {
                    if (gitHubWatchList.add(repository)) added++ else duplicates++
                } catch (_: IOException) {
                    failed.add(repository.id)
                }
            }
            val message = when {
                dialog.selected.size == 1 && failed.isNotEmpty() -> context.getString(R.string.github_add_failed)
                added == 0 && failed.isEmpty() -> context.getString(R.string.app_already_added)
                else -> context.getString(R.string.github_add_result, added, duplicates, failed.size)
            }
            if (added > 0 && failed.isEmpty()) {
                emitAction(GitHubDialogAction.Message(message))
            } else {
                viewState = dialog.copy(
                    selected = failed.toPersistentSet(),
                    watched = (dialog.watched + (dialog.selected - failed.toSet())).toPersistentSet(),
                    message = message
                )
            }
            if (added > 0) {
                if (!prefs.areNotificationsEnabled && prefs.updatesFrequency > 0) {
                    emitAction(GitHubDialogAction.RequestNotifications)
                } else {
                    finishAddition()
                }
            }
        }
    }

    private suspend fun finishAddition() {
        if (prefs.useAutoSync) SyncScheduler(context).ensureScheduled(prefs)
        val review = viewState
        if (review is GitHubDialogState.Review && review.busy) emitAction(GitHubDialogAction.Added)
    }
}