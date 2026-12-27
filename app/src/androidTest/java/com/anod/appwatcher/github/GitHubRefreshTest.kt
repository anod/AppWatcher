package com.anod.appwatcher.github

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.entities.App
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GitHubRefreshTest {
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