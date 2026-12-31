package com.anod.appwatcher.search

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.Ballot
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.NewLabel
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.anod.appwatcher.R
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.Tag
import com.anod.appwatcher.releases.toApp
import com.anod.appwatcher.utils.AppIconLoader
import com.anod.appwatcher.utils.POST_NOTIFICATIONS_PERMISSION
import com.anod.appwatcher.utils.isPostNotificationsPermissionRequired
import com.anod.appwatcher.utils.postNotificationsPermissionRequestInput
import com.anod.appwatcher.watchlist.AppItemSelection
import info.anodsplace.compose.CheckBoxItem
import info.anodsplace.permissions.AppPermissions

@Composable
internal fun RepositoryDialog(
    initialState: RepositoryDialogState,
    generation: Int,
    viewModelStoreOwner: ViewModelStoreOwner,
    appIconLoader: AppIconLoader,
    onDismiss: () -> Unit,
    onSearch: (String) -> Unit,
    onOpenRepository: (App) -> Unit,
    searchContent: @Composable () -> Unit
) {
    val viewModel = viewModel(viewModelStoreOwner = viewModelStoreOwner, key = "repository-import-$generation") { RepositoryDialogViewModel(initialState) }
    val state by viewModel.viewStates.collectAsState()
    val context = LocalContext.current
    val currentOnOpenRepository by rememberUpdatedState(onOpenRepository)
    val permission = rememberLauncherForActivityResult(AppPermissions.Request()) {
        viewModel.handleEvent(RepositoryDialogEvent.NotificationPermission(it[POST_NOTIFICATIONS_PERMISSION] == true))
    }
    LaunchedEffect(viewModel) {
        viewModel.viewActions.collect { action ->
            when (action) {
                RepositoryDialogAction.RequestNotifications -> if (isPostNotificationsPermissionRequired()) {
                    permission.launch(postNotificationsPermissionRequestInput())
                } else {
                    viewModel.handleEvent(RepositoryDialogEvent.NotificationPermission(false))
                }
                is RepositoryDialogAction.Message -> Toast.makeText(context, action.text, Toast.LENGTH_SHORT).show()
                is RepositoryDialogAction.OpenRepository -> currentOnOpenRepository(action.app)
            }
        }
    }
    when (val current = state) {
        is RepositoryDialogState.Review -> RepositorySelection(current, appIconLoader, onDismiss, viewModel::handleEvent)
        else -> {
            searchContent()
            RepositoryDialogContent(current, onDismiss, onSearch, viewModel::handleEvent)
        }
    }
}

@Composable
private fun RepositoryDialogContent(state: RepositoryDialogState, onDismiss: () -> Unit, onSearch: (String) -> Unit, onEvent: (RepositoryDialogEvent) -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onEvent(RepositoryDialogEvent.ImportObtainium(uri))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.add_release)) },
        text = {
            when (state) {
                is RepositoryDialogState.Reading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                is RepositoryDialogState.Review -> Unit
                is RepositoryDialogState.Entry -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = state.text,
                        onValueChange = { onEvent(RepositoryDialogEvent.Input(it)) },
                        label = { Text(stringResource(R.string.release_input)) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { if (state.text.isNotBlank()) onSearch(state.text) })
                    )
                    TextButton(onClick = { picker.launch(arrayOf("application/json", "text/plain")) }) {
                        Text(stringResource(R.string.release_import))
                    }
                    if (state.message.isNotEmpty()) Text(state.message, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            if (state is RepositoryDialogState.Entry) {
                Button(onClick = { onSearch(state.text) }, enabled = state.text.isNotBlank()) {
                    Text(stringResource(R.string.search_action))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RepositorySelection(
    state: RepositoryDialogState.Review,
    appIconLoader: AppIconLoader,
    onDismiss: () -> Unit,
    onEvent: (RepositoryDialogEvent) -> Unit
) {
    val canAdd = !state.busy && state.selected.isNotEmpty()
    val onBack = {
        if (state.selectionMode && !state.busy) onEvent(RepositoryDialogEvent.SelectionMode(false)) else onDismiss()
    }
    BackHandler(enabled = state.selectionMode, onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val subtitle = state.title.ifBlank { state.fileName }
                    if (state.selectionMode || subtitle.isBlank()) {
                        Text(
                            if (state.selectionMode) {
                                stringResource(R.string.number_selected, state.selected.size)
                            } else {
                                stringResource(R.string.release_review)
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    } else {
                        Column {
                            Text(stringResource(R.string.import_action), maxLines = 1)
                            Text(
                                subtitle,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    if (state.selectionMode) {
                        IconButton(onClick = { onEvent(RepositoryDialogEvent.SelectAll(false)) }, enabled = canAdd) {
                            Icon(Icons.Default.Deselect, contentDescription = stringResource(R.string.none))
                        }
                        IconButton(onClick = { onEvent(RepositoryDialogEvent.SelectAll(true)) }, enabled = !state.busy && !state.allSelected) {
                            Icon(Icons.Default.SelectAll, contentDescription = stringResource(R.string.all))
                        }
                    } else {
                        IconButton(onClick = { onEvent(RepositoryDialogEvent.SelectionMode(true)) }, enabled = !state.busy) {
                            Icon(Icons.Default.Ballot, contentDescription = stringResource(R.string.import_mode))
                        }
                    }
                }
            )
        },
        bottomBar = {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                if (state.message.isNotEmpty()) Text(state.message, style = MaterialTheme.typography.bodySmall)
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.selectionMode) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = { onEvent(RepositoryDialogEvent.ShowTags(true)) },
                            enabled = canAdd && (state.tags.isNotEmpty() || state.categories.isNotEmpty())
                        ) {
                            val count = state.selectedTags.size + state.appliedCategoryCount
                            Text(if (count == 0) stringResource(R.string.tags) else stringResource(R.string.release_import_tags_count, count))
                        }
                        Button(onClick = { onEvent(RepositoryDialogEvent.Add) }, enabled = canAdd) {
                            Text(stringResource(R.string.release_import_count, state.selected.size))
                        }
                    }
                }
            }
        },
        contentWindowInsets = WindowInsets.statusBars
    ) { padding ->
        LazyColumn(Modifier.fillMaxWidth().padding(padding)) {
            items(state.repositories, key = { it.id }) { repo ->
                val watched = repo.id in state.watched
                MarketAppItem(
                    app = repo.toApp(),
                    onClick = { onEvent(if (state.selectionMode) RepositoryDialogEvent.Toggle(repo.id) else RepositoryDialogEvent.OpenRepository(repo)) },
                    onLongClick = { onEvent(RepositoryDialogEvent.LongClick(repo.id)) },
                    isWatched = watched,
                    isInstalled = false,
                    showReleaseInfo = false,
                    enabled = !state.busy,
                    selection = when {
                        !state.selectionMode -> AppItemSelection.None
                        watched -> AppItemSelection.Disabled
                        repo.id in state.selected -> AppItemSelection.Selected
                        else -> AppItemSelection.NotSelected
                    },
                    appIconLoader = appIconLoader
                )
            }
            itemsIndexed(state.skipped, key = { index, _ -> "skipped:$index" }) { _, entry ->
                SkippedImportItem(
                    title = entry.name,
                    source = entry.source,
                    reason = entry.duplicateOf?.let { stringResource(R.string.release_import_duplicate, it.name) }
                        ?: stringResource(R.string.release_import_unsupported),
                    duplicate = entry.duplicateOf != null
                )
            }
        }
    }
    if (state.showTags) {
        val close = { onEvent(RepositoryDialogEvent.ShowTags(false)) }
        AlertDialog(
            onDismissRequest = close,
            title = { Text(stringResource(R.string.tags)) },
            text = {
                // Categories apply only to repositories in that category; they reuse the first tag with the same name.
                val categories = state.categoryNames.associateBy { it.lowercase() }
                val categoryTagIds = state.tags.distinctBy { it.name.lowercase() }.filter { it.name.lowercase() in categories }.map { it.id }.toSet()
                val existing = state.tags.map { tag ->
                    val category = tag.name.lowercase().takeIf { tag.id in categoryTagIds }
                    CheckBoxItem(
                        key = if (category != null) "c:$category" else "t:${tag.id}",
                        checked = if (category != null) category in state.selectedCategories else tag.id in state.selectedTags,
                        title = tag.name,
                        icon = Icons.AutoMirrored.Filled.Label,
                        iconTint = Color(tag.color)
                    )
                }
                val created = categories.filterKeys { key -> state.tags.none { it.name.lowercase() == key } }.map { (key, name) ->
                    CheckBoxItem(
                        key = "c:$key",
                        checked = key in state.selectedCategories,
                        title = name,
                        icon = Icons.Filled.NewLabel,
                        iconTint = Color(state.categoryColors[name] ?: Tag.DEFAULT_COLOR)
                    )
                }
                val onToggle = { item: CheckBoxItem ->
                    val id = item.key.substring(2)
                    onEvent(if (item.key.startsWith("c:")) RepositoryDialogEvent.ToggleCategory(id) else RepositoryDialogEvent.ToggleTag(id.toInt()))
                }
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    if (created.isNotEmpty()) {
                        item(key = "new") { TagSectionHeader(stringResource(R.string.release_import_new_tags)) }
                        items(created, key = { it.key }) { TagCheckRow(it, onToggle) }
                        if (existing.isNotEmpty()) item(key = "existing") { TagSectionHeader(stringResource(R.string.release_import_existing_tags)) }
                    }
                    items(existing, key = { it.key }) { TagCheckRow(it, onToggle) }
                }
            },
            confirmButton = {
                TextButton(onClick = close) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }
}

@Composable
private fun TagSectionHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 12.dp, top = 12.dp, bottom = 4.dp)
    )
}

@Composable
private fun TagCheckRow(item: CheckBoxItem, onToggle: (CheckBoxItem) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = item.checked, role = Role.Checkbox) { onToggle(item) },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = item.checked, onCheckedChange = null, modifier = Modifier.padding(12.dp))
        Text(item.title.orEmpty(), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f).padding(horizontal = 4.dp, vertical = 8.dp))
        item.icon?.let { Icon(it, contentDescription = null, tint = item.iconTint ?: LocalContentColor.current) }
    }
}