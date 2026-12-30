package com.anod.appwatcher.search

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.anod.appwatcher.R
import com.anod.appwatcher.compose.rememberViewModeStoreOwner
import com.anod.appwatcher.utils.POST_NOTIFICATIONS_PERMISSION
import com.anod.appwatcher.utils.isPostNotificationsPermissionRequired
import com.anod.appwatcher.utils.postNotificationsPermissionRequestInput
import info.anodsplace.permissions.AppPermissions

@Composable
internal fun RepositoryDialog(initialState: RepositoryDialogState, onDismiss: () -> Unit, onSearch: (String) -> Unit, onSuccess: () -> Unit) {
    val viewModel = viewModel(viewModelStoreOwner = rememberViewModeStoreOwner()) { RepositoryDialogViewModel(initialState) }
    val state by viewModel.viewStates.collectAsState()
    val context = LocalContext.current
    val currentOnSuccess by rememberUpdatedState(onSuccess)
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
                RepositoryDialogAction.Added -> currentOnSuccess()
            }
        }
    }
    RepositoryDialogContent(state, onDismiss, onSearch, viewModel::handleEvent)
}

@Composable
private fun RepositoryDialogContent(state: RepositoryDialogState, onDismiss: () -> Unit, onSearch: (String) -> Unit, onEvent: (RepositoryDialogEvent) -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onEvent(RepositoryDialogEvent.ImportObtainium(uri))
    }
    val allWatched = state is RepositoryDialogState.Review && state.allWatched
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (state is RepositoryDialogState.Review) R.string.release_review else R.string.add_release)) },
        text = {
            when (state) {
                is RepositoryDialogState.Reading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                is RepositoryDialogState.Review -> RepositorySelection(state, onEvent)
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
            when (state) {
                is RepositoryDialogState.Reading -> Unit
                is RepositoryDialogState.Entry -> Button(onClick = { onSearch(state.text) }, enabled = state.text.isNotBlank()) {
                    Text(stringResource(R.string.search_action))
                }
                is RepositoryDialogState.Review -> if (allWatched) {
                    TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
                } else {
                    Button(onClick = { onEvent(RepositoryDialogEvent.Add) }, enabled = !state.busy && state.selected.isNotEmpty()) {
                        Text(stringResource(R.string.release_import_count, state.selected.size))
                    }
                }
            }
        },
        dismissButton = {
            if (!allWatched) {
                TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
            }
        }
    )
}

@Composable
private fun RepositorySelection(state: RepositoryDialogState.Review, onEvent: (RepositoryDialogEvent) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LazyColumn(Modifier.heightIn(max = 320.dp)) {
            items(state.repositories, key = { it.id }) { repo ->
                val watched = repo.id in state.watched
                val checked = watched || repo.id in state.selected
                val enabled = !watched && !state.busy
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = checked,
                            enabled = enabled,
                            role = Role.Checkbox,
                            onValueChange = { onEvent(RepositoryDialogEvent.Toggle(repo.id)) }
                        )
                        .heightIn(min = 48.dp)
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                    Column {
                        Text(repo.name, style = MaterialTheme.typography.bodyMedium)
                        if (watched) Text(stringResource(R.string.watching), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.message.isNotEmpty()) Text(state.message, style = MaterialTheme.typography.bodySmall)
    }
}