package com.anod.appwatcher.github

import androidx.room.withTransaction
import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.contentValues
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.AppChange
import com.anod.appwatcher.database.entities.Price
import com.anod.appwatcher.sync.UpdatedApp
import com.anod.appwatcher.utils.compareLettersAndDigits
import info.anodsplace.applog.AppLog
import java.io.IOException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

internal class GitHubWatchList(private val database: AppsDatabase, private val feed: GitHubFeed) {
    data class Result(val updates: List<UpdatedApp>, val unavailable: Int)

    suspend fun add(repository: GitHubRepository): Boolean {
        val existing = database.apps().loadApp(repository.id)
        if (existing != null && existing.status != App.STATUS_DELETED) return false
        val releases = feed.load(repository)
        return database.withTransaction {
            if (database.apps().loadApp(repository.id) != existing) return@withTransaction false
            val app = App(
                rowId = existing?.rowId ?: -1,
                appId = repository.id,
                packageName = repository.id,
                versionNumber = 0,
                versionName = "",
                title = repository.name,
                creator = repository.name.substringBefore('/'),
                iconUrl = "https://github.com/${repository.name.substringBefore('/')}.png?size=128",
                status = App.STATUS_NORMAL,
                uploadDate = "",
                price = Price("", "", 0),
                detailsUrl = repository.releasesUrl,
                uploadTime = 0L,
                appType = "github",
                syncTime = 0L,
                recentFlag = false
            )
            val rowId = if (existing == null) AppListTable.Queries.insertInTransaction(app, database).toInt() else existing.rowId
            check(rowId > 0)
            database.changelog().deleteForApp(app.appId)
            save(app.copy(rowId = rowId), releases, initial = true)
            true
        }
    }

    suspend fun refresh(apps: List<App>, lastUpdatesViewed: Boolean): Result {
        val updates = mutableListOf<UpdatedApp>()
        var unavailable = 0
        // Bound both concurrent requests and the number of parsed feeds held before a commit.
        for (batch in apps.chunked(FEED_BATCH_SIZE)) {
            val results = coroutineScope {
                batch.map { app -> async { loadReleases(app) } }.awaitAll()
            }
            unavailable += results.count { it == null }
            if (results.all { it == null }) continue
            database.withTransaction {
                batch.forEachIndexed { index, app ->
                    val releases = results[index] ?: return@forEachIndexed
                    applyReleases(app, releases, lastUpdatesViewed)?.let(updates::add)
                }
            }
        }
        return Result(updates, unavailable)
    }

    private suspend fun loadReleases(app: App): List<GitHubRelease>? = try {
        val repo = GitHubRepository.parse(app.appId.removePrefix(GITHUB_PREFIX)) ?: throw IOException("Invalid repository")
        feed.load(repo)
    } catch (e: IOException) {
        AppLog.w("Cannot refresh GitHub feed for row ${app.rowId}: ${e.javaClass.simpleName}", "UpdateCheck")
        null
    }

    private suspend fun applyReleases(app: App, releases: List<GitHubRelease>, lastUpdatesViewed: Boolean): UpdatedApp? {
        // A user can unwatch or restore a backup while the request is in flight.
        if (database.apps().loadAppRow(app.rowId) != app) return null
        val latest = database.changelog().latest(app.appId)
        val baseline = releases.indexOfFirst { it.tag == app.versionName }
        // Watchlist backups include the last tag but not necessarily its release notes.
        if (baseline >= 0 && (latest?.versionName != app.versionName || latest.versionCode != app.versionNumber)) {
            database.changelog().deleteForApp(app.appId)
            val restored = releases.drop(baseline).take(app.versionNumber)
            saveChanges(app, restored, app.versionNumber - restored.size)
        }
        val unseen = newReleases(app, releases, baseline)
        if (unseen.isEmpty()) {
            if (lastUpdatesViewed && app.status == App.STATUS_UPDATED) {
                database.apps().clearUpdateStatus(app.rowId)
            }
            return null
        }
        val updated = save(app, unseen, initial = false)
        val notes = unseen.first().notes
        return UpdatedApp(updated, notes, installedVersionCode = 0, installedEnabled = false, isNewUpdate = true)
            .copy(noNewDetails = notes.compareLettersAndDigits(latest?.details))
    }

    private val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault())

    private suspend fun newReleases(app: App, releases: List<GitHubRelease>, baseline: Int): List<GitHubRelease> {
        if (baseline == 0) return emptyList()
        if (app.versionName.isEmpty()) return releases
        val known = database.changelog().versionNames(app.appId).toSet()
        if (baseline > 0) return releases.take(baseline).filterNot { it.tag in known }
        // A deleted tag can expose older releases at the bottom of the feed.
        return releases.takeWhile { it.tag !in known && it.updated.toEpochMilli() > app.uploadTime }
    }

    private fun saveChanges(app: App, releases: List<GitHubRelease>, startCode: Int) {
        // Git tags have no integer version code. Assign local sequence numbers for the changelog join.
        var code = startCode
        for (release in releases.asReversed()) {
            val change = AppChange(app.appId, ++code, release.tag, release.notes, date.format(release.updated), false)
            AppListTable.Queries.insertChangelogInTransaction(change.contentValues, app.rowId.toLong(), database)
        }
    }

    private suspend fun save(app: App, releases: List<GitHubRelease>, initial: Boolean): App {
        saveChanges(app, releases, app.versionNumber)
        val latest = releases.firstOrNull()
        val updated = app.copy(
            versionNumber = app.versionNumber + releases.size,
            versionName = latest?.tag.orEmpty(),
            uploadTime = latest?.updated?.toEpochMilli() ?: 0L,
            uploadDate = latest?.let { date.format(it.updated) }.orEmpty(),
            status = if (initial) App.STATUS_NORMAL else App.STATUS_UPDATED,
            syncTime = if (initial) 0L else System.currentTimeMillis()
        )
        check(database.apps().update(updated) == 1)
        return updated
    }

    private companion object {
        const val FEED_BATCH_SIZE = 4
    }
}