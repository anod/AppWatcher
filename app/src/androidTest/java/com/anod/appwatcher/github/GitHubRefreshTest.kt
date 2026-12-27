package com.anod.appwatcher.github

import androidx.core.net.toUri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.anod.appwatcher.backup.DbBackupManager
import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.webUrl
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
class GitHubRefreshTest {
    @Test
    fun mixedBackupRestoresReleaseBaselinesAndRebuildsNotesWithoutAnUpdate() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val original = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java).build()
        val restored = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java).build()
        val file = File.createTempFile("watchlist", ".json", context.cacheDir)
        try {
            val repo = requireNotNull(GitHubRepository.parse("Owner/Project"))
            val empty = requireNotNull(GitHubRepository.parse("Owner/Empty"))
            val play = App.fromLocalPackage(-1, "example.app", 123456789L, 42, "4.2", "Example", null).copy(status = App.STATUS_UPDATED)
            var releases = listOf(GitHubRelease("v2-beta", Instant.ofEpochSecond(200), "Beta"), GitHubRelease("v1", Instant.EPOCH, "First"))
            val feed = GitHubFeed { if (it.id == repo.id) releases else emptyList() }
            val watches = GitHubWatchList(original, feed)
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
            assertEquals(setOf(repo.id, empty.id), restored.apps().gitHubApps().map { it.appId }.toSet())
            assertEquals("https://github.com/owner/project/releases/tag/v2-beta", restored.apps().loadApp(repo.id)?.webUrl)
            assertEquals(play.webUrl, restored.apps().loadApp(play.appId)?.webUrl)
            assertTrue(restored.changelog().ofApp(repo.id).isEmpty())

            val watchList = GitHubWatchList(restored, feed)
            suspend fun refresh() = watchList.refresh(restored.apps().gitHubApps(), lastUpdatesViewed = false).updates
            assertFalse(watchList.add(repo))
            assertTrue(refresh().isEmpty())
            assertEquals(original.changelog().ofApp(repo.id), restored.changelog().ofApp(repo.id))
            releases = listOf(GitHubRelease("v2", Instant.ofEpochSecond(300), "Stable")) + releases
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
    fun boundedRefreshKeepsSuccessfulResultsAndIgnoresUnwatchedRows() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppsDatabase::class.java).build()
        try {
            val baseline = GitHubWatchList(db) { emptyList() }
            repeat(9) { baseline.add(requireNotNull(GitHubRepository.parse("owner/repo$it"))) }
            val apps = db.apps().gitHubApps()
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var active = 0
            var peak = 0
            val watchList = GitHubWatchList(db) { repo ->
                peak = maxOf(peak, ++active)
                if (active == 4) started.complete(Unit)
                resume.await()
                active--
                if (repo.id == apps[1].appId) throw IOException("Unavailable")
                listOf(GitHubRelease("v2", Instant.EPOCH, "Release notes"))
            }
            val refresh = async { watchList.refresh(apps, lastUpdatesViewed = true) }
            withTimeout(5_000) { started.await() }
            db.apps().updateStatus(apps.first().rowId, App.STATUS_DELETED)
            resume.complete(Unit)
            val result = refresh.await()
            assertEquals(4, peak)
            assertEquals(1, result.unavailable)
            assertEquals(7, result.updates.size)
            assertEquals(App.STATUS_DELETED, db.apps().loadAppRow(apps.first().rowId)?.status)
            assertTrue(watchList.refresh(db.apps().gitHubApps(), lastUpdatesViewed = true).updates.isEmpty())
        } finally {
            db.close()
        }
    }
}