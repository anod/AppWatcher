package com.anod.appwatcher.search

import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.anod.appwatcher.R
import com.anod.appwatcher.github.GitHubWatchList
import com.anod.appwatcher.github.parseRepositories
import com.anod.appwatcher.sync.SyncScheduler
import com.anod.appwatcher.utils.BaseFlowViewModel
import com.anod.appwatcher.utils.prefs
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.buffer
import okio.source
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

data class GitHubDialogState(val text: String, val busy: Boolean = false, val message: String? = null)

internal sealed interface GitHubDialogEvent {
    class Input(val text: String) : GitHubDialogEvent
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
    private val gitHubWatchList: GitHubWatchList by inject()

    init {
        viewState = initialState
    }

    override fun handleEvent(event: GitHubDialogEvent) {
        when (event) {
            is GitHubDialogEvent.Input -> viewState = GitHubDialogState(event.text)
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
        val dialog = viewState
        viewState = dialog.copy(busy = true)
        viewModelScope.launch {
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
            viewState = when {
                result == null -> dialog.copy(message = context.getString(R.string.failed_to_read_file))
                result.repositories.isEmpty() -> dialog.copy(message = context.getString(R.string.github_invalid))
                else -> GitHubDialogState(
                    text = result.repositories.joinToString("\n") { it.name },
                    message = context.getString(R.string.github_import_preview, result.skipped)
                )
            }
        }
    }

    private fun addGitHub() {
        val dialog = viewState
        if (dialog.busy) return
        viewState = dialog.copy(busy = true, message = null)
        viewModelScope.launch {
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
                emitAction(GitHubDialogAction.Message(message))
            } else {
                viewState = dialog.copy(
                    text = if (failed.isEmpty()) dialog.text else failed.joinToString("\n"),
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
        if (viewState.busy) emitAction(GitHubDialogAction.Added)
    }
}