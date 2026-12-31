package com.anod.appwatcher.search

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import com.anod.appwatcher.R
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.TagsTable
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.Tag
import com.anod.appwatcher.releases.ReleaseRepository
import com.anod.appwatcher.releases.ReleaseWatchList
import com.anod.appwatcher.releases.RepositoryImport
import com.anod.appwatcher.releases.SkippedImport
import com.anod.appwatcher.releases.parseRepositories
import com.anod.appwatcher.sync.SyncScheduler
import com.anod.appwatcher.utils.BaseFlowViewModel
import com.anod.appwatcher.utils.prefs
import java.io.IOException
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentMap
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

sealed class RepositoryDialogState {
    data class Entry(val text: String, val message: String) : RepositoryDialogState()
    data class Reading(val uri: String) : RepositoryDialogState()
    internal data class Review(
        val repositories: ImmutableList<ReleaseRepository>,
        val skipped: ImmutableList<SkippedImport>,
        val watched: ImmutableSet<String>,
        val selected: PersistentSet<String>,
        val message: String,
        val busy: Boolean,
        val tags: ImmutableList<Tag>,
        val selectedTags: PersistentSet<Int>,
        val showTags: Boolean,
        val selectionMode: Boolean,
        val title: String,
        val fileName: String,
        val categories: ImmutableMap<String, ImmutableList<String>>,
        val categoryColors: ImmutableMap<String, Int>,
        val selectedCategories: PersistentSet<String>
    ) : RepositoryDialogState() {
        val allSelected: Boolean get() = selected.size == repositories.size - watched.size
        val categoryNames: List<String> get() = categories.values.flatten().distinctBy { it.lowercase() }.sortedWith(String.CASE_INSENSITIVE_ORDER)

        // Checked categories that apply to at least one selected repository.
        val appliedCategoryCount: Int get() = selected.flatMap { categories[it].orEmpty() }.map { it.lowercase() }.filter { it in selectedCategories }.distinct().size
    }
}

// Every Obtainium category starts selected, keyed by lowercase name.
private fun Map<String, List<String>>.allCategories(): PersistentSet<String> = values.flatten().map { it.lowercase() }.toPersistentSet()

internal suspend fun RepositoryImport.importPreview(context: Context, database: AppsDatabase, fileName: String?): RepositoryDialogState {
    if (repositories.isEmpty()) return RepositoryDialogState.Entry("", context.getString(R.string.release_invalid))
    val ids = repositories.map { it.id }
    val watched = database.apps().loadRowIds(ids).map { it.packageName }.toPersistentSet()
    return RepositoryDialogState.Review(
        repositories = repositories.toPersistentList(),
        skipped = skipped.toPersistentList(),
        watched = watched,
        selected = persistentSetOf(),
        message = "",
        busy = false,
        tags = persistentListOf(),
        selectedTags = persistentSetOf(),
        showTags = false,
        selectionMode = false,
        title = title.orEmpty(),
        fileName = fileName.orEmpty(),
        categories = categories.mapValues { it.value.toPersistentList() }.toPersistentMap(),
        categoryColors = categoryColors.toPersistentMap(),
        selectedCategories = categories.allCategories()
    )
}

internal sealed interface RepositoryDialogEvent {
    class Input(val text: String) : RepositoryDialogEvent
    class Toggle(val id: String) : RepositoryDialogEvent
    class LongClick(val id: String) : RepositoryDialogEvent
    class SelectionMode(val enabled: Boolean) : RepositoryDialogEvent
    class SelectAll(val enabled: Boolean) : RepositoryDialogEvent
    class OpenRepository(val repository: ReleaseRepository) : RepositoryDialogEvent
    class ShowTags(val show: Boolean) : RepositoryDialogEvent
    class ToggleTag(val id: Int) : RepositoryDialogEvent
    class ToggleCategory(val name: String) : RepositoryDialogEvent
    class ImportObtainium(val uri: Uri) : RepositoryDialogEvent
    data object Add : RepositoryDialogEvent
    class NotificationPermission(val granted: Boolean) : RepositoryDialogEvent
}

internal sealed interface RepositoryDialogAction {
    data object RequestNotifications : RepositoryDialogAction
    class Message(val text: String) : RepositoryDialogAction
    class OpenRepository(val app: App) : RepositoryDialogAction
}

internal class RepositoryDialogViewModel(initialState: RepositoryDialogState) : BaseFlowViewModel<RepositoryDialogState, RepositoryDialogEvent, RepositoryDialogAction>(), KoinComponent {
    private val context: Context by inject()
    private val database: AppsDatabase by inject()
    private val releaseWatchList: ReleaseWatchList by inject()
    private var aliases: PersistentMap<String, String> = persistentMapOf()

    init {
        viewState = initialState
        if (initialState is RepositoryDialogState.Reading) importObtainium(initialState.uri.toUri())
        if (initialState is RepositoryDialogState.Review) observeReview()
    }

    override fun handleEvent(event: RepositoryDialogEvent) {
        when (event) {
            is RepositoryDialogEvent.Input -> viewState = RepositoryDialogState.Entry(event.text, "")
            is RepositoryDialogEvent.Toggle -> updateReview { review ->
                if (event.id in review.watched || review.repositories.none { it.id == event.id }) {
                    review
                } else {
                    review.copy(selected = review.selected.toggled(event.id))
                }
            }
            is RepositoryDialogEvent.LongClick -> updateReview { review ->
                val selectable = event.id !in review.watched && review.repositories.any { it.id == event.id }
                when {
                    review.selectionMode -> if (selectable) review.copy(selected = review.selected.toggled(event.id)) else review
                    else -> review.copy(selectionMode = true, selected = if (selectable) review.selected.add(event.id) else review.selected)
                }
            }
            is RepositoryDialogEvent.SelectionMode -> updateReview { review ->
                if (event.enabled) {
                    review.copy(selectionMode = true)
                } else {
                    review.copy(
                        selectionMode = false,
                        selected = persistentSetOf(),
                        selectedTags = persistentSetOf(),
                        selectedCategories = review.categories.allCategories(),
                        showTags = false
                    )
                }
            }
            is RepositoryDialogEvent.SelectAll -> updateReview { review ->
                val selected = if (event.enabled) review.repositories.map { it.id }.filterNot { it in review.watched } else emptyList()
                review.copy(selectionMode = true, selected = selected.toPersistentSet())
            }
            is RepositoryDialogEvent.OpenRepository -> openRepository(event.repository)
            is RepositoryDialogEvent.ShowTags -> updateReview { it.copy(showTags = event.show) }
            is RepositoryDialogEvent.ToggleTag -> updateReview { review ->
                if (review.tags.none { it.id == event.id }) {
                    review
                } else {
                    review.copy(selectedTags = review.selectedTags.toggled(event.id))
                }
            }
            is RepositoryDialogEvent.ToggleCategory -> updateReview { review ->
                val key = event.name.lowercase()
                if (key in review.categories.allCategories()) review.copy(selectedCategories = review.selectedCategories.toggled(key)) else review
            }
            is RepositoryDialogEvent.ImportObtainium -> importObtainium(event.uri)
            RepositoryDialogEvent.Add -> addRepositories()
            is RepositoryDialogEvent.NotificationPermission -> viewModelScope.launch {
                if (!event.granted && prefs.notificationDisabledToastCount < 3) {
                    emitAction(RepositoryDialogAction.Message(context.getString(R.string.notifications_not_enabled)))
                    prefs.notificationDisabledToastCount++
                }
                if (prefs.useAutoSync) SyncScheduler(context).ensureScheduled(prefs)
            }
        }
    }

    private fun importObtainium(uri: Uri) {
        viewState = RepositoryDialogState.Reading(uri.toString())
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
                RepositoryDialogState.Entry("", context.getString(R.string.failed_to_read_file))
            } catch (_: SecurityException) {
                RepositoryDialogState.Entry("", context.getString(R.string.failed_to_read_file))
            }
            if (viewState is RepositoryDialogState.Review) observeReview()
        }
    }

    private fun displayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: RuntimeException) {
        null
    } ?: uri.lastPathSegment?.substringAfterLast('/')

    private inline fun updateReview(update: (RepositoryDialogState.Review) -> RepositoryDialogState.Review) {
        val review = viewState
        if (review is RepositoryDialogState.Review && !review.busy) viewState = update(review)
    }

    private fun <T> PersistentSet<T>.toggled(value: T): PersistentSet<T> =
        if (value in this) remove(value) else add(value)

    private fun observeReview() {
        viewModelScope.launch {
            database.apps().observePackagesList().distinctUntilChanged().collect { packages ->
                val review = viewState as? RepositoryDialogState.Review ?: return@collect
                val ids = review.repositories.map { it.id }.toSet()
                val saved = packages.asSequence().map { it.packageName }.toSet()
                // A moved repository is saved under its canonical id.
                val watched = ids.filter { it in saved || aliases[it] in saved }.toPersistentSet()
                viewState = review.copy(watched = watched, selected = review.selected.removeAll(watched))
            }
        }
        viewModelScope.launch {
            database.tags().observe().distinctUntilChanged().collect { tags ->
                val review = viewState as? RepositoryDialogState.Review ?: return@collect
                viewState = review.copy(
                    tags = tags.toPersistentList(),
                    selectedTags = review.selectedTags.retainAll(tags.map { it.id }.toSet())
                )
            }
        }
    }

    private fun openRepository(repository: ReleaseRepository) {
        val review = viewState
        if (review !is RepositoryDialogState.Review || review.busy) return
        viewState = review.copy(busy = true, message = "")
        viewModelScope.launch {
            val saved = database.apps().loadApp(repository.id)?.takeUnless { it.status == App.STATUS_DELETED }
            val app = try {
                saved ?: releaseWatchList.search(repository)
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                null
            }
            val current = viewState as? RepositoryDialogState.Review ?: return@launch
            viewState = current.copy(
                busy = false,
                message = if (app == null) context.getString(R.string.release_add_failed) else ""
            )
            if (app != null) emitAction(RepositoryDialogAction.OpenRepository(app))
        }
    }

    private fun addRepositories() {
        val dialog = viewState
        if (dialog !is RepositoryDialogState.Review || dialog.busy || dialog.selected.isEmpty()) return
        viewState = dialog.copy(busy = true, message = "")
        viewModelScope.launch {
            if (prefs.useAutoSync) SyncScheduler(context).ensureScheduled(prefs)
            val selected = dialog.repositories.filter { it.id in dialog.selected }
            fun categories(repository: ReleaseRepository) =
                dialog.categories[repository.id].orEmpty().filter { it.lowercase() in dialog.selectedCategories }
            val (added, duplicates, failed, moved) = releaseWatchList.addAll(selected) { repository ->
                val names = categories(repository)
                val categoryTags = if (names.isEmpty()) {
                    emptyMap()
                } else {
                    TagsTable.Queries.findOrCreate(
                        names.map { Tag(0, it, dialog.categoryColors[it] ?: Tag.DEFAULT_COLOR, Tag.STATUS_NORMAL) },
                        database
                    )
                }
                dialog.selectedTags + names.mapNotNull { categoryTags[it.lowercase()] }
            }
            aliases = aliases.putAll(moved)
            val message = when {
                dialog.selected.size == 1 && failed.isNotEmpty() -> context.getString(R.string.release_add_failed)
                added == 0 && failed.isEmpty() -> context.getString(R.string.app_already_added)
                else -> context.getString(R.string.release_add_result, added, duplicates, failed.size)
            }
            val current = viewState as? RepositoryDialogState.Review ?: return@launch
            val retry = (failed - current.watched).toPersistentSet()
            viewState = current.copy(
                selected = retry,
                selectedTags = if (retry.isEmpty()) persistentSetOf() else current.selectedTags,
                selectedCategories = if (retry.isEmpty()) current.categories.allCategories() else current.selectedCategories,
                watched = (current.watched + (dialog.selected - failed)).toPersistentSet(),
                busy = false,
                message = message
            )
            if (added > 0 && !prefs.areNotificationsEnabled && prefs.updatesFrequency > 0) {
                emitAction(RepositoryDialogAction.RequestNotifications)
            }
        }
    }
}