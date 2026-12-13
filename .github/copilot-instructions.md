# AppWatcher Copilot instructions

## Build, test, and lint

- Setup: initialize the `lib` submodule with `git submodule update --init --recursive`, create `local.properties` with `sdk.dir=...`, and provide debug Google Services config as `app/google-services.json` copied from `google-services.json.debug`.
- In task worktrees, copy ignored local build inputs from the main checkout before building: `local.properties`, `app/google-services.json` when present, and any other required local/private files. Keep these files untracked and do not print their contents.
- Commands:
  - Build debug APK: `./gradlew :app:assembleDebug`
  - Install/deploy debug APK to a connected device: `./gradlew :app:installDebug`
  - Run app unit tests: `./gradlew :app:testDebugUnitTest`
  - Run one test class/method: `./gradlew :app:testDebugUnitTest --tests "com.anod.appwatcher.watchlist.WatchListPagingSourceTest"`
  - Android lint: `./gradlew :app:lintDebug`
  - ktlint checks: `./gradlew ktlintCheck`
- On Windows, use `.\gradlew.bat` instead of `./gradlew`, and run it from the repository/worktree root.
- CI runs JDK 21, writes `app/google-services.json` from secrets, initializes submodules, and runs `./gradlew testDebugUnitTest`; test failures are `continue-on-error`, so inspect uploaded reports.

## Crashlytics investigation

- For Crashlytics issue URLs, extract the issue id from `/issues/{issue-id}` and the event id from the `sessionEventKey` query parameter.
- Use Firebase Console or authenticated local tooling to inspect issue and event details. Keep Firebase project ids, app ids, OAuth tokens, raw logs, and private Crashlytics URLs out of commits, PR descriptions, and public docs.
- The Firebase CLI only exposes Crashlytics mapping/symbol upload commands, not issue/event reads. If REST API access is needed, use the current local Firebase CLI auth token without printing or copying token values.
- Inspect the issue title, fatal exception, app version, device/OS, stack trace, breadcrumbs, and logs. Verify the inferred app flow against app logs; if logs do not identify the triggering UI action, add a targeted `AppLog` at the app-owned boundary that launches the crashing flow.

## Release and open testing

- "Prepare the branch for release" means preparing a publishable Play/open-testing version, not installing on a device. Before creating an open testing release, bump `versionCode`, regenerate the release baseline profile with `:app:generateReleaseBaselineProfile` on a physical device, and include any changed generated baseline profile files.
- Encode `versionCode` as the single-digit major, minor, and patch components followed by a two-digit build counter (`MmpBB`). For a new `versionName`, start the `versionCode` build counter at `00` (for example, `versionName` `1.7.1` maps to `versionCode` `17100`); additional builds of that version increment the suffix (`17101`, `17102`, and so on).
- Build the signed release Android App Bundle with `:app:bundleRelease`; open testing publishes the `.aab` from `app/build/outputs/bundle/release/`, not an APK or AAR.
- Keep release signing, Play API, Firebase, and Google Services files out of git. Release builds read the private Google Services file directly from `APPWATCHER_GOOGLE_SERVICES_FILE` in the user's Gradle user home `gradle.properties` (the `GRADLE_USER_HOME` directory, defaulting to `~/.gradle` or `%USERPROFILE%\.gradle` on Windows), alongside signing settings such as `APPWATCHER_KEYSTORE_FILE`, `APPWATCHER_KEYSTORE_PASSWORD`, `APPWATCHER_KEY_ALIAS`, and `APPWATCHER_KEY_PASSWORD`; do not print private values in logs or copy them into tracked files.
- This repo does not configure a Play publishing Gradle plugin; upload the release `.aab` to the Play Console open testing track using the approved local Play publishing tooling or web UI.

## Worktree workflow

- Work only in a dedicated git worktree for every task; keep the main checkout on `master` for coordination and branch management.
- Create task worktrees inside the main checkout's ignored `wt/` folder, for example `git worktree add -b <branch> wt/<branch> origin/master` (Windows: `wt\<branch>`).
- After creating a task worktree, copy necessary ignored local build files from the main checkout into the same relative paths in the task worktree, especially `local.properties` and `app/google-services.json` when available.
- When the task branch/PR has been merged, remove the task worktree with `git worktree remove <path>` and run `git worktree prune` to delete stale metadata.
- When changing files inside the `lib` submodule, treat `lib` as its own repository: commit the `lib` changes inside `lib`, push that commit to the submodule remote, and verify the exact pushed SHA is fetchable.
- After the `lib` commit is pushed and verified, update the parent AppWatcher repository's `lib` gitlink/submodule pointer to that new commit, then include the pointer update in the parent AppWatcher commit/PR.

## Architecture

- Multi-module Android app: `:app` is the Compose app, `:playstore` wraps Play Store/DFE APIs as KMP Android, and shared code is under `:lib:*` (`applog`, `compose`, `context`, `framework`, `graphics`, `ktx`, `notification`, `permissions`, `playservices`, `viewmodel`).
- `AppWatcherApplication` starts Koin and wires Room `AppsDatabase`, `Preferences`, network/connectivity, notifications, icon loading, Play Store API, backup, installed-app support, and app-wide coroutine scope.
- Navigation uses AndroidX Navigation 3: `AppWatcherActivity` owns `NavDisplay`, `rememberNavBackStack`, and serializable `SceneNavKey` entries.
- List/detail navigation uses the custom `rememberResizableListDetailSceneStrategy`/`ResizableListDetailSceneStrategy` wrapper around `ListDetailPaneScaffold` for pane drag/resize. Preserve the themed scaffold background and `minPaneWidth` clamp when changing split-pane gaps or resize behavior.
- Each scene is responsible for applying its own `AppTheme`; do not add a global app theme wrapper around `NavDisplay` or `AppWatcherActivity`. Details and dialogs may apply nested `AppTheme` for custom app/tag colors, but avoid nested themes that both update system bars.
- View models generally extend `BaseFlowViewModel<State, Event, Action>`, expose `viewStates`, and emit one-shot `viewActions`. There are app-local and `lib:viewmodel` implementations; follow nearby imports.
- Scene composables collect `viewStates`, render a `*Screen`, and collect `viewActions` in `LaunchedEffect` for navigation/toasts/activity starts.
- One-shot `viewActions` collectors should use stable `LaunchedEffect` keys such as the view model or `Unit`. For changing callbacks like navigation lambdas, wrap them with `rememberUpdatedState` and call the current value from inside the collector instead of keying the collector by the lambda.
- Watchlist-style screens share `WatchListPage`, `WatchListScreen`, `WatchListPagerFactory`, `SectionHeaderFactory`, and `WatchListPagingSource`. Paging data is cached in the pager factory and section headers are inserted with `PagingData.insertSeparators`.
- Watchlist paging uses a custom raw-query `PagingSource`, not Room-generated paging. Keep app-list ordering deterministic with a stable row-id tie-breaker, and bridge `AppListTable.Queries.changes(db.apps())` to invalidate cached pager factories when app rows mutate.
- Duplicate Lazy/Paging keys in watchlist-style lists usually indicate duplicate data emitted within one paging generation. Do not hide this by adding volatile values to Compose keys; fix ordering, invalidation, or section key construction at the paging/data layer.
- `WatchListStateViewModel` receives functional list behavior directly: `WatchListTagFilter.None`, `Untagged`, or `Tag(id)`, plus `showOnDeviceApps` and `showRecentlyInstalledApps`. Keep `Tag` for UI state/title/color, and use `WatchListTagFilter` for query semantics so “no tag filter” and explicit untagged remain distinct.
- Room schema is in `app/schemas`; migrations are in `AppsDatabase`; app list queries live in `AppListTable.Queries`. Play Store documents are converted to entities outside Room entity constructors.
- Play Store/network calls go through `:playstore` and DFE APIs in feature view models/paging sources. Sync/account/backup are split across `sync`, `accounts`, and `backup`.
- On Android 15+, missing or ambiguous device registration requires explicit account confirmation. Sync records `STATUS_SKIPPED_DEVICE_REGISTRATION` and posts an authentication-channel notification that opens a fresh main screen for account selection; it must not retry check-in automatically or report this expected state as a non-fatal error. Successful session initialization clears the registration notification.
- When AccountManager rejects the saved account and it is missing from the app's visible accounts, `AuthTokenBlocking` throws `AccountInaccessibleException`, sets the device-local `isAccountSignInRequired` flag and advances `accountSignInRequestId`. It persists this at the shared token boundary, so lost access found by any flow, including Play authentication recovery, counts; sync propagates the exception to its skipped handler. Scheduled sync then records `STATUS_SKIPPED_SIGN_IN_REQUIRED` before requesting a token, without reporting a non-fatal error or posting a notification; manual sync still requests a token. The main screen requests account selection on open and once per `accountSignInRequestId` on resume, and when refresh is requested while the flag is set. Any successful token refresh for the saved account, from any flow, clears the flag; selecting a different account also clears it. The saved account is kept so its device registration survives re-selection.
- Sync failure diagnostics retain sanitized cause types, not the original throwable cause. Keep all sync diagnostics reportable to Crashlytics and label their messages with `failureKind=expected-transient` for expected transport failures, AccountManager token timeouts and Play HTTP 429/5xx, or `failureKind=unexpected` for other failures (including parsing and TLS protocol/certificate validation). TLS handshake failures require a typed transport cause to receive the transient label; ambiguous bare handshake failures remain unexpected. The transient label is a triage hint, not proof that a repeated failure is harmless; preserve failed history and logs without adding network-error notifications.
- `UpdateCheck` caps an active sync with its explicit `syncTimeout: Duration` (6 minutes, under WorkManager's 10-minute limit). A timed-out or stopped sync marks its unfinished history row `STATUS_INTERRUPTED` (persisted value 8; never renumber history statuses) and reports `SyncInterruptedException` with `failureKind=unexpected` for the deadline or `expected-transient` for external cancellation. Once update commits start, the result, unread flag and notification are recorded non-cancellable so cancellation cannot leave committed updates unannounced.

## Repository-specific conventions

- Pass dependencies/theme data explicitly into scene composables. The project only uses `koin-core`; there is no Koin Compose helper dependency.
- Use `KoinComponent` with `by inject()` or `utils/KoinExtensions.kt` in view models/services. Avoid Koin lookups inside low-level reusable composables unless nearby code already does so.
- Top-level Compose screen functions should generally take immutable screen state as input and expose a single typed `onEvent` callback for output. Keep dependency lookup and `viewActions` collection in the scene wrapper rather than the reusable screen where practical.
- Preserve existing Kotlin formatting. Do not run broad `ktlintFormat`/autoformat over source files unless explicitly requested; keep existing multiline constructor/property declarations and avoid collapsing multiline data classes just to satisfy formatting tools. Declaration parameters/properties may stay on their own lines, short inheritance lists should stay inline when readable, and boolean operators such as `&&`/`||` should not be split onto standalone lines.
- The project intentionally disables several ktlint wrapping rules in `.editorconfig` to preserve manual wrapping style; do not re-enable them or reformat files broadly unless the task is explicitly about changing formatting policy.
- `.editorconfig` sets `insert_final_newline = false`; avoid adding final newlines when touching files where ktlint enforces this setting.
- In Compose rows, `horizontalArrangement = Arrangement.Center` only centers within the row's measured width. If content must be centered within a cell or column, give the row an explicit width such as `Modifier.fillMaxWidth()` or use an equivalent parent alignment.
- Keep `AppTheme` ownership at scene/window boundaries. Details in list-detail layouts should not fight the list scene for status bar ownership; standalone details/dialogs may own themed bars.
- In list-detail detail panes, protect interactive/text content from `WindowInsets.displayCutout` while allowing the header background and app bar to draw behind the camera/cutout area.
- The `playstore` module intentionally has Kotlin sources under `src/androidMain/java`; its Gradle config explicitly adds that directory. Do not “clean up” the source path without updating the MPP source-set wiring.
- `:playstore:testAndroidHostTest` may discover zero tests; its Gradle build disables failure for no discovered tests.
- Compose BOM versions are exposed from `lib:compose` with an API platform dependency so consuming modules inherit Compose artifact versions.
- Avoid committing generated/local files such as `local.properties`, `app/google-services.json`, build outputs, or IDE settings.
