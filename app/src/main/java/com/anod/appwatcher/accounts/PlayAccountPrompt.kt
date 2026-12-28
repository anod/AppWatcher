package com.anod.appwatcher.accounts

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.anod.appwatcher.R
import com.anod.appwatcher.search.RetryButton
import com.anod.appwatcher.utils.POST_NOTIFICATIONS_PERMISSION
import com.anod.appwatcher.utils.isPostNotificationsPermissionRequired
import com.anod.appwatcher.utils.postNotificationsPermissionRequestInput
import info.anodsplace.permissions.AppPermissions

@Composable
internal fun playAccountViewModel(onAccountReady: () -> Unit = {}): PlayAccountViewModel {
    val model: PlayAccountViewModel = viewModel()
    val context = LocalContext.current
    val currentOnAccountReady by rememberUpdatedState(onAccountReady)
    val chooser = rememberLauncherForActivityResult(AccountSelectionRequest()) {
        model.handleEvent(PlayAccountEvent.Selected(it))
    }
    val authorization = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.handleEvent(PlayAccountEvent.ResumeAuthorization)
    }
    val permission = rememberLauncherForActivityResult(AppPermissions.Request()) {
        model.handleEvent(PlayAccountEvent.NotificationPermissionResult(it[POST_NOTIFICATIONS_PERMISSION] == true))
    }
    LaunchedEffect(model) {
        model.viewActions.collect { action ->
            when (action) {
                is PlayAccountAction.Choose -> chooser.launch(action.account)
                is PlayAccountAction.Authorize -> authorization.launch(action.intent)
                is PlayAccountAction.Error -> Toast.makeText(context, action.message, Toast.LENGTH_SHORT).show()
                PlayAccountAction.Initialized -> currentOnAccountReady()
                PlayAccountAction.RequestNotificationPermission -> if (isPostNotificationsPermissionRequired()) {
                    permission.launch(postNotificationsPermissionRequestInput())
                } else {
                    model.handleEvent(PlayAccountEvent.NotificationPermissionResult(true))
                }
            }
        }
    }
    return model
}

@Composable
internal fun PlayListPrompt(access: PlayAccess, onEvent: (PlayAccountEvent) -> Unit, modifier: Modifier = Modifier) {
    when (access) {
        PlayAccess.Required -> PlayAccountPrompt(
            message = stringResource(R.string.play_account_required),
            onChoose = { onEvent(PlayAccountEvent.Choose) },
            modifier = modifier
        )
        PlayAccess.Checking -> CircularProgressIndicator(modifier = modifier)
        PlayAccess.Failed -> RetryButton(onRetryClick = { onEvent(PlayAccountEvent.Retry) })
        PlayAccess.Ready -> Unit
    }
}

@Composable
internal fun PlayAccountPrompt(message: String, onChoose: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = message, textAlign = TextAlign.Center)
        Button(onClick = onChoose) {
            Text(text = stringResource(R.string.choose_an_account))
        }
    }
}

@Composable
internal fun PlayRefreshDialog(onChoose: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(stringResource(R.string.play_account_refresh)) },
        confirmButton = {
            TextButton(onClick = onChoose) { Text(stringResource(R.string.choose_an_account)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        }
    )
}