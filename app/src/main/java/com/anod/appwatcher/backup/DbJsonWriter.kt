package com.anod.appwatcher.backup

import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.PackageRowPair
import info.anodsplace.framework.json.JsonWriter
import java.io.IOException
import java.io.Writer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * @author alex
 * *
 * @date 2015-02-27
 */

typealias TagId = Int

class DbJsonWriter {

    /** Returns only the app deletion markers serialized into this snapshot. */
    @Throws(IOException::class)
    suspend fun write(file: Writer, db: AppsDatabase): List<PackageRowPair> = withContext(Dispatchers.IO) {
        val writer = JsonWriter(file)
        writer.beginObject()

        val tags = db.tags().load().associateBy { it.id }
        val appsTags = mutableMapOf<String, MutableList<TagId>>()
        db.appTags().load().forEach {
            if (appsTags[it.appId] == null) {
                appsTags[it.appId] = mutableListOf()
            }
            appsTags[it.appId]!!.add(it.tagId)
        }

        val appList = writer.name("apps")
        appList.beginArray()
        val deletedApps = buildList {
            AppListTable.Queries.load(true, db.apps()).use { apps ->
                apps.forEach { app ->
                    val appTags = appsTags[app.appId]?.mapNotNull { tags[it] }.orEmpty()
                    AppJsonObject.write(app, appTags, appList)
                    if (app.status == App.STATUS_DELETED) {
                        add(PackageRowPair(app.rowId, app.packageName))
                    }
                }
            }
        }
        appList.endArray()

        val tagList = writer.name("tags")
        tagList.beginArray()
        tags.forEach { TagJsonObject(it.value, tagList) }
        tagList.endArray()

        writer.endObject()
        writer.close()
        deletedApps
    }
}