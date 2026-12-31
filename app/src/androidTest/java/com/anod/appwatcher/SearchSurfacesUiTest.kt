package com.anod.appwatcher

import android.app.Activity
import android.app.Instrumentation
import android.content.IntentFilter
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.anod.appwatcher.accounts.AccountSelectionRequest
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.releases.FeedRelease
import com.anod.appwatcher.releases.ReleaseRepository
import com.anod.appwatcher.releases.ReleaseWatchList
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.koin.java.KoinJavaComponent.getKoin

/**
 * Composes and measures every Material3 `TextField` surface of the app on a real device.
 *
 * `play-services-oss-licenses` hard-requires its own `compose-material3` build, and Gradle's
 * highest-version-wins once let that override the Compose BOM. The resulting ABI skew against
 * `compose-foundation` crashed every `TextField` while it was measured, so these tests reveal the
 * field and type into it rather than only asserting that navigation reached the screen.
 *
 * The walk is deliberately a single test: the six search bars are all the same `SearchTopBar`
 * composable with different arguments, and an extra `@Test` costs a full activity launch. The
 * licenses screen is separate because it is a separate activity owned by Play services.
 */
@RunWith(AndroidJUnit4::class)
class SearchSurfacesUiTest {
    private val compose = createAndroidComposeRule<AppWatcherActivity>()
    private val support = AppWatcherUiTestSupport(compose)

    @get:Rule
    val rules: RuleChain = RuleChain
        .outerRule(StableStartupPreferencesRule())
        .around(compose)

    @Before
    fun waitForApp() {
        support.awaitAppReady()
    }

    @Test
    fun addSupportsSourceButtonsAndRepositoryPaste(): Unit = with(support) {
        openDrawerItem(text(R.string.navdrawer_item_add), fromEnd = false)
        waitForText(text(R.string.add_play_store))
        compose.onNodeWithText(text(R.string.add_release)).performClick()
        waitForText(text(R.string.release_import))
        compose.onNodeWithText(text(android.R.string.cancel)).performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }

        val field = compose.onNode(hasSetTextAction())
        compose.onNodeWithText(text(R.string.add_play_store)).performClick()
        field.assertIsFocused()
        val koin = getKoin()
        val original = koin.get<ReleaseWatchList>()
        val originalDatabase = koin.get<AppsDatabase>()
        val database = Room.inMemoryDatabaseBuilder(compose.activity.applicationContext, AppsDatabase::class.java).build()
        val fake = ReleaseWatchList(database) { repo ->
            listOf(FeedRelease("v1.2", Instant.EPOCH, "Notes for ${repo.name}"))
        }
        val watched = "ImranR98/Obtainium"
        val unwatched = "TeamNewPipe/NewPipe"
        val other = "AntennaPod/AntennaPod"
        runBlocking { fake.add(requireNotNull(ReleaseRepository.parse(watched))) }
        koin.declare(database)
        koin.declare(fake)
        try {
            field.performTextReplacement("https://github.com/Owner/Project/releases.atom")
            compose.onNodeWithText(text(R.string.add_play_store)).assertIsNotEnabled()
            field.performImeAction()
            waitForText(compose.activity.getString(R.string.release_version, "GitHub", "v1.2"))
            compose.onNode(isDialog()).assertDoesNotExist()
            val searchTitle = compose.onNode(hasText("Owner/Project") and !hasSetTextAction(), useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot
            compose.onNode(hasText("Owner/Project") and !hasSetTextAction()).performClick()
            waitForText("Notes for Owner/Project")
            compose.onNodeWithContentDescription(text(R.string.back)).performClick()
            waitForText("Owner/Project")

            field.performTextReplacement(
                """{"apps":[{"url":"https://github.com/$watched"},{"url":"https://github.com/$unwatched"},{"url":"https://github.com/$other"}]}"""
            )
            compose.onNodeWithContentDescription(text(R.string.add_submit)).performClick()
            waitForText(text(R.string.release_review))
            assertTextExists(text(R.string.watching))
            val watchedTitle = compose.onNodeWithText(watched, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val newTitle = compose.onNodeWithText(unwatched, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertEquals("Repository titles should have the same left edge", newTitle.left, watchedTitle.left, 0.5f)
            assertEquals("Import results should use the normal search inset", searchTitle.left, newTitle.left, 0.5f)
            compose.onNodeWithText(compose.activity.getString(R.string.release_import_count, 0)).assertDoesNotExist()

            compose.onNodeWithText(unwatched).performClick()
            waitForText("Notes for $unwatched")
            compose.onNodeWithContentDescription(text(R.string.back)).performClick()
            waitForText(text(R.string.release_review))

            compose.onNodeWithText(other).performTouchInput { longClick() }
            assertTextExists(compose.activity.getString(R.string.release_import_count, 1))
            compose.onNodeWithText(watched).performClick()
            assertTextExists(compose.activity.getString(R.string.release_import_count, 1))
            compose.onNodeWithContentDescription(text(R.string.all)).performClick()
            assertTextExists(compose.activity.getString(R.string.release_import_count, 2))
            compose.onNodeWithContentDescription(text(R.string.none)).performClick()
            compose.onNodeWithText(compose.activity.getString(R.string.release_import_count, 0)).assertIsNotEnabled()
            compose.onNodeWithText(other).performClick()
            assertTextExists(compose.activity.getString(R.string.release_import_count, 1))
            compose.onNodeWithContentDescription(text(R.string.back)).performClick()
            waitForText(text(R.string.release_review))
            compose.onNodeWithText(compose.activity.getString(R.string.release_import_count, 0)).assertDoesNotExist()
        } finally {
            compose.activityRule.scenario.close()
            koin.declare(originalDatabase)
            koin.declare(original)
            database.close()
        }
    }

    @Test
    fun signedOutPlayListsKeepAccountActionAfterCancellation(): Unit = with(support) {
        listOf(R.string.navdrawer_item_wishlist, R.string.navdrawer_item_purchases).forEach { title ->
            openDrawerItem(text(title), fromEnd = false)
            waitForText(text(R.string.play_account_required))
            compose.onNodeWithText(text(R.string.retry)).assertDoesNotExist()
            chooseAccountAndCancel()
            assertTextExists(text(R.string.play_account_required))
            returnToWatchList()
        }
    }

    @Test
    fun signedOutInstalledAppsOnlyRequireAnAccountForImport(): Unit = with(support) {
        openDrawerItem(text(R.string.installed), fromEnd = false)
        compose.onNodeWithText(text(R.string.play_account_import)).assertDoesNotExist()
        compose.onNodeWithContentDescription(text(R.string.import_mode)).performClick()
        waitForText(text(R.string.play_account_import))
        compose.onNodeWithText(text(R.string.import_action)).assertDoesNotExist()
        chooseAccountAndCancel()
        assertTextExists(text(R.string.play_account_import))
    }

    private fun chooseAccountAndCancel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val picker = AccountSelectionRequest().createIntent(compose.activity, null)
        val canceled = Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        val monitor = picker.component?.let {
            instrumentation.addMonitor(it.className, canceled, true)
        } ?: instrumentation.addMonitor(IntentFilter(requireNotNull(picker.action)), canceled, true)
        try {
            val choose = compose.onNodeWithText(support.text(R.string.choose_an_account))
            choose.performClick()
            compose.waitUntil(5_000) { monitor.hits > 0 }
            compose.waitForIdle()
            choose.assertIsDisplayed()
            assertEquals(1, monitor.hits)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test
    fun searchSurfaces_composeMeasureAndAcceptInput(): Unit = with(support) {
        typeIntoTextField(query = "gmail", surface = "watch list")
        returnToWatchList()

        // Add opens with its field already visible, the rest reveal it on demand.
        listOf(
            R.string.navdrawer_item_add to "add apps",
            R.string.installed to "installed",
            R.string.navdrawer_item_wishlist to "wishlist",
            R.string.navdrawer_item_purchases to "purchases"
        ).forEach { (titleRes, surface) ->
            openDrawerItem(text(titleRes), fromEnd = false)
            typeIntoTextField(query = "gmail", surface = surface)
            returnToWatchList()
        }

        openDrawerItem(text(R.string.menu_add), fromEnd = true)
        typeIntoTextField(query = "games", surface = "edit tag dialog")
    }

    @Test
    fun ossLicenses_screenOpens(): Unit = with(support) {
        openDrawerItem(text(R.string.navdrawer_item_settings), fromEnd = false)
        waitForText(text(R.string.navdrawer_item_settings))

        val licenses = text(R.string.pref_title_opensource)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(licenses))

        assertActivityOpens(OSS_LICENSES_ACTIVITY) {
            compose.onNodeWithText(licenses).performClick()
        }
    }

    private companion object {
        const val OSS_LICENSES_ACTIVITY = "com.google.android.gms.oss.licenses.v2.OssLicensesMenuActivity"
    }
}