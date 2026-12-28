package com.anod.appwatcher.utils

import android.content.ComponentName
import android.content.Intent
import androidx.core.net.toUri

/**
 * @author Alex Gavrishev
 * @date 14/02/2018
 */
object StoreIntent {
    const val URL_PLAY_STORE = "market://details?id=%s"
    const val URL_WEB_PLAY_STORE = "https://play.google.com/store/apps/details?id=%s"
}

private val packageName = Regex("""[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)+""")

internal fun playStorePackage(input: String): String? {
    if (packageName.matches(input)) return input
    val uri = input.toUri()
    val playLink = uri.scheme == "https" && uri.host == "play.google.com" && uri.path == "/store/apps/details"
    val marketLink = uri.scheme == "market" && uri.host == "details"
    if (!playLink && !marketLink) return null
    return uri.getQueryParameter("id")?.takeIf(packageName::matches)
}

fun Intent.forPlayStore(pkg: String): Intent {
    val url = String.format(StoreIntent.URL_PLAY_STORE, pkg)
    this.action = Intent.ACTION_VIEW
    this.data = url.toUri()
    return this
}

fun Intent.forMyApps(update: Boolean): Intent {
    action = "com.google.android.finsky.VIEW_MY_DOWNLOADS"
    component = ComponentName(
        "com.android.vending",
        "com.android.vending.AssetBrowserActivity"
    )
    if (update) {
        this.putExtra("trigger_update_all", true)
    }
    return this
}