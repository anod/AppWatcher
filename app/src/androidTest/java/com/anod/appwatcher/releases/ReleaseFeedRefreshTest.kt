package com.anod.appwatcher.releases

import androidx.core.net.toUri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.anod.appwatcher.backup.DbBackupManager
import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.webUrl
import com.anod.appwatcher.sync.UpdatedApp
import info.anodsplace.context.ApplicationContext
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReleaseFeedRefreshTest {
    @Test
    fun mixedBackupRestoresReleaseBaselinesAndRebuildsNotesWithoutAnUpdate() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val original = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java).build()
        val restored = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java).build()
        val file = File.createTempFile("watchlist", ".json", context.cacheDir)
        try {
            val repo = requireNotNull(ReleaseRepository.parse("Owner/Project"))
            val empty = requireNotNull(ReleaseRepository.parse("Owner/Empty"))
            val play = App.fromLocalPackage(-1, "example.app", 123456789L, 42, "4.2", "Example", null).copy(status = App.STATUS_UPDATED)
            var releases = listOf(FeedRelease("v2-beta", Instant.ofEpochSecond(200), "Beta"), FeedRelease("v1", Instant.EPOCH, "First"))
            val feed = ReleaseFeed { if (it.id == repo.id) releases else emptyList() }
            val watches = ReleaseWatchList(original, feed)
            watches.add(repo)
            watches.add(empty)
            AppListTable.Queries.insert(play, original)
            val shared = original.tags().insert("Apps & tools", 0xFF112233.toInt()).toInt()
            val beta = original.tags().insert("Beta", 0xFF445566.toInt()).toInt()
            original.appTags().insert(play.appId, shared)
            original.appTags().insert(repo.id, shared)
            original.appTags().insert(repo.id, beta)

            val appContext = ApplicationContext(context)
            assertEquals(DbBackupManager.RESULT_OK, DbBackupManager(appContext, original).doExport(file.toUri()))
            val exported = file.readText()
            val backup = DbBackupManager(appContext, restored)
            assertEquals(DbBackupManager.RESULT_OK, backup.doImport(file.toUri()))
            assertEquals(DbBackupManager.RESULT_OK, backup.doExport(file.toUri()))
            assertEquals(exported, file.readText())
            assertEquals(setOf(repo.id, empty.id), restored.apps().releaseFeedApps().map { it.appId }.toSet())
            assertEquals("https://github.com/owner/project/releases/tag/v2-beta", restored.apps().loadApp(repo.id)?.webUrl)
            assertEquals(play.webUrl, restored.apps().loadApp(play.appId)?.webUrl)
            assertTrue(restored.changelog().ofApp(repo.id).isEmpty())

            val watchList = ReleaseWatchList(restored, feed)
            suspend fun refresh() = buildList<UpdatedApp> {
                watchList.refresh(restored.apps().releaseFeedApps(), lastUpdatesViewed = false) { addAll(it.updates) }
            }
            assertFalse(watchList.add(repo))
            assertTrue(refresh().isEmpty())
            assertEquals(original.changelog().ofApp(repo.id), restored.changelog().ofApp(repo.id))
            releases = listOf(FeedRelease("v2", Instant.ofEpochSecond(300), "Stable")) + releases
            assertEquals(3, refresh().single().versionNumber)
            assertEquals("v2", restored.apps().loadApp(repo.id)?.versionName)
            assertTrue(refresh().isEmpty())
        } finally {
            file.delete()
            original.close()
            restored.close()
        }
    }

    @Test
    fun restoringAnOlderBackupDoesNotHideAReleaseAlreadySeenOnThisDevice() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java).build()
        val file = File.createTempFile("watchlist", ".json", context.cacheDir)
        try {
            val repo = requireNotNull(ReleaseRepository.parse("Owner/Project"))
            var releases = listOf(FeedRelease("v1", Instant.EPOCH, "First"))
            val watches = ReleaseWatchList(db) { releases }
            suspend fun refresh() = buildList<UpdatedApp> {
                watches.refresh(db.apps().releaseFeedApps(), lastUpdatesViewed = false) { addAll(it.updates) }
            }
            val backup = DbBackupManager(ApplicationContext(context), db)
            watches.add(repo)
            assertEquals(DbBackupManager.RESULT_OK, backup.doExport(file.toUri()))
            releases = listOf(FeedRelease("v2", Instant.ofEpochSecond(200), "Second"))
            assertEquals(1, refresh().size)
            assertEquals("v2", db.apps().loadApp(repo.id)?.versionName)

            assertEquals(DbBackupManager.RESULT_OK, backup.doImport(file.toUri()))
            assertEquals("v1", db.apps().loadApp(repo.id)?.versionName)
            assertEquals(listOf("v1"), db.changelog().versionNames(repo.id))
            assertEquals(1, refresh().size)
            assertEquals("v2", db.apps().loadApp(repo.id)?.versionName)
            assertEquals(listOf("v2", "v1"), db.changelog().ofApp(repo.id).map { it.versionName })
            assertTrue(refresh().isEmpty())

            // Rewatching gives v2 the same local sequence number as the backup's v1.
            db.apps().updateStatus(db.apps().releaseFeedApps().single().rowId, App.STATUS_DELETED)
            assertTrue(watches.add(repo))
            assertEquals(DbBackupManager.RESULT_OK, backup.doImport(file.toUri()))
            assertTrue(db.changelog().ofApp(repo.id).isEmpty())
            assertEquals(1, refresh().size)
            assertEquals("v2", db.apps().loadApp(repo.id)?.versionName)
        } finally {
            file.delete()
            db.close()
        }
    }

    @Test
    fun bulkImportBoundsParallelLoadsAndSeparatesDuplicatesFromFailures() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java).build()
        try {
            val repos = (1..9).map { requireNotNull(ReleaseRepository.parse("owner/repo$it")) }
            ReleaseWatchList(db) { emptyList() }.add(repos.last())
            val feed = PausedFeed(unavailableId = repos.first().id)
            val importing = async { ReleaseWatchList(db, feed).addAll(repos) { emptySet() } }
            feed.awaitBatch()
            feed.resume()
            assertEquals(ReleaseWatchList.ImportResult(7, 1, setOf(repos.first().id), emptyMap()), importing.await())
            assertEquals(4, feed.peak)
            assertEquals(8, feed.requests)
            assertEquals(8, db.apps().releaseFeedApps().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun boundedRefreshKeepsSuccessfulResultsAndIgnoresUnwatchedRows() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java).build()
        try {
            val baseline = ReleaseWatchList(db) { emptyList() }
            repeat(9) { baseline.add(requireNotNull(ReleaseRepository.parse("owner/repo$it"))) }
            val apps = db.apps().releaseFeedApps()
            val feed = PausedFeed(unavailableId = apps[1].appId)
            val watchList = ReleaseWatchList(db, feed)
            val batches = mutableListOf<ReleaseWatchList.Batch>()
            val refresh = async { watchList.refresh(apps, lastUpdatesViewed = true, onBatch = batches::add) }
            feed.awaitBatch()
            db.apps().updateStatus(apps.first().rowId, App.STATUS_DELETED)
            feed.resume()
            refresh.await()
            assertEquals(4, feed.peak)
            assertEquals(1, batches.sumOf { it.failures.size })
            assertEquals(7, batches.sumOf { it.updates.size })
            assertEquals(App.STATUS_DELETED, db.apps().loadAppRow(apps.first().rowId)?.status)
            watchList.refresh(db.apps().releaseFeedApps(), lastUpdatesViewed = true) { assertTrue(it.updates.isEmpty()) }
        } finally {
            db.close()
        }
    }

    private class PausedFeed(private val unavailableId: String) : ReleaseFeed {
        private val started = CompletableDeferred<Unit>()
        private val gate = CompletableDeferred<Unit>()
        private var active = 0
        var peak = 0
            private set
        var requests = 0
            private set

        suspend fun awaitBatch() = withTimeout(5_000) { started.await() }
        fun resume() = gate.complete(Unit)

        override suspend fun load(repository: ReleaseRepository): List<FeedRelease> {
            requests++
            peak = maxOf(peak, ++active)
            if (active == 4) started.complete(Unit)
            gate.await()
            active--
            if (repository.id == unavailableId) throw IOException("Unavailable")
            return listOf(FeedRelease("v2", Instant.EPOCH, "Release notes"))
        }
    }
}