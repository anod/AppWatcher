package com.anod.appwatcher.releases

import android.app.Application
import android.app.Notification
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import com.anod.appwatcher.accounts.toAndroidAccount
import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.TagsTable
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.AppSource
import com.anod.appwatcher.database.entities.Schedule
import com.anod.appwatcher.database.entities.Tag
import com.anod.appwatcher.database.entities.cleanChangeHtml
import com.anod.appwatcher.database.entities.source
import com.anod.appwatcher.database.entities.webUrl
import com.anod.appwatcher.search.RepositoryDialogState
import com.anod.appwatcher.search.SearchInput
import com.anod.appwatcher.search.importPreview
import com.anod.appwatcher.sync.SyncFailureException
import com.anod.appwatcher.sync.UpdateCheck
import com.anod.appwatcher.sync.UpdateCheckHarness
import finsky.protos.Details
import info.anodsplace.applog.AppLog
import java.io.IOException
import java.security.cert.CertificateException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.Cache
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ReleaseFeedTest {
    private val repo = requireNotNull(ReleaseRepository.parse("Owner/Project"))
    private val stable = FeedRelease("v1", Instant.parse("2026-06-01T10:00:00Z"), "First")
    private var releases = listOf(stable)
    private var pausedId = "github:slow/feed"
    private val errors = mutableMapOf<String, IOException>()
    private val refreshStarted = CompletableDeferred<Unit>()
    private val resumeRefresh = CompletableDeferred<Unit>()
    private val harness = UpdateCheckHarness(ApplicationProvider.getApplicationContext()) {
        if (it.id == pausedId) {
            refreshStarted.complete(Unit)
            resumeRefresh.await()
        }
        errors[it.id]?.let { error -> throw error }
        releases
    }
    private val db = harness.database
    private val manual = Data.Builder().putBoolean(UpdateCheck.EXTRAS_MANUAL, true).build()
    private val lastSyncStop
        get() = shadowOf(ApplicationProvider.getApplicationContext<Application>()).broadcastIntents.last { it.action == UpdateCheck.SYNC_STOP }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun cancellingAFeedLoadCancelsTheUnderlyingCall() = runBlocking {
        val started = CompletableDeferred<Call>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            started.complete(chain.call())
            release.await(5, TimeUnit.SECONDS)
            throw IOException("Test interceptor released")
        }.build()
        Cache(harness.context.cacheDir.resolve("test-feeds"), 1024L).use { cache ->
            val request = async { AtomReleaseFeed(client, cache).load(repo) }
            try {
                val call = withTimeout(5_000) { started.await() }
                request.cancelAndJoin()
                assertTrue(call.isCanceled())
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun refreshingFeedsDoesNotReserveThePlaySession() = runBlocking {
        ReleaseWatchList(db) { releases }.add(requireNotNull(ReleaseRepository.parse("Slow/Feed")))
        val refresh = async { harness.updateCheck.perform(manual) }
        try {
            withTimeout(5_000) { refreshStarted.await() }
            harness.coordinator.withUserInitiatedSession { }
        } finally {
            resumeRefresh.complete(Unit)
        }
        assertEquals(0, refresh.await())
    }

    @Test
    fun deadlineCoversStalledFeedsAndStopsProgressOnce() = runBlocking {
        ReleaseWatchList(db) { releases }.add(requireNotNull(ReleaseRepository.parse("Slow/Feed")))
        val check = harness.createUpdateCheck(500.milliseconds)
        val broadcasts = shadowOf(ApplicationProvider.getApplicationContext<Application>()).broadcastIntents
        val before = broadcasts.size
        assertEquals(-1, withTimeout(5_000) { check.perform(manual) })
        assertTrue(refreshStarted.isCompleted)
        assertEquals(Schedule.STATUS_INTERRUPTED, db.schedules().load().first().single().result)
        assertEquals(
            listOf(UpdateCheck.SYNC_PROGRESS, UpdateCheck.SYNC_STOP),
            broadcasts.drop(before).map { it.action }.filter { it == UpdateCheck.SYNC_PROGRESS || it == UpdateCheck.SYNC_STOP }
        )
        assertFalse(lastSyncStop.hasExtra(UpdateCheck.EXTRA_UPDATES_COUNT))
    }

    @Test
    fun cancellingAStalledFeedAfterPlayFailureKeepsAValidFailureDuration() = runBlocking {
        harness.releaseWatchList.add(repo)
        pausedId = repo.id
        val play = db.apps().releaseFeedApps().single().copy(rowId = -1, appId = "example.app", packageName = "example.app", appType = "")
        AppListTable.Queries.insert(play, db)
        harness.dfeApi.bulkDetailsFailure = IllegalStateException("Play failed")

        val reported = captureSyncErrors {
            val refresh = async { harness.updateCheck.perform(manual) }
            try {
                withTimeout(5_000) { refreshStarted.await() }
            } finally {
                refresh.cancelAndJoin()
            }
        }

        val schedule = db.schedules().load().first().single()
        assertEquals(Schedule.STATUS_INTERRUPTED, schedule.result)
        val message = requireNotNull(reported.filterIsInstance<SyncFailureException>().single().message)
        assertTrue(message, "play-store-update-check" in message)
        val duration = message.substringAfter("durationMs=").substringBefore(';').toLong()
        assertTrue(message, duration in 0L..(schedule.finish - schedule.start))
    }

    @Test
    fun cancellationDuringALaterFeedBatchAnnouncesOnlyCommittedUpdates() = runBlocking {
        val baseline = ReleaseWatchList(db) { releases }
        repeat(5) { baseline.add(requireNotNull(ReleaseRepository.parse("owner/repo$it"))) }
        pausedId = db.apps().releaseFeedApps().last().appId
        harness.preferences.isLastUpdatesViewed = true
        releases = listOf(stable.copy(tag = "v2", notes = "New"), stable)
        val refresh = async { harness.updateCheck.perform(Data.EMPTY) }
        try {
            withTimeout(5_000) { refreshStarted.await() }
        } finally {
            refresh.cancelAndJoin()
        }
        assertTrue(refresh.isCancelled)
        assertFalse(harness.preferences.isLastUpdatesViewed)
        assertEquals("v1", db.apps().loadApp(pausedId)?.versionName)
        assertEquals(4, db.apps().releaseFeedApps().count { it.status == App.STATUS_UPDATED })
        val result = db.schedules().load().first().single()
        assertEquals(Schedule.STATUS_INTERRUPTED, result.result)
        assertEquals(4, result.checked)
        assertEquals(4, result.notified)
        assertEquals(1, harness.notifications.posted.size)
    }

    @Test
    fun obtainiumExportsAndShareLinksOnlySelectReleaseRepositories() {
        val app = """{"id":"org.example","url":"https://github.com/Owner/Project","additionalSettings":"{}"}"""
        val array = """[$app,{"url":"https://f-droid.org/packages/example"}]"""
        val link = "obtainium://app/${Uri.encode(app)}"
        val expected = SearchInput.Repositories(repo.name)
        assertEquals(expected, SearchInput.shared("obtainium://apps/${Uri.encode(array)}", ""))
        assertEquals(expected, SearchInput.shared("obtainium://add?url=${Uri.encode("https://github.com/Owner/Project")}", ""))
        val redirect = "https://apps.obtainium.imranr.dev/redirect?r="
        for (nested in listOf(link, Uri.encode(link))) {
            assertEquals(expected, SearchInput.shared(redirect + nested, ""))
        }
        assertEquals(SearchInput.PlayStore.Package("example.app"), SearchInput.shared("https://play.google.com/store/apps/details?id=example.app", ""))
        for (input in listOf(array, """{"schemaVersion":2,"apps":$array}""", link, "https://apps.obtainium.imranr.dev/redirect?r=$link")) {
            val parsed = parseRepositories(input)
            assertEquals(repo.feedUrl, parsed.repositories.single().feedUrl)
        }
        val mixed = parseRepositories("Owner/Project\nhttps://github.com/owner/project/releases.atom\nhttps://github.com.example.org/a/b")
        assertEquals(repo.id, mixed.repositories.single().id)
        assertEquals(
            listOf(
                SkippedImport("owner/project", "https://github.com/owner/project/releases.atom", mixed.repositories.single()),
                SkippedImport("https://github.com.example.org/a/b", "https://github.com.example.org/a/b", null)
            ),
            mixed.skipped
        )
        val export = parseRepositories(
            """{"apps":[{"name":"Project","url":"https://github.com/owner/project"},{"name":"Store","url":"https://f-droid.org/packages/x"},""" +
                """{"name":"Copy","url":"https://github.com/Owner/Project"}]}"""
        )
        assertEquals(listOf("Store" to null, "Copy" to repo.id), export.skipped.map { it.name to it.duplicateOf?.id })
        assertTrue(parseRepositories("https://github.com/../repo\nhttps://github.com/user/../\n{invalid").repositories.isEmpty())
    }

    @Test
    fun obtainiumPreviewStartsUnselectedAndDistinguishesWatchedRepositories() = runBlocking {
        assertTrue(harness.releaseWatchList.add(repo))
        val input = parseRepositories("""{"schemaVersion":2,"apps":[{"url":"https://github.com/owner/project"},{"url":"https://github.com/New/Repo"}]}""")
        val context = ApplicationProvider.getApplicationContext<Application>()
        val preview = input.importPreview(context, db, fileName = null) as RepositoryDialogState.Review
        assertEquals(setOf(repo.id), preview.watched)
        assertTrue(preview.selected.isEmpty())
        assertTrue(preview.message.isEmpty())
        db.apps().updateStatus(requireNotNull(db.apps().loadApp(repo.id)).rowId, App.STATUS_DELETED)
        val removed = input.importPreview(context, db, fileName = null) as RepositoryDialogState.Review
        assertTrue(removed.watched.isEmpty())
        assertTrue(removed.selected.isEmpty())
    }

    @Test
    fun obtainiumPreviewTitleUsesExportTitleThenFileName() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val apps = """"apps":[{"url":"https://github.com/owner/project"}]"""
        val titled = parseRepositories("""{"title":" My apps ",$apps}""").importPreview(context, db, "export.json") as RepositoryDialogState.Review
        assertEquals("My apps", titled.title)
        val untitled = parseRepositories("{$apps}").importPreview(context, db, "export.json") as RepositoryDialogState.Review
        assertEquals("", untitled.title)
        assertEquals("export.json", untitled.fileName)
        val blankTitle = parseRepositories("""{"title":" ","name":"Named",$apps}""").importPreview(context, db, "export.json") as RepositoryDialogState.Review
        assertEquals("Named", blankTitle.title)
    }

    @Test
    fun bulkImportOnlyTagsRepositoriesSuccessfullyAddedByTheBatch() = runBlocking {
        val added = requireNotNull(ReleaseRepository.parse("owner/new"))
        val failed = requireNotNull(ReleaseRepository.parse("owner/failure"))
        assertTrue(harness.releaseWatchList.add(repo))
        errors[failed.id] = IOException("Unavailable")
        val tagId = db.tags().insert("Imported", 0).toInt()

        val result = harness.releaseWatchList.addAll(listOf(repo, added, failed)) { setOf(tagId) }

        assertEquals(ReleaseWatchList.ImportResult(1, 1, setOf(failed.id), emptyMap()), result)
        assertEquals(listOf(added.id to tagId), db.appTags().load().map { it.appId to it.tagId })
    }

    @Test
    fun obtainiumCategoriesParseWithColorsAndMapToMatchingOrNewTags() = runBlocking {
        val input = parseRepositories(
            """{"apps":[
                {"url":"https://github.com/owner/project","categories":["Social"," tools "]},
                {"url":"https://github.com/owner/new","categories":["Tools","Media"]},
                {"url":"https://github.com/owner/plain"}
            ],"settings":{"categories":"{\"Media\":4294198070,\"Social\":4280391411}"}}"""
        )
        assertEquals(mapOf(repo.id to listOf("Social", "tools"), "github:owner/new" to listOf("Tools", "Media")), input.categories)
        assertEquals(0xFFF44336.toInt(), input.categoryColors["Media"])

        val existing = db.tags().insert("TOOLS", 1).toInt()
        val ids = TagsTable.Queries.findOrCreate(listOf(Tag(0, "tools", 2, Tag.STATUS_NORMAL), Tag(0, "Media", 3, Tag.STATUS_NORMAL)), db)
        assertEquals(existing, ids["tools"])
        assertEquals(listOf("Media" to 3, "TOOLS" to 1), db.tags().load().map { it.name to it.color })

        val added = harness.releaseWatchList.addAll(input.repositories.take(2)) { repository ->
            input.categories[repository.id].orEmpty().mapNotNull { ids[it.lowercase()] }.toSet()
        }
        assertEquals(2, added.added)
        assertEquals(
            setOf(repo.id to existing, "github:owner/new" to existing, "github:owner/new" to ids.getValue("media")),
            db.appTags().load().map { it.appId to it.tagId }.toSet()
        )
    }

    @Test
    fun malformedReleaseFeedIdentityNeverFallsBackToPlayStore() = runBlocking {
        val preview = harness.releaseWatchList.search(repo)
        val invalid = preview.copy(appId = "github:missing-repository")
        assertEquals(AppSource.ReleaseFeed, invalid.source)
        assertEquals(null, invalid.webUrl)
        val play = preview.copy(appId = "example.app", packageName = "example.app")
        assertEquals("https://play.google.com/store/apps/details?id=example.app", play.webUrl)
    }

    @Test
    fun parserKeepsGitHubOrderAndDecodesHtmlWithoutTrustingEntryLinks() {
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Release notes</title>
              <entry><id>tag:github.com,2008:Repository/123/v2-beta</id>
                <updated>2026-06-01T10:00:00Z</updated><link href="https://other.invalid/"/>
                <content type="html">&lt;p&gt;A &amp;amp; B&lt;/p&gt;</content></entry>
              <entry><id>tag:github.com,2008:Repository/123/v1</id>
                <updated>2026-06-02T10:00:00Z</updated></entry>
            </feed>
        """.trimIndent()
        val feed = parseReleases(xml.byteInputStream(), ReleaseHost.GitHub)
        assertEquals(listOf("v2-beta", "v1"), feed.map { it.tag })
        assertEquals("<p>A &amp; B</p>", feed.first().notes)
        assertThrows(IOException::class.java) { parseReleases("<html/>".byteInputStream(), ReleaseHost.GitHub) }
        assertThrows(IOException::class.java) { parseReleases("<!DOCTYPE feed>$xml".byteInputStream(), ReleaseHost.GitHub) }
        assertThrows(IOException::class.java) { parseReleases(xml.replace("2026-06-01", "invalid").byteInputStream(), ReleaseHost.GitHub) }
    }

    @Test
    fun gitLabLinksKeepProjectCaseAndParseReleaseFeeds() {
        val project = "https://gitlab.com/droiddeck/DroidDeck"
        val links = listOf("$project/-/releases/0.9.1", "$project/-/releases.atom", "$project/-/tags", "$project.git", "$project/")
        for (link in links) {
            val gitLab = requireNotNull(ReleaseRepository.parse(link)) { link }
            assertEquals("gitlab:droiddeck/DroidDeck", gitLab.id)
            assertEquals("$project/-/releases.atom", gitLab.feedUrl)
            assertEquals("$project/-/releases/v1%2Fbeta", gitLab.releaseUrl("v1/beta"))
            assertEquals(SearchInput.Repositories(project), SearchInput.shared(link, ""))
        }
        assertEquals("group/sub/project", ReleaseRepository.parse("https://gitlab.com/group/sub/project/-/releases")?.name)
        assertEquals(project, ReleaseRepository.fromId("gitlab:droiddeck/DroidDeck")?.reference)
        assertEquals(null, ReleaseRepository.parse("https://gitlab.com/single"))
        assertEquals(null, ReleaseRepository.parse("https://gitlab.com/group/-/releases"))
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry><id>$project/-/releases/v1%2Fbeta</id><updated>2026-12-29T00:20:08Z</updated>
                <content type="html">&lt;p&gt;Notes&lt;/p&gt;</content></entry>
              <entry><id>tag:github.com,2008:Repository/123/v1</id><updated>2026-06-02T10:00:00Z</updated></entry>
            </feed>
        """.trimIndent()
        assertThrows(IOException::class.java) { parseReleases(xml.byteInputStream(), ReleaseHost.GitLab) }
        val feed = parseReleases(xml.substringBefore("  <entry><id>tag:").plus("</feed>").byteInputStream(), ReleaseHost.GitLab)
        assertEquals(listOf("v1/beta"), feed.map { it.tag })
        assertEquals("<p>Notes</p>", feed.single().notes)
    }

    @Test
    fun gitLabCaseRedirectsResolveOnlyToTheSameProject() = runBlocking {
        var location = "https://gitlab.com/droiddeck/DroidDeck/-/releases.atom"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(301).message("Moved Permanently")
                .header("Location", location).body("".toResponseBody()).build()
        }.build()
        Cache(harness.context.cacheDir.resolve("test-redirects"), 1024L).use { cache ->
            val feed = AtomReleaseFeed(client, cache)
            val variant = requireNotNull(ReleaseRepository.parse("https://gitlab.com/droiddeck/droiddeck"))
            val moved = assertThrows(ReleaseFeedMovedException::class.java) { runBlocking { feed.load(variant) } }
            assertEquals("gitlab:droiddeck/DroidDeck", moved.repository.id)
            for (other in listOf("https://gitlab.com/other/project/-/releases.atom", "https://example.org/droiddeck/DroidDeck/-/releases.atom")) {
                location = other
                val error = assertThrows(ReleaseFeedHttpException::class.java) { runBlocking { feed.load(variant) } }
                assertEquals(301, error.statusCode)
            }
        }
    }

    @Test
    fun gitLabCaseVariantsSearchAndWatchTheCanonicalProjectOnce() = runBlocking {
        val canonical = requireNotNull(ReleaseRepository.parse("https://gitlab.com/droiddeck/DroidDeck"))
        val variant = requireNotNull(ReleaseRepository.parse("https://gitlab.com/droiddeck/droiddeck"))
        val watchList = ReleaseWatchList(db) {
            if (it.id != canonical.id) throw ReleaseFeedMovedException(canonical)
            releases
        }
        assertEquals(canonical.id, watchList.search(variant).appId)
        assertTrue(watchList.add(variant))
        assertFalse(watchList.add(variant))
        assertEquals(
            ReleaseWatchList.ImportResult(0, 1, emptySet(), mapOf(variant.id to canonical.id)),
            watchList.addAll(listOf(variant)) { emptySet() }
        )
        val looping = ReleaseWatchList(db) { throw ReleaseFeedMovedException(variant) }
        assertThrows(ReleaseFeedMovedException::class.java) { runBlocking { looping.search(canonical) } }
        assertEquals(null, db.apps().loadApp(variant.id))
        assertEquals(canonical.id, db.apps().loadApp(canonical.id)?.appId)
    }

    @Test
    fun repositorySearchRestoresNavigationStateSavedBeforeTheRename() {
        val saved = """{"type":"com.anod.appwatcher.search.SearchInput.GitHub","text":"Owner/Project"}"""
        assertEquals(SearchInput.Repositories("Owner/Project"), Json.decodeFromString<SearchInput>(saved))
    }

    @Test
    fun searchPreviewsTheFeedWithoutWatchingAndReusesItForTheFirstBaseline() = runBlocking {
        var loads = 0
        val watchList = ReleaseWatchList(db) {
            loads++
            listOf(stable.copy(tag = "v2-beta"), stable)
        }
        val preview = watchList.search(repo)
        assertEquals("v2-beta", preview.versionName)
        assertEquals(listOf("v2-beta", "v1"), watchList.previewChanges(preview).map { it.versionName })
        assertEquals(null, db.apps().loadApp(repo.id))
        assertTrue(db.changelog().ofApp(repo.id).isEmpty())
        assertTrue(watchList.add(preview))
        assertFalse(watchList.add(preview))
        assertEquals(1, loads)
        assertEquals(2, db.apps().loadApp(repo.id)?.versionNumber)
        assertEquals(listOf("v2-beta", "v1"), db.changelog().ofApp(repo.id).map { it.versionName })
    }

    @Test
    fun firstFetchIsBaselineAndSubsequentReleasesAppearOnceWithoutPlayAccount() = runBlocking {
        harness.preferences.account = null
        assertTrue(harness.releaseWatchList.add(repo))
        assertFalse(harness.releaseWatchList.add(requireNotNull(ReleaseRepository.parse(repo.feedUrl.lowercase()))))
        assertEquals(0, harness.updateCheck.perform(Data.EMPTY))
        assertTrue(harness.notifications.posted.isEmpty())
        assertEquals(App.STATUS_NORMAL, db.apps().releaseFeedApps().single().status)
        releases = listOf(stable.copy(tag = "v3-beta", notes = "Preview"), stable.copy(tag = "v2"), stable)
        harness.preferences.lastUpdateTime = -1
        assertEquals(1, harness.updateCheck.perform(Data.EMPTY))
        val item = AppListTable.Queries.loadAppList(0, "", db.apps()).first().single()
        assertEquals(App.STATUS_UPDATED, item.app.status)
        assertEquals("https://github.com/owner/project/releases/tag/v3-beta", item.app.webUrl)
        assertEquals("Preview", item.changeDetails)
        assertEquals(listOf("v3-beta", "v2", "v1"), db.changelog().ofApp(repo.id).map { it.versionName })
        assertEquals(1, harness.notifications.posted.size)
        assertFalse(harness.preferences.isLastUpdatesViewed)

        harness.preferences.lastUpdateTime = -1
        assertEquals(0, harness.updateCheck.perform(Data.EMPTY))
        assertEquals(1, harness.notifications.posted.size)
        assertEquals(App.STATUS_UPDATED, db.apps().releaseFeedApps().single().status)
        harness.preferences.isLastUpdatesViewed = true
        assertEquals(0, harness.updateCheck.perform(manual))
        assertFalse(lastSyncStop.getBooleanExtra(UpdateCheck.EXTRA_PLAY_ACCOUNT_REQUIRED, false))
        assertEquals(App.STATUS_NORMAL, db.apps().releaseFeedApps().single().status)
        assertEquals(0, harness.tokenRequests)
        assertEquals(0, harness.dfeApi.uploadCalls)
        assertEquals(0, harness.dfeApi.bulkDetailsCalls)
    }

    @Test
    fun scheduledSyncWithPausedPlayAccountStillChecksReleaseFeeds() = runBlocking {
        assertTrue(harness.releaseWatchList.add(repo))
        val play = db.apps().releaseFeedApps().single().copy(rowId = -1, appId = "example.app", packageName = "example.app", appType = "")
        AppListTable.Queries.insert(play, db)
        assertTrue(harness.preferences.saveAccountSignInRequired(harness.preferences.account!!.toAndroidAccount(), true))
        // Requesting a token would end the Play check as STATUS_FAILED_NO_TOKEN instead.
        harness.requireInteraction = true

        assertEquals(-1, harness.updateCheck.perform(Data.EMPTY))

        val schedule = db.schedules().load().first().single()
        assertEquals(Schedule.STATUS_SKIPPED_SIGN_IN_REQUIRED, schedule.result)
        assertEquals("Release feeds are still checked", 1, schedule.checked)
        assertEquals(0, harness.dfeApi.bulkDetailsCalls)
    }

    @Test
    fun restoredWatchRebuildsNotesAndDoesNotAnnounceAnEditedOrRemovedTag() = runBlocking {
        val newer = stable.copy(tag = "v2", updated = stable.updated.plusSeconds(10))
        releases = listOf(newer, stable)
        harness.releaseWatchList.add(repo)
        db.changelog().deleteForApp(repo.id)
        assertEquals(0, harness.updateCheck.perform(manual))
        assertEquals(listOf("v2", "v1"), db.changelog().ofApp(repo.id).map { it.versionName })
        val edited = stable.copy(updated = stable.updated.plusSeconds(20))
        releases = listOf(edited, newer)
        assertEquals(0, harness.updateCheck.perform(manual))
        releases = listOf(edited, stable.copy(tag = "v0"))
        assertEquals(0, harness.updateCheck.perform(manual))
        assertEquals("v2", db.apps().loadApp(repo.id)?.versionName)
    }

    @Test
    fun firstRefreshAfterRestoreRebuildsAnEditedOlderTagBehindTheSavedRelease() = runBlocking {
        val saved = stable.copy(tag = "v2", updated = stable.updated.plusSeconds(10))
        releases = listOf(saved, stable)
        harness.releaseWatchList.add(repo)
        db.changelog().deleteForApp(repo.id)

        releases = listOf(stable.copy(updated = stable.updated.plusSeconds(20)), saved)
        assertEquals(0, harness.updateCheck.perform(Data.EMPTY))
        assertEquals("v2", db.apps().loadApp(repo.id)?.versionName)
        assertEquals(listOf("v2", "v1"), db.changelog().ofApp(repo.id).map { it.versionName })
        assertTrue(harness.notifications.posted.isEmpty())
        assertEquals(0, harness.updateCheck.perform(manual))

        releases = listOf(releases.first(), stable.copy(tag = "v3"), saved)
        assertEquals(1, harness.updateCheck.perform(manual))
        assertEquals("v3", db.apps().loadApp(repo.id)?.versionName)
    }

    @Test
    fun longNotesAreBoundedOnlyInTheReleaseListPreview() = runBlocking {
        val notes = "<p>First line</p>" + "x".repeat(32_000) + "Last line"
        releases = listOf(stable.copy(notes = notes))
        harness.releaseWatchList.add(repo)
        val item = AppListTable.Queries.loadAppList(0, "", db.apps()).first().single()
        val preview = item.cleanChangeHtml()
        assertTrue(preview.startsWith("First line"))
        assertFalse(preview.contains("Last line"))
        assertEquals(notes, db.changelog().ofApp(repo.id).single().details)
        assertTrue(item.copy(app = item.app.copy(appId = "example.play")).cleanChangeHtml().endsWith("Last line"))
    }

    @Test
    fun restoredWatchAnnouncesNewerNumericTagsEvenWhenTheSavedTagAgedOut() = runBlocking {
        releases = listOf(stable.copy(tag = "v1.9.0"))
        harness.releaseWatchList.add(repo)
        db.changelog().deleteForApp(repo.id)
        val newer = listOf(stable.copy(tag = "v1.10.1"), stable.copy(tag = "v1.10"))
        val older = stable.copy(tag = "v1.9", updated = stable.updated.plusSeconds(30))
        releases = newer + older
        assertEquals(1, harness.updateCheck.perform(Data.EMPTY))
        assertEquals("v1.10.1", db.apps().loadApp(repo.id)?.versionName)
        assertEquals(listOf("v1.10.1", "v1.10", "v1.9"), db.changelog().ofApp(repo.id).map { it.versionName })
        assertEquals(0, harness.updateCheck.perform(manual))

        releases = listOf(older.copy(updated = stable.updated.plusSeconds(40))) + newer
        assertEquals(0, harness.updateCheck.perform(manual))
        assertEquals("v1.10.1", db.apps().loadApp(repo.id)?.versionName)
        assertEquals(1, harness.notifications.posted.size)
    }

    @Test
    fun rolloverRecognizesANewerNumericTagBehindUnverifiedAndOlderTags() = runBlocking {
        releases = listOf(stable.copy(tag = "v2"))
        harness.releaseWatchList.add(repo)
        val newer = stable.copy(tag = "v10", updated = stable.updated.plusSeconds(10))
        releases = listOf(stable.copy(tag = "nightly"), stable.copy(updated = stable.updated.plusSeconds(20)), newer)

        assertEquals(1, harness.updateCheck.perform(manual))
        assertEquals("v10", db.apps().loadApp(repo.id)?.versionName)
        assertEquals(0, harness.updateCheck.perform(manual))
        releases = listOf(newer)
        assertEquals(0, harness.updateCheck.perform(manual))
        assertEquals("v10", db.apps().loadApp(repo.id)?.versionName)
    }

    @Test
    fun editedRolloverAnchorDoesNotHideANewReleaseBelowIt() = runBlocking {
        releases = listOf(stable.copy(tag = "spring"))
        harness.releaseWatchList.add(repo)
        val summer = stable.copy(tag = "summer", updated = stable.updated.plusSeconds(10))
        releases = listOf(summer)
        assertEquals(0, harness.updateCheck.perform(manual))

        val fall = stable.copy(tag = "fall", updated = stable.updated.plusSeconds(20))
        val winter = stable.copy(tag = "winter-old", updated = stable.updated.minusSeconds(10))
        releases = listOf(summer.copy(updated = stable.updated.plusSeconds(30)), fall, winter)
        assertEquals(1, harness.updateCheck.perform(manual))
        assertEquals("fall", db.apps().loadApp(repo.id)?.versionName)
        assertEquals(listOf("fall", "spring", "summer", "winter-old"), db.changelog().ofApp(repo.id).map { it.versionName })
        assertEquals(0, harness.updateCheck.perform(manual))

        releases = listOf(winter.copy(updated = stable.updated.plusSeconds(40)), fall)
        assertEquals(0, harness.updateCheck.perform(manual))
        assertEquals("fall", db.apps().loadApp(repo.id)?.versionName)
    }

    @Test
    fun editingAnOlderTagSeenDuringPartialRolloverDoesNotAnnounceIt() = runBlocking {
        val spring = stable.copy(tag = "spring")
        val winter = stable.copy(tag = "winter", updated = stable.updated.minusSeconds(10))
        val autumn = stable.copy(tag = "autumn", updated = stable.updated.minusSeconds(20))
        releases = listOf(spring, winter)
        harness.releaseWatchList.add(repo)

        releases = listOf(winter, autumn)
        assertEquals(0, harness.updateCheck.perform(manual))

        releases = listOf(autumn.copy(updated = stable.updated.plusSeconds(10)), winter)
        harness.preferences.lastUpdateTime = -1
        assertEquals(0, harness.updateCheck.perform(Data.EMPTY))
        assertTrue(harness.notifications.posted.isEmpty())
        assertEquals("spring", db.apps().loadApp(repo.id)?.versionName)
        assertEquals(listOf("spring", "winter", "autumn"), db.changelog().ofApp(repo.id).map { it.versionName })
    }

    @Test
    fun nonNumericFeedRolloverPreservesHistoryAndRecognizesTheNextReleaseOnce() = runBlocking {
        val original = stable.copy(tag = "spring")
        releases = listOf(original)
        harness.releaseWatchList.add(repo)
        val watched = db.apps().loadApp(repo.id)
        val previous = db.changelog().ofApp(repo.id).single()

        releases = listOf(stable.copy(tag = "summer", updated = stable.updated.plusSeconds(10)))
        assertEquals(0, harness.updateCheck.perform(Data.EMPTY))
        assertEquals(0, harness.updateCheck.perform(manual))
        assertTrue(harness.notifications.posted.isEmpty())
        assertEquals(watched, db.apps().loadApp(repo.id))
        assertEquals(previous, db.changelog().latest(repo.id))

        releases = listOf(stable.copy(tag = "fall", notes = "New", updated = stable.updated.plusSeconds(20))) + releases
        harness.preferences.lastUpdateTime = -1
        assertEquals(1, harness.updateCheck.perform(Data.EMPTY))
        assertEquals("fall", db.apps().loadApp(repo.id)?.versionName)
        assertEquals(1, harness.notifications.posted.size)
        assertEquals(0, harness.updateCheck.perform(manual))
        assertEquals(3, db.changelog().ofApp(repo.id).size)
    }

    @Test
    fun missingRestoredTagDoesNotDowngradeToAnEditedReleaseOrBlockFutureUpdates() = runBlocking {
        val v2 = stable.copy(tag = "v2", updated = stable.updated.plusSeconds(10))
        releases = listOf(v2, stable)
        harness.releaseWatchList.add(repo)
        db.changelog().deleteForApp(repo.id)
        releases = listOf(stable.copy(updated = stable.updated.plusSeconds(20)))
        assertEquals(0, harness.updateCheck.perform(Data.EMPTY))
        assertEquals(0, harness.updateCheck.perform(manual))
        assertEquals("v2", db.apps().loadApp(repo.id)?.versionName)
        assertTrue(harness.notifications.posted.isEmpty())
        releases = listOf(stable.copy(tag = "v3", updated = stable.updated.plusSeconds(30))) + releases
        assertEquals(1, harness.updateCheck.perform(manual))
        assertEquals("v3", db.apps().loadApp(repo.id)?.versionName)
    }

    @Test
    fun firstReleaseOfEmptyFeedIsAnnouncedAndUnwatchedRepositoriesAreSkipped() = runBlocking {
        releases = emptyList()
        harness.releaseWatchList.add(repo)
        releases = listOf(stable)
        assertEquals(1, harness.updateCheck.perform(manual))
        val row = db.apps().releaseFeedApps().single()
        db.apps().updateStatus(row.rowId, App.STATUS_DELETED)
        assertFalse(db.apps().hasReleaseFeedApps())
        releases = listOf(stable.copy(tag = "v2"), stable)
        harness.releaseWatchList.refresh(listOf(row), lastUpdatesViewed = true) { assertTrue(it.updates.isEmpty()) }
        assertEquals(App.STATUS_DELETED, db.apps().loadApp(repo.id)?.status)
        assertTrue(harness.releaseWatchList.add(repo))
        assertEquals(0, harness.updateCheck.perform(manual))
    }

    @Test
    fun scheduledReleaseStillNotifiesWhenPlayIsSignedOut() = runBlocking {
        harness.releaseWatchList.add(repo)
        val play = db.apps().releaseFeedApps().single().copy(rowId = -1, appId = "example.app", packageName = "example.app", appType = "")
        AppListTable.Queries.insert(play, db)
        harness.preferences.account = null
        releases = listOf(stable.copy(tag = "v2", notes = "Second"), stable)
        assertEquals(1, harness.updateCheck.perform(Data.EMPTY))
        val notification = harness.notifications.posted.single().second
        assertTrue(notification.actions.none { it.title == harness.context.getString(com.anod.appwatcher.R.string.store) })
        assertEquals(1, db.schedules().load().first().single().notified)
        assertEquals(0, harness.dfeApi.bulkDetailsCalls)
        assertFalse(lastSyncStop.getBooleanExtra(UpdateCheck.EXTRA_PLAY_ACCOUNT_REQUIRED, false))
        assertEquals(-1, harness.updateCheck.perform(manual))
        assertTrue(lastSyncStop.getBooleanExtra(UpdateCheck.EXTRA_PLAY_ACCOUNT_REQUIRED, false))
    }

    @Test
    fun mixedRefreshReportsExpiredPlayAuthorizationOnlyForManualChecks() = runBlocking {
        harness.releaseWatchList.add(repo)
        val play = db.apps().releaseFeedApps().single().copy(rowId = -1, appId = "example.app", packageName = "example.app", appType = "")
        AppListTable.Queries.insert(play, db)
        harness.requireInteraction = true
        assertEquals(-1, harness.updateCheck.perform(Data.EMPTY))
        assertFalse(lastSyncStop.getBooleanExtra(UpdateCheck.EXTRA_PLAY_ACCOUNT_REQUIRED, false))

        releases = listOf(stable.copy(tag = "v2"), stable)
        assertEquals(1, harness.updateCheck.perform(manual))
        assertEquals(Schedule.STATUS_FAILED_NO_TOKEN, db.schedules().load().first().first().result)
        assertEquals("v2", db.apps().loadApp(repo.id)?.versionName)
        assertEquals(0, harness.dfeApi.bulkDetailsCalls)
        assertTrue(lastSyncStop.getBooleanExtra(UpdateCheck.EXTRA_PLAY_ACCOUNT_REQUIRED, false))
        assertFalse(lastSyncStop.getBooleanExtra(UpdateCheck.EXTRA_PLAY_TOKEN_FAILED, false))

        harness.requireInteraction = false
        harness.tokenUnavailable = true
        assertEquals(-1, harness.updateCheck.perform(manual))
        assertFalse(lastSyncStop.getBooleanExtra(UpdateCheck.EXTRA_PLAY_ACCOUNT_REQUIRED, false))
        assertTrue(lastSyncStop.getBooleanExtra(UpdateCheck.EXTRA_PLAY_TOKEN_FAILED, false))
    }

    @Test
    fun replacementNotificationIncludesOnlyUnreadReleasesPassingTheOriginalFilters() = runBlocking {
        harness.preferences.isNotifyNoChanges = false
        harness.releaseWatchList.add(repo)
        val suppressed = requireNotNull(ReleaseRepository.parse("Owner/Suppressed"))
        ReleaseWatchList(db) { listOf(stable.copy(notes = "New")) }.add(suppressed)
        releases = listOf(stable.copy(tag = "v2", notes = "New"), stable)
        assertEquals(2, harness.updateCheck.perform(Data.EMPTY))
        assertEquals("New version of Owner/Project", harness.notifications.posted.single().second.extras.getString(Notification.EXTRA_TITLE))
        harness.preferences.lastUpdateTime = -1
        assertEquals(0, harness.updateCheck.perform(Data.EMPTY))
        assertEquals(1, harness.notifications.posted.size)
        val other = requireNotNull(ReleaseRepository.parse("Owner/Another"))
        ReleaseWatchList(db) { listOf(stable) }.add(other)
        harness.preferences.lastUpdateTime = -1
        assertEquals(1, harness.updateCheck.perform(Data.EMPTY))
        assertEquals("Owner/Project, Owner/Another", harness.notifications.posted.last().second.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test
    fun feedFailuresReportOnlySanitizedDiagnosticsAndDoNotBlockOtherFeeds() = runBlocking {
        harness.releaseWatchList.add(repo)
        val failures = listOf(
            ReleaseFeedHttpException(429), ReleaseFeedHttpException(503), ReleaseFeedHttpException(404),
            SSLHandshakeException("private").apply { initCause(CertificateException("private")) },
            assertThrows(IOException::class.java) { parseReleases("<private/>".byteInputStream(), ReleaseHost.GitHub) }
        )
        val unavailable = failures + ReleaseFeedHttpException(429)
        unavailable.forEachIndexed { index, failure ->
            val broken = requireNotNull(ReleaseRepository.parse("owner/broken$index"))
            harness.releaseWatchList.add(broken)
            errors[broken.id] = failure
        }
        releases = listOf(stable.copy(tag = "v2"), stable)
        val reported = captureSyncErrors {
            assertEquals(1, harness.updateCheck.perform(manual))
        }
        assertEquals(failures.size, reported.size)
        assertEquals(unavailable.size, db.schedules().load().first().single().unavailable)
        assertTrue(reported.all { it is SyncFailureException && it.cause == null })
        val messages = reported.map { requireNotNull(it.message) }
        assertTrue(messages.all { "release-feed" in it && "private" !in it && "owner/" !in it })
        assertEquals(2, messages.count { "failureKind=expected-transient" in it })
        assertEquals(3, messages.count { "failureKind=unexpected" in it })
        assertTrue(messages.any { "CertificateException" in it })
        assertTrue(messages.any { "XmlPullParserException" in it })
    }

    private suspend fun captureSyncErrors(sync: suspend () -> Unit): List<Throwable> {
        val reported = mutableListOf<Throwable>()
        val previous = AppLog.instance.listener
        AppLog.instance.listener = object : AppLog.Listener {
            override fun onLogException(tr: Throwable) {
                reported.add(tr)
            }
        }
        try {
            sync()
        } finally {
            AppLog.instance.listener = previous
        }
        return reported
    }

    @Test
    fun mixedRefreshExcludesFeedsFromPlayAndDoesNotLoseOtherUpdatesOnFeedFailure() = runBlocking {
        harness.releaseWatchList.add(repo)
        val other = requireNotNull(ReleaseRepository.parse("owner/second"))
        harness.releaseWatchList.add(other)
        val play = db.apps().releaseFeedApps().first().copy(rowId = -1, appId = "example.app", packageName = "example.app", appType = "")
        AppListTable.Queries.insert(play, db)
        val sent = mutableListOf<String>()
        harness.dfeApi.bulkDetailsResponse = { ids, _ ->
            sent.addAll(ids.map { it.packageName })
            Details.BulkDetailsResponse.getDefaultInstance()
        }
        errors[repo.id] = IOException("Unavailable")
        releases = listOf(stable.copy(tag = "v2"), stable)
        assertEquals(1, harness.updateCheck.perform(manual))
        assertTrue(lastSyncStop.getBooleanExtra(UpdateCheck.EXTRA_FEED_FAILED, false))
        assertEquals(1, lastSyncStop.getIntExtra(UpdateCheck.EXTRA_UPDATES_COUNT, -1))
        assertEquals(listOf("example.app"), sent)
        assertEquals("v1", db.apps().loadApp(repo.id)?.versionName)
        assertEquals("v2", db.apps().loadApp(other.id)?.versionName)
        assertTrue(harness.notifications.posted.isEmpty())
    }
}