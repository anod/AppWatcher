package com.anod.appwatcher.preferences

import android.content.Context
import android.text.format.DateUtils
import android.text.format.Formatter
import com.anod.appwatcher.BuildConfig
import com.anod.appwatcher.R
import com.anod.appwatcher.diagnostics.DiagnosticStorageState
import info.anodsplace.compose.PreferenceItem
import info.anodsplace.playservices.GooglePlayServices
import java.time.Instant
import java.util.Locale

private val appVersion: String
    get() = "%s (%d)".format(Locale.US, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)

/** When the list was last backed up to Google Drive, or "never". */
internal fun driveBackupTime(context: Context, time: Long): String = if (time == -1L) {
    context.getString(R.string.never)
} else {
    DateUtils.getRelativeDateTimeString(context, time, 0, DateUtils.WEEK_IN_MILLIS, DateUtils.FORMAT_ABBREV_ALL).toString()
}

private fun renderDriveSyncTime(prefs: Preferences, context: Context): String {
    if (prefs.isDriveAccountSignInRequired) {
        return context.getString(if (prefs.isDriveAccountUpdateRequired) R.string.google_drive_update_summary else R.string.google_drive_account_required)
    }
    return context.getString(R.string.pref_descr_drive_sync_now, driveBackupTime(context, prefs.lastDriveSyncTime))
}

private fun diagnosticsSummary(enabled: Boolean, storage: DiagnosticStorageState, context: Context): String {
    if (!enabled && storage.bytes == 0L && !storage.error) return ""
    val oldest = storage.oldest?.let { Instant.ofEpochMilli(it).toString() } ?: context.getString(R.string.never)
    val stats = context.getString(
        R.string.diagnostics_retained_summary,
        oldest, Formatter.formatFileSize(context, storage.bytes), storage.dropped, storage.writeFailures
    )
    return if (storage.error) "$stats\n${context.getString(R.string.diagnostics_error)}" else stats
}

fun preferenceItems(
    prefs: Preferences,
    inProgress: Boolean,
    playServices: GooglePlayServices,
    context: Context,
    diagnosticStorage: DiagnosticStorageState
): List<PreferenceItem> {
    val hasPlayServices = playServices.isSupported
    val useAutoSync = prefs.useAutoSync

    return mutableListOf(
        PreferenceItem.Category(titleRes = R.string.category_updates),
        PreferenceItem.Pick(
            entriesRes = R.array.updates_frequency,
            entryValuesRes = R.array.updates_frequency_values,
            value = if (prefs.areNotificationsEnabled) prefs.updatesFrequency.toString() else "0",
            titleRes = R.string.pref_title_updates_frequency,
            key = "update_frequency",
            enabled = prefs.areNotificationsEnabled
        ),
        PreferenceItem.Switch(
            checked = prefs.isWifiOnly,
            enabled = useAutoSync,
            titleRes = R.string.menu_wifi_only,
            key = "wifi_only"
        ),
        PreferenceItem.Switch(
            checked = prefs.isRequiresCharging,
            enabled = useAutoSync,
            titleRes = R.string.menu_requires_charging,
            key = "requires-charging"
        ),
        PreferenceItem.Text(
            titleRes = R.string.refresh_history,
            key = "refresh-history"
        ),
        PreferenceItem.Category(titleRes = R.string.settings_notifications),
        PreferenceItem.Switch(
            checked = prefs.isNotifyInstalledUpToDate,
            titleRes = R.string.uptodate_title,
            summaryRes = R.string.uptodate_summary,
            key = Preferences.NOTIFY_INSTALLED_UPTODATE
        ),
        PreferenceItem.Switch(
            checked = prefs.isNotifyInstalled,
            titleRes = R.string.pref_notify_installed,
            summaryRes = R.string.pref_notify_installed_summary,
            key = "notify-installed"
        ),
        PreferenceItem.Switch(
            checked = prefs.isNotifyNoChanges,
            titleRes = R.string.pref_notify_no_changes,
            summaryRes = R.string.pref_notify_no_changes_summary,
            key = "notify-no-changes"
        ),

        PreferenceItem.Category(titleRes = R.string.pref_header_drive_sync),
        PreferenceItem.Switch(
            checked = if (hasPlayServices) prefs.isDriveSyncEnabled else false,
            enabled = hasPlayServices,
            titleRes = R.string.pref_title_drive_sync_enabled,
            summaryRes = if (hasPlayServices) R.string.pref_descr_drive_sync_enabled else 0,
            summary = if (hasPlayServices) "" else playServices.availabilityMessage,
            key = "drive_sync"
        ),
        PreferenceItem.Text(
            enabled = if (hasPlayServices && !inProgress) prefs.isDriveSyncEnabled else false,
            titleRes = if (prefs.isDriveAccountSignInRequired) R.string.google_drive_choose_account else R.string.pref_title_drive_sync_now,
            summary = if (hasPlayServices) renderDriveSyncTime(prefs, context) else "",
            key = "drive-sync-now"
        ),

        PreferenceItem.Category(titleRes = R.string.pref_header_backup),
        PreferenceItem.Text(
            titleRes = R.string.pref_title_export,
            summaryRes = R.string.pref_descr_export,
            key = "export"
        ),
        PreferenceItem.Text(
            titleRes = R.string.pref_title_import,
            summaryRes = R.string.pref_descr_import,
            key = "import"
        ),

        PreferenceItem.Category(titleRes = R.string.pref_header_interface),
        PreferenceItem.Pick(
            entriesRes = R.array.themes,
            entryValuesRes = 0,
            value = prefs.themeIndex.toString(),
            titleRes = R.string.pref_title_theme,
            key = "theme"
        ),
        PreferenceItem.Switch(
            checked = prefs.showRecent,
            titleRes = R.string.pref_show_recent_title,
            summaryRes = R.string.pref_show_recent_descr,
            key = "show-recent"
        ),
        PreferenceItem.Switch(
            checked = prefs.showOnDevice,
            titleRes = R.string.pref_show_ondevice_title,
            summaryRes = R.string.pref_show_ondevice_descr,
            key = "show-on-device"
        ),
        PreferenceItem.Switch(
            checked = prefs.showRecentlyDiscovered,
            titleRes = R.string.pref_show_recently_discovered_title,
            summaryRes = R.string.pref_show_recently_discovered_descr,
            key = "show-recently-updated"
        ),
        PreferenceItem.Pick(
            entriesRes = R.array.filter_titles,
            entryValuesRes = 0,
            value = prefs.defaultMainFilterId.toString(),
            titleRes = R.string.pref_default_filter,
            summaryRes = R.string.pref_default_filter_summary,
            key = "default-filter"
        ),
        PreferenceItem.Switch(
            checked = prefs.enablePullToRefresh,
            titleRes = R.string.pref_pull_to_refresh,
            key = "pull-to-refresh"
        ),
        PreferenceItem.Placeholder(
            titleRes = R.string.adaptive_icon_style,
            summaryRes = R.string.adaptive_icon_style_summary,
            key = "icon-style"
        ),

        PreferenceItem.Category(titleRes = R.string.pref_privacy),
        PreferenceItem.Switch(
            checked = prefs.collectCrashReports,
            titleRes = R.string.crash_reports_title,
            summaryRes = R.string.crash_reports_descr,
            key = "crash-reports"
        ),

        PreferenceItem.Category(titleRes = R.string.pref_header_about),
        PreferenceItem.Text(
            titleRes = R.string.pref_title_about,
            summary = appVersion,
            key = "about"
        ),
        PreferenceItem.Text(
            titleRes = R.string.pref_title_opensource,
            summaryRes = R.string.pref_descr_opensource,
            key = "licenses"
        ),
        PreferenceItem.Text(
            titleRes = R.string.user_log,
            key = "user-log"
        )
    ).apply {
        if (prefs.isDiagnosticsAllowed) {
            add(PreferenceItem.Category(titleRes = R.string.diagnostics_title))
            add(PreferenceItem.Switch(
                checked = prefs.isDiagnosticsEnabled,
                titleRes = R.string.diagnostics_record,
                summary = diagnosticsSummary(prefs.isDiagnosticsEnabled, diagnosticStorage, context),
                key = "diagnostics-enabled"
            ))
        }
        if (BuildConfig.DEBUG) {
            add(PreferenceItem.Text(
                title = "Test notification",
                key = "test-notification"
            ))
            add(PreferenceItem.Text(
                title = "Db cleanup",
                key = "db-cleanup"
            ))
        }
    }
}