package com.anod.appwatcher.backup.gdrive

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.anod.appwatcher.R

/** Asks to sign in to Google Drive again with the current account and confirms the first backup. */
@Composable
internal fun DriveBackupDialog(prompt: DriveBackupPrompt, onEvent: (DriveBackupEvent) -> Unit) {
    when (prompt) {
        DriveBackupPrompt.Hidden -> Unit
        is DriveBackupPrompt.Paused -> PausedDialog(prompt, onEvent)
        is DriveBackupPrompt.Connecting -> {
            key(prompt.request) {
                DriveAccountPicker(account = prompt.account) { onEvent(DriveBackupEvent.AccountResult(prompt.request, it)) }
            }
            ProgressDialog(message = R.string.google_drive_signing_in, action = android.R.string.cancel, onAction = { onEvent(DriveBackupEvent.Dismiss) })
        }
        is DriveBackupPrompt.BackingUp -> ProgressDialog(message = R.string.google_drive_backing_up, action = R.string.hide, onAction = { onEvent(DriveBackupEvent.Dismiss) })
        is DriveBackupPrompt.Connected -> ConnectedDialog(prompt, onEvent)
    }
}

@Composable
private fun PausedDialog(prompt: DriveBackupPrompt.Paused, onEvent: (DriveBackupEvent) -> Unit) {
    val update = prompt.pause == DriveBackupPause.Update
    // A missing account cannot be authorized again, so only the account chosen before the update is proposed.
    val proposed = prompt.account.takeIf { update }
    val dismiss = { onEvent(DriveBackupEvent.Dismiss) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(if (update) R.string.google_drive_sign_in_again_title else R.string.google_drive_account_not_found)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(if (update) R.string.google_drive_sign_in_again_message else R.string.google_drive_account_missing_message))
                prompt.account?.let { account ->
                    AccountRow(
                        name = account.name,
                        note = if (update) null else stringResource(R.string.google_drive_account_not_on_device),
                        onChange = proposed?.let { { onEvent(DriveBackupEvent.Connect(null)) } }
                    )
                }
                prompt.error?.let { ErrorText(it) }
            }
        },
        confirmButton = {
            TextButton(onClick = { onEvent(DriveBackupEvent.Connect(proposed)) }) {
                Text(stringResource(if (proposed != null) R.string.google_drive_sign_in else R.string.choose_an_account))
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss) { Text(stringResource(R.string.not_now)) }
        }
    )
}

@Composable
private fun ConnectedDialog(prompt: DriveBackupPrompt.Connected, onEvent: (DriveBackupEvent) -> Unit) {
    val dismiss = { onEvent(DriveBackupEvent.Dismiss) }
    val ok = @Composable { TextButton(onClick = dismiss) { Text(stringResource(android.R.string.ok)) } }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(if (prompt.error == null) R.string.google_drive_backup_resumed_title else R.string.google_drive_first_backup_failed_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (prompt.error == null) {
                    Text(stringResource(R.string.google_drive_backup_resumed_message))
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        ErrorText(prompt.error)
                        Text(stringResource(R.string.google_drive_backup_retry_later))
                    }
                }
                AccountRow(name = prompt.account.name, note = null, onChange = null)
            }
        },
        confirmButton = {
            if (prompt.error == null) {
                ok()
            } else {
                TextButton(onClick = { onEvent(DriveBackupEvent.Retry) }) { Text(stringResource(R.string.try_again)) }
            }
        },
        dismissButton = if (prompt.error == null) null else ok
    )
}

@Composable
private fun ProgressDialog(@StringRes message: Int, @StringRes action: Int, onAction: () -> Unit) {
    AlertDialog(
        onDismissRequest = onAction,
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                Text(stringResource(message))
            }
        },
        confirmButton = {
            TextButton(onClick = onAction) { Text(stringResource(action)) }
        }
    )
}

@Composable
private fun AccountRow(name: String, note: String?, onChange: (() -> Unit)?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(
            imageVector = Icons.Filled.AccountCircle,
            contentDescription = null,
            modifier = Modifier.size(40.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            note?.let { Text(text = it, style = MaterialTheme.typography.bodySmall) }
        }
        onChange?.let { TextButton(onClick = it) { Text(stringResource(R.string.google_drive_change_account)) } }
    }
}

@Composable
private fun ErrorText(@StringRes message: Int) {
    Text(text = stringResource(message), color = MaterialTheme.colorScheme.error)
}