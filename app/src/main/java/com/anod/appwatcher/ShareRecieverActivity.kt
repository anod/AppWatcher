package com.anod.appwatcher

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.anod.appwatcher.search.SearchInput

class ShareRecieverActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = intent
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()

        val searchIntent = Intent(this, AppWatcherActivity::class.java)
        val title = intent.getStringExtra(Intent.EXTRA_TITLE).orEmpty()
        when (val input = SearchInput.shared(text, title)) {
            is SearchInput.GitHub -> searchIntent.putExtra(AppWatcherActivity.EXTRA_GITHUB_REPOSITORIES, input.text)
            is SearchInput.PlayStore -> {
                searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_KEYWORD, input.query)
                searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_EXACT, true)
            }
            is SearchInput.Edit -> searchIntent.putExtra(AppWatcherActivity.EXTRA_SEARCH_KEYWORD, input.text)
        }
        startActivity(searchIntent)
        finish()
    }
}