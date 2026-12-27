package com.anod.appwatcher.database.entities

import com.anod.appwatcher.github.GITHUB_PREFIX
import com.anod.appwatcher.github.GitHubRepository
import com.anod.appwatcher.utils.StoreIntent

internal enum class AppSource {
    PlayStore,
    GitHub;

    companion object {
        fun fromId(id: String): AppSource = if (id.startsWith(GITHUB_PREFIX)) GitHub else PlayStore
    }
}

internal val App.source: AppSource get() = AppSource.fromId(appId)

internal val App.webUrl: String?
    get() = when (source) {
        AppSource.PlayStore -> String.format(StoreIntent.URL_WEB_PLAY_STORE, packageName)
        AppSource.GitHub -> GitHubRepository.fromId(appId)?.releaseUrl(versionName)
    }