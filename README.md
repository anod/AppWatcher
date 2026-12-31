App Watcher for Android
=======================

![Android CI](https://github.com/anod/AppWatcher/workflows/Android%20CI/badge.svg)

App Watcher notifies you about updates of applications from Play Store even the app is not installed currently on your device and provides quick access to the "What's new" section.

With App Watcher you can follow changes of apps you love, know about new features, bug fixes and new levels update for games.

App Watcher checks daily the list for updates in Play Store and will notify you when there is a new version available.

## Features

- Add an app from Play Market to watch list (Use Share)
- Track public GitHub and GitLab.com releases alongside Play Store apps
- Manual and automatic updates
- Quick shortcut to see what's new/changelog in app
- Share application
- Update notification
- Google Drive backup
- Filter list by: Installed/Not installed
- Import from PLay Store watchlist

[Google Play Store][1]

## GitHub and GitLab releases

Open **Add** and submit an app name, package ID, Play Store link, GitHub `owner/repo`, GitHub
or GitLab.com project or release URL, `releases.atom` URL, or Obtainium link or JSON. The search
field recognizes the source. You can also choose **Play Store** or **Releases** directly. A bare
`owner/repo` means GitHub; GitLab projects, including subgroups, need a link. For ambiguous names
like `AC/DC`, press Enter for GitHub or **Play Store** for a keyword search. Release feeds
do not require a Google account. Open the search result to see releases and tap the eye
to watch the repository. Searching alone never changes your watchlist.

Watching or rewatching saves the current releases without notifying you. Manual refresh and
scheduled checks then follow new tags in the repository's
release feed, including prereleases. Open a watchlist entry for release notes and a link to
the release page. Tracking is by repository, not installed package; App Watcher does not install APKs.
Refresh and bulk import check up to four feeds at a time. App Watcher uses HTTP
cache validators to avoid downloading unchanged feeds again while cached.

Share a GitHub, GitLab or Obtainium link or an Obtainium JSON export directly to App Watcher.
You can also pick an export (`apps` array or legacy list) under **Add > Releases > Import from Obtainium**
or paste multiple repositories, one per line. Open a result to see its releases, watch it, and
assign tags as usual. For bulk import, long-press a result or tap the import button to start
selecting, like **Installed** import. Tap results or use **Select all**, then optionally choose
tags before adding. Already watched repositories are marked and can't be selected. Only GitHub
and GitLab.com repository URLs are imported; other sources, credentials, APK choices, and version
filters are ignored.

**Settings > List backup** exports and restores the combined Play Store and release feed
watchlist, including tags and the last tracked release. Restoring a nonempty App Watcher
backup replaces the list. Release notes are not in the backup. Restore keeps matching local
history through the saved tag, and the next refresh rebuilds missing notes from the feed
when available. When rebuilding history or when the saved tag has left the feed, App Watcher
compares simple numeric tags such as `v1.9` and `v1.10` to avoid announcing an edited older
release. It checks each unfamiliar tag even if an older release was edited and moved to the
top. If the saved tag is missing, App Watcher remembers every tag it can't verify as
newer, even when it finds a new release in the same feed. Later edits to those tags
won't trigger an update.

## Build

1. Checkout

    ```shell
    git clone
    git submodule init
    git submodule update
    ```

2. Configure

    - Define a valid SDK location
      1. Create local.properties file
      2. Set sdk.dir path (Example: `sdk.dir=~/Library/Android/sdk`)
    - For debug builds, move and rename `google-services.json.debug` into `app/google-services.json`
    - For release builds, keep private files out of git. Gradle reads the release Google Services file directly from `APPWATCHER_GOOGLE_SERVICES_FILE` in the user's Gradle user home `gradle.properties`, alongside signing values `APPWATCHER_KEYSTORE_FILE`, `APPWATCHER_KEYSTORE_PASSWORD`, `APPWATCHER_KEY_ALIAS`, and `APPWATCHER_KEY_PASSWORD`.

3. Build

    ```shell
    ./gradlew installDebug
    ```

Dependency updates prefer stable releases. Material3 stays on the release the Compose BOM pairs
with its Compose Foundation line (currently 1.5.0 with Foundation 1.13.x). Drive backup uses
the device account chooser for explicit account selection and Google Identity Services for
Drive app-data consent.
After upgrading from legacy Google Sign-In, the main screen asks to sign in to Google Drive again and
shows the account remembered by Google Sign-In. Signing in with it, or choosing another account,
resumes backup in place and runs a first backup to confirm it worked; Settings offers the same account
choice, and the account remembered by Google Sign-In is then forgotten. This account is stored only on the
device and is independent of the Play Store account.
The first backup after reconnecting merges the existing Drive copy before uploading local changes.
Turning backup off cancels queued and in-progress Drive transfers without stopping app update checks.

## Local sync diagnostics

Settings shows the Local diagnostics section only while the selected account is a diagnostic
account. Configure the private, comma-separated `APPWATCHER_DIAGNOSTIC_ACCOUNTS` property in the
Gradle user home `gradle.properties` (`GRADLE_USER_HOME`, otherwise `~/.gradle`). Values are
normalized and SHA-256 hashed before entering BuildConfig. The allowlist is a rollout mechanism,
not a security boundary. An absent/empty property disables the allowlist. Consent persists on this
device and is bound to the selected account. Recording is off by default. When disabled or not
allowed, no logging tee is installed.

The section has one switch, Record local diagnostic logs. While it is on, the switch description
shows the retained size, oldest entry, dropped lines and write failures, and app log lines are also
saved under `noBackupFilesDir/diagnostics`. Logs may contain package names and error messages.
Startup logs include device power/background restrictions, recent process exit reasons and sync
work state. Recording is bounded and non-blocking; lines may be truncated or dropped under load.
Files rotate with a 30-day retention and a 10 MiB cap, evicting the oldest segments first. Nothing
can be logged while Android does not run the app.

While recording is on, the App log screen shows the newest 4,000 recorded lines instead of logcat.
Logs stay on the device unless you manually use its Share action. Share creates a snapshot under the
narrow `diagnostic-exports` cache FileProvider path and grants temporary read permission through
Android's share sheet. Nothing uploads automatically. Up to three snapshots remain cached (at most
10 MiB beyond the retained-log cap); cached exports expire after 24 hours on the next diagnostic
operation. Recipients control their exported copies.

Switching the switch off deletes the retained logs and snapshots; there is no separate delete
action. Recording also stops and the logs are deleted when the selected account changes or signs
out, and at startup when recording is not enabled for the selected account. Release bundles must be
rebuilt to include this feature.

## Author

Alex Gavrishev, 2012

## License

```license
Project is licensed under a Creative Commons Attribution-ShareAlike 3.0 Unported License.
http://creativecommons.org/licenses/by-sa/3.0/
```

 [1]: https://play.google.com/store/apps/details?id=com.anod.appwatcher