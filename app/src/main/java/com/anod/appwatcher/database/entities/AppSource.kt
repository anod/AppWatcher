package com.anod.appwatcher.database.entities

import com.anod.appwatcher.releases.ReleaseRepository
import com.anod.appwatcher.utils.StoreIntent

internal enum class AppSource {
    PlayStore,
    ReleaseFeed;

    companion object {
        // Matches RELEASE_FEED_GLOB: only release feed ids contain a colon.
        fun fromId(id: String): AppSource = if (':' in id) ReleaseFeed else PlayStore
    }
}

internal val App.source: AppSource get() = AppSource.fromId(appId)

internal val App.webUrl: String?
    get() = when (source) {
        AppSource.PlayStore -> String.format(StoreIntent.URL_WEB_PLAY_STORE, packageName)
        AppSource.ReleaseFeed -> ReleaseRepository.fromId(appId)?.releaseUrl(versionName)
    }