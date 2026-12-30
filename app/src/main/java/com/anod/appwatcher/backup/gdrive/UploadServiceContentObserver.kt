package com.anod.appwatcher.backup.gdrive

import android.content.Context
import androidx.room.InvalidationTracker
import androidx.work.ExistingWorkPolicy
import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.AppTagsTable
import com.anod.appwatcher.database.TagsTable
import com.anod.appwatcher.preferences.Preferences
import info.anodsplace.applog.AppLog
import java.util.concurrent.atomic.AtomicLong

/**
 * @author Alex Gavrishev
 * @date 26/06/2017
 */

class UploadServiceContentObserver(private val context: Context, private val prefs: Preferences)
: InvalidationTracker.Observer(AppListTable.TABLE, TagsTable.TABLE, AppTagsTable.TABLE) {

    private val changes = AtomicLong()
    internal val revision: Long get() = changes.get()

    override fun onInvalidated(tables: Set<String>) {
        changes.incrementAndGet()
        // The first merge writes remote rows to Room. Do not let those writes cancel their own worker.
        schedule(if (prefs.lastDriveSyncTime == -1L) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE)
    }

    // A late invalidation or follow-up must not enqueue more work after cancellation.
    @Synchronized
    internal fun schedule(policy: ExistingWorkPolicy) {
        if (!prefs.isDriveSyncEnabled || prefs.isDriveAccountSignInRequired) return
        AppLog.d("Schedule GDrive upload: $policy")
        UploadService.schedule(prefs.isWifiOnly, prefs.isRequiresCharging, policy, context)
    }

    @Synchronized
    internal fun cancel() = UploadService.cancel(context)

    /** Uploads later watch list changes; registering again replaces an earlier registration. */
    internal fun observe(invalidationTracker: InvalidationTracker) {
        invalidationTracker.removeObserver(this)
        invalidationTracker.addObserver(this)
    }
}