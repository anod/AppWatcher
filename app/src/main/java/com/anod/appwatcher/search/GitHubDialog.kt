package com.anod.appwatcher.search

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import com.anod.appwatcher.R
import com.anod.appwatcher.compose.rememberViewModeStoreOwner
import com.anod.appwatcher.utils.POST_NOTIFICATIONS_PERMISSION
import com.anod.appwatcher.utils.isPostNotificationsPermissionRequired
import com.anod.appwatcher.utils.postNotificationsPermissionRequestInput
import info.anodsplace.permissions.AppPermissions

@Composable
internal fun GitHubDialog(initialState: GitHubDialogState, onDismiss: () -> Unit, onSuccess: () -> Unit) {
    val viewModel = viewModel(viewModelStoreOwner = rememberViewModeStoreOwner()) { GitHubDialogViewModel(initialState) }
    val state by viewModel.viewStates.collectAsState()
    val context = LocalContext.current
    val currentOnSuccess by rememberUpdatedState(onSuccess)
    val permission = rememberLauncherForActivityResult(AppPermissions.Request()) {
        viewModel.handleEvent(GitHubDialogEvent.NotificationPermission(it[POST_NOTIFICATIONS_PERMISSION] == true))
    }
    LaunchedEffect(viewModel) {
        viewModel.viewActions.collect { action ->
            when (action) {
                GitHubDialogAction.RequestNotifications -> if (isPostNotificationsPermissionRequired()) {
                    permission.launch(postNotificationsPermissionRequestInput())
                } else {
                    viewModel.handleEvent(GitHubDialogEvent.NotificationPermission(false))
                }
                is GitHubDialogAction.Message -> Toast.makeText(context, action.text, Toast.LENGTH_SHORT).show()
                GitHubDialogAction.Added -> currentOnSuccess()
            }
        }
    }
    GitHubDialogContent(state, onDismiss, viewModel::handleEvent)
}

@Composable
private fun GitHubDialogContent(state: GitHubDialogState, onDismiss: () -> Unit, onEvent: (GitHubDialogEvent) -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onEvent(GitHubDialogEvent.ImportObtainium(uri))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.github_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.github_hint))
                OutlinedTextField(
                    value = state.text,
                    onValueChange = { onEvent(GitHubDialogEvent.Input(it)) },
                    label = { Text(stringResource(R.string.github_input)) },
                    enabled = !state.busy,
                    maxLines = 5
                )
                TextButton(
                    onClick = { picker.launch(arrayOf("application/json", "text/plain")) },
                    enabled = !state.busy
                ) {
                    Text(stringResource(R.string.github_import))
                }
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.message?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(onClick = { onEvent(GitHubDialogEvent.Add) }, enabled = !state.busy && state.text.isNotBlank()) {
                Text(stringResource(R.string.menu_add))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}