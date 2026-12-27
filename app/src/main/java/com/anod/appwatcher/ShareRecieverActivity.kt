package com.anod.appwatcher

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.anod.appwatcher.github.sharedRepositories
import com.anod.appwatcher.utils.playStorePackage

class ShareRecieverActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = intent
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()

        val searchIntent = Intent(this, AppWatcherActivity::class.java)
        val repositories = sharedRepositories(text)
        if (repositories != null) {
            searchIntent.putExtra(AppWatcherActivity.EXTRA_GITHUB_REPOSITORIES, repositories)
            startActivity(searchIntent)
            finish()
            return
        }
        val id = playStorePackage(text)
        val title = intent.getStringExtra(Intent.EXTRA_TITLE).orEmpty()
        searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_KEYWORD, id ?: title.ifBlank { text })
        searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_PACKAGE, id != null)
        searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_EXACT, id != null)
        searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_SHARE, true)
        startActivity(searchIntent)
        finish()
    }
}