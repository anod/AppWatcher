package com.anod.appwatcher.backup.gdrive

import android.accounts.Account
import android.text.format.Formatter
import androidx.room.withTransaction
import com.anod.appwatcher.backup.DbJsonWriter
import com.anod.appwatcher.database.AppTagsTable
import com.anod.appwatcher.database.AppsDatabase
import info.anodsplace.applog.AppLog
import info.anodsplace.context.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * @author Alex Gavrishev
 * @date 26/06/2017
 */
class GDriveUpload(private val googleAccount: Account, private val context: ApplicationContext, private val database: AppsDatabase) {

    @Throws(Exception::class)
    suspend fun doUploadInBackground() {
        sLock.withLock {
            try {
                doUploadLocked(database)
            } catch (e: Exception) {
                throw e
            }
        }
    }

    @Throws(Exception::class)
    private suspend fun doUploadLocked(db: AppsDatabase) = withContext(Dispatchers.IO) {
        AppLog.i("Upload to remote " + AppListFile.fileName, "GDriveUpload")

        val driveClient = DriveService(createCredentials(context.actual, googleAccount), "AppWatcher")
        val file = DriveIdFile(AppListFile, driveClient, context.actual)

        file.uploadAndClean(file.getId(), db, context, "GDriveUpload")
    }

    companion object {
        /**
         * Lock used when maintaining queue of requested updates.
         */
        private val sLock = Mutex()
    }
}

internal suspend fun DriveIdFile.uploadAndClean(driveId: String?, db: AppsDatabase, context: ApplicationContext, tag: String) {
    val deletedTagIds = db.tags().loadDeletedIds()
    val uploaded = write(driveId, DbJsonWriter(), db)
    AppLog.i("Uploaded ${Formatter.formatShortFileSize(context.actual, uploaded.bytes)}", tag)

    db.withTransaction {
        val numRows = uploaded.deletedApps.sumOf { db.apps().cleanDeleted(it.rowId, it.packageName) }
        val numTags = db.appTags().clean()
        AppTagsTable.Queries.clean(db)
        val numDeletedTags = if (deletedTagIds.isNotEmpty()) {
            db.tags().cleanDeleted(deletedTagIds)
        } else {
            0
        }
        AppLog.i("Cleaned $numRows locally deleted apps, $numTags tags, $numDeletedTags deleted tag records", tag)
    }
}