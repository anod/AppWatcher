package com.anod.appwatcher.utils

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.anod.appwatcher.sync.UpdateCheck
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

enum class SyncProgress {
    Refreshing,
    Finished,
    NoUpdates,
    GitHubFailed,
    PlayTokenFailed,
    PlayAccountRequired;

    val isRefreshing: Boolean get() = this == Refreshing
}

fun syncProgressFlow(application: Application): Flow<SyncProgress> = callbackFlow {
    val syncFinishedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UpdateCheck.SYNC_PROGRESS -> trySendBlocking(SyncProgress.Refreshing)
                UpdateCheck.SYNC_STOP -> {
                    val gitHubFailed = intent.getBooleanExtra(UpdateCheck.EXTRA_GITHUB_FAILED, false)
                    if (gitHubFailed) trySendBlocking(SyncProgress.GitHubFailed)
                    val progress = when {
                        intent.getBooleanExtra(UpdateCheck.EXTRA_PLAY_ACCOUNT_REQUIRED, false) -> SyncProgress.PlayAccountRequired
                        intent.getBooleanExtra(UpdateCheck.EXTRA_PLAY_TOKEN_FAILED, false) -> SyncProgress.PlayTokenFailed
                        gitHubFailed -> return
                        intent.getIntExtra(UpdateCheck.EXTRA_UPDATES_COUNT, -1) == 0 -> SyncProgress.NoUpdates
                        else -> SyncProgress.Finished
                    }
                    trySendBlocking(progress)
                }
            }
        }
    }
    val filter = IntentFilter().apply {
        addAction(UpdateCheck.SYNC_PROGRESS)
        addAction(UpdateCheck.SYNC_STOP)
    }

    ContextCompat.registerReceiver(
        application,
        syncFinishedReceiver,
        filter,
        ContextCompat.RECEIVER_NOT_EXPORTED
    )

    awaitClose {
        application.unregisterReceiver(syncFinishedReceiver)
    }
}