package com.anod.appwatcher.search

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import com.anod.appwatcher.R
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.Tag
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
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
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
        val busy: Boolean,
        val tags: ImmutableList<Tag>,
        val selectedTags: PersistentSet<Int>,
        val showTags: Boolean,
        val selectionMode: Boolean,
        val title: String,
        val fileName: String
    ) : GitHubDialogState() {
        val allSelected: Boolean get() = selected.size == repositories.size - watched.size
    }
}

internal suspend fun RepositoryImport.importPreview(context: Context, database: AppsDatabase, fileName: String?): GitHubDialogState {
    if (repositories.isEmpty()) return GitHubDialogState.Entry("", context.getString(R.string.github_invalid))
    val ids = repositories.map { it.id }
    val watched = database.apps().loadRowIds(ids).map { it.packageName }.toPersistentSet()
    return GitHubDialogState.Review(
        repositories = repositories.toPersistentList(),
        watched = watched,
        selected = persistentSetOf(),
        message = if (skipped > 0) context.getString(R.string.github_import_preview, skipped) else "",
        busy = false,
        tags = persistentListOf(),
        selectedTags = persistentSetOf(),
        showTags = false,
        selectionMode = false,
        title = title.orEmpty(),
        fileName = fileName.orEmpty()
    )
}

internal sealed interface GitHubDialogEvent {
    class Input(val text: String) : GitHubDialogEvent
    class Toggle(val id: String) : GitHubDialogEvent
    class LongClick(val id: String) : GitHubDialogEvent
    class SelectionMode(val enabled: Boolean) : GitHubDialogEvent
    class SelectAll(val enabled: Boolean) : GitHubDialogEvent
    class OpenRepository(val repository: GitHubRepository) : GitHubDialogEvent
    class ShowTags(val show: Boolean) : GitHubDialogEvent
    class ToggleTag(val id: Int) : GitHubDialogEvent
    class ImportObtainium(val uri: Uri) : GitHubDialogEvent
    data object Add : GitHubDialogEvent
    class NotificationPermission(val granted: Boolean) : GitHubDialogEvent
}

internal sealed interface GitHubDialogAction {
    data object RequestNotifications : GitHubDialogAction
    class Message(val text: String) : GitHubDialogAction
    class OpenRepository(val app: App) : GitHubDialogAction
}

internal class GitHubDialogViewModel(initialState: GitHubDialogState) : BaseFlowViewModel<GitHubDialogState, GitHubDialogEvent, GitHubDialogAction>(), KoinComponent {
    private val context: Context by inject()
    private val database: AppsDatabase by inject()
    private val gitHubWatchList: GitHubWatchList by inject()

    init {
        viewState = initialState
        if (initialState is GitHubDialogState.Reading) importObtainium(initialState.uri.toUri())
        if (initialState is GitHubDialogState.Review) observeReview()
    }

    override fun handleEvent(event: GitHubDialogEvent) {
        when (event) {
            is GitHubDialogEvent.Input -> viewState = GitHubDialogState.Entry(event.text, "")
            is GitHubDialogEvent.Toggle -> updateReview { review ->
                if (event.id in review.watched || review.repositories.none { it.id == event.id }) {
                    review
                } else {
                    review.copy(selected = review.selected.toggled(event.id))
                }
            }
            is GitHubDialogEvent.LongClick -> updateReview { review ->
                val selectable = event.id !in review.watched && review.repositories.any { it.id == event.id }
                when {
                    review.selectionMode -> if (selectable) review.copy(selected = review.selected.toggled(event.id)) else review
                    else -> review.copy(selectionMode = true, selected = if (selectable) review.selected.add(event.id) else review.selected)
                }
            }
            is GitHubDialogEvent.SelectionMode -> updateReview { review ->
                if (event.enabled) {
                    review.copy(selectionMode = true)
                } else {
                    review.copy(selectionMode = false, selected = persistentSetOf(), selectedTags = persistentSetOf(), showTags = false)
                }
            }
            is GitHubDialogEvent.SelectAll -> updateReview { review ->
                val selected = if (event.enabled) review.repositories.map { it.id }.filterNot { it in review.watched } else emptyList()
                review.copy(selectionMode = true, selected = selected.toPersistentSet())
            }
            is GitHubDialogEvent.OpenRepository -> openRepository(event.repository)
            is GitHubDialogEvent.ShowTags -> updateReview { it.copy(showTags = event.show) }
            is GitHubDialogEvent.ToggleTag -> updateReview { review ->
                if (review.tags.none { it.id == event.id }) {
                    review
                } else {
                    review.copy(selectedTags = review.selectedTags.toggled(event.id))
                }
            }
            is GitHubDialogEvent.ImportObtainium -> importObtainium(event.uri)
            GitHubDialogEvent.Add -> addGitHub()
            is GitHubDialogEvent.NotificationPermission -> viewModelScope.launch {
                if (!event.granted && prefs.notificationDisabledToastCount < 3) {
                    emitAction(GitHubDialogAction.Message(context.getString(R.string.notifications_not_enabled)))
                    prefs.notificationDisabledToastCount++
                }
                if (prefs.useAutoSync) SyncScheduler(context).ensureScheduled(prefs)
            }
        }
    }

    private fun importObtainium(uri: Uri) {
        viewState = GitHubDialogState.Reading(uri.toString())
        viewModelScope.launch {
            viewState = try {
                val (import, fileName) = withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open export")
                    val import = stream.source().buffer().use {
                        if (it.request(8L * 1024 * 1024 + 1)) throw IOException("Export too large")
                        parseRepositories(it.readUtf8())
                    }
                    import to if (import.title == null) displayName(uri) else null
                }
                import.importPreview(context, database, fileName)
            } catch (_: IOException) {
                GitHubDialogState.Entry("", context.getString(R.string.failed_to_read_file))
            } catch (_: SecurityException) {
                GitHubDialogState.Entry("", context.getString(R.string.failed_to_read_file))
            }
            if (viewState is GitHubDialogState.Review) observeReview()
        }
    }

    private fun displayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: RuntimeException) {
        null
    } ?: uri.lastPathSegment?.substringAfterLast('/')

    private inline fun updateReview(update: (GitHubDialogState.Review) -> GitHubDialogState.Review) {
        val review = viewState
        if (review is GitHubDialogState.Review && !review.busy) viewState = update(review)
    }

    private fun <T> PersistentSet<T>.toggled(value: T): PersistentSet<T> =
        if (value in this) remove(value) else add(value)

    private fun observeReview() {
        viewModelScope.launch {
            database.apps().observePackagesList().distinctUntilChanged().collect { packages ->
                val review = viewState as? GitHubDialogState.Review ?: return@collect
                val ids = review.repositories.map { it.id }.toSet()
                val watched = packages.asSequence().map { it.packageName }.filter { it in ids }.toPersistentSet()
                viewState = review.copy(watched = watched, selected = review.selected.removeAll(watched))
            }
        }
        viewModelScope.launch {
            database.tags().observe().distinctUntilChanged().collect { tags ->
                val review = viewState as? GitHubDialogState.Review ?: return@collect
                viewState = review.copy(
                    tags = tags.toPersistentList(),
                    selectedTags = review.selectedTags.retainAll(tags.map { it.id }.toSet())
                )
            }
        }
    }

    private fun openRepository(repository: GitHubRepository) {
        val review = viewState
        if (review !is GitHubDialogState.Review || review.busy) return
        viewState = review.copy(busy = true, message = "")
        viewModelScope.launch {
            val saved = database.apps().loadApp(repository.id)?.takeUnless { it.status == App.STATUS_DELETED }
            val app = try {
                saved ?: gitHubWatchList.search(repository)
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                null
            }
            val current = viewState as? GitHubDialogState.Review ?: return@launch
            viewState = current.copy(
                busy = false,
                message = if (app == null) context.getString(R.string.github_add_failed) else ""
            )
            if (app != null) emitAction(GitHubDialogAction.OpenRepository(app))
        }
    }

    private fun addGitHub() {
        val dialog = viewState
        if (dialog !is GitHubDialogState.Review || dialog.busy || dialog.selected.isEmpty()) return
        viewState = dialog.copy(busy = true, message = "")
        viewModelScope.launch {
            if (prefs.useAutoSync) SyncScheduler(context).ensureScheduled(prefs)
            val (added, duplicates, failed) = gitHubWatchList.addAll(
                dialog.repositories.filter { it.id in dialog.selected }, dialog.selectedTags
            )
            val message = when {
                dialog.selected.size == 1 && failed.isNotEmpty() -> context.getString(R.string.github_add_failed)
                added == 0 && failed.isEmpty() -> context.getString(R.string.app_already_added)
                else -> context.getString(R.string.github_add_result, added, duplicates, failed.size)
            }
            val current = viewState as? GitHubDialogState.Review ?: return@launch
            val retry = (failed - current.watched).toPersistentSet()
            viewState = current.copy(
                selected = retry,
                selectedTags = if (retry.isEmpty()) persistentSetOf() else current.selectedTags,
                watched = (current.watched + (dialog.selected - failed)).toPersistentSet(),
                busy = false,
                message = message
            )
            if (added > 0 && !prefs.areNotificationsEnabled && prefs.updatesFrequency > 0) {
                emitAction(GitHubDialogAction.RequestNotifications)
            }
        }
    }
}