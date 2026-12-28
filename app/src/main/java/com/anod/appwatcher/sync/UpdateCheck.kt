package com.anod.appwatcher.sync

import android.accounts.Account
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.RemoteException
import android.provider.BaseColumns
import android.text.format.DateUtils
import androidx.work.Data
import com.anod.appwatcher.BuildConfig
import com.anod.appwatcher.accounts.AccountInaccessibleException
import com.anod.appwatcher.accounts.AuthAccountInitializer
import com.anod.appwatcher.accounts.AuthTokenStartIntent
import com.anod.appwatcher.accounts.AuthTokenTimeoutException
import com.anod.appwatcher.accounts.AuthTokenUnavailableException
import com.anod.appwatcher.accounts.DeviceRegistrationException
import com.anod.appwatcher.accounts.DeviceRegistrationNotification
import com.anod.appwatcher.accounts.PlaySessionCoordinator
import com.anod.appwatcher.backup.gdrive.DriveSyncProblems
import com.anod.appwatcher.backup.gdrive.GDriveSilentSignIn
import com.anod.appwatcher.backup.gdrive.GDriveSync
import com.anod.appwatcher.database.AppListTable
import com.anod.appwatcher.database.AppSyncUpdate
import com.anod.appwatcher.database.AppsDatabase
import com.anod.appwatcher.database.Cleanup
import com.anod.appwatcher.database.SchedulesTable
import com.anod.appwatcher.database.contentValues
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.AppChange
import com.anod.appwatcher.database.entities.AppListItem
import com.anod.appwatcher.database.entities.Schedule
import com.anod.appwatcher.database.entities.preserveCachedMetadata
import com.anod.appwatcher.database.entities.toApp
import com.anod.appwatcher.github.GitHubHttpException
import com.anod.appwatcher.github.GitHubWatchList
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.utils.PackageState
import com.anod.appwatcher.utils.PackageStateCache
import com.anod.appwatcher.utils.compareLettersAndDigits
import com.anod.appwatcher.utils.date.UploadDateParserCache
import com.anod.appwatcher.utils.extractUploadDate
import com.anod.appwatcher.utils.stateFor
import finsky.api.BulkDocId
import finsky.api.DfeApi
import finsky.api.DfeParseError
import finsky.api.DfeServerError
import finsky.api.Document
import finsky.api.filterDocuments
import info.anodsplace.applog.AppLog
import info.anodsplace.framework.content.InstalledApps
import info.anodsplace.framework.net.NetworkConnectivity
import info.anodsplace.ktx.Hash
import info.anodsplace.playstore.AppDetailsFilter
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.time.Instant
import java.util.*
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.Koin
import org.koin.core.parameter.parametersOf

/**
 *  @author alex
 *  @date 6/3/2017
 */

class UpdateCheck internal constructor(
    private val context: info.anodsplace.context.ApplicationContext,
    private val packageStates: PackageStateCache,
    private val notificationManager: info.anodsplace.notification.NotificationManager,
    private val database: AppsDatabase,
    private val preferences: Preferences,
    private val networkConnection: NetworkConnectivity,
    private val authAccount: AuthAccountInitializer,
    private val uploadDateParserCache: UploadDateParserCache,
    private val playSessionCoordinator: PlaySessionCoordinator,
    private val deviceRegistrationNotification: DeviceRegistrationNotification,
    private val driveSyncProblems: DriveSyncProblems,
    private val gitHubWatchList: GitHubWatchList,
    private val koin: Koin,
    /** Caps active sync time after acquiring the session; WorkManager cancellation also interrupts the session wait. */
    private val syncTimeout: Duration
) {

    private val syncMutex = Mutex()

    private data class SyncOutcome(val schedule: Schedule, val gitHubFailed: Boolean, val interactionRequired: Boolean = false) {
        val updateCount = if (schedule.result == Schedule.STATUS_SUCCESS || schedule.found > 0) schedule.found else -1
    }

    private sealed class PlayResult(val status: Int, val updates: List<UpdatedApp>, val checked: Int, val unavailable: Int) {
        constructor(status: Int) : this(status, emptyList(), 0, 0)

        data object NotNeeded : PlayResult(Schedule.STATUS_SUCCESS)
        data object InteractionRequired : PlayResult(Schedule.STATUS_FAILED_NO_TOKEN)
        class Completed(updates: List<UpdatedApp>, checked: Int, unavailable: Int) : PlayResult(Schedule.STATUS_SUCCESS, updates, checked, unavailable)
        class Skipped(status: Int) : PlayResult(status)
        class Failed(val stage: SyncFailureStage, val cause: Throwable) : PlayResult(Schedule.STATUS_FAILED)
    }

    private data class PendingAppUpdate(
        val rowId: Long,
        val expectedAppId: String,
        val expectedPackageName: String,
        val values: ContentValues,
        val changelog: ContentValues?,
        val updatedApp: UpdatedApp?,
        val diagnostic: AppSyncDiagnostic
    )

    private data class AppUpdateResult(
        val values: ContentValues,
        val updatedApp: UpdatedApp?,
        val persistChangelog: Boolean,
        val installedVersion: Int,
        val installedEnabled: Boolean,
        val decision: AppUpdateDecision
    )

    private data class AppSyncDiagnostic(
        val syncId: Long,
        val packageName: String,
        val installedVersion: Int,
        val installedEnabled: Boolean,
        val cachedVersion: Int,
        val updateRemoteVersion: Int?,
        val fullRemoteVersion: Int?,
        val availability: String,
        val statusBefore: Int,
        val decision: AppUpdateDecision,
        val signal: SyncDecisionSignal,
        val verbose: Boolean
    )

    companion object {
        private const val ONE_SEC_IN_MILLIS = 1000
        private const val BULK_SIZE = 20
        internal const val MAX_CHUNK_ATTEMPTS = 3
        private const val CHUNK_RETRY_DELAY_MILLIS = 250L

        // Drive maintenance runs while perform() holds syncMutex, so a stalled transfer must not hold it.
        private const val DRIVE_SYNC_TIMEOUT_MILLIS = 2 * DateUtils.MINUTE_IN_MILLIS
        internal const val EXTRAS_MANUAL = "manual"

        const val SYNC_STOP = "com.anod.appwatcher.sync.start"
        const val SYNC_PROGRESS = "com.anod.appwatcher.sync.progress"
        const val EXTRA_UPDATES_COUNT = "extra_updates_count"
        const val EXTRA_GITHUB_FAILED = "extra_github_failed"
        const val EXTRA_PLAY_ACCOUNT_REQUIRED = "extra_play_account_required"
        const val EXTRA_PLAY_TOKEN_FAILED = "extra_play_token_failed"
    }

    suspend fun perform(extras: Data): Int = syncMutex.withLock {
        val manualSync = extras.getBoolean(EXTRAS_MANUAL, false)
        AppLog.i("Perform ${if (manualSync) "manual" else "scheduled"} sync", "UpdateCheck")
        val gitHubApps = database.apps().gitHubApps()
        val needsPlay = gitHubApps.isEmpty() || database.apps().hasPlayStoreApps()
        playSessionCoordinator.withSyncSession(needsPlay) { releasePlay ->
            // A cancelled run must still get the id of its committed row so it can finish it.
            val schedule = withContext(NonCancellable) {
                Schedule(manualSync).let { it.copy(id = SchedulesTable.Queries.insert(it, database)) }
            }
            var outcome = SyncOutcome(schedule, gitHubFailed = false)
            try {
                outcome = withTimeout(syncTimeout) {
                    syncSerialized(schedule, gitHubApps, needsPlay, releasePlay)
                }
            } catch (e: CancellationException) {
                val timedOut = e is TimeoutCancellationException
                withContext(NonCancellable) { recordInterruptedSync(schedule, timedOut) }
                if (!timedOut) throw e
            } finally {
                finishSync(outcome)
            }
            outcome.updateCount
        }
    }

    private suspend fun recordInterruptedSync(schedule: Schedule, timedOut: Boolean) {
        try {
            val finish = System.currentTimeMillis()
            val recorded = database.schedules().markInterrupted(schedule.id, finish) > 0
            val reason = if (timedOut) "timeout" else "cancellation"
            val message = "${if (schedule.reason == Schedule.REASON_MANUAL) "manual" else "scheduled"} " +
                "sync #${schedule.id} interrupted by $reason; " +
                "started=${Instant.ofEpochMilli(schedule.start)}; " +
                "durationMs=${finish - schedule.start}; " +
                "failureKind=${if (timedOut) "unexpected" else "expected-transient"}"
            if (recorded) {
                AppLog.e(message, "UpdateCheck", SyncInterruptedException(message))
            } else {
                AppLog.w("$message (result already recorded)", "UpdateCheck")
            }
        } catch (e: Exception) {
            AppLog.e("Cannot record interrupted sync", "UpdateCheck", e)
        }
    }

    private suspend fun syncSerialized(
        schedule: Schedule,
        gitHubApps: List<App>,
        needsPlay: Boolean,
        releasePlay: () -> Unit
    ): SyncOutcome = withContext(Dispatchers.Default) {
        val manualSync = schedule.reason == Schedule.REASON_MANUAL
        if (preferences.account == null && gitHubApps.isEmpty()) {
            AppLog.w("No active account, skipping sync...", "UpdateCheck")
            return@withContext skipSync(schedule, Schedule.STATUS_FAILED_NO_ACCOUNT)
        }

        // Skip any check if sync requested from application
        if (!manualSync) {
            if (preferences.isWifiOnly && !networkConnection.isWifiEnabled) {
                AppLog.i("Wifi not enabled, skipping update check....", "UpdateCheck")
                return@withContext skipSync(schedule, Schedule.STATUS_SKIPPED_NO_WIFI)
            }
            val updateTime = preferences.lastUpdateTime
            if (updateTime != (-1).toLong() && System.currentTimeMillis() - updateTime < ONE_SEC_IN_MILLIS) {
                AppLog.i("Last update less than second, skipping...", "UpdateCheck")
                return@withContext skipSync(schedule, Schedule.STATUS_SKIPPED_MIN_TIME)
            }
        }

        AppLog.i("Perform synchronization", "UpdateCheck")
        context.sendBroadcast(Intent(SYNC_PROGRESS).apply { `package` = context.actual.packageName })

        val lastUpdatesViewed = preferences.isLastUpdatesViewed
        val play = when {
            !needsPlay -> PlayResult.NotNeeded
            preferences.account == null -> PlayResult.Skipped(Schedule.STATUS_FAILED_NO_ACCOUNT)
            !manualSync && preferences.isAccountSignInRequired -> {
                AppLog.w("Account requires sign in, skipping scheduled Play Store check until it is accessible again", "UpdateCheck")
                PlayResult.Skipped(Schedule.STATUS_SKIPPED_SIGN_IN_REQUIRED)
            }
            else -> checkPlayStoreInSession(schedule, lastUpdatesViewed)
        }
        releasePlay()
        if (play is PlayResult.Failed) {
            reportFailure(schedule.finish(play.status), play.stage, play.cause)
        }
        val updatedApps = play.updates.toMutableList()
        var checked = play.checked
        var gitHubFailures = 0
        var interrupted = false
        val finished: Schedule
        try {
            if (gitHubApps.isNotEmpty()) {
                val reportedFailures = mutableSetOf<String>()
                gitHubWatchList.refresh(gitHubApps, lastUpdatesViewed) { batch ->
                    checked += batch.checked
                    updatedApps.addAll(batch.updates)
                    gitHubFailures += batch.failures.size
                    for (error in batch.failures) {
                        if (reportedFailures.add(SyncFailureException.signature(error))) {
                            reportFailure(schedule.finish(Schedule.STATUS_FAILED), SyncFailureStage.GITHUB_FEED, error)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            interrupted = true
            throw e
        } finally {
            // A stopped worker must not lose results already committed by Play or an earlier feed batch.
            val status = when {
                checked < play.checked + gitHubApps.size -> Schedule.STATUS_FAILED
                play.status != Schedule.STATUS_SUCCESS -> play.status
                gitHubFailures > 0 && gitHubFailures == checked -> Schedule.STATUS_FAILED
                else -> Schedule.STATUS_SUCCESS
            }
            // Leave interrupted rows unfinished for markInterrupted, retaining committed batch counts.
            finished = if (interrupted) {
                schedule.copy(checked = checked, found = updatedApps.size, unavailable = play.unavailable + gitHubFailures)
            } else {
                schedule.finish(status, checked, updatedApps.size, play.unavailable + gitHubFailures)
            }
            withContext(NonCancellable) {
                SchedulesTable.Queries.save(finished, database)
                if (finished.result == Schedule.STATUS_SUCCESS) preferences.lastUpdateTime = finished.finish
                if (!manualSync && updatedApps.any { it.isNewUpdate } && lastUpdatesViewed) {
                    preferences.isLastUpdatesViewed = false
                }
                if (status == Schedule.STATUS_SUCCESS || updatedApps.isNotEmpty()) {
                    notifyIfNeeded(manualSync, updatedApps, finished, if (lastUpdatesViewed) emptyList() else gitHubApps)
                }
            }
        }
        if (updatedApps.isNotEmpty() && updatedApps.first().uploadTime == 0L) {
            AppLog.e("Cannot parse update upload date")
        }

        performMaintenance(manualSync, finished.finish)
        AppLog.d("Finish::perform()")
        SyncOutcome(finished, gitHubFailed = manualSync && gitHubFailures > 0, interactionRequired = play is PlayResult.InteractionRequired)
    }

    private fun reportFailure(schedule: Schedule, stage: SyncFailureStage, cause: Throwable) {
        val failure = SyncFailureException(schedule, stage, cause)
        AppLog.e(checkNotNull(failure.message), "UpdateCheck", failure)
    }

    private suspend fun unreadGitHubUpdates(apps: List<App>): List<UpdatedApp> {
        val unread = apps.filter { it.status == App.STATUS_UPDATED }.associateBy { it.rowId }
        return AppListTable.Queries.loadAppList(unread.keys.toList(), database.apps()).mapNotNull { item ->
            // Skip rows updated again, unwatched or replaced while the feeds were loading.
            if (item.app != unread[item.app.rowId]) return@mapNotNull null
            UpdatedApp(item.app, item.changeDetails.orEmpty(), installedVersionCode = 0, installedEnabled = false, isNewUpdate = false)
                .copy(noNewDetails = item.noNewDetails)
        }
    }

    private suspend fun skipSync(schedule: Schedule, status: Int): SyncOutcome {
        val skipped = schedule.finish(status)
        SchedulesTable.Queries.save(skipped, database)
        return SyncOutcome(skipped, gitHubFailed = false)
    }

    private fun finishSync(outcome: SyncOutcome) {
        val schedule = outcome.schedule
        val manual = schedule.reason == Schedule.REASON_MANUAL
        val playAccountRequired = outcome.interactionRequired ||
            schedule.result == Schedule.STATUS_FAILED_NO_ACCOUNT ||
            schedule.result == Schedule.STATUS_SKIPPED_SIGN_IN_REQUIRED
        context.sendBroadcast(Intent(SYNC_STOP).apply {
            `package` = context.actual.packageName
            if (outcome.updateCount >= 0) putExtra(EXTRA_UPDATES_COUNT, outcome.updateCount)
            putExtra(EXTRA_GITHUB_FAILED, outcome.gitHubFailed)
            putExtra(EXTRA_PLAY_ACCOUNT_REQUIRED, manual && playAccountRequired)
            putExtra(EXTRA_PLAY_TOKEN_FAILED, manual && schedule.result == Schedule.STATUS_FAILED_NO_TOKEN && !outcome.interactionRequired)
        })
    }

    private suspend fun checkPlayStoreInSession(schedule: Schedule, lastUpdatesViewed: Boolean): PlayResult =
        try {
            val manualSync = schedule.reason == Schedule.REASON_MANUAL
            authAccount.refreshInSession()
            deviceRegistrationNotification.cancel()
            AppLog.d("Last update viewed: $lastUpdatesViewed")
            val installedPackageStates = packageStates.reload(listOf("com.android.vending"))
            val playStoreVersion = installedPackageStates.stateFor("com.android.vending").packageInfo.versionCode
            AppLog.i(
                "Play Store update check started (syncId=${schedule.id}, " +
                    "type=${if (manualSync) "manual" else "scheduled"}, build=${BuildConfig.VERSION_CODE}, " +
                    "sdk=${Build.VERSION.SDK_INT}, device=${Build.MANUFACTURER}/${Build.MODEL}, " +
                    "playStore=$playStoreVersion)",
                "UpdateCheck"
            )

            try {
                doSync(
                    lastUpdatesViewed = lastUpdatesViewed,
                    syncId = schedule.id,
                    verboseDiagnostics = manualSync
                )
            } catch (e: AuthTokenStartIntent) {
                throw e
            } catch (e: AccountInaccessibleException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PlayResult.Failed(SyncFailureStage.PLAY_STORE_UPDATE_CHECK, e)
            }
        } catch (e: AuthTokenStartIntent) {
            AppLog.e("AuthToken: require interactive sign in")
            PlayResult.InteractionRequired
        } catch (_: AccountInaccessibleException) {
            AppLog.w("Account is no longer accessible, skipping Play Store check until it is selected again", "UpdateCheck")
            PlayResult.Skipped(Schedule.STATUS_SKIPPED_SIGN_IN_REQUIRED)
        } catch (e: AuthTokenUnavailableException) {
            AppLog.e("Cannot receive access token", e)
            PlayResult.Skipped(Schedule.STATUS_FAILED_NO_TOKEN)
        } catch (_: DeviceRegistrationException) {
            AppLog.w("Device registration requires account confirmation, skipping sync", "UpdateCheck")
            deviceRegistrationNotification.show()
            PlayResult.Skipped(Schedule.STATUS_SKIPPED_DEVICE_REGISTRATION)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PlayResult.Failed(SyncFailureStage.SESSION_INITIALIZATION, e)
        }

    @Throws(RemoteException::class)
    private suspend fun doSync(
        lastUpdatesViewed: Boolean,
        syncId: Long,
        verboseDiagnostics: Boolean
    ): PlayResult.Completed {
        val sortId = preferences.sortIndex
        val apps = AppListTable.Queries.loadPlaySyncList(sortId, database.apps())
        if (apps.isEmpty) {
            apps.close()
            AppLog.i("Sync finished: no apps", "UpdateCheck")
            return PlayResult.Completed(emptyList(), 0, 0)
        }

        val localAppChunks = try {
            apps.chunked(BULK_SIZE) { list ->
                list.associateBy { it.app.packageName }
            }
        } finally {
            apps.close()
        }
        val installedPackageStates = packageStates.load(
            localAppChunks.flatMap { it.keys }
        )
        var unavailable = 0
        val fetchedChunks = fetchAllChunks(
            chunks = localAppChunks,
            maxAttempts = MAX_CHUNK_ATTEMPTS,
            initialRetryDelayMillis = CHUNK_RETRY_DELAY_MILLIS
        ) { localApps ->
            val docIds = localApps.map { BulkDocId(it.key, it.value.app.versionNumber) }
            val dfeApi = koin.get<DfeApi>()
            AppLog.d("Sending chunk of ${docIds.size} apps")
            val responseDocuments = dfeApi.details(
                docIds,
                includeDetails = true,
                forUpdateCheck = true
            )
                .filterDocuments { true }
            val classification = classifyBulkDocuments(localApps.keys, responseDocuments)
            val documents = classification.documents
            unavailable += (docIds.size - documents.size)
            logUnusableDocuments(
                syncId = syncId,
                localApps = localApps,
                packageNames = classification.missingDocIds,
                decision = AppUpdateDecision.MISSING_RESPONSE_KEEP,
                verboseDiagnostics = verboseDiagnostics,
                installedPackageStates = installedPackageStates
            )
            logUnusableDocuments(
                syncId = syncId,
                localApps = localApps,
                packageNames = classification.withoutDetailsDocIds,
                decision = AppUpdateDecision.RESPONSE_WITHOUT_DETAILS_KEEP,
                verboseDiagnostics = verboseDiagnostics,
                installedPackageStates = installedPackageStates
            )
            val availabilitySummary = documents
                .groupingBy { it.availabilityRestriction?.toString() ?: "absent" }
                .eachCount()
                .toSortedMap()
                .entries
                .joinToString { "${it.key}=${it.value}" }
            AppLog.i(
                "Sent ${docIds.size}, received ${responseDocuments.size}, usable ${documents.size}, " +
                    "withoutDetails ${classification.withoutDetailsDocIds.size}, " +
                    "missing ${classification.missingDocIds.size}, availability {$availabilitySummary}",
                "UpdateCheck"
            )
            documents
        }
        // The update-check response (?au=1) only signals availability, so fetch full documents for
        // apps that moved to a new version.
        val releaseDetails = fetchReleaseDetails(selectReleaseDetailsApps(fetchedChunks))
        // Applied chunk by chunk so only one chunk worth of prepared updates is held at a time.
        // Each chunk commits its own transaction, so a failure part way through leaves earlier
        // chunks applied. That is safe: a row and its changelog still commit together, app rows
        // carry no cross-row invariant, and the next sync re-fetches and reconciles whatever the
        // failed run did not reach.
        // Cancellation is deferred from here: committed updates must reach the unread flag and
        // notification that syncSerialized records, also non-cancellable.
        val updatedApps = withContext(NonCancellable) {
            val updatedApps = mutableListOf<UpdatedApp>()
            for ((localApps, documents) in fetchedChunks) {
                val pendingUpdates = prepareAppUpdates(
                    documents,
                    localApps,
                    lastUpdatesViewed,
                    releaseDetails,
                    syncId,
                    verboseDiagnostics,
                    installedPackageStates
                )
                updatedApps.addAll(applyAppUpdates(pendingUpdates, database))
            }
            updatedApps
        }

        val checked = localAppChunks.sumOf { it.size }
        AppLog.i(
            "Play Store update check finished (syncId=$syncId, checked=$checked, " +
                "updates=${updatedApps.size}, unavailable=$unavailable)",
            "UpdateCheck"
        )
        return PlayResult.Completed(updates = updatedApps, checked = checked, unavailable = unavailable)
    }

    /**
     * Full documents for apps that moved to a new version, from the plain (non `?au=1`) endpoint,
     * chunked at [BULK_SIZE].
     *
     * Best-effort: a failing chunk is skipped and apps Play does not return are simply absent, so
     * they keep their sparse document and cached values.
     *
     * The bulk request carries only doc ids and `includeDetails`, so the response cannot be narrowed
     * to the changelog: `includeDetails = false` would drop `recentChangesHtml` itself.
     */
    private suspend fun fetchReleaseDetails(docIds: List<BulkDocId>): Map<String, Document> {
        if (docIds.isEmpty()) {
            return emptyMap()
        }
        val dfeApi = koin.get<DfeApi>()
        val details = mutableMapOf<String, Document>()
        for (chunk in docIds.chunked(BULK_SIZE)) {
            val documents = try {
                dfeApi.details(
                    chunk,
                    includeDetails = true,
                    forUpdateCheck = false
                ).filterDocuments(AppDetailsFilter.hasAppDetails)
            } catch (e: AccountInaccessibleException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(
                    "Cannot fetch release details for ${chunk.size} apps: ${e.syncFailureDescription()}",
                    "UpdateCheck"
                )
                continue
            }
            for (document in documents) {
                details[document.docId] = document
            }
        }
        AppLog.i(
            "Fetched release details for ${details.size} of ${docIds.size} apps",
            "UpdateCheck"
        )
        return details
    }

    private fun logUnusableDocuments(
        syncId: Long,
        localApps: Map<String, AppListItem>,
        packageNames: Set<String>,
        decision: AppUpdateDecision,
        verboseDiagnostics: Boolean,
        installedPackageStates: Map<String, PackageState>
    ) {
        if (!verboseDiagnostics) {
            return
        }
        for (packageName in packageNames) {
            val localItem = localApps.getValue(packageName)
            val packageState = installedPackageStates.stateFor(packageName)
            logSyncDiagnostic(
                diagnostic = AppSyncDiagnostic(
                    syncId = syncId,
                    packageName = packageName,
                    installedVersion = packageState.packageInfo.versionCode,
                    installedEnabled = packageState.isInstalled && packageState.isEnabled,
                    cachedVersion = localItem.app.versionNumber,
                    updateRemoteVersion = null,
                    fullRemoteVersion = null,
                    availability = "unknown",
                    statusBefore = localItem.app.status,
                    decision = decision,
                    signal = SyncDecisionSignal.NONE,
                    verbose = true
                ),
                dbApplied = null
            )
        }
    }

    private suspend fun performMaintenance(manualSync: Boolean, now: Long) {
        if (manualSync) {
            return
        }
        if (preferences.isDriveSyncEnabled) {
            AppLog.d("DriveSyncEnabled = true")
            performGDriveSync(preferences, now)
        } else {
            AppLog.d("DriveSyncEnabled = false, skipping...")
        }
        Cleanup(preferences, database).performIfNeeded(now)
    }

    private fun prepareAppUpdates(
        documents: List<Document>,
        localApps: Map<String, AppListItem>,
        lastUpdatesViewed: Boolean,
        releaseDetails: Map<String, Document>,
        syncId: Long,
        verboseDiagnostics: Boolean,
        installedPackageStates: Map<String, PackageState>
    ): List<PendingAppUpdate> {
        val pendingUpdates = mutableListOf<PendingAppUpdate>()
        for (marketApp in documents) {
            val docId = marketApp.docId
            localApps[docId]?.let { localItem ->
                // Play advancing between the two requests would file one version's details under
                // another.
                val fullDocument = releaseDetails[docId]
                val releaseApp = fullDocument
                    ?.takeIf { it.appDetails.versionCode == marketApp.appDetails.versionCode }
                    ?: marketApp
                val result = updateApp(
                    marketDoc = marketApp,
                    releaseDoc = releaseApp,
                    localItem = localItem,
                    lastUpdatesViewed = lastUpdatesViewed,
                    packageState = installedPackageStates.stateFor(localItem.app.packageName)
                )
                val diagnostic = AppSyncDiagnostic(
                    syncId = syncId,
                    packageName = localItem.app.packageName,
                    installedVersion = result.installedVersion,
                    installedEnabled = result.installedEnabled,
                    cachedVersion = localItem.app.versionNumber,
                    updateRemoteVersion = marketApp.appDetails.versionCode,
                    fullRemoteVersion = fullDocument?.appDetails?.versionCode,
                    availability = marketApp.availabilityRestriction?.toString() ?: "absent",
                    statusBefore = localItem.app.status,
                    decision = result.decision,
                    signal = detectSyncDecisionSignal(
                        decision = result.decision,
                        installedVersion = result.installedVersion,
                        remoteVersion = marketApp.appDetails.versionCode
                    ),
                    verbose = verboseDiagnostics
                )
                val isNewVersion = marketApp.appDetails.versionCode > localItem.app.versionNumber
                val recentChanges = releaseApp.appDetails.recentChangesHtml?.trim().orEmpty()
                val noNewDetails = if (isNewVersion) {
                    recentChanges.compareLettersAndDigits(localItem.changeDetails)
                } else {
                    localItem.noNewDetails
                }
                // Rows are keyed by (app_id, code) and inserted with CONFLICT_REPLACE, so a write
                // without a description would blank real notes, version name and upload date.
                val persistChangelog = result.persistChangelog && recentChanges.isNotBlank()
                if (result.values.size() > 0) {
                    pendingUpdates.add(
                        PendingAppUpdate(
                            rowId = localItem.app.rowId.toLong(),
                            expectedAppId = localItem.app.appId,
                            expectedPackageName = localItem.app.packageName,
                            values = result.values,
                            changelog = if (persistChangelog) {
                                AppChange(
                                    docId,
                                    releaseApp.appDetails.versionCode,
                                    releaseApp.appDetails.versionString,
                                    recentChanges,
                                    releaseApp.appDetails.uploadDate,
                                    noNewDetails
                                ).contentValues
                            } else {
                                null
                            },
                            updatedApp = result.updatedApp?.copy(
                                recentChanges = recentChanges,
                                noNewDetails = noNewDetails
                            ),
                            diagnostic = diagnostic
                        )
                    )
                } else {
                    logSyncDiagnostic(diagnostic, dbApplied = null)
                }
            }
        }
        return pendingUpdates
    }

    private suspend fun applyAppUpdates(
        pendingUpdates: List<PendingAppUpdate>,
        db: AppsDatabase
    ): List<UpdatedApp> {
        if (pendingUpdates.isEmpty()) {
            return emptyList()
        }

        val updates = pendingUpdates.map { update ->
            AppSyncUpdate(
                rowId = update.rowId,
                expectedAppId = update.expectedAppId,
                expectedPackageName = update.expectedPackageName,
                values = update.values,
                changelogValues = update.changelog
            )
        }
        val appliedRowIds = AppListTable.Queries.applySyncUpdates(
            updates,
            db
        )
        val skippedRowIds = updates
            .map { it.rowId }
            .filterNot { it in appliedRowIds }
        if (skippedRowIds.isNotEmpty()) {
            AppLog.w(
                "Skipped ${skippedRowIds.size} app rows changed during synchronization",
                "UpdateCheck"
            )
        }
        pendingUpdates.forEach {
            logSyncDiagnostic(it.diagnostic, dbApplied = it.rowId in appliedRowIds)
        }
        return pendingUpdates
            .filter { it.rowId in appliedRowIds }
            .mapNotNull { it.updatedApp }
    }

    /**
     * [marketDoc] (`?au=1`) stays the authority on availability and on which version to store;
     * [releaseDoc] carries that version's data - the full document when fetched, else [marketDoc].
     */
    private fun updateApp(
        marketDoc: Document,
        releaseDoc: Document,
        localItem: AppListItem,
        lastUpdatesViewed: Boolean,
        packageState: PackageState
    ): AppUpdateResult {
        val appDetails = marketDoc.appDetails
        val localApp = localItem.app

        val values = ContentValues()
        val installedInfo = packageState.packageInfo
        val installedEnabled = packageState.isInstalled && packageState.isEnabled
        val unavailableAction = reconcileUnavailableUpdate(marketDoc, localApp, installedInfo, values)
        if (unavailableAction != UnavailableUpdateAction.NONE) {
            return AppUpdateResult(
                values = values,
                updatedApp = null,
                persistChangelog = false,
                installedVersion = installedInfo.versionCode,
                installedEnabled = installedEnabled,
                decision = if (unavailableAction == UnavailableUpdateAction.ROLL_BACK) {
                    AppUpdateDecision.UNAVAILABLE_ROLLBACK
                } else {
                    AppUpdateDecision.UNAVAILABLE_SUPPRESSED
                }
            )
        }
        if (reconcileVersionRollback(appDetails.versionCode, localApp, values)) {
            AppLog.w(
                "Play Store version rolled back: ${localApp.versionNumber} -> ${appDetails.versionCode}",
                "UpdateCheck"
            )
            updateLocalApp(releaseDoc, localApp, values, uploadDateParserCache)
            return AppUpdateResult(
                values = values,
                updatedApp = null,
                persistChangelog = true,
                installedVersion = installedInfo.versionCode,
                installedEnabled = installedEnabled,
                decision = AppUpdateDecision.REMOTE_ROLLBACK
            )
        }

        val decision = selectAppUpdateDecision(
            remoteVersion = appDetails.versionCode,
            cachedVersion = localApp.versionNumber,
            installedVersion = installedInfo.versionCode,
            status = localApp.status,
            lastUpdatesViewed = lastUpdatesViewed
        )
        if (decision == AppUpdateDecision.MARK_UPDATED) {
            AppLog.i(
                "Play update candidate: installed ${installedInfo.versionCode}, cached ${localApp.versionNumber}, " +
                    "remote ${appDetails.versionCode}, restriction " +
                    (marketDoc.availabilityRestriction?.toString() ?: "absent"),
                "UpdateCheck"
            )
            val uploadTime = releaseDoc.extractUploadDate(uploadDateParserCache)
            val newApp = releaseDoc.toApp(
                rowId = localApp.rowId,
                status = App.STATUS_UPDATED,
                uploadTime = uploadTime,
                syncTime = System.currentTimeMillis(),
            ).preserveCachedMetadata(localApp)
            val recentChanges = releaseDoc.appDetails.recentChangesHtml ?: ""
            return AppUpdateResult(
                values = newApp.contentValues,
                updatedApp = UpdatedApp(newApp, recentChanges, installedInfo.versionCode, installedEnabled, true),
                persistChangelog = true,
                installedVersion = installedInfo.versionCode,
                installedEnabled = installedEnabled,
                decision = decision
            )
        }

        var updatedApp: UpdatedApp? = null
        when (decision) {
            AppUpdateDecision.RESTORE_DEVICE_UPDATE ->
                values.put(AppListTable.Columns.STATUS, App.STATUS_UPDATED)
            AppUpdateDecision.CLEAR_INSTALLED_UPDATE,
            AppUpdateDecision.CLEAR_VIEWED_UPDATE -> {
                values.put(AppListTable.Columns.STATUS, App.STATUS_NORMAL)
                values.put(AppListTable.Columns.SYNC_TIMESTAMP, 0L)
            }
            AppUpdateDecision.KEEP_UPDATED -> {
                val recentChanges = releaseDoc.appDetails.recentChangesHtml ?: ""
                updatedApp = UpdatedApp(localApp, recentChanges, installedInfo.versionCode, installedEnabled, false)
            }
            AppUpdateDecision.MISSING_RESPONSE_KEEP,
            AppUpdateDecision.RESPONSE_WITHOUT_DETAILS_KEEP,
            AppUpdateDecision.UNAVAILABLE_SUPPRESSED,
            AppUpdateDecision.UNAVAILABLE_ROLLBACK,
            AppUpdateDecision.REMOTE_ROLLBACK,
            AppUpdateDecision.MARK_UPDATED,
            AppUpdateDecision.REFRESH_INSTALLED_CURRENT,
            AppUpdateDecision.KEEP_DEVICE_UPDATE,
            AppUpdateDecision.CURRENT -> {
            }
        }
        updateLocalApp(releaseDoc, localApp, values, uploadDateParserCache)
        return AppUpdateResult(
            values = values,
            updatedApp = updatedApp,
            persistChangelog = true,
            installedVersion = installedInfo.versionCode,
            installedEnabled = installedEnabled,
            decision = decision
        )
    }

    private fun logSyncDiagnostic(diagnostic: AppSyncDiagnostic, dbApplied: Boolean?) {
        if (
            !diagnostic.verbose &&
            (diagnostic.decision == AppUpdateDecision.CURRENT || diagnostic.decision.isSteadyState) &&
            diagnostic.signal == SyncDecisionSignal.NONE &&
            dbApplied != false
        ) {
            return
        }
        val fullRemoteVersion = diagnostic.fullRemoteVersion?.toString() ?: "missing"
        val updateRemoteVersion = diagnostic.updateRemoteVersion?.toString() ?: "missing"
        val applied = dbApplied?.toString() ?: "not-required"
        val packageId = packageDiagnosticId(diagnostic.packageName)
        AppLog.i(
            "Sync app decision (syncId=${diagnostic.syncId}, packageId=$packageId, " +
                "installed=${diagnostic.installedVersion}, enabled=${diagnostic.installedEnabled}, " +
                "cached=${diagnostic.cachedVersion}, " +
                "updateRemote=$updateRemoteVersion, " +
                "fullRemote=$fullRemoteVersion, availability=${diagnostic.availability}, " +
                "statusBefore=${diagnostic.statusBefore}, decision=${diagnostic.decision.value}, " +
                "signal=${diagnostic.signal.value}, dbApplied=$applied)",
            "UpdateCheck"
        )
    }

    private suspend fun notifyIfNeeded(manualSync: Boolean, updatedApps: List<UpdatedApp>, schedule: Schedule, unreadFeeds: List<App>) {
        val sn = SyncNotification(context, notificationManager)
        if (manualSync) {
            if (updatedApps.isEmpty()) {
                AppLog.i("No new updates", "UpdateCheck")
            } else {
                AppLog.i("Updates found: ${updatedApps.size}", "UpdateCheck")
            }
            sn.cancel()
        } else if (updatedApps.isNotEmpty()) {
            val candidates = if (unreadFeeds.isEmpty()) updatedApps else updatedApps + unreadGitHubUpdates(unreadFeeds)
            val filter = SyncNotification.Filter(preferences)
            val filteredApps = if (filter.hasFilters) {
                filter.apply(candidates)
            } else {
                candidates
            }
            AppLog.i("Notifying about ${filteredApps.size} updates", "UpdateCheck")
            database.schedules().updateNotified(schedule.id, filteredApps.size)
            if (filteredApps.isNotEmpty()) {
                sn.show(filteredApps)
            }
        } else {
            AppLog.i("No new updates", "UpdateCheck")
        }
    }

    private suspend fun performGDriveSync(pref: Preferences, now: Long) {
        val generation = driveSyncProblems.syncGeneration("UpdateCheck") ?: return
        val driveSyncTime = pref.lastDriveSyncTime
        if (driveSyncTime == (-1).toLong() || now > DateUtils.DAY_IN_MILLIS + driveSyncTime) {
            AppLog.d("DriveSync perform sync")
            val signIn = GDriveSilentSignIn(context)

            try {
                AppLog.i("Perform Google Drive sync", "UpdateCheck")
                val completed = syncGDriveWithin(
                    DRIVE_SYNC_TIMEOUT_MILLIS,
                    signIn = { signIn.signInLocked { driveSyncProblems.notifySignInRequired(generation) } }
                ) { googleAccount ->
                    koin.get<GDriveSync> { parametersOf(googleAccount) }.doSync()
                }
                if (completed) {
                    driveSyncProblems.syncSucceeded(generation)
                } else {
                    AppLog.e("Perform Google Drive sync timed out after ${DRIVE_SYNC_TIMEOUT_MILLIS}ms", "UpdateCheck")
                }
            } catch (e: GDriveSync.SyncError) {
                if (e.error != null) {
                    AppLog.e("Perform Google Drive sync exception: Requires interactive sign in: '${e.message}'", "UpdateCheck")
                } else if (!driveSyncProblems.handle(e, "UpdateCheck", generation)) {
                    AppLog.e("Perform Google Drive sync exception: ${e.message}", "UpdateCheck", e)
                }
            }
        } else {
            AppLog.d("Google Drive sync is fresh")
        }
    }
}

/**
 * Copy the fetched release onto the watched row.
 *
 * The `?au=1` response omits optional metadata for unchanged documents, so a blank field means
 * "not reported", not "cleared", and only reported fields are written. Same-version and rollback
 * rows are built here rather than through
 * [com.anod.appwatcher.database.entities.preserveCachedMetadata].
 */
internal fun updateLocalApp(
    releaseDoc: Document,
    localApp: App,
    values: ContentValues,
    uploadDateParserCache: UploadDateParserCache
) {
    values.put(BaseColumns._ID, localApp.rowId)
    values.put(AppListTable.Columns.VERSION_NUMBER, releaseDoc.appDetails.versionCode)

    val uploadDate = releaseDoc.appDetails.uploadDate
    if (!uploadDate.isNullOrBlank()) {
        values.put(AppListTable.Columns.UPLOAD_TIMESTAMP, releaseDoc.extractUploadDate(uploadDateParserCache))
        values.put(AppListTable.Columns.UPLOAD_DATE, uploadDate)
    }

    val versionString = releaseDoc.appDetails.versionString
    if (!versionString.isNullOrBlank()) {
        values.put(AppListTable.Columns.VERSION_NAME, versionString)
    }

    val appType = releaseDoc.appDetails.appType
    if (!appType.isNullOrBlank() && appType != localApp.appType) {
        values.put(AppListTable.Columns.APP_TYPE, appType)
    }

    // Reported as a whole, so an entirely empty offer means no price was returned.
    val offer = releaseDoc.offer
    val hasOffer = !offer.formattedAmount.isNullOrBlank() ||
        !offer.currencyCode.isNullOrBlank() ||
        offer.micros > 0
    if (hasOffer) {
        if (offer.currencyCode != localApp.price.cur) {
            values.put(AppListTable.Columns.PRICE_CURRENCY, offer.currencyCode)
        }
        if (offer.formattedAmount != localApp.price.text) {
            values.put(AppListTable.Columns.PRICE_TEXT, offer.formattedAmount)
        }
        if (localApp.price.micros != offer.micros.toInt()) {
            values.put(AppListTable.Columns.PRICE_MICROS, offer.micros)
        }
    }

    if (!releaseDoc.iconUrl.isNullOrEmpty()) {
        values.put(AppListTable.Columns.ICON_URL, releaseDoc.iconUrl)
    }
}

/**
 * Apps whose update-check document reports a new version, as doc ids for a follow-up bulk request.
 *
 * Collected across all update-check chunks so the caller can re-split them into dense requests:
 * updates are usually scattered a few per chunk.
 */
internal fun selectReleaseDetailsApps(
    fetchedChunks: List<Pair<Map<String, AppListItem>, List<Document>>>
): List<BulkDocId> = fetchedChunks
    .asSequence()
    .flatMap { (localApps, documents) -> documents.asSequence().map { localApps[it.docId] to it } }
    .filter { (localItem, document) ->
        localItem != null && document.appDetails.versionCode > localItem.app.versionNumber
    }
    .map { (_, document) -> BulkDocId(document.docId, document.appDetails.versionCode) }
    .distinctBy { it.packageName }
    .toList()

internal data class BulkDocumentClassification(
    val documents: List<Document>,
    val withoutDetailsDocIds: Set<String>,
    val missingDocIds: Set<String>
)

internal fun classifyBulkDocuments(
    requestedDocIds: Set<String>,
    responseDocuments: List<Document>
): BulkDocumentClassification {
    val returnedDocIds = responseDocuments.mapTo(mutableSetOf()) { it.docId }
    val documents = responseDocuments.filter {
        it.docId in requestedDocIds && AppDetailsFilter.hasAppDetails(it)
    }
    val usableDocIds = documents.mapTo(mutableSetOf()) { it.docId }
    return BulkDocumentClassification(
        documents = documents,
        withoutDetailsDocIds = (returnedDocIds intersect requestedDocIds) - usableDocIds,
        missingDocIds = requestedDocIds - returnedDocIds
    )
}

internal fun reconcileVersionRollback(marketVersionCode: Int, localApp: App, values: ContentValues): Boolean {
    if (marketVersionCode >= localApp.versionNumber) {
        return false
    }
    values.put(AppListTable.Columns.STATUS, App.STATUS_NORMAL)
    values.put(AppListTable.Columns.SYNC_TIMESTAMP, 0L)
    return true
}

internal enum class UnavailableUpdateAction {
    NONE,
    SUPPRESS,
    ROLL_BACK
}

internal enum class AppUpdateDecision(val value: String) {
    MISSING_RESPONSE_KEEP("missing-response-keep"),
    RESPONSE_WITHOUT_DETAILS_KEEP("response-without-details-keep"),
    UNAVAILABLE_SUPPRESSED("unavailable-suppressed"),
    UNAVAILABLE_ROLLBACK("unavailable-rollback"),
    REMOTE_ROLLBACK("remote-rollback"),
    MARK_UPDATED("mark-updated"),
    REFRESH_INSTALLED_CURRENT("refresh-installed-current"),
    RESTORE_DEVICE_UPDATE("restore-device-update"),
    KEEP_DEVICE_UPDATE("keep-device-update"),
    CLEAR_INSTALLED_UPDATE("clear-installed-update"),
    CLEAR_VIEWED_UPDATE("clear-viewed-update"),
    KEEP_UPDATED("keep-updated"),
    CURRENT("current");

    val isSteadyState: Boolean
        get() = this == MISSING_RESPONSE_KEEP ||
            this == RESPONSE_WITHOUT_DETAILS_KEEP ||
            this == UNAVAILABLE_SUPPRESSED ||
            this == UNAVAILABLE_ROLLBACK ||
            this == KEEP_DEVICE_UPDATE ||
            this == KEEP_UPDATED
}

internal enum class SyncDecisionSignal(val value: String) {
    NONE("none"),
    INVALID_MARKED_NOT_NEWER_THAN_INSTALLED("invalid-marked-not-newer-than-installed"),
    DEVICE_UPDATE_RESTORED("device-update-restored"),
    INSTALLED_UPDATE_CLEARED("installed-update-cleared")
}

internal fun detectSyncDecisionSignal(
    decision: AppUpdateDecision,
    installedVersion: Int,
    remoteVersion: Int
): SyncDecisionSignal = when {
    decision == AppUpdateDecision.MARK_UPDATED && remoteVersion <= installedVersion ->
        SyncDecisionSignal.INVALID_MARKED_NOT_NEWER_THAN_INSTALLED
    decision == AppUpdateDecision.RESTORE_DEVICE_UPDATE ->
        SyncDecisionSignal.DEVICE_UPDATE_RESTORED
    decision == AppUpdateDecision.CLEAR_INSTALLED_UPDATE ->
        SyncDecisionSignal.INSTALLED_UPDATE_CLEARED
    else -> SyncDecisionSignal.NONE
}

internal fun selectAppUpdateDecision(
    remoteVersion: Int,
    cachedVersion: Int,
    installedVersion: Int,
    status: Int,
    lastUpdatesViewed: Boolean
): AppUpdateDecision {
    require(remoteVersion >= cachedVersion)
    val isInstalled = installedVersion > 0
    return when {
        isInstalled && remoteVersion <= installedVersion && status == App.STATUS_UPDATED ->
            AppUpdateDecision.CLEAR_INSTALLED_UPDATE
        isInstalled && remoteVersion <= installedVersion && remoteVersion > cachedVersion ->
            AppUpdateDecision.REFRESH_INSTALLED_CURRENT
        isInstalled && remoteVersion <= installedVersion ->
            AppUpdateDecision.CURRENT
        remoteVersion > cachedVersion ->
            AppUpdateDecision.MARK_UPDATED
        isInstalled && status == App.STATUS_UPDATED ->
            AppUpdateDecision.KEEP_DEVICE_UPDATE
        isInstalled ->
            AppUpdateDecision.RESTORE_DEVICE_UPDATE
        status == App.STATUS_UPDATED && lastUpdatesViewed ->
            AppUpdateDecision.CLEAR_VIEWED_UPDATE
        status == App.STATUS_UPDATED ->
            AppUpdateDecision.KEEP_UPDATED
        else ->
            AppUpdateDecision.CURRENT
    }
}

private fun packageDiagnosticId(packageName: String): String =
    Hash.sha256(packageName).encoded.take(12)

internal fun reconcileUnavailableUpdate(
    marketDoc: Document,
    localApp: App,
    installedInfo: InstalledApps.Info,
    values: ContentValues
): UnavailableUpdateAction {
    if (
        !marketDoc.isUnavailableForUpdate ||
        !installedInfo.isInstalled ||
        !installedInfo.isUpdatable(marketDoc.appDetails.versionCode)
    ) {
        return UnavailableUpdateAction.NONE
    }
    if (
        localApp.versionNumber == marketDoc.appDetails.versionCode &&
        localApp.versionNumber > installedInfo.versionCode
    ) {
        values.put(AppListTable.Columns.STATUS, App.STATUS_NORMAL)
        values.put(AppListTable.Columns.VERSION_NUMBER, installedInfo.versionCode)
        values.put(AppListTable.Columns.VERSION_NAME, installedInfo.versionName)
        values.put(AppListTable.Columns.UPLOAD_TIMESTAMP, 0L)
        values.put(AppListTable.Columns.UPLOAD_DATE, "")
        values.put(AppListTable.Columns.SYNC_TIMESTAMP, 0L)
        return UnavailableUpdateAction.ROLL_BACK
    }
    if (
        localApp.versionNumber <= installedInfo.versionCode &&
        (localApp.status != App.STATUS_NORMAL || localApp.syncTime != 0L)
    ) {
        values.put(AppListTable.Columns.STATUS, App.STATUS_NORMAL)
        values.put(AppListTable.Columns.SYNC_TIMESTAMP, 0L)
    }
    return UnavailableUpdateAction.SUPPRESS
}

/**
 * Signs in to Google Drive and syncs within [timeoutMillis], returning false on timeout. Cancellation
 * interrupts the blocking silent sign-in and Drive transfers, so a stalled step can't hold the caller.
 */
internal suspend fun syncGDriveWithin(
    timeoutMillis: Long,
    signIn: () -> Account,
    sync: suspend (Account) -> Unit
): Boolean = withTimeoutOrNull(timeoutMillis) {
    sync(runInterruptible(Dispatchers.IO, signIn))
} != null

internal suspend fun <T, R> fetchAllChunks(
    chunks: List<T>,
    maxAttempts: Int,
    initialRetryDelayMillis: Long,
    fetch: suspend (T) -> R
): List<Pair<T, R>> {
    require(maxAttempts > 0)
    require(initialRetryDelayMillis >= 0)
    val fetched = ArrayList<Pair<T, R>>(chunks.size)
    for (chunk in chunks) {
        var attempt = 1
        while (true) {
            try {
                fetched.add(Pair(chunk, fetch(chunk)))
                break
            } catch (error: Exception) {
                if (attempt >= maxAttempts || !isTransientChunkFailure(error)) {
                    throw error
                }
                AppLog.w(
                    "Retrying Play Store chunk after attempt $attempt: ${error.syncFailureDescription()}",
                    "UpdateCheck"
                )
                delay(initialRetryDelayMillis * attempt)
                attempt++
            }
        }
    }
    return fetched
}

private fun isTransientChunkFailure(error: Exception): Boolean =
    error is IOException ||
        (error is DfeServerError &&
            (error.statusCode == 429 || error.statusCode?.let { it in 500..599 } == true))

private fun Throwable.syncFailureDescription(): String {
    val details = when (this) {
        is DfeServerError -> " [statusCode=${statusCode ?: "none"}]"
        is GitHubHttpException -> " [statusCode=$statusCode]"
        else -> ""
    }
    return "${javaClass.name}$details"
}

internal enum class SyncFailureStage(val value: String) {
    SESSION_INITIALIZATION("session-initialization"),
    PLAY_STORE_UPDATE_CHECK("play-store-update-check"),
    GITHUB_FEED("github-feed")
}

/** Reported when a sync stops without recording a result; carries no cause so crash filters keep it. */
internal class SyncInterruptedException(message: String) : Exception(message)

internal class SyncFailureException(
    schedule: Schedule,
    stage: SyncFailureStage,
    error: Throwable
) : Exception(createMessage(schedule, stage, error)) {
    init {
        stackTrace = error.stackTrace
    }

    companion object {
        private const val MAX_CAUSE_DEPTH = 8

        private fun createMessage(
            schedule: Schedule,
            stage: SyncFailureStage,
            error: Throwable
        ): String {
            val syncType = if (schedule.reason == Schedule.REASON_MANUAL) "manual" else "scheduled"
            return "$syncType sync #${schedule.id} failed during ${stage.value}; " +
                "started=${Instant.ofEpochMilli(schedule.start)}; " +
                "durationMs=${schedule.finish - schedule.start}; " +
                signature(error)
        }

        fun signature(error: Throwable): String {
            val failureKind = if (isExpectedTransientFailure(error)) "expected-transient" else "unexpected"
            return "failureKind=$failureKind; causeChain=${error.describeChain()}"
        }

        private fun isExpectedTransientFailure(error: Throwable): Boolean {
            val causes = error.causeChain()
            val statusCode = causes.firstNotNullOfOrNull {
                when (it) {
                    is DfeServerError -> it.statusCode
                    is GitHubHttpException -> it.statusCode
                    else -> null
                }
            }
            if (statusCode != null) return statusCode == 429 || statusCode in 500..599
            if (causes.any {
                    it is DfeParseError ||
                        it is CertificateException ||
                        it is CertPathValidatorException ||
                        it is SSLProtocolException ||
                        it is SSLPeerUnverifiedException
                }) {
                return false
            }
            return causes.any {
                it is UnknownHostException ||
                    it is SocketException ||
                    it is InterruptedIOException ||
                    it is EOFException ||
                    it is AuthTokenTimeoutException ||
                    it.javaClass.name == "android.system.GaiException" ||
                    (it is IOException && it.message?.contains("NetworkError") == true)
            }
        }

        private fun Throwable.describeChain(): String =
            causeChain().joinToString(" <- ", transform = Throwable::syncFailureDescription)

        private fun Throwable.causeChain(): List<Throwable> {
            val causes = mutableListOf<Throwable>()
            val seen = mutableSetOf<Throwable>()
            var current: Throwable? = this
            while (current != null && causes.size < MAX_CAUSE_DEPTH && seen.add(current)) {
                causes.add(current)
                current = current.cause
            }
            return causes
        }
    }
}