package com.anod.appwatcher.backup.gdrive

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.anod.appwatcher.R
import com.anod.appwatcher.preferences.driveBackupTime

/** Shows paused Drive backup with its current setting, resumes it with the proposed account and confirms the first backup. */
@Composable
internal fun DriveBackupDialog(prompt: DriveBackupPrompt, onEvent: (DriveBackupEvent) -> Unit) {
    when (prompt) {
        DriveBackupPrompt.Hidden -> Unit
        is DriveBackupPrompt.Paused -> PausedDialog(prompt, onEvent)
        is DriveBackupPrompt.Connecting -> {
            key(prompt.request) {
                DriveAccountPicker(prompt.account) { onEvent(DriveBackupEvent.AccountResult(prompt.request, it)) }
            }
            ProgressDialog(message = R.string.google_drive_connecting, onHide = null)
        }
        is DriveBackupPrompt.BackingUp -> ProgressDialog(message = R.string.google_drive_backing_up, onHide = { onEvent(DriveBackupEvent.Dismiss) })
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
        title = { Text(stringResource(if (update) R.string.google_drive_update_title else R.string.google_drive_account_not_found)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(if (update) R.string.google_drive_update_message else R.string.google_drive_account_missing_message))
                CurrentSetting(
                    status = stringResource(R.string.google_drive_status_paused),
                    account = when {
                        prompt.account == null -> stringResource(R.string.google_drive_status_no_account)
                        update -> stringResource(R.string.google_drive_status_account, prompt.account.name)
                        else -> stringResource(R.string.google_drive_status_account_missing, prompt.account.name)
                    },
                    lastBackup = prompt.lastBackup,
                    onChangeAccount = proposed?.let { { onEvent(DriveBackupEvent.Connect(null)) } }
                )
                prompt.error?.let { ErrorText(it) }
            }
        },
        confirmButton = {
            TextButton(onClick = { onEvent(DriveBackupEvent.Connect(proposed)) }) {
                Text(stringResource(if (proposed != null) R.string.google_drive_use_account else R.string.choose_an_account))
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
        title = { Text(stringResource(if (prompt.error == null) R.string.google_drive_backup_resumed_title else R.string.gdrive_connected)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (prompt.error == null) {
                    Text(stringResource(R.string.google_drive_backup_resumed_message))
                } else {
                    Text(stringResource(R.string.google_drive_first_backup_failed))
                    ErrorText(prompt.error)
                    Text(stringResource(R.string.google_drive_backup_retry_later))
                }
                CurrentSetting(
                    status = stringResource(R.string.google_drive_status_on),
                    account = stringResource(R.string.google_drive_status_account, prompt.account.name),
                    lastBackup = prompt.lastBackup,
                    onChangeAccount = null
                )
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
private fun ProgressDialog(@StringRes message: Int, onHide: (() -> Unit)?) {
    AlertDialog(
        onDismissRequest = { onHide?.invoke() },
        title = { Text(stringResource(R.string.google_drive_update_title)) },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                Text(stringResource(message))
            }
        },
        confirmButton = {
            if (onHide != null) TextButton(onClick = onHide) { Text(stringResource(R.string.hide)) }
        }
    )
}

@Composable
private fun CurrentSetting(status: String, account: String, lastBackup: Long, onChangeAccount: (() -> Unit)?) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.google_drive_current_setting),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Text(status)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = account, modifier = Modifier.weight(1f))
                if (onChangeAccount != null) {
                    TextButton(onClick = onChangeAccount) { Text(stringResource(R.string.google_drive_change_account)) }
                }
            }
            Text(stringResource(R.string.google_drive_status_last_backup, driveBackupTime(LocalContext.current, lastBackup)))
        }
    }
}

@Composable
private fun ErrorText(@StringRes message: Int) {
    Text(text = stringResource(message), color = MaterialTheme.colorScheme.error)
}