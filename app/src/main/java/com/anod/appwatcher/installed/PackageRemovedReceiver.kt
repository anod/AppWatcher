// Copyright (c) 2020. Alex Gavrishev
package com.anod.appwatcher.installed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.anod.appwatcher.utils.PackageChangedReceiver
import com.anod.appwatcher.utils.PackageStateCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

class PackageRemovedReceiver(
    private val packageStates: PackageStateCache,
    private val packageChanged: PackageChangedReceiver,
    private val appScope: CoroutineScope
) : BroadcastReceiver() {

    // Android does not deliver package added, replaced or changed broadcasts to manifest receivers,
    // so listen for as long as the process holding the cached package states is alive.
    fun register(context: Context) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(context, this, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        val packageName = intent.data?.schemeSpecificPart ?: return
        when (action) {
            Intent.ACTION_PACKAGE_ADDED -> {
                // An update is followed by ACTION_PACKAGE_REPLACED, so refresh only once for it.
                if (!intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                    handlePackageChange(packageName, requireStateChange = false)
                }
            }
            Intent.ACTION_PACKAGE_FULLY_REMOVED,
            Intent.ACTION_PACKAGE_REPLACED -> {
                handlePackageChange(packageName, requireStateChange = false)
            }
            Intent.ACTION_PACKAGE_CHANGED -> {
                if (isApplicationPackageChange(packageName, intent.getStringArrayExtra(Intent.EXTRA_CHANGED_COMPONENT_NAME_LIST))) {
                    handlePackageChange(packageName, requireStateChange = true)
                }
            }
        }
    }

    private fun handlePackageChange(
        packageName: String,
        requireStateChange: Boolean
    ) {
        val pendingResult = goAsync()
        appScope.launch {
            try {
                val packageStateRefresh = packageStates.refresh(packageName)
                if (!requireStateChange || packageStateRefresh.changed) {
                    packageChanged.emit(packageName + ":" + System.currentTimeMillis())
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

internal fun isApplicationPackageChange(
    packageName: String,
    changedComponents: Array<String>?
): Boolean = changedComponents == null || packageName in changedComponents