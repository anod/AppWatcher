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
    data class ImportResult(val added: Int, val duplicates: Int, val failed: Set<String>)

    private sealed interface FeedResult {
        data class Loaded(val app: App, val releases: List<GitHubRelease>) : FeedResult
        data object Unavailable : FeedResult
    }

    private sealed interface Addition {
        data object Added : Addition
        data object Duplicate : Addition
        data class Failed(val id: String) : Addition
    }

    // Keep release notes out of the navigation bundle. Only reuse the exact search result, never a later search.
    @Volatile
    private var lastSearch: FeedResult.Loaded? = null

    suspend fun search(repository: GitHubRepository): App {
        val releases = feed.load(repository)
        val app = repository.toApp().withReleases(releases, initial = true)
        lastSearch = FeedResult.Loaded(app, releases)
        return app
    }

    suspend fun previewChanges(app: App): List<AppChange> {
        val releases = previewReleases(app)
        return releases.mapIndexed { index, release -> release.toChange(app.appId, releases.size - index) }
    }

    private suspend fun previewReleases(app: App): List<GitHubRelease> {
        val cached = lastSearch
        if (cached?.app === app) return cached.releases
        return loadFeed(app).also { lastSearch = FeedResult.Loaded(app, it) }
    }

    suspend fun addPreview(app: App): Boolean = add(app.copy(versionNumber = 0)) { previewReleases(app) }

    suspend fun add(repository: GitHubRepository): Boolean = add(repository.toApp()) { feed.load(repository) }

    suspend fun addAll(repositories: List<GitHubRepository>): ImportResult {
        val results = repositories.chunked(FEED_BATCH_SIZE).flatMap { batch ->
            batch.mapConcurrent { repository ->
                try {
                    if (add(repository)) Addition.Added else Addition.Duplicate
                } catch (_: IOException) {
                    Addition.Failed(repository.id)
                }
            }
        }
        return ImportResult(
            added = results.count { it == Addition.Added },
            duplicates = results.count { it == Addition.Duplicate },
            failed = results.filterIsInstance<Addition.Failed>().map { it.id }.toSet()
        )
    }

    private fun GitHubRepository.toApp() = App(
        rowId = -1,
        appId = id,
        packageName = id,
        versionNumber = 0,
        versionName = "",
        title = name,
        creator = name.substringBefore('/'),
        iconUrl = "https://github.com/${name.substringBefore('/')}.png?size=128",
        status = App.STATUS_NORMAL,
        uploadDate = "",
        price = Price("", "", 0),
        detailsUrl = releasesUrl,
        uploadTime = 0L,
        appType = "github",
        syncTime = 0L,
        recentFlag = false
    )

    private suspend fun add(app: App, load: suspend () -> List<GitHubRelease>): Boolean {
        val existing = database.apps().loadApp(app.appId)
        if (existing != null && existing.status != App.STATUS_DELETED) return false
        val releases = load()
        return database.withTransaction {
            if (database.apps().loadApp(app.appId) != existing) return@withTransaction false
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
            val results = batch.mapConcurrent(::loadReleases)
            val loaded = results.filterIsInstance<FeedResult.Loaded>()
            unavailable += results.size - loaded.size
            if (loaded.isEmpty()) continue
            database.withTransaction {
                for ((app, releases) in loaded) {
                    applyReleases(app, releases, lastUpdatesViewed)?.let(updates::add)
                }
            }
        }
        return Result(updates, unavailable)
    }

    private suspend fun loadFeed(app: App): List<GitHubRelease> {
        val repo = GitHubRepository.fromId(app.appId) ?: throw IOException("Invalid repository")
        return feed.load(repo)
    }

    private suspend fun <T, R> List<T>.mapConcurrent(action: suspend (T) -> R): List<R> = coroutineScope {
        map { async { action(it) } }.awaitAll()
    }

    private suspend fun loadReleases(app: App): FeedResult = try {
        FeedResult.Loaded(app, loadFeed(app))
    } catch (e: IOException) {
        AppLog.w("Cannot refresh GitHub feed for row ${app.rowId}: ${e.javaClass.simpleName}", "UpdateCheck")
        FeedResult.Unavailable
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
            val change = release.toChange(app.appId, ++code)
            AppListTable.Queries.insertChangelogInTransaction(change.contentValues, app.rowId.toLong(), database)
        }
    }

    private fun GitHubRelease.toChange(appId: String, version: Int) =
        AppChange(appId, version, tag, notes, date.format(updated), false)

    private fun App.withReleases(releases: List<GitHubRelease>, initial: Boolean): App {
        val latest = releases.firstOrNull()
        return copy(
            versionNumber = versionNumber + releases.size,
            versionName = latest?.tag.orEmpty(),
            uploadTime = latest?.updated?.toEpochMilli() ?: 0L,
            uploadDate = latest?.let { date.format(it.updated) }.orEmpty(),
            status = if (initial) App.STATUS_NORMAL else App.STATUS_UPDATED,
            syncTime = if (initial) 0L else System.currentTimeMillis()
        )
    }

    private suspend fun save(app: App, releases: List<GitHubRelease>, initial: Boolean): App {
        saveChanges(app, releases, app.versionNumber)
        val updated = app.withReleases(releases, initial)
        check(database.apps().update(updated) == 1)
        return updated
    }

    private companion object {
        const val FEED_BATCH_SIZE = 4
    }
}