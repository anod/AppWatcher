package com.anod.appwatcher

import android.app.Activity
import android.content.Intent
import android.net.UrlQuerySanitizer
import android.os.Bundle
import com.anod.appwatcher.github.sharedRepositories

class ShareRecieverActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = intent
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)

        val searchIntent = Intent(this, AppWatcherActivity::class.java)
        val repositories = text?.trim()?.let(::sharedRepositories)
        if (repositories != null) {
            searchIntent.putExtra(AppWatcherActivity.EXTRA_GITHUB_REPOSITORIES, repositories)
            startActivity(searchIntent)
            finish()
            return
        }
        var fallback = true
        if (text != null && text.startsWith(URL_PLAYSTORE)) {
            val sanitizer = UrlQuerySanitizer(text)
            val id = sanitizer.getValue("id")
            if (id != null) {
                searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_PACKAGE, true)
                searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_KEYWORD, id)
                searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_EXACT, true)
                fallback = false
            }
        }

        if (fallback) {
            val title = intent.getStringExtra(Intent.EXTRA_TITLE)
            if (title != null && title != "") {
                searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_KEYWORD, title)
            } else if (text != null && text != "") {
                searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_KEYWORD, text)
            } else {
                searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_KEYWORD, "")
            }
            searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_EXACT, false)
        }
        searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_SHARE, true)
        startActivity(searchIntent)
        finish()
    }

    companion object {
        private const val URL_PLAYSTORE = "https://play.google.com"
    }
}