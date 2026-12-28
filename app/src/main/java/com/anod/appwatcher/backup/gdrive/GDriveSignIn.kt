package com.anod.appwatcher.backup.gdrive

import android.accounts.Account
import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.anod.appwatcher.R
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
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
    class Failed(val code: Int) : DriveSignInResult
}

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

private suspend fun chooseAccount(activity: Activity): Account? {
    val manager = CredentialManager.create(activity)
    // An explicit replacement must not reuse the credential provider's last session.
    manager.clearCredentialState(ClearCredentialStateRequest())
    val option = GetSignInWithGoogleOption.Builder(activity.getString(R.string.default_web_client_id)).build()
    val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
    val credential = manager.getCredential(activity, request).credential
    if (credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) return null
    val email = GoogleIdTokenCredential.createFrom(credential.data).email
    return if (email.isNullOrBlank()) null else Account(email, GoogleAuthUtil.GOOGLE_ACCOUNT_TYPE)
}

@Composable
internal fun DriveAccountPicker(onResult: (DriveSignInResult) -> Unit) {
    val activity = checkNotNull(LocalActivity.current)
    val client = remember(activity) { Identity.getAuthorizationClient(activity) }
    val currentOnResult by rememberUpdatedState(onResult)
    var pendingAccount by rememberSaveable { mutableStateOf<Account?>(null) }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val account = pendingAccount ?: return@rememberLauncherForActivityResult
        currentOnResult(driveConsentResult(account, result, client::getAuthorizationResultFromIntent))
    }

    LaunchedEffect(activity) {
        if (pendingAccount != null) return@LaunchedEffect
        val result = try {
            val account = chooseAccount(activity)
            if (account == null) {
                DriveSignInResult.Failed(CommonStatusCodes.INVALID_ACCOUNT)
            } else {
                val authorization = client.authorize(driveAuthorizationRequest(account)).await()
                val pendingIntent = authorization.pendingIntent
                if (pendingIntent != null) {
                    pendingAccount = account
                    consent.launch(IntentSenderRequest.Builder(pendingIntent).build())
                    return@LaunchedEffect
                }
                authorizedAccount(account, authorization)
            }
        } catch (_: GetCredentialCancellationException) {
            DriveSignInResult.Canceled
        } catch (_: CancellationException) {
            ensureActive()
            DriveSignInResult.Canceled
        } catch (e: ApiException) {
            e.signInFailure()
        } catch (_: ClearCredentialException) {
            DriveSignInResult.Failed(CommonStatusCodes.INTERNAL_ERROR)
        } catch (_: NoCredentialException) {
            DriveSignInResult.Failed(CommonStatusCodes.INVALID_ACCOUNT)
        } catch (_: GetCredentialException) {
            DriveSignInResult.Failed(CommonStatusCodes.SIGN_IN_REQUIRED)
        } catch (_: GoogleIdTokenParsingException) {
            DriveSignInResult.Failed(CommonStatusCodes.INVALID_ACCOUNT)
        }
        currentOnResult(result)
    }
}