package com.anod.appwatcher.watchlist

import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anod.appwatcher.R
import com.anod.appwatcher.accounts.AuthAccount
import com.anod.appwatcher.compose.AddIcon
import com.anod.appwatcher.compose.AppTheme
import com.anod.appwatcher.compose.TagIcon
import com.anod.appwatcher.database.entities.Tag
import com.anod.appwatcher.preferences.Preferences
import com.anod.appwatcher.preferences.SelectedTheme
import com.anod.appwatcher.utils.contentColor
import java.util.concurrent.TimeUnit

@Composable
fun MainDrawer(mainState: MainViewState, onMainEvent: (MainViewEvent) -> Unit) {
    ModalDrawerSheet(
        windowInsets = WindowInsets.navigationBars.only(WindowInsetsSides.Start.plus(WindowInsetsSides.Bottom))
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            DrawerContent(
                mainState = mainState,
                onMainEvent = onMainEvent
            )
        }
    }
}

@Composable
private fun ColumnScope.DrawerContent(mainState: MainViewState, onMainEvent: (MainViewEvent) -> Unit) {
    val startPaddingValues = WindowInsets.displayCutout.only(WindowInsetsSides.Start).asPaddingValues()
    val contentPadding = WindowInsets.statusBars.only(WindowInsetsSides.Vertical).union(WindowInsets.displayCutout.only(WindowInsetsSides.Start)).asPaddingValues()
    DrawerHeader(
        contentPadding = contentPadding,
        mainState = mainState,
        onMainEvent = onMainEvent
    )

    mainState.drawerItems.forEach { item ->
        val title = stringResource(id = item.title)
        NavigationDrawerItem(
            icon = { Icon(item.icon, contentDescription = title) },
            label = { Text(title) },
            selected = false,
            onClick = {
                onMainEvent(MainViewEvent.DrawerItemClick(item.id))
            },
            modifier = Modifier
                .padding(startPaddingValues)
                .padding(NavigationDrawerItemDefaults.ItemPadding)
        )
    }

    HorizontalDivider(
        modifier = Modifier
            .padding(startPaddingValues)
            .padding(horizontal = 24.dp)
            .fillMaxWidth()
    )

    Text(
        text = stringResource(id = R.string.tags),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier
            .padding(startPaddingValues)
            .padding(horizontal = 24.dp, vertical = 8.dp)
    )

    mainState.tags.forEach { (tag, count) ->
        val renderedTag = if (tag.isEmpty) tag.copy(name = stringResource(R.string.untagged), color = MaterialTheme.colorScheme.primaryContainer.toArgb()) else tag
        NavigationDrawerItem(
            icon = { TagIcon(outlined = true, contentDescription = renderedTag.name) },
            label = { Text(renderedTag.name) },
            badge = { TagBadge(Color(tag.color), count) },
            selected = false,
            onClick = {
                onMainEvent(MainViewEvent.NavigateToTag(renderedTag))
            },
            modifier = Modifier
                .padding(startPaddingValues)
                .padding(NavigationDrawerItemDefaults.ItemPadding)
                .height(42.dp)
        )
    }

    NavigationDrawerItem(
        icon = { AddIcon() },
        label = { Text(text = stringResource(id = R.string.menu_add)) },
        selected = false,
        onClick = {
            onMainEvent(MainViewEvent.AddNewTagDialog(show = true))
        },
        modifier = Modifier
            .padding(startPaddingValues)
            .padding(NavigationDrawerItemDefaults.ItemPadding)
            .height(48.dp)
    )
}

@Composable
private fun DrawerHeader(contentPadding: PaddingValues, mainState: MainViewState, onMainEvent: (MainViewEvent) -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .padding(vertical = 12.dp)
                .padding(contentPadding)
        ) {
            Text(
                text = stringResource(id = R.string.app_name),
                style = MaterialTheme.typography.headlineLarge
            )

            OutlinedButton(
                modifier = Modifier.padding(top = 12.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = LocalContentColor.current
                ),
                border = BorderStroke(1.dp, LocalContentColor.current),
                onClick = { onMainEvent(MainViewEvent.ChooseAccount) }
            ) {
                if (mainState.account == null) {
                    Text(text = stringResource(id = R.string.choose_an_account))
                } else {
                    Text(text = mainState.account.name)
                }
            }

            if (mainState.lastUpdate > 0) {
                val context = LocalContext.current
                val relativeTime = remember(mainState.lastUpdate) {
                    DateUtils.getRelativeDateTimeString(context, mainState.lastUpdate, DateUtils.MINUTE_IN_MILLIS, DateUtils.WEEK_IN_MILLIS, 0)
                }
                Text(
                    modifier = Modifier.padding(top = 4.dp),
                    text = stringResource(id = R.string.last_update, relativeTime)
                )
            }
        }
    }
}

@Composable
private fun TagBadge(color: Color, count: Int, modifier: Modifier = Modifier) {
    Badge(
        modifier
            .size(24.dp),
        containerColor = color,
        contentColor = color.contentColor
    ) {
        Text(
            text = if (count > 99) "99+" else "" + count,
            fontSize = if (count > 99) 8.sp else 12.sp,
            maxLines = 1
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun DrawerContentPreviewNoAccountPreview() {
    AppTheme {
        MainDrawer(
            mainState = MainViewState(showDriveBackupPrompt = false),
            onMainEvent = { }
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun DrawerContentPreviewWithAccountPreview() {
    AppTheme {
        MainDrawer(
            mainState = MainViewState(
                showDriveBackupPrompt = false,
                account = AuthAccount("very_long_email_address@example.com", "test", "", "", ""),
                lastUpdate = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2),
                tags = listOf(
                    Pair(Tag("Banana", Color.Yellow.toArgb()), 90),
                    Pair(Tag("Kiwi", Color.DarkGray.toArgb()), 125),
                    Pair(Tag("Apple", Color.Red.toArgb()), 0),
                )
            ),
            onMainEvent = {}
        )
    }
}

// Reproduces a dark palette where primaryContainer resolves to a light tone, which used to render the header unreadable
@Preview(showSystemUi = true)
@Composable
private fun DrawerContentLightPrimaryContainerPreview() {
    AppTheme(theme = SelectedTheme(mode = Preferences.THEME_MODE_DARK)) {
        MaterialTheme(
            colorScheme = MaterialTheme.colorScheme.copy(
                primaryContainer = Color(0xFFdde3e7),
                onPrimaryContainer = Color(0xFF171c1f)
            )
        ) {
            MainDrawer(
                mainState = MainViewState(
                    showDriveBackupPrompt = false,
                    account = AuthAccount("very_long_email_address@example.com", "test", "", "", ""),
                    lastUpdate = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(5),
                    tags = listOf(
                        Pair(Tag("Banana", Color.Yellow.toArgb()), 90),
                        Pair(Tag("Kiwi", Color.DarkGray.toArgb()), 125),
                    )
                ),
                onMainEvent = {}
            )
        }
    }
}