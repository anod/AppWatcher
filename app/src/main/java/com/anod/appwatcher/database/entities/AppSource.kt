package com.anod.appwatcher.database.entities

import com.anod.appwatcher.github.GitHubRepository
import com.anod.appwatcher.utils.StoreIntent

// GitHub covers every release feed host, such as GitLab.
internal enum class AppSource {
    PlayStore,
    GitHub;

    companion object {
        // Matches RELEASE_FEED_GLOB: only release feed ids contain a colon.
        fun fromId(id: String): AppSource = if (':' in id) GitHub else PlayStore
    }
}

internal val App.source: AppSource get() = AppSource.fromId(appId)

internal val App.webUrl: String?
    get() = when (source) {
        AppSource.PlayStore -> String.format(StoreIntent.URL_WEB_PLAY_STORE, packageName)
        AppSource.GitHub -> GitHubRepository.fromId(appId)?.releaseUrl(versionName)
    }