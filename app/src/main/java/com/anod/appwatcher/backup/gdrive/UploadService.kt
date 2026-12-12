package com.anod.appwatcher.backup.gdrive

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.anod.appwatcher.AppWatcherActivity
import com.anod.appwatcher.utils.prefs
import info.anodsplace.applog.AppLog
import info.anodsplace.context.ApplicationContext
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

        fun schedule(requiresWifi: Boolean, requiresCharging: Boolean, context: Context) {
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

            WorkManager.getInstance(context).enqueueUniqueWork(TAG, ExistingWorkPolicy.REPLACE, request)
        }
    }

    override suspend fun doWork(): Result {
        AppLog.d("Scheduled call executed. Id: $id")
        AppLog.d("DriveSync perform upload")

        val googleAccount = GDriveSignIn.getLastSignedInAccount(applicationContext)
        if (googleAccount == null) {
            AppLog.e("Account is null")
            return Result.failure()
        }

        val worker = get<GDriveUpload> { parametersOf(googleAccount) }
        val driveSyncProblems = DriveSyncProblems(ApplicationContext(applicationContext), get(), prefs)
        try {
            worker.doUploadInBackground()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val recoverable = DriveService.extractUserRecoverableException(e)
            if (recoverable == null) {
                if (!driveSyncProblems.handle(e, TAG)) {
                    AppLog.e("UploadService::doWork - ${e.message}", e)
                }
            } else {
                AppLog.e("UploadService::doWork requires interactive sign in: ${e.message}", TAG)
            }
            recoverable?.let {
                val settingActivity = AppWatcherActivity.gDriveSignInIntent(applicationContext).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                GDriveSignIn.showResolutionNotification(
                    PendingIntent.getActivity(applicationContext, 0, settingActivity, PendingIntent.FLAG_IMMUTABLE),
                    info.anodsplace.context.ApplicationContext(applicationContext)
                )
            }
            return Result.failure()
        }

        prefs.lastDriveSyncTime = System.currentTimeMillis()
        driveSyncProblems.resolved()
        return Result.success()
    }
}