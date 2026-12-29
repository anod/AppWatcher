package com.anod.appwatcher.backup.gdrive

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.http.HttpResponseException
import info.anodsplace.applog.AppLog
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.parameter.parametersOf

/**
 * @author Alex Gavrishev
 * @date 13/06/2017
 */
class UploadService(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params), KoinComponent {

    companion object {
        private const val WINDOW_START_DELAY_SECONDS = 60L
        private const val TAG = "GDriveUpload"

        fun schedule(requiresWifi: Boolean, requiresCharging: Boolean, policy: ExistingWorkPolicy, context: Context) {
            val constraints: Constraints = Constraints.Builder().apply {
                setRequiresCharging(requiresCharging)
                if (requiresWifi) {
                    setRequiredNetworkType(NetworkType.UNMETERED)
                } else {
                    setRequiredNetworkType(NetworkType.CONNECTED)
                }
            }.build()

            val request: OneTimeWorkRequest =
                OneTimeWorkRequest.Builder(UploadService::class.java)
                    .setInputData(Data.EMPTY)
                    .setConstraints(constraints)
                    .setInitialDelay(WINDOW_START_DELAY_SECONDS, TimeUnit.SECONDS)
                    .build()

            WorkManager.getInstance(context).enqueueUniqueWork(TAG, policy, request)
        }

        internal fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(TAG)
        }
    }

    override suspend fun doWork(): Result {
        AppLog.d("Scheduled call executed. Id: $id")
        val driveSyncProblems = get<DriveSyncProblems>()
        val session = driveSyncProblems.syncSession(TAG) ?: return Result.failure()
        val observer = get<UploadServiceContentObserver>()
        var snapshotRevision: Long? = null
        try {
            val completed = driveSyncProblems.runSync(session) { account ->
                // A queued upload can run before scheduled maintenance after an account change.
                if (session.lastSyncTime == -1L) {
                    get<GDriveSync> { parametersOf(account) }.doSync { snapshotRevision = observer.revision }
                } else {
                    get<GDriveUpload> { parametersOf(account) }.doUploadInBackground()
                }
            }
            if (!completed) return Result.failure()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val recoverable = if (e is GDriveSync.SyncError) e.error else DriveService.extractUserRecoverableException(e)
            if (recoverable != null) {
                AppLog.w("Upload requires interactive sign in", TAG)
                driveSyncProblems.notifySignInRequired(session.generation)
            } else if (!driveSyncProblems.handle(e, TAG, session.generation)) {
                // KEEP folded local edits into this worker. Retry the full merge with WorkManager backoff.
                if (e is GDriveSync.SyncError && e.isTransientTransferFailure()) {
                    if (!driveSyncProblems.isSessionActive(session.generation)) return Result.failure()
                    AppLog.w("Retrying initial Drive merge after a network failure", TAG)
                    return Result.retry()
                }
                AppLog.e("UploadService::doWork - ${e.message}", e)
            }
            return Result.failure()
        }

        // KEEP coalesced changes during the merge, including edits too late for the outgoing file.
        if (snapshotRevision != null && snapshotRevision != observer.revision) {
            observer.schedule(ExistingWorkPolicy.APPEND_OR_REPLACE)
        }
        return Result.success()
    }
}

private fun GDriveSync.SyncError.isTransientTransferFailure(): Boolean = when (val error = cause) {
    is HttpResponseException -> when (error.statusCode) {
        408, 429, in 500..599 -> true
        403 -> error is GoogleJsonResponseException && error.details?.errors?.any {
            it.reason == "rateLimitExceeded" || it.reason == "userRateLimitExceeded"
        } == true
        else -> false
    }
    is EOFException, is SocketException, is SocketTimeoutException, is UnknownHostException -> true
    is IOException -> error.message == "NetworkError"
    else -> false
}