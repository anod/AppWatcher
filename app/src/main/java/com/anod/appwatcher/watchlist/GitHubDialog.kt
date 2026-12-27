package com.anod.appwatcher.watchlist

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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.anod.appwatcher.R

data class GitHubDialogState(val text: String = "", val busy: Boolean = false, val message: String? = null)

@Composable
internal fun GitHubDialog(state: GitHubDialogState, onEvent: (MainViewEvent) -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onEvent(MainViewEvent.ImportObtainium(uri))
    }
    AlertDialog(
        onDismissRequest = { onEvent(MainViewEvent.DismissGitHub) },
        title = { Text(stringResource(R.string.github_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.github_hint))
                OutlinedTextField(
                    value = state.text,
                    onValueChange = { onEvent(MainViewEvent.GitHubInput(it)) },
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
            TextButton(onClick = { onEvent(MainViewEvent.AddGitHub) }, enabled = !state.busy && state.text.isNotBlank()) {
                Text(stringResource(R.string.menu_add))
            }
        },
        dismissButton = {
            TextButton(onClick = { onEvent(MainViewEvent.DismissGitHub) }) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}