package com.anod.appwatcher.preferences

import android.accounts.Account
import android.annotation.SuppressLint
import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.edit
import com.anod.appwatcher.accounts.AuthAccount
import com.anod.appwatcher.accounts.GfsIdResult
import com.anod.appwatcher.diagnostics.DiagnosticAccounts
import com.anod.appwatcher.diagnostics.DiagnosticAllowlist
import com.anod.appwatcher.model.Filters
import com.google.android.gms.auth.GoogleAuthUtil
import info.anodsplace.applog.AppLog
import info.anodsplace.graphics.AdaptiveIcon
import info.anodsplace.notification.NotificationManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SelectedTheme(val id: Int = Preferences.THEME_DEFAULT, val mode: Int = Preferences.THEME_MODE_SYSTEM) {
    val isBlack: Boolean = id == Preferences.THEME_BLACK
    val isDark: Boolean = mode == Preferences.THEME_MODE_DARK
    val isSystem: Boolean = mode == Preferences.THEME_MODE_SYSTEM
}

class Preferences(
    context: Context,
    private val notificationManager: NotificationManager,
    private val appScope: CoroutineScope,
    private val diagnosticAllowlist: DiagnosticAllowlist
) : SharedPreferences.OnSharedPreferenceChangeListener {
    private val _changes = MutableSharedFlow<String>()
    private val preferences = context.getSharedPreferences(PREFS_NAME, 0)
    private val devicePreferences = context.getSharedPreferences(DEVICE_PREFS_NAME, 0)
    private val _selectedThemeFlow = MutableStateFlow(readSelectedTheme())

    val selectedThemeFlow: StateFlow<SelectedTheme> = _selectedThemeFlow.asStateFlow()

    val isDiagnosticsAllowed: Boolean
        get() = diagnosticAccountHash?.let { it in diagnosticAllowlist } == true

    var isDiagnosticsEnabled: Boolean
        get() = isDiagnosticsAllowed && devicePreferences.getString("diagnostic-consent", null) ==
            diagnosticAccountHash
        set(value) {
            val hash = if (value && isDiagnosticsAllowed) diagnosticAccountHash else null
            devicePreferences.edit().putString("diagnostic-consent", hash).apply()
        }

    @Volatile
    private var diagnosticAccountHash: String? = null

    @Volatile
    private var accountSnapshot: AuthAccount? = null
        set(value) {
            val accountHash = value?.name?.let(DiagnosticAccounts::hash)
            val consent = devicePreferences.getString("diagnostic-consent", null)
            if (consent != null && consent != accountHash) {
                devicePreferences.edit().remove("diagnostic-consent").apply()
            }
            diagnosticAccountHash = accountHash
            field = value
            appScope.launch { _changes.emit("diagnostic-account") }
        }

    val changes: Flow<String> = _changes

    init {
        migrateDeviceRegistrationPreferences(
            legacyPreferences = preferences,
            devicePreferences = devicePreferences,
            isSameDeviceUpgrade = isSameDeviceUpgrade(context),
            wasRestored = devicePreferences.getBoolean(RESTORED_FROM_BACKUP, false)
        )
        accountSnapshot = readAccount()
        preferences.registerOnSharedPreferenceChangeListener(this)
        devicePreferences.registerOnSharedPreferenceChangeListener(this)
    }

    var account: AuthAccount?
        get() = accountSnapshot
        set(value) {
            editAccount(
                account = value,
                deviceRegistrationPending = null,
                deviceRegistrationAuthorized = null,
                deviceConfigRevision = null
            ).apply()
            accountSnapshot = value
        }

    val deviceIdentity: GfsIdResult
        get() = accountSnapshot?.let { GfsIdResult(it.gfsId, it.gfsIdToken) } ?: GfsIdResult("", "")

    val isDeviceRegistrationPending: Boolean
        get() = devicePreferences.getBoolean(DEVICE_REGISTRATION_PENDING, false)

    val isDeviceRegistrationAuthorized: Boolean
        get() = devicePreferences.getBoolean(DEVICE_REGISTRATION_AUTHORIZED, false)

    /** The Drive backup problem the user was last notified about, until it is cleared. */
    var driveSyncProblem: String?
        get() = devicePreferences.getString(DRIVE_SYNC_PROBLEM, null)
        set(value) = devicePreferences.edit().apply {
            if (value == null) remove(DRIVE_SYNC_PROBLEM) else putString(DRIVE_SYNC_PROBLEM, value)
        }.apply()

    internal var driveAccount: Account?
        get() = devicePreferences.getString(DRIVE_ACCOUNT_NAME, null)?.let { Account(it, GoogleAuthUtil.GOOGLE_ACCOUNT_TYPE) }
        set(value) = devicePreferences.edit { putString(DRIVE_ACCOUNT_NAME, value?.name) }

    // A pending account chooser or consent result can outlive the app process.
    internal var driveAccountGeneration: Int
        get() = devicePreferences.getInt(DRIVE_ACCOUNT_GENERATION, 0)
        set(value) = devicePreferences.edit { putInt(DRIVE_ACCOUNT_GENERATION, value) }

    // Legacy installs saved the Drive switch, but only Google Sign-In knew which account was chosen.
    var isDriveAccountSignInRequired: Boolean
        get() = devicePreferences.getBoolean(DRIVE_ACCOUNT_SIGN_IN_REQUIRED, false) ||
            (isDriveSyncEnabled && !devicePreferences.contains(DRIVE_ACCOUNT_NAME))
        set(value) = devicePreferences.edit {
            putBoolean(DRIVE_ACCOUNT_SIGN_IN_REQUIRED, value)
            if (!value) remove(DRIVE_ACCOUNT_PROMPT_DISMISSED)
        }

    /** Backup was switched on before the Drive sign-in update, so the backup account has to be confirmed again. */
    internal val isDriveAccountUpdateRequired: Boolean
        get() = isDriveAccountSignInRequired && !devicePreferences.contains(DRIVE_ACCOUNT_NAME)

    internal var isDriveAccountPromptDismissed: Boolean
        get() = devicePreferences.getBoolean(DRIVE_ACCOUNT_PROMPT_DISMISSED, false)
        set(value) = devicePreferences.edit { putBoolean(DRIVE_ACCOUNT_PROMPT_DISMISSED, value) }

    val deviceConfigRevision: Int
        get() = devicePreferences.getInt(DEVICE_CONFIG_REVISION, 0)

    /** The saved account lost access to the app; scheduled sync stays paused until a token refresh for it succeeds. */
    val isAccountSignInRequired: Boolean
        get() = accountSnapshot?.name?.let { it == inaccessibleAccountName } == true

    private val inaccessibleAccountName: String?
        get() = devicePreferences.getString(INACCESSIBLE_ACCOUNT_NAME, null)

    // Serializes pause writes so each one checks the saved account it applies to.
    private val inaccessibleAccountLock = Any()

    /** Advances in memory each time a loss of access is recorded, so a screen can prompt once per loss. */
    @Volatile
    var accountSignInLoss = 0
        private set

    /**
     * Records that [account] lost access, or clears that once it regains access. Results for an account
     * that is no longer saved are ignored, so a late result cannot pause or resume the saved account.
     */
    suspend fun saveAccountSignInRequired(account: Account, required: Boolean): Boolean {
        if (required == (inaccessibleAccountName == account.name)) {
            return true
        }
        return withContext(Dispatchers.IO) {
            synchronized(inaccessibleAccountLock) {
                val savedAccount = accountSnapshot
                if (savedAccount?.name != account.name || savedAccount.type != account.type) {
                    return@withContext true
                }
                if (required) {
                    // Advanced before the commit, so a visible pause never carries an older loss.
                    accountSignInLoss++
                }
                devicePreferences.edit().apply {
                    if (required) {
                        putString(INACCESSIBLE_ACCOUNT_NAME, account.name)
                    } else {
                        remove(INACCESSIBLE_ACCOUNT_NAME)
                    }
                }.commit()
            }
        }
    }

    val isDeviceRegistrationRequired: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            accountSnapshot?.gfsId.isNullOrEmpty()

    suspend fun saveAccount(
        account: AuthAccount?,
        deviceRegistrationPending: Boolean?,
        deviceRegistrationAuthorized: Boolean?,
        deviceConfigRevision: Int?
    ): Boolean = withContext(Dispatchers.IO) {
        val committed = editAccount(
            account,
            deviceRegistrationPending,
            deviceRegistrationAuthorized,
            deviceConfigRevision
        ).commit()
        if (committed) {
            accountSnapshot = account
        }
        committed
    }

    suspend fun saveDeviceRegistrationPending(pending: Boolean): Boolean = withContext(Dispatchers.IO) {
        devicePreferences.edit().putBoolean(DEVICE_REGISTRATION_PENDING, pending).commit()
    }

    suspend fun saveDeviceRegistrationAuthorization(authorized: Boolean): Boolean = withContext(Dispatchers.IO) {
        devicePreferences.edit().putBoolean(DEVICE_REGISTRATION_AUTHORIZED, authorized).commit()
    }

    private fun editAccount(
        account: AuthAccount?,
        deviceRegistrationPending: Boolean?,
        deviceRegistrationAuthorized: Boolean?,
        deviceConfigRevision: Int?
    ): SharedPreferences.Editor = devicePreferences.edit().apply {
        if (account?.name != accountSnapshot?.name || account?.type != accountSnapshot?.type) {
            // Lost access belongs to the previous account.
            remove(INACCESSIBLE_ACCOUNT_NAME)
        }
        if (account == null) {
            remove(ACCOUNT_NAME)
            remove(ACCOUNT_TYPE)
            remove(GFS_ID)
            remove(GFS_TOKEN)
            remove(DEVICE_CONFIG)
            remove(DEVICE_REGISTRATION_PENDING)
            remove(DEVICE_REGISTRATION_AUTHORIZED)
            remove(DEVICE_CONFIG_REVISION)
        } else {
            putString(ACCOUNT_NAME, account.name)
            putString(ACCOUNT_TYPE, account.type)
            putString(GFS_ID, account.gfsId)
            putString(GFS_TOKEN, account.gfsIdToken)
            putString(DEVICE_CONFIG, account.deviceConfig)
        }
        if (deviceRegistrationPending != null) {
            putBoolean(DEVICE_REGISTRATION_PENDING, deviceRegistrationPending)
        }
        if (deviceRegistrationAuthorized != null) {
            putBoolean(DEVICE_REGISTRATION_AUTHORIZED, deviceRegistrationAuthorized)
        }
        if (deviceConfigRevision != null) {
            putInt(DEVICE_CONFIG_REVISION, deviceConfigRevision)
        }
    }

    private fun readAccount(): AuthAccount? {
        val name = devicePreferences.getString(ACCOUNT_NAME, null) ?: return null
        val type = devicePreferences.getString(ACCOUNT_TYPE, null) ?: return null
        return AuthAccount(
            name = name,
            type = type,
            gfsId = normalizeDeviceId(devicePreferences.getString(GFS_ID, "") ?: ""),
            gfsIdToken = devicePreferences.getString(GFS_TOKEN, "") ?: "",
            deviceConfig = devicePreferences.getString(DEVICE_CONFIG, "") ?: ""
        )
    }

    var notificationDisabledToastCount: Int
        get() = preferences.getInt("noti_disabled_toasts", -0)
        set(value) = preferences.edit().putInt("noti_disabled_toasts", value).apply()

    var lastUpdateTime: Long
        get() = preferences.getLong(LAST_UPDATE_TIME, -1)
        set(value) = preferences.edit().putLong(LAST_UPDATE_TIME, value).apply()

    var isWifiOnly: Boolean
        get() = preferences.getBoolean(WIFI_ONLY, false)
        set(value) = preferences.edit().putBoolean(WIFI_ONLY, value).apply()

    var isLastUpdatesViewed: Boolean
        get() = preferences.getBoolean(VIEWED, true)
        set(value) = preferences.edit().putBoolean(VIEWED, value).apply()

    var isDriveSyncEnabled: Boolean
        get() = preferences.getBoolean(DRIVE_SYNC, false)
        set(value) = preferences.edit().putBoolean(DRIVE_SYNC, value).apply()

    var lastDriveSyncTime: Long
        get() = preferences.getLong(DRIVE_SYNC_TIME, -1)
        set(value) = preferences.edit().putLong(DRIVE_SYNC_TIME, value).apply()

    var lastCleanupTime: Long
        get() = preferences.getLong("cleanup-time", -1)
        set(value) = preferences.edit().putLong("cleanup-time", value).apply()

    val areNotificationsEnabled: Boolean
        get() = notificationManager.areNotificationsEnabled

    val useAutoSync: Boolean
        get() = this.updatesFrequency > 0 && notificationManager.areNotificationsEnabled

    var updatesFrequency: Int
        get() {
            val freq = preferences.getInt(UPDATE_FREQUENCY, -1)
            if (freq == -1) {
                // 2 hrs fallback
                return if (preferences.getBoolean(AUTOSYNC, true)) 7200 else 0
            }
            return freq
        }
        set(value) {
            preferences.edit().putInt(UPDATE_FREQUENCY, value).apply()
        }

    var isRequiresCharging: Boolean
        get() = preferences.getBoolean(REQUIRES_CHARGING, false)
        set(requiresCharging) = preferences.edit().putBoolean(REQUIRES_CHARGING, requiresCharging).apply()

    var sortIndex: Int
        get() = preferences.getInt(SORT_INDEX, 0)
        set(index) = preferences.edit().putInt(SORT_INDEX, index).apply()

    var versionCode: Int
        get() = preferences.getInt(VERSION_CODE, 0)
        set(value) = preferences.edit().putInt(VERSION_CODE, value).apply()

    var isNotifyInstalledUpToDate: Boolean
        get() = preferences.getBoolean(NOTIFY_INSTALLED_UPTODATE, true)
        set(notify) = preferences.edit().putBoolean(NOTIFY_INSTALLED_UPTODATE, notify).apply()

    var isNotifyInstalled: Boolean
        get() = preferences.getBoolean("notify-installed", true)
        set(notify) = preferences.edit().putBoolean("notify-installed", notify).apply()

    var isNotifyNoChanges: Boolean
        get() = preferences.getBoolean("notify-no-changes", true)
        set(notify) = preferences.edit().putBoolean("notify-no-changes", notify).apply()

    var showRecent: Boolean
        get() = preferences.getBoolean(SHOW_RECENT, true)
        set(value) = preferences.edit().putBoolean(SHOW_RECENT, value).apply()

    var showOnDevice: Boolean
        get() = preferences.getBoolean(SHOW_ON_DEVICE, false)
        set(value) = preferences.edit().putBoolean(SHOW_ON_DEVICE, value).apply()

    var showRecentlyDiscovered: Boolean
        get() = preferences.getBoolean(SHOW_RECENTLY_DISCOVERED, true)
        set(value) = preferences.edit().putBoolean(SHOW_RECENTLY_DISCOVERED, value).apply()

    val selectedTheme: SelectedTheme
        get() = readSelectedTheme()

    private val uiMode: Int
        get() = preferences.getInt(NIGHT_MODE, UiModeManager.MODE_NIGHT_AUTO)

    private val themeMode: Int
        get() = uiModeMap[uiMode] ?: THEME_MODE_LIGHT

    private val theme: Int
        get() = preferences.getInt(THEME, THEME_DEFAULT)

    var themeIndex: Int
        get() = themesCombined.indexOf("$uiMode-$theme")
        set(value) {
            preferences.edit()
                .putInt(NIGHT_MODE, uiModes[value])
                .putInt(THEME, themeIds[value])
                .apply()
            _selectedThemeFlow.value = readSelectedTheme()
        }

    private fun readSelectedTheme(): SelectedTheme = SelectedTheme(theme, themeMode)

    var defaultMainFilterId: Int
        get() = preferences.getInt(DEFAULT_MAIN_FILTER_ID, Filters.ALL)
        set(filterId) = preferences.edit().putInt(DEFAULT_MAIN_FILTER_ID, filterId).apply()

    var enablePullToRefresh: Boolean
        get() = preferences.getBoolean(PULL_TO_REFRESH, true)
        set(value) = preferences.edit().putBoolean(PULL_TO_REFRESH, value).apply()

    var collectCrashReports: Boolean
        get() = preferences.getBoolean("crash-reports", true)

        @SuppressLint("ApplySharedPref")
        set(value) {
            preferences.edit().putBoolean("crash-reports", value).commit()
        }

    var iconShape: String
        get() = preferences.getString(ICON_SHAPE, defaultSystemMask)!!
        set(value) = preferences.edit().putString(ICON_SHAPE, value).apply()

    val defaultSystemMask: String by lazy {
        AdaptiveIcon.getSystemDefaultMask()
    }

    companion object {
        const val RECENT_DAYS: Long = 2

        private const val VIEWED = "viewed"
        const val LAST_UPDATE_TIME = "last_update_time"
        private const val WIFI_ONLY = "wifi_only"
        private const val GFS_ID = "gfs_id"
        private const val GFS_TOKEN = "gfs_token"
        private const val DEVICE_CONFIG = "device_config"
        private const val DEVICE_REGISTRATION_PENDING = "device_registration_pending"
        private const val DEVICE_REGISTRATION_AUTHORIZED = "device_registration_authorized"
        private const val DEVICE_CONFIG_REVISION = "device_config_revision"
        private const val DRIVE_SYNC_PROBLEM = "drive_sync_problem"
        private const val DRIVE_ACCOUNT_NAME = "drive_account_name"
        private const val DRIVE_ACCOUNT_GENERATION = "drive_account_generation"
        private const val DRIVE_ACCOUNT_SIGN_IN_REQUIRED = "drive_account_sign_in_required"

        // Renamed with the main-screen sign-in prompt so a dismissal of the earlier 1.8.0 dialog does not hide it.
        private const val DRIVE_ACCOUNT_PROMPT_DISMISSED = "drive_sign_in_prompt_dismissed"
        private const val INACCESSIBLE_ACCOUNT_NAME = "inaccessible_account_name"
        private const val ACCOUNT_NAME = "account_name"
        private const val ACCOUNT_TYPE = "account_type"
        private const val SORT_INDEX = "sort_index"
        const val DEFAULT_MAIN_FILTER_ID = "default_main_filter_id"
        const val SHOW_RECENT = "show-recent"
        const val SHOW_ON_DEVICE = "show-on-device"
        const val SHOW_RECENTLY_DISCOVERED = "show-recently-updated"
        const val PULL_TO_REFRESH = "pull-to-refresh"
        const val ICON_SHAPE = "adaptive-icon-shape"

        const val SORT_NAME_ASC = 0
        const val SORT_NAME_DESC = 1
        const val SORT_DATE_ASC = 2
        const val SORT_DATE_DESC = 3

        private const val PREFS_NAME = "WatcherPrefs"
        internal const val DEVICE_PREFS_NAME = "DeviceRegistration"
        internal const val RESTORED_FROM_BACKUP = "restored_from_backup"
        private const val DRIVE_SYNC = "drive_sync"
        private const val DRIVE_SYNC_TIME = "drive_sync_time"
        private const val AUTOSYNC = "autosync"
        private const val REQUIRES_CHARGING = "requires-charging"
        private const val UPDATE_FREQUENCY = "update_frequency"

        const val VERSION_CODE = "version_code"
        const val NOTIFY_INSTALLED_UPTODATE = "notify_installed_uptodate"
        const val NIGHT_MODE = "night-mode"
        const val THEME = "theme"

        const val THEME_DEFAULT = 0
        const val THEME_BLACK = 1

        const val THEME_MODE_SYSTEM = -1
        const val THEME_MODE_LIGHT = 1
        const val THEME_MODE_DARK = 2

        private val themesCombined = arrayOf(
            "${UiModeManager.MODE_NIGHT_AUTO}-$THEME_DEFAULT",
            "${UiModeManager.MODE_NIGHT_AUTO}-$THEME_BLACK",
            "${UiModeManager.MODE_NIGHT_NO}-$THEME_DEFAULT",
            "${UiModeManager.MODE_NIGHT_YES}-$THEME_DEFAULT",
            "${UiModeManager.MODE_NIGHT_YES}-$THEME_BLACK",
        )

        private val uiModes = arrayOf(
            UiModeManager.MODE_NIGHT_AUTO,
            UiModeManager.MODE_NIGHT_AUTO,
            UiModeManager.MODE_NIGHT_NO,
            UiModeManager.MODE_NIGHT_YES,
            UiModeManager.MODE_NIGHT_YES,
        )

        private val uiModeMap = mapOf(
            UiModeManager.MODE_NIGHT_AUTO to THEME_MODE_SYSTEM,
            UiModeManager.MODE_NIGHT_NO to THEME_MODE_LIGHT,
            UiModeManager.MODE_NIGHT_YES to THEME_MODE_DARK
        )

        private val themeIds = arrayOf(
            THEME_DEFAULT,
            THEME_BLACK,
            THEME_DEFAULT,
            THEME_DEFAULT,
            THEME_BLACK,
        )

        internal fun migrateDeviceRegistrationPreferences(
            legacyPreferences: SharedPreferences,
            devicePreferences: SharedPreferences,
            isSameDeviceUpgrade: Boolean,
            wasRestored: Boolean
        ) {
            if (
                isSameDeviceUpgrade &&
                !wasRestored &&
                legacyPreferences.contains(ACCOUNT_NAME) &&
                !devicePreferences.contains(ACCOUNT_NAME)
            ) {
                val editor = devicePreferences.edit()
                copyString(legacyPreferences, editor, ACCOUNT_NAME)
                copyString(legacyPreferences, editor, ACCOUNT_TYPE)
                copyDeviceId(legacyPreferences, editor)
                copyString(legacyPreferences, editor, GFS_TOKEN)
                copyString(legacyPreferences, editor, DEVICE_CONFIG)
                copyBoolean(legacyPreferences, editor, DEVICE_REGISTRATION_PENDING)
                copyBoolean(legacyPreferences, editor, DEVICE_REGISTRATION_AUTHORIZED)
                copyInt(legacyPreferences, editor, DEVICE_CONFIG_REVISION)
                if (!editor.commit()) {
                    AppLog.e("Unable to migrate device registration preferences")
                    return
                }
            }

            val removed = legacyPreferences.edit()
                .remove(ACCOUNT_NAME)
                .remove(ACCOUNT_TYPE)
                .remove(GFS_ID)
                .remove(GFS_TOKEN)
                .remove(DEVICE_CONFIG)
                .remove(DEVICE_REGISTRATION_PENDING)
                .remove(DEVICE_REGISTRATION_AUTHORIZED)
                .remove(DEVICE_CONFIG_REVISION)
                .commit()
            if (!removed) {
                AppLog.e("Unable to remove legacy device registration preferences")
                return
            }
            if (wasRestored && !devicePreferences.edit().remove(RESTORED_FROM_BACKUP).commit()) {
                AppLog.e("Unable to clear restored device registration state")
            }
        }

        internal fun normalizeDeviceId(deviceId: String): String {
            val normalized = deviceId.lowercase()
            if (normalized.matches(Regex("[0-9a-f]{1,16}"))) {
                return normalized.takeIf { id -> id.any { it != '0' } }.orEmpty()
            }
            if (normalized.matches(Regex("-[0-9a-f]{1,16}"))) {
                val signedId = normalized.toLongOrNull(16) ?: return ""
                return java.lang.Long.toHexString(signedId).takeUnless { it == "0" }.orEmpty()
            }
            return ""
        }

        private fun copyString(
            source: SharedPreferences,
            destination: SharedPreferences.Editor,
            key: String
        ) {
            if (source.contains(key)) {
                destination.putString(key, source.getString(key, null))
            }
        }

        private fun copyBoolean(
            source: SharedPreferences,
            destination: SharedPreferences.Editor,
            key: String
        ) {
            if (source.contains(key)) {
                destination.putBoolean(key, source.getBoolean(key, false))
            }
        }

        private fun copyDeviceId(
            source: SharedPreferences,
            destination: SharedPreferences.Editor
        ) {
            if (source.contains(GFS_ID)) {
                destination.putString(
                    GFS_ID,
                    normalizeDeviceId(source.getString(GFS_ID, null).orEmpty())
                )
            }
        }

        private fun copyInt(
            source: SharedPreferences,
            destination: SharedPreferences.Editor,
            key: String
        ) {
            if (source.contains(key)) {
                destination.putInt(key, source.getInt(key, 0))
            }
        }

        private fun isSameDeviceUpgrade(context: Context): Boolean {
            val packageInfo = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.PackageInfoFlags.of(0)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(context.packageName, 0)
                }
            } catch (error: PackageManager.NameNotFoundException) {
                AppLog.e(error)
                return false
            }
            return packageInfo.firstInstallTime < packageInfo.lastUpdateTime
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (sharedPreferences === preferences && (key == null || key == NIGHT_MODE || key == THEME)) {
            _selectedThemeFlow.value = readSelectedTheme()
        }
        if (key != null) {
            appScope.launch {
                _changes.emit(key)
            }
        }
    }
}