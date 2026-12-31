package com.anod.appwatcher.releases

import androidx.room.withTransaction
import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.AppTagsTable
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.contentValues
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.AppChange
import com.anod.appwatcher.database.entities.Price
import com.anod.appwatcher.sync.UpdatedApp
import com.anod.appwatcher.utils.compareLettersAndDigits
import java.io.IOException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class ReleaseWatchList(private val database: AppsDatabase, private val feed: ReleaseFeed) {
    data class Batch(val checked: Int, val updates: List<UpdatedApp>, val failures: List<IOException>)

    // Moved maps an imported repository id to the canonical id it was saved under.
    data class ImportResult(val added: Int, val duplicates: Int, val failed: Set<String>, val moved: Map<String, String>)

    private sealed interface FeedResult {
        data class Loaded(val app: App, val releases: List<FeedRelease>) : FeedResult
        data class Unavailable(val error: IOException) : FeedResult
    }

    private sealed interface Addition {
        data class Added(val savedId: String) : Addition
        data class Duplicate(val savedId: String) : Addition
        data class Failed(val id: String) : Addition
    }

    // Keep release notes out of the navigation bundle. Only reuse the exact search result, never a later search.
    @Volatile
    private var lastSearch: FeedResult.Loaded? = null

    suspend fun search(repository: ReleaseRepository): App = canonical(repository) { exact ->
        val releases = feed.load(exact)
        val app = exact.toApp().withReleases(releases, initial = true)
        lastSearch = FeedResult.Loaded(app, releases)
        app
    }

    suspend fun previewChanges(app: App): List<AppChange> {
        val releases = previewReleases(app)
        return releases.mapIndexed { index, release -> release.toChange(app.appId, releases.size - index, noNewDetails = false) }
    }

    private suspend fun previewReleases(app: App): List<FeedRelease> {
        val cached = lastSearch
        if (cached?.app === app) return cached.releases
        return loadFeed(app).also { lastSearch = FeedResult.Loaded(app, it) }
    }

    suspend fun add(app: App): Boolean = add(app.copy(rowId = -1, versionNumber = 0), { emptySet() }) { rewatch ->
        if (rewatch || app.rowId > 0) loadFeed(app) else previewReleases(app)
    }

    suspend fun add(repository: ReleaseRepository): Boolean = add(repository) { emptySet() } is Addition.Added

    private suspend fun add(repository: ReleaseRepository, tagIds: suspend (ReleaseRepository) -> Set<Int>): Addition = canonical(repository) { exact ->
        val added = add(exact.toApp(), { tagIds(repository) }) { feed.load(exact) }
        if (added) Addition.Added(exact.id) else Addition.Duplicate(exact.id)
    }

    // Save the canonical id so a case variant cannot add a duplicate. Retry only once.
    private suspend fun <T> canonical(repository: ReleaseRepository, action: suspend (ReleaseRepository) -> T): T = try {
        action(repository)
    } catch (e: ReleaseFeedMovedException) {
        action(e.repository)
    }

    // Tag ids are resolved inside the add transaction, so tags created there are kept only with the added app.
    suspend fun addAll(repositories: List<ReleaseRepository>, tagIds: suspend (ReleaseRepository) -> Set<Int>): ImportResult {
        val results = repositories.chunked(FEED_BATCH_SIZE).flatMap { batch ->
            batch.mapConcurrent { repository ->
                val result = try {
                    add(repository, tagIds)
                } catch (_: IOException) {
                    Addition.Failed(repository.id)
                }
                repository.id to result
            }
        }
        return ImportResult(
            added = results.count { it.second is Addition.Added },
            duplicates = results.count { it.second is Addition.Duplicate },
            failed = results.mapNotNull { (it.second as? Addition.Failed)?.id }.toSet(),
            moved = results.mapNotNull { (id, result) ->
                val saved = when (result) {
                    is Addition.Added -> result.savedId
                    is Addition.Duplicate -> result.savedId
                    is Addition.Failed -> id
                }
                if (saved == id) null else id to saved
            }.toMap()
        )
    }

    private suspend fun add(app: App, tagIds: suspend () -> Set<Int>, load: suspend (rewatch: Boolean) -> List<FeedRelease>): Boolean {
        val existing = database.apps().loadApp(app.appId)
        if (existing != null && existing.status != App.STATUS_DELETED) return false
        val releases = load(existing != null)
        return database.withTransaction {
            if (database.apps().loadApp(app.appId) != existing) return@withTransaction false
            val rowId = if (existing == null) AppListTable.Queries.insertInTransaction(app, database).toInt() else existing.rowId
            check(rowId > 0)
            database.changelog().deleteForApp(app.appId)
            save(app.copy(rowId = rowId), releases, initial = true, noNewDetails = false)
            val ids = tagIds()
            if (ids.isNotEmpty()) {
                for (tagId in database.tags().loadIds().filter { it in ids }) {
                    check(AppTagsTable.Queries.insert(tagId, app.appId, database) > 0)
                }
            }
            true
        }
    }

    suspend fun refresh(apps: List<App>, lastUpdatesViewed: Boolean, onBatch: (Batch) -> Unit) {
        // Bound both concurrent requests and the number of parsed feeds held before a commit.
        for (batch in apps.chunked(FEED_BATCH_SIZE)) {
            val results = batch.mapConcurrent(::loadReleases)
            val loaded = results.filterIsInstance<FeedResult.Loaded>()
            val failures = results.filterIsInstance<FeedResult.Unavailable>().map { it.error }
            currentCoroutineContext().ensureActive()
            // Hand off only committed updates, even if cancellation arrives as Room returns.
            withContext(NonCancellable) {
                val updates = if (loaded.isEmpty()) {
                    emptyList()
                } else {
                    database.withTransaction {
                        loaded.mapNotNull { (app, releases) -> applyReleases(app, releases, lastUpdatesViewed) }
                    }
                }
                onBatch(Batch(batch.size, updates, failures))
            }
        }
    }

    private suspend fun loadFeed(app: App): List<FeedRelease> {
        val repo = ReleaseRepository.fromId(app.appId) ?: throw IOException("Invalid repository")
        return feed.load(repo)
    }

    private suspend fun <T, R> List<T>.mapConcurrent(action: suspend (T) -> R): List<R> = coroutineScope {
        map { async { action(it) } }.awaitAll()
    }

    private suspend fun loadReleases(app: App): FeedResult = try {
        FeedResult.Loaded(app, loadFeed(app))
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        FeedResult.Unavailable(e)
    }

    private suspend fun applyReleases(app: App, releases: List<FeedRelease>, lastUpdatesViewed: Boolean): UpdatedApp? {
        // A user can unwatch or restore a backup while the request is in flight.
        if (database.apps().loadAppRow(app.rowId) != app) return null
        val latest = database.changelog().latest(app.appId)
        val baseline = releases.indexOfFirst { it.tag == app.versionName }
        // Watchlist backups include the last tag but not necessarily its release notes.
        val previousNotes = if (baseline >= 0 && (latest?.versionName != app.versionName || latest.versionCode != app.versionNumber)) {
            restoreChanges(app, releases, baseline)
        } else {
            latest?.details
        }
        val unseen = newReleases(app, releases, baseline)
        if (unseen.isEmpty()) {
            if (lastUpdatesViewed && app.status == App.STATUS_UPDATED) {
                database.apps().clearUpdateStatus(app.rowId)
            }
            return null
        }
        val notes = unseen.first().notes
        val noNewDetails = notes.compareLettersAndDigits(previousNotes)
        val updated = save(app, unseen, initial = false, noNewDetails = noNewDetails)
        return UpdatedApp(updated, notes, installedVersionCode = 0, installedEnabled = false, isNewUpdate = true)
            .copy(noNewDetails = noNewDetails)
    }

    private val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault())

    private suspend fun restoreChanges(app: App, releases: List<FeedRelease>, baseline: Int): String {
        database.changelog().deleteForApp(app.appId)
        val restored = buildList {
            add(releases[baseline])
            // An edit can move an older tag ahead of the saved release while local history is missing.
            val saved = app.versionName.numericVersion()
            if (saved != null) {
                for (release in releases.take(baseline)) {
                    val version = release.tag.numericVersion() ?: continue
                    if (!version.isNewerThan(saved)) add(release)
                }
            }
            addAll(releases.drop(baseline + 1))
        }
        val notes = restored.first().notes
        val unchanged = app.status == App.STATUS_UPDATED && notes.compareLettersAndDigits(restored.getOrNull(1)?.notes)
        saveChanges(app, restored, app.versionNumber - restored.size, noNewDetails = unchanged)
        return notes
    }

    private suspend fun newReleases(app: App, releases: List<FeedRelease>, baseline: Int): List<FeedRelease> {
        if (baseline == 0) return emptyList()
        if (app.versionName.isEmpty()) return releases
        val known = database.changelog().versionNames(app.appId).toSet()
        if (baseline > 0) return releases.take(baseline).filterNot { it.tag in known }
        // An edit can move an old tag ahead of a new release, so check each unknown tag.
        val candidates = releases.filterNot { it.tag in known }
        val overlapsHistory = candidates.size < releases.size
        val saved = app.versionName.numericVersion()
        val (unseen, anchors) = candidates.partition { release ->
            val version = release.tag.numericVersion()
            if (saved != null && version != null) {
                version.isNewerThan(saved)
            } else {
                overlapsHistory && release.updated.toEpochMilli() > app.uploadTime
            }
        }
        // An edit can move any rejected tag above the next baseline, even one below it today.
        if (anchors.isNotEmpty()) {
            val oldest = database.changelog().oldestVersionCode(app.appId) ?: app.versionNumber
            saveChanges(app, anchors, oldest - 1 - anchors.size, noNewDetails = false)
        }
        return unseen
    }

    private fun String.numericVersion(): List<Int>? {
        val match = numericTag.matchEntire(this) ?: return null
        return match.groupValues[1].split('.').map { it.toIntOrNull() ?: return null }
    }

    private fun List<Int>.isNewerThan(saved: List<Int>): Boolean {
        for (index in 0 until maxOf(size, saved.size)) {
            val current = getOrElse(index) { 0 }
            val previous = saved.getOrElse(index) { 0 }
            if (current != previous) return current > previous
        }
        return false
    }

    private fun saveChanges(app: App, releases: List<FeedRelease>, startCode: Int, noNewDetails: Boolean) {
        // Git tags have no integer version code. Assign local sequence numbers for the changelog join.
        var code = startCode
        for (release in releases.asReversed()) {
            val change = release.toChange(app.appId, ++code, noNewDetails && release == releases.first())
            AppListTable.Queries.insertChangelogInTransaction(change.contentValues, app.rowId.toLong(), database)
        }
    }

    private fun FeedRelease.toChange(appId: String, version: Int, noNewDetails: Boolean) =
        AppChange(appId, version, tag, notes, date.format(updated), noNewDetails)

    private fun App.withReleases(releases: List<FeedRelease>, initial: Boolean): App {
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

    private suspend fun save(app: App, releases: List<FeedRelease>, initial: Boolean, noNewDetails: Boolean): App {
        saveChanges(app, releases, app.versionNumber, noNewDetails)
        val updated = app.withReleases(releases, initial)
        check(database.apps().update(updated) == 1)
        return updated
    }

    private companion object {
        const val FEED_BATCH_SIZE = 4
        val numericTag = Regex("""[vV]?(\d+(?:\.\d+)*)""")
    }
}

internal fun ReleaseRepository.toApp() = App(
    rowId = -1,
    appId = id,
    packageName = id,
    versionNumber = 0,
    versionName = "",
    title = name,
    creator = owner,
    iconUrl = iconUrl,
    status = App.STATUS_NORMAL,
    uploadDate = "",
    price = Price("", "", 0),
    detailsUrl = releasesUrl,
    uploadTime = 0L,
    appType = host.name.lowercase(),
    syncTime = 0L,
    recentFlag = false
)