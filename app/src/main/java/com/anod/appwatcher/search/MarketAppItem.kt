package com.anod.appwatcher.search

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.toUpperCase
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.AsyncImage
import com.anod.appwatcher.R
import com.anod.appwatcher.compose.AppTheme
import com.anod.appwatcher.database.entities.App
import com.anod.appwatcher.database.entities.AppSource
import com.anod.appwatcher.database.entities.source
import com.anod.appwatcher.database.entities.toApp
import com.anod.appwatcher.details.releaseVersion
import com.anod.appwatcher.utils.AppIconLoader
import com.anod.appwatcher.utils.date.UploadDateParserCache
import com.anod.appwatcher.watchlist.AppItemSelection
import com.anod.appwatcher.watchlist.SelectedIcon
import com.anod.appwatcher.watchlist.selectedIconScale
import finsky.api.Document
import finsky.protos.AppDetails
import finsky.protos.DocDetails
import finsky.protos.DocV2
import org.koin.java.KoinJavaComponent

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MarketAppItem(
    app: App,
    onClick: () -> Unit,
    isWatched: Boolean,
    isInstalled: Boolean,
    showReleaseInfo: Boolean,
    enabled: Boolean,
    onLongClick: (() -> Unit)?,
    selection: AppItemSelection,
    appIconLoader: AppIconLoader = KoinJavaComponent.getKoin().get()
) {
    Box {
        val rowEnabled = enabled && selection != AppItemSelection.Disabled
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    enabled = rowEnabled,
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = if (onLongClick != null) stringResource(R.string.import_mode) else null
                )
                .then(
                    if (selection == AppItemSelection.None) {
                        Modifier
                    } else {
                        Modifier.semantics { selected = selection == AppItemSelection.Selected }
                    }
                )
                .background(color = if (isWatched) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.38f) else MaterialTheme.colorScheme.surface)
                .padding(top = 8.dp, bottom = 8.dp, start = 16.dp, end = 16.dp)
                .heightIn(min = 68.dp)
        ) {
            val imageRequest = remember(app.iconUrl) {
                appIconLoader.request(app.iconUrl)
            }
            Box {
                AsyncImage(
                    model = imageRequest,
                    contentDescription = app.title,
                    imageLoader = appIconLoader.coilLoader,
                    modifier = Modifier
                        .selectedIconScale(selection)
                        .size(40.dp)
                        .padding(top = 8.dp),
                    placeholder = painterResource(id = R.drawable.ic_app_icon_placeholder),
                    error = painterResource(id = R.drawable.ic_app_icon_placeholder)
                )
                SelectedIcon(itemSelection = selection, modifier = Modifier.align(Alignment.BottomEnd))
            }

            Column(
                modifier = Modifier.weight(1f).padding(start = 16.dp)
            ) {
                Text(text = app.title, style = MaterialTheme.typography.bodyLarge)
                val subtitle = when (app.source) {
                    AppSource.ReleaseFeed -> if (showReleaseInfo) LocalContext.current.releaseVersion(app.appId, app.versionName) else app.creator
                    AppSource.PlayStore -> app.creator
                }
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        maxLines = 1,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = app.uploadDate, maxLines = 1, modifier = Modifier.weight(1f), overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall
                    )
                    if (app.source == AppSource.ReleaseFeed) {
                        if (isWatched) {
                            Text(stringResource(R.string.watching), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                        }
                    } else if (isInstalled) {
                        Text(
                            text = stringResource(id = R.string.installed).toUpperCase(Locale.current),
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        val free = stringResource(R.string.free)
                        val offerText by remember(app.price, free) {
                            mutableStateOf(
                                when {
                                    app.price.micros == null -> ""
                                    app.price.micros == 0 -> free
                                    else -> app.price.text
                                }
                            )
                        }
                        if (offerText.isNotEmpty()) {
                            Text(
                                text = offerText, color = MaterialTheme.colorScheme.primary, maxLines = 1, style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 72.dp)
                .align(alignment = Alignment.BottomEnd), color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
        )
    }
}

// A disabled import row with the reason it cannot be added. Duplicates look like already added rows.
@Composable
fun SkippedImportItem(title: String, source: String, reason: String, duplicate: Boolean) {
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (duplicate) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.38f) else MaterialTheme.colorScheme.surface)
                .alpha(if (duplicate) 1f else 0.6f)
                .padding(top = 8.dp, bottom = 8.dp, start = 16.dp, end = 16.dp)
                .heightIn(min = 68.dp)
        ) {
            Box(
                Modifier.padding(top = 8.dp).size(32.dp).background(MaterialTheme.colorScheme.surfaceVariant, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    if (duplicate) Icons.Default.ContentCopy else Icons.Default.LinkOff,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Column(modifier = Modifier.weight(1f).padding(start = 24.dp)) {
                Text(text = title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (source.isNotEmpty() && source != title) {
                    Text(text = source, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                }
                Text(
                    text = reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (duplicate) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        HorizontalDivider(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 72.dp)
                .align(alignment = Alignment.BottomEnd), color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
        )
    }
}

@Composable
@Preview(showBackground = true, showSystemUi = true)
private fun MarketAppItemPreview() {
    val appIconLoader = AppIconLoader.Simple(
        LocalContext.current, ImageLoader.Builder(LocalContext.current).build()
    )
    val doc = Document(doc = DocV2.newBuilder().run {
        title = "App Watcher"
        creator = "Me"
        details = DocDetails.newBuilder().run {
            appDetails = AppDetails.newBuilder().run {
                uploadDate = "25 Aug 2022"
                packageName = "info.anodsplace.appwatcher"
                build()
            }
            build()
        }
        build()
    })
    val app = doc.toApp(UploadDateParserCache())
    AppTheme {
        Column {
            listOf(true to true, false to true, true to false, false to false).forEach { (isWatched, isInstalled) ->
                MarketAppItem(
                    app = app,
                    onClick = { },
                    isWatched = isWatched,
                    isInstalled = isInstalled,
                    appIconLoader = appIconLoader,
                    showReleaseInfo = true,
                    enabled = true,
                    onLongClick = null,
                    selection = AppItemSelection.None
                )
            }
        }
    }
}