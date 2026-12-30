package com.anod.appwatcher.backup.gdrive

import android.accounts.Account
import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.anod.appwatcher.R
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DriveBackupDialogTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val account = Account("legacy@example.invalid", "com.google")
    private val prompt = mutableStateOf<DriveBackupPrompt>(DriveBackupPrompt.Hidden)
    private val events = mutableListOf<DriveBackupEvent>()

    @Before
    fun showDialog() {
        compose.setContent {
            MaterialTheme {
                DriveBackupDialog(prompt = prompt.value, onEvent = { events += it })
            }
        }
    }

    private fun show(state: DriveBackupPrompt) {
        prompt.value = state
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg args: Any) = compose.onNodeWithText(context.getString(id, *args))

    @Test
    fun updateAsksToSignInAgainWithTheRememberedAccount() {
        show(DriveBackupPrompt.Paused(DriveBackupPause.Update, account, error = null))

        text(R.string.google_drive_sign_in_again_title).assertIsDisplayed()
        text(R.string.google_drive_sign_in_again_message).assertIsDisplayed()
        compose.onNodeWithText(account.name).assertIsDisplayed()

        text(R.string.google_drive_sign_in).performClick()
        text(R.string.google_drive_change_account).performClick()
        text(R.string.not_now).performClick()

        assertEquals(listOf(account, null), events.filterIsInstance<DriveBackupEvent.Connect>().map { it.account })
        assertEquals(DriveBackupEvent.Dismiss, events.last())
    }

    @Test
    fun updateWithoutARememberedAccountAsksToChooseOne() {
        show(DriveBackupPrompt.Paused(DriveBackupPause.Update, account = null, error = R.string.check_connection))

        text(R.string.check_connection).assertIsDisplayed()
        text(R.string.google_drive_change_account).assertDoesNotExist()
        text(R.string.choose_an_account).performClick()

        assertEquals(null, (events.single() as DriveBackupEvent.Connect).account)
    }

    @Test
    fun firstBackupResultConfirmsTheAccountOrOffersARetry() {
        show(DriveBackupPrompt.Connected(account, error = null))

        text(R.string.google_drive_backup_resumed_title).assertIsDisplayed()
        compose.onNodeWithText(account.name).assertIsDisplayed()

        show(DriveBackupPrompt.Connected(account, error = R.string.google_drive_storage_full))

        text(R.string.google_drive_first_backup_failed_title).assertIsDisplayed()
        text(R.string.google_drive_storage_full).assertIsDisplayed()
        text(R.string.try_again).performClick()
        compose.onNodeWithText(context.getString(android.R.string.ok)).performClick()

        assertEquals(listOf(DriveBackupEvent.Retry, DriveBackupEvent.Dismiss), events)
    }
}