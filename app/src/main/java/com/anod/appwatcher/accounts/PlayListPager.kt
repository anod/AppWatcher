package com.anod.appwatcher.accounts

import android.accounts.Account
import androidx.paging.PagingData
import com.anod.appwatcher.search.ListItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.plus

internal class PlayListPager(
    private val scope: CoroutineScope,
    private val createPager: (CoroutineScope) -> Flow<PagingData<ListItem>>
) {
    private var account: Account? = null
    private var cacheScope: CoroutineScope? = null
    private var pages: Flow<PagingData<ListItem>> = emptyFlow()

    fun forAccount(current: Account?): Flow<PagingData<ListItem>> {
        if (current != account) {
            // cachedIn keeps loading even after the list leaves composition.
            cacheScope?.cancel()
            cacheScope = current?.let { scope + Job(scope.coroutineContext.job) }
            pages = cacheScope?.let(createPager) ?: emptyFlow()
            account = current
        }
        return pages
    }
}