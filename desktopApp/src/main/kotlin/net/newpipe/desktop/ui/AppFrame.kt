/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.ui

import androidx.compose.foundation.DarkDefaultContextMenuRepresentation
import androidx.compose.foundation.LightDefaultContextMenuRepresentation
import androidx.compose.foundation.LocalContextMenuRepresentation
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.newpipe.app.navigation.Destination
import net.newpipe.app.navigation.NavDisplay
import net.newpipe.app.theme.Service
import net.newpipe.desktop.extract.Extraction
import net.newpipe.desktop.sync.SyncStatus
import newpipe.desktopapp.generated.resources.Res
import newpipe.desktopapp.generated.resources.ic_arrow_back
import newpipe.desktopapp.generated.resources.ic_arrow_drop_down
import newpipe.desktopapp.generated.resources.ic_close
import newpipe.desktopapp.generated.resources.ic_cloud
import newpipe.desktopapp.generated.resources.ic_file_download
import newpipe.desktopapp.generated.resources.ic_history
import newpipe.desktopapp.generated.resources.ic_list
import newpipe.desktopapp.generated.resources.ic_rss_feed
import newpipe.desktopapp.generated.resources.ic_search
import newpipe.desktopapp.generated.resources.ic_settings
import newpipe.desktopapp.generated.resources.ic_subscriptions
import newpipe.desktopapp.generated.resources.ic_trending_up
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource

/** Everything inside the window. */
@Composable
fun AppFrame(app: AppState, onClose: () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    CompositionLocalProvider(
        LocalApp provides app,
        LocalContextMenuRepresentation provides
            if (dark) DarkDefaultContextMenuRepresentation else LightDefaultContextMenuRepresentation,
        LocalScrollbarStyle provides ScrollbarStyle(
            minimalHeight = 32.dp,
            thickness = 8.dp,
            shape = RoundedCornerShape(4.dp),
            hoverDurationMillis = 300,
            unhoverColor = colors.onSurface.copy(alpha = 0.2f),
            hoverColor = colors.onSurface.copy(alpha = 0.5f)
        )
    ) {
        Surface(Modifier.fillMaxSize()) {
            Box {
                if (app.fullscreen) {
                    PlayerView(Modifier.fillMaxSize())
                } else {
                    Column {
                        TopBar(dark)
                        Row(Modifier.weight(1f)) {
                            SideBar()
                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                CurrentScreen()
                                Messages()
                            }
                        }
                        if (app.navigator.current.screen != Screen.Watch) MiniPlayer()
                    }
                }
                if (app.fullscreen) Messages()
            }
            if (app.addingToPlaylist.isNotEmpty()) {
                AddToPlaylistDialog(app.addingToPlaylist) { app.addingToPlaylist = emptyList() }
            }
            app.waitingForSetup?.let { DownloadSetupDialog(it) }
            if (app.confirmingClose) {
                ConfirmDialog(
                    "Close NewPipe?",
                    "Songs that are still being downloaded will be stopped.",
                    "Close NewPipe",
                    { app.confirmingClose = false },
                    onClose
                )
            }
        }
    }
}

@Composable
private fun BoxScope.Messages() =
    SnackbarHost(LocalApp.current.snackbar, Modifier.align(Alignment.BottomCenter).widthIn(max = 600.dp))

@Composable
private fun CurrentScreen() {
    val navigator = LocalApp.current.navigator
    val states = rememberSaveableStateHolder()
    val entry = navigator.current
    states.SaveableStateProvider(entry.id) {
        CompositionLocalProvider(LocalEntry provides entry) {
            when (val screen = entry.screen) {
                Screen.Trending -> TrendingScreen()
                Screen.Feed -> FeedScreen()
                Screen.Subscriptions -> SubscriptionsScreen()
                Screen.Playlists -> PlaylistsScreen()
                Screen.History -> HistoryScreen()
                Screen.Downloads -> DownloadsScreen()
                Screen.Settings -> SettingsScreen()
                Screen.About -> NavDisplay(Destination.About, navigator::back)
                Screen.Watch -> WatchScreen()
                is Screen.Search -> SearchScreen(screen)
                is Screen.Channel -> ChannelScreen(screen)
                is Screen.RemotePlaylist -> RemotePlaylistScreen(screen)
                is Screen.LocalPlaylist -> LocalPlaylistScreen(screen)
            }
        }
    }
}

// region Side bar

private class Root(val screen: Screen, val label: String, val icon: DrawableResource)

private val ROOTS = listOf(
    Root(Screen.Trending, "Trending", Res.drawable.ic_trending_up),
    Root(Screen.Feed, "What's new", Res.drawable.ic_rss_feed),
    Root(Screen.Subscriptions, "Channels", Res.drawable.ic_subscriptions),
    Root(Screen.Playlists, "Playlists", Res.drawable.ic_list),
    Root(Screen.History, "History", Res.drawable.ic_history),
    Root(Screen.Downloads, "Downloads", Res.drawable.ic_file_download),
    Root(Screen.Settings, "Settings", Res.drawable.ic_settings)
)

@Composable
private fun SideBar() {
    val app = LocalApp.current
    val navigator = app.navigator
    val downloads by app.downloads.downloads.collectAsState()
    NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.Top, Alignment.CenterHorizontally) {
            Spacer(Modifier.height(4.dp))
            ROOTS.forEach { root ->
                val active = if (root.screen == Screen.Downloads) downloads.count { it.isActive } else 0
                NavigationRailItem(
                    selected = navigator.stack.first().screen == root.screen,
                    onClick = { navigator.openRoot(root.screen) },
                    icon = {
                        BadgedBox({ if (active > 0) Badge { Text("$active") } }) {
                            Icon(painterResource(root.icon), null)
                        }
                    },
                    label = { Text(root.label) }
                )
            }
        }
    }
}

// endregion
// region Top bar

@Composable
private fun TopBar(dark: Boolean) {
    val app = LocalApp.current
    val service = Service.entries.first { it.serviceId == app.serviceId }
    val colors = if (dark) service.darkScheme else service.lightScheme
    Surface(color = colors.primaryContainer, contentColor = colors.onPrimaryContainer) {
        Row(
            Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 12.dp),
            Arrangement.spacedBy(12.dp),
            Alignment.CenterVertically
        ) {
            Box(Modifier.width(56.dp)) {
                IconAction(Res.drawable.ic_arrow_back, "Back (Alt+Left)", enabled = app.navigator.canGoBack) {
                    app.navigator.back()
                }
            }
            Text(
                "NewPipe",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Box(Modifier.weight(1f), Alignment.Center) { SearchField(Modifier.widthIn(max = 640.dp)) }
            ServiceMenu(service)
            SyncButton()
        }
    }
}

@Composable
private fun ServiceMenu(service: Service) {
    val app = LocalApp.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(
            { expanded = true },
            colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)
        ) {
            Text(service.serviceName)
            AppIcon(Res.drawable.ic_arrow_drop_down, "Choose service")
        }
        DropdownMenu(expanded, { expanded = false }) {
            Service.entries.forEach {
                DropdownMenuItem(
                    { Text(it.serviceName, fontWeight = if (it == service) FontWeight.Bold else null) },
                    {
                        expanded = false
                        app.selectService(it.serviceId)
                        app.navigator.openRoot(Screen.Trending)
                    }
                )
            }
        }
    }
}

@Composable
private fun SyncButton() {
    val app = LocalApp.current
    val status by app.sync.status.collectAsState()
    val current = status
    val text = when {
        current !is SyncStatus.SignedIn -> "Sign in to sync your playlists and subscriptions"
        current.running -> "Syncing…"
        current.error != null -> "Sync failed: ${current.error}"
        else -> "${current.username} · in sync since ${formatAge(current.lastSync)}"
    }
    TooltipArea({ Tooltip(text) }) {
        Box(contentAlignment = Alignment.Center) {
            val failed = current is SyncStatus.SignedIn && current.error != null
            IconAction(
                Res.drawable.ic_cloud,
                text,
                tint = LocalContentColor.current.copy(alpha = if (current is SyncStatus.SignedIn) 1f else 0.5f)
            ) {
                if (current is SyncStatus.SignedIn && !failed) {
                    app.scope.launch { app.sync.syncNow() }
                } else {
                    app.navigator.openRoot(Screen.Settings)
                }
            }
            if (current is SyncStatus.SignedIn && current.running) {
                CircularProgressIndicator(Modifier.size(36.dp), LocalContentColor.current, strokeWidth = 2.dp)
            }
            if (failed) {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(6.dp).size(16.dp)
                        .background(MaterialTheme.colorScheme.error, RoundedCornerShape(8.dp)),
                    Alignment.Center
                ) {
                    Text("!", color = MaterialTheme.colorScheme.onError, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun Tooltip(text: String) = Surface(
    shape = RoundedCornerShape(6.dp),
    color = MaterialTheme.colorScheme.inverseSurface,
    contentColor = MaterialTheme.colorScheme.inverseOnSurface
) {
    Text(text, Modifier.widthIn(max = 360.dp).padding(8.dp), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun SearchField(modifier: Modifier = Modifier) {
    val app = LocalApp.current
    val focusManager = LocalFocusManager.current
    val focusRequester = remember { FocusRequester() }
    val screen = app.navigator.current.screen
    var field by remember { mutableStateOf(TextFieldValue()) }
    var focused by remember { mutableStateOf(false) }
    var suggestions by remember { mutableStateOf(emptyList<String>()) }
    var selected by remember { mutableIntStateOf(-1) }
    // Suggestions are only wanted for what was typed, not for what was put into the field here
    var typed by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(app.searchRequests) {
        if (app.searchRequests > 0) {
            focusRequester.requestFocus()
            field = field.copy(selection = TextRange(0, field.text.length))
        }
    }
    LaunchedEffect(screen) {
        typed = null
        if (focused) focusManager.clearFocus()
        if (screen is Screen.Search) field = TextFieldValue(screen.text, TextRange(screen.text.length))
    }
    LaunchedEffect(typed, focused, app.serviceId) {
        selected = -1
        val text = typed?.trim()
        if (!focused || text == null || text.startsWith("http")) {
            suggestions = emptyList()
            return@LaunchedEffect
        }
        val earlier = withContext(Dispatchers.IO) { app.library.searches(text) }
        suggestions = earlier
        if (text.isEmpty()) return@LaunchedEffect
        delay(200)
        suggestions = (earlier + Extraction.suggestions(app.serviceId, text)).distinct().take(12)
    }

    val submit = { text: String ->
        typed = null
        suggestions = emptyList()
        focusManager.clearFocus()
        app.search(text)
        if (app.navigator.current.screen !is Screen.Search) field = TextFieldValue()
    }
    val content = LocalContentColor.current
    Box(modifier) {
        Row(
            Modifier.fillMaxWidth().height(40.dp)
                .background(content.copy(alpha = if (focused) 0.28f else 0.18f), RoundedCornerShape(20.dp))
                .padding(start = 14.dp, end = 4.dp),
            Arrangement.spacedBy(10.dp),
            Alignment.CenterVertically
        ) {
            AppIcon(Res.drawable.ic_search, null, Modifier.size(20.dp))
            Box(Modifier.weight(1f)) {
                if (field.text.isEmpty()) {
                    Text(
                        "Search or paste a link",
                        color = content.copy(alpha = 0.75f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    field,
                    {
                        if (it.text != field.text) typed = it.text
                        field = it
                    },
                    Modifier.fillMaxWidth().focusRequester(focusRequester)
                        .onFocusChanged {
                            focused = it.isFocused
                            app.typing = it.isFocused
                            if (it.isFocused && field.text.isEmpty()) typed = ""
                        }
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (event.key) {
                                Key.DirectionDown -> selected = (selected + 1).coerceAtMost(suggestions.lastIndex)
                                Key.DirectionUp -> selected = (selected - 1).coerceAtLeast(-1)
                                Key.Enter, Key.NumPadEnter -> submit(suggestions.getOrNull(selected) ?: field.text)
                                Key.Escape -> focusManager.clearFocus()
                                else -> return@onPreviewKeyEvent false
                            }
                            true
                        },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = content),
                    singleLine = true,
                    cursorBrush = SolidColor(content)
                )
            }
            if (field.text.isNotEmpty()) {
                IconAction(Res.drawable.ic_close, "Clear", Modifier.size(32.dp)) {
                    field = TextFieldValue()
                    typed = ""
                    focusRequester.requestFocus()
                }
            }
        }
        DropdownMenu(
            suggestions.isNotEmpty() && focused,
            { suggestions = emptyList() },
            Modifier.width(560.dp),
            // The focus stays in the text field
            properties = PopupProperties(focusable = false)
        ) {
            suggestions.forEachIndexed { index, suggestion ->
                DropdownMenuItem(
                    { Text(suggestion) },
                    { submit(suggestion) },
                    Modifier.background(
                        MaterialTheme.colorScheme.onSurface.copy(alpha = if (index == selected) 0.1f else 0f)
                    )
                )
            }
        }
    }
}

// endregion
