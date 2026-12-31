package com.anod.appwatcher.backup.gdrive

import android.accounts.Account
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.AccountSelectionRequest
import com.anod.appwatcher.accounts.AccountSelectionResult
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.signin.internal.Storage
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAccountCredential
import com.google.api.client.http.HttpRequestInitializer
import com.google.api.services.drive.DriveScopes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await

internal fun createCredentials(context: Context, googleAccount: Account): HttpRequestInitializer = GoogleAccountCredential
    .usingOAuth2(context, listOf(DriveScopes.DRIVE_APPDATA))
    .setSelectedAccount(googleAccount)

sealed interface DriveSignInResult {
    class Connected(val account: Account) : DriveSignInResult
    data object Canceled : DriveSignInResult
    class Failed(val code: Int) : DriveSignInResult {
        @get:StringRes
        val message: Int
            get() = when (code) {
                CommonStatusCodes.INVALID_ACCOUNT -> R.string.no_gdrive_account
                CommonStatusCodes.NETWORK_ERROR -> R.string.check_connection
                else -> R.string.google_drive_sync_failed
            }
    }
}

/**
 * The account chosen for Drive backup with Google Sign-In before the upgrade, while the device still remembers it.
 * Google Sign-In's client was removed from play-services-auth, but its saved account is still read from the same storage.
 */
internal fun legacyDriveAccount(context: Context): Account? = Storage.getInstance(context).savedDefaultGoogleSignInAccount?.account

/** Forgets the legacy account once a Drive account is chosen, so it is not proposed again, e.g. after a device transfer. */
internal fun clearLegacyDriveAccount(context: Context) = Storage.getInstance(context).clear()

internal fun driveAuthorizationRequest(account: Account): AuthorizationRequest = AuthorizationRequest.builder()
    .setAccount(account)
    .setRequestedScopes(listOf(Scope(DriveScopes.DRIVE_APPDATA)))
    .build()

private fun authorizedAccount(account: Account, result: AuthorizationResult): DriveSignInResult =
    if (!result.accessToken.isNullOrBlank() && DriveScopes.DRIVE_APPDATA in result.grantedScopes) {
        DriveSignInResult.Connected(account)
    } else {
        DriveSignInResult.Failed(CommonStatusCodes.SIGN_IN_REQUIRED)
    }

private fun ApiException.signInFailure(): DriveSignInResult = when (statusCode) {
    CommonStatusCodes.CANCELED -> DriveSignInResult.Canceled
    else -> DriveSignInResult.Failed(statusCode)
}

internal fun driveConsentResult(account: Account, result: ActivityResult, extract: (Intent) -> AuthorizationResult): DriveSignInResult {
    val data = result.data
    if (data == null && result.resultCode == Activity.RESULT_CANCELED) return DriveSignInResult.Canceled
    if (data == null || data.hasExtra(ActivityResultContracts.StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION)) {
        return DriveSignInResult.Failed(CommonStatusCodes.INTERNAL_ERROR)
    }
    return try {
        // A canceled result can also carry a specific Google API error.
        val authorization = extract(data)
        if (result.resultCode == Activity.RESULT_OK) authorizedAccount(account, authorization) else DriveSignInResult.Canceled
    } catch (e: ApiException) {
        e.signInFailure()
    }
}

/** Authorizes Drive backup for [account], or for the account the user picks when it is null. */
@Composable
internal fun DriveAccountPicker(account: Account?, onResult: (DriveSignInResult) -> Unit) {
    val activity = checkNotNull(LocalActivity.current)
    val client = remember(activity) { Identity.getAuthorizationClient(activity) }
    val currentOnResult by rememberUpdatedState(onResult)
    var selectedAccount by rememberSaveable { mutableStateOf(account) }
    var awaitingResult by rememberSaveable { mutableStateOf(false) }
    val chooser = rememberLauncherForActivityResult(AccountSelectionRequest()) { result ->
        when (result) {
            is AccountSelectionResult.Success -> {
                selectedAccount = result.account
                awaitingResult = false
            }
            AccountSelectionResult.Canceled -> currentOnResult(DriveSignInResult.Canceled)
            is AccountSelectionResult.Error -> currentOnResult(DriveSignInResult.Failed(CommonStatusCodes.INTERNAL_ERROR))
        }
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val account = selectedAccount ?: return@rememberLauncherForActivityResult
        currentOnResult(driveConsentResult(account, result, client::getAuthorizationResultFromIntent))
    }

    LaunchedEffect(activity, selectedAccount) {
        // The registry will deliver the existing chooser or consent result after recreation.
        if (awaitingResult) return@LaunchedEffect
        val result = try {
            val account = selectedAccount
            if (account == null) {
                awaitingResult = true
                chooser.launch(null)
                return@LaunchedEffect
            }
            if (account.type != GoogleAuthUtil.GOOGLE_ACCOUNT_TYPE) {
                currentOnResult(DriveSignInResult.Failed(CommonStatusCodes.INVALID_ACCOUNT))
                return@LaunchedEffect
            }
            val authorization = client.authorize(driveAuthorizationRequest(account)).await()
            val pendingIntent = authorization.pendingIntent
            if (pendingIntent != null) {
                awaitingResult = true
                consent.launch(IntentSenderRequest.Builder(pendingIntent).build())
                return@LaunchedEffect
            }
            authorizedAccount(account, authorization)
        } catch (_: CancellationException) {
            ensureActive()
            DriveSignInResult.Canceled
        } catch (e: ApiException) {
            e.signInFailure()
        } catch (_: ActivityNotFoundException) {
            DriveSignInResult.Failed(CommonStatusCodes.INTERNAL_ERROR)
        }
        currentOnResult(result)
    }
}