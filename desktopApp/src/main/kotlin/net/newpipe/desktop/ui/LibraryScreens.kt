/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.ui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import net.newpipe.app.composable.ReorderableItem
import net.newpipe.app.composable.rememberReorderableListState
import net.newpipe.desktop.data.LocalPlaylist
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.extract.Extraction
import net.newpipe.sync.ItemKey
import newpipe.desktopapp.generated.resources.Res
import newpipe.desktopapp.generated.resources.ic_add
import newpipe.desktopapp.generated.resources.ic_drag_handle
import newpipe.desktopapp.generated.resources.ic_playlist_play
import newpipe.desktopapp.generated.resources.ic_refresh

@Composable
fun Header(title: String, actions: @Composable () -> Unit = {}) {
    // The buttons move below the title if there is not enough space
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
        Arrangement.spacedBy(8.dp),
        Arrangement.spacedBy(4.dp),
        Alignment.CenterVertically
    ) {
        Text(
            title,
            Modifier.weight(1f).width(220.dp),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )
        Row(Modifier, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) { actions() }
    }
}

@Composable
fun FeedScreen() {
    val app = LocalApp.current
    val videos by libraryState { feed() }
    val hasSubscriptions by libraryState { subscriptions().isNotEmpty() }
    var progress by retain("progress") { mutableStateOf<Pair<Int, Int>?>(null) }

    val update = {
        if (progress == null) {
            progress = 0 to 0
            app.run {
                try {
                    val failed = Extraction.updateFeed(app.library, app.settings.fastFeed) { done, total ->
                        progress = done to total
                    }
                    if (failed.isNotEmpty()) {
                        app.message(
                            if (failed.size == 1) {
                                "${failed.single().name} could not be loaded"
                            } else {
                                "${failed.size} channels could not be loaded"
                            }
                        )
                    }
                } finally {
                    progress = null
                }
            }
        }
    }
    LaunchedEffect(Unit) { if (isFirstTime()) update() }
    val loaded = videos ?: return CenterProgress()

    Column(Modifier.fillMaxSize()) {
        progress?.let { (done, total) ->
            LinearProgressIndicator(
                { if (total == 0) 0f else done.toFloat() / total },
                Modifier.fillMaxWidth()
            )
        }
        ItemGrid {
            fullWidth("header") {
                Header("What's new") {
                    progress?.let { (done, total) ->
                        if (total > 0) Text("$done of $total channels", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconAction(Res.drawable.ic_refresh, "Refresh", enabled = progress == null) { update() }
                }
            }
            items(loaded.size, { loaded[it].key.toString() }) { VideoCard(loaded[it]) }
            if (loaded.isEmpty() && progress == null) {
                fullWidth("empty") {
                    CenterMessage(
                        if (hasSubscriptions == true) {
                            "Nothing new in the last weeks"
                        } else {
                            "New videos of the channels you subscribe to appear here"
                        },
                        Modifier.heightIn(min = 300.dp)
                    )
                }
            }
        }
    }
}

private val refreshedOnce = java.util.concurrent.atomic.AtomicBoolean()

/** The feed is refreshed automatically only once, when it is opened for the first time. */
private fun isFirstTime() = refreshedOnce.compareAndSet(false, true)

@Composable
fun SubscriptionsScreen() {
    val app = LocalApp.current
    val subscriptions by libraryState { subscriptions() }
    var filter by retain("filter") { mutableStateOf("") }
    val shown = subscriptions?.filter { it.name.contains(filter, ignoreCase = true) } ?: return CenterProgress()

    if (subscriptions!!.isEmpty()) {
        CenterMessage(
            "You have no subscriptions yet.\n\nImport a backup of NewPipe for Android or sign in to " +
                "your online profile in the settings, or search for channels you like.",
            action = "Open settings",
            onAction = { app.navigator.openRoot(Screen.Settings) }
        )
        return
    }
    ItemGrid(minWidth = 150.dp) {
        fullWidth("header") {
            Header("Subscriptions (${subscriptions!!.size})") {
                AppTextField(filter, { filter = it }, "Filter")
            }
        }
        items(shown.size, { shown[it].uid }) { index ->
            val channel = shown[index]
            ChannelCard(
                channel.name,
                channel.avatarUrl,
                "",
                menu = {
                    listOf(
                        MenuEntry("Unsubscribe") {
                            app.run("Unsubscribed from ${channel.name}") {
                                app.library.unsubscribe(ItemKey(channel.serviceId, channel.url))
                            }
                        },
                        MenuEntry("Copy link") { app.copy(channel.url) },
                        MenuEntry("Open in browser") { app.openInBrowser(channel.url) }
                    )
                }
            ) { app.openChannel(channel.serviceId, channel.url, channel.name) }
        }
    }
}

// region Playlists

@Composable
fun NameDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { AppTextField(name, { name = it }, "Name", Modifier.fillMaxWidth()) },
        confirmButton = {
            Button(
                {
                    onConfirm(name.trim())
                    onDismiss()
                },
                enabled = name.isNotBlank()
            ) { Text(confirm) }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) =
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            Button({
                onConfirm()
                onDismiss()
            }) { Text(confirm) }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } }
    )

/** Shown by the app for [AppState.addingToPlaylist]. */
@Composable
fun AddToPlaylistDialog(videos: List<Video>, onDismiss: () -> Unit) {
    val app = LocalApp.current
    val playlists by libraryState { playlists() }
    var creating by remember { mutableStateOf(false) }
    if (creating) {
        NameDialog("New playlist", "", "Create", onDismiss) { name ->
            app.run("Added to $name") { app.library.createPlaylist(name, videos) }
        }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (videos.size == 1) "Add to playlist" else "Add ${videos.size} videos to playlist") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                item {
                    Row(
                        Modifier.fillMaxWidth().clickable { creating = true }.padding(12.dp),
                        Arrangement.spacedBy(12.dp),
                        Alignment.CenterVertically
                    ) {
                        AppIcon(Res.drawable.ic_add, null)
                        Text("New playlist")
                    }
                }
                val existing = playlists.orEmpty()
                items(existing.size) { index ->
                    val playlist = existing[index]
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            app.run("Added to ${playlist.name}") {
                                app.library.addToPlaylist(playlist.uid, videos)
                            }
                            onDismiss()
                        }.padding(12.dp),
                        Arrangement.spacedBy(12.dp),
                        Alignment.CenterVertically
                    ) {
                        AppIcon(Res.drawable.ic_playlist_play, null)
                        Text(playlist.name, Modifier.weight(1f))
                        Text(
                            playlist.videoCount.toString(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("Cancel") } }
    )
}

@Composable
fun PlaylistsScreen() {
    val app = LocalApp.current
    val playlists by libraryState { playlists() }
    val bookmarks by libraryState { bookmarks() }
    var creating by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<LocalPlaylist?>(null) }
    var deleting by remember { mutableStateOf<LocalPlaylist?>(null) }

    if (creating) {
        NameDialog("New playlist", "", "Create", { creating = false }) { name ->
            app.run { app.library.createPlaylist(name) }
        }
    }
    renaming?.let { playlist ->
        NameDialog("Rename playlist", playlist.name, "Rename", { renaming = null }) { name ->
            app.run { app.library.renamePlaylist(playlist.uid, name) }
        }
    }
    deleting?.let { playlist ->
        ConfirmDialog(
            "Delete playlist?",
            "“${playlist.name}” will be deleted here and, if you are signed in, on all your devices.",
            "Delete",
            { deleting = null }
        ) { app.run { app.library.deletePlaylist(playlist.uid) } }
    }

    val own = playlists ?: return CenterProgress()
    val remote = bookmarks ?: return CenterProgress()
    ItemGrid {
        fullWidth("header") {
            Header("Playlists") { OutlinedButton({ creating = true }) { Text("New playlist") } }
        }
        items(own.size, { "local${own[it].uid}" }) { index ->
            val playlist = own[index]
            PlaylistCard(
                playlist.name,
                playlist.thumbnailUrl,
                playlist.videoCount.toLong(),
                "",
                menu = {
                    listOf(
                        MenuEntry("Rename…") { renaming = playlist },
                        MenuEntry("Delete…") { deleting = playlist }
                    )
                }
            ) { app.navigator.open(Screen.LocalPlaylist(playlist.uid, playlist.name)) }
        }
        if (own.isEmpty() && remote.isEmpty()) {
            fullWidth("empty") {
                CenterMessage("You have no playlists yet", Modifier.heightIn(min = 300.dp))
            }
        }
        if (remote.isNotEmpty()) {
            fullWidth("bookmarks") { SectionTitle("Bookmarked playlists") }
            items(remote.size, { "remote${remote[it].uid}" }) { index ->
                val playlist = remote[index]
                PlaylistCard(
                    playlist.name,
                    playlist.thumbnailUrl,
                    playlist.videoCount,
                    playlist.uploader.orEmpty(),
                    menu = {
                        listOf(
                            MenuEntry("Remove bookmark") {
                                app.run { app.library.removeBookmark(ItemKey(playlist.serviceId, playlist.url)) }
                            },
                            MenuEntry("Copy link") { app.copy(playlist.url) },
                            MenuEntry("Open in browser") { app.openInBrowser(playlist.url) }
                        )
                    }
                ) {
                    app.navigator.open(Screen.RemotePlaylist(playlist.serviceId, playlist.url, playlist.name))
                }
            }
        }
    }
}

/** A playlist may contain the same video twice, so the key of an entry includes its occurrence. */
private data class Entry(val key: String, val video: Video)

private fun List<Video>.toEntries(): List<Entry> {
    val seen = HashMap<ItemKey, Int>()
    return map { video ->
        val count = seen.merge(video.key, 1, Int::plus)
        Entry("${video.key}#$count", video)
    }
}

@Composable
fun LocalPlaylistScreen(screen: Screen.LocalPlaylist) {
    val app = LocalApp.current
    val stored by libraryState(screen.uid) { playlistVideos(screen.uid) }
    val name by libraryState(screen.uid) { playlists().find { it.uid == screen.uid }?.name.orEmpty() }
    var entries by remember { mutableStateOf<List<Entry>?>(null) }
    LaunchedEffect(stored) { stored?.let { entries = it.toEntries() } }

    val reorder = rememberReorderableListState(onMove = { from, to ->
        val list = entries.orEmpty()
        val fromIndex = list.indexOfFirst { it.key == from }
        val toIndex = list.indexOfFirst { it.key == to }
        if (fromIndex >= 0 && toIndex >= 0) {
            entries = list.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
        }
    })
    // Save the new order when the mouse button is released
    LaunchedEffect(reorder.draggingKey) {
        val videos = entries?.map { it.video } ?: return@LaunchedEffect
        if (reorder.draggingKey == null && stored != null && videos != stored) {
            app.run { app.library.setPlaylistVideos(screen.uid, videos) }
        }
    }

    val list = entries ?: return CenterProgress()
    val videos = list.map { it.video }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            reorder.lazyListState,
            GRID_PADDING,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            item("header", contentType = "header") {
                Header(name ?: screen.name) {
                    val total = videos.sumOf { it.duration.coerceAtLeast(0) }
                    Text(
                        "${plural(videos.size.toLong(), "video")} · ${formatTime(total)}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.padding(4.dp))
                    Button({ app.watch(videos) }, enabled = videos.isNotEmpty()) { Text("Play all") }
                    OutlinedButton({ app.watch(videos.shuffled()) }, enabled = videos.isNotEmpty()) {
                        Text("Shuffle")
                    }
                    OutlinedButton({ app.download(videos, name ?: screen.name) }, enabled = videos.isNotEmpty()) {
                        Text("Download all")
                    }
                }
            }
            if (videos.isEmpty()) {
                item("empty") {
                    CenterMessage(
                        "This playlist is empty. Use “Add to playlist” in the menu of any video.",
                        Modifier.heightIn(min = 300.dp)
                    )
                }
            }
            itemsIndexed(list, { _, entry -> entry.key }, { _, _ -> "video" }) { index, entry ->
                ReorderableItem(reorder, entry.key) { handle ->
                    VideoRow(
                        entry.video,
                        extra = listOf(
                            MenuEntry("Remove from playlist") {
                                app.run {
                                    app.library.setPlaylistVideos(
                                        screen.uid,
                                        videos.filterIndexed { i, _ -> i != index }
                                    )
                                }
                            }
                        ),
                        leading = { AppIcon(Res.drawable.ic_drag_handle, "Drag to move", handle) }
                    ) { app.watch(videos, index) }
                }
            }
        }
        VerticalScrollbar(
            rememberScrollbarAdapter(reorder.lazyListState),
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(4.dp)
        )
    }
}

// endregion

@Composable
fun HistoryScreen() {
    val app = LocalApp.current
    val videos by libraryState { history() }
    var clearing by remember { mutableStateOf(false) }
    if (clearing) {
        ConfirmDialog(
            "Clear history?",
            "Watched videos, playback positions and searches will be deleted on this computer.",
            "Clear",
            { clearing = false }
        ) { app.run { app.library.clearHistory() } }
    }
    val loaded = videos ?: return CenterProgress()
    if (loaded.isEmpty()) {
        CenterMessage(
            if (app.settings.keepHistory) "Videos you watch appear here" else "The history is turned off in the settings"
        )
        return
    }
    ItemGrid {
        fullWidth("header") {
            Header("History") { OutlinedButton({ clearing = true }) { Text("Clear history…") } }
        }
        items(loaded.size, { loaded[it].key.toString() }) { index ->
            val video = loaded[index]
            VideoCard(
                video,
                extra = listOf(
                    MenuEntry("Remove from history") {
                        app.run { app.library.removeFromHistory(video.key) }
                    }
                )
            )
        }
    }
}
