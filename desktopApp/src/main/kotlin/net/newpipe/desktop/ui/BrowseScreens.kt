/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.data.bestFor
import net.newpipe.desktop.extract.Chunk
import net.newpipe.desktop.extract.Extraction
import net.newpipe.sync.ItemKey
import newpipe.desktopapp.generated.resources.Res
import newpipe.desktopapp.generated.resources.ic_playlist_play
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.stream.StreamInfoItem

/** "music_songs" and "New & hot" to something readable. */
private fun readable(id: String): String =
    id.replace('_', ' ').replaceFirstChar { it.uppercase() }

@Composable
private fun Chips(ids: List<String>, selected: String, onSelect: (String) -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        Arrangement.spacedBy(8.dp)
    ) {
        ids.forEach { id ->
            FilterChip(id == selected, { onSelect(id) }, { Text(readable(id)) })
        }
    }
}

@Composable
fun TrendingScreen() {
    val app = LocalApp.current
    val serviceId = app.serviceId
    val kiosks = retain("kiosks$serviceId") {
        Loader(app.scope) { Extraction.kiosks(serviceId) }
    }
    val selected = retain("selected$serviceId") { mutableStateOf("") }
    val pagers = retain("pagers$serviceId") { mutableStateMapOf<String, Pager<InfoItem>>() }

    val ids = kiosks.value
    when {
        kiosks.error != null -> CenterMessage(kiosks.error!!, action = "Try again", onAction = kiosks::reload)
        ids == null -> CenterProgress()
        ids.isEmpty() -> CenterMessage("${serviceName(serviceId)} has no front page. Use the search instead.")
        else -> {
            val id = selected.value.ifEmpty { ids.first() }
            LaunchedEffect(id) {
                pagers.getOrPut(id) { Pager(app.scope) { page -> Extraction.kiosk(serviceId, id, page) } }
            }
            Column(Modifier.fillMaxSize().padding(top = 8.dp)) {
                if (ids.size > 1) Chips(ids, id) { selected.value = it }
                pagers[id]?.let { PagedGrid(it) } ?: CenterProgress()
            }
        }
    }
}

@Composable
fun SearchScreen(screen: Screen.Search) {
    val app = LocalApp.current
    val filters = retain("filters") { Extraction.searchFilters(screen.serviceId) }
    val filter = retain("filter") { mutableStateOf(filters.firstOrNull().orEmpty()) }
    val pagers = retain("pagers") { mutableStateMapOf<String, Pager<InfoItem>>() }
    LaunchedEffect(filter.value) {
        pagers.getOrPut(filter.value) {
            val id = filter.value
            Pager(app.scope) { page -> Extraction.search(screen.serviceId, screen.text, id, page) }
        }
    }
    Column(Modifier.fillMaxSize().padding(top = 8.dp)) {
        Chips(filters, filter.value) { filter.value = it }
        pagers[filter.value]?.let { PagedGrid(it, emptyText = "Nothing found for “${screen.text}”") }
            ?: CenterProgress()
    }
}

@Composable
fun SubscribeButton(serviceId: Int, url: String, name: String, avatarUrl: String?) {
    val app = LocalApp.current
    val key = ItemKey(serviceId, url)
    val subscribed by libraryState(key) { isSubscribed(key) }
    when (subscribed) {
        null -> Unit
        true -> FilledTonalButton({ app.run { app.library.unsubscribe(key) } }) { Text("Subscribed") }
        false -> Button({ app.run { app.library.subscribe(serviceId, url, name, avatarUrl) } }) {
            Text("Subscribe")
        }
    }
}

@Composable
fun ChannelScreen(screen: Screen.Channel) {
    val app = LocalApp.current
    val channel = retain("channel") {
        Loader(app.scope) {
            Extraction.channel(screen.serviceId, screen.url).also { info ->
                app.run { app.library.refreshSubscription(info) }
            }
        }
    }
    val info = channel.value
    if (info == null) {
        channel.error?.let { CenterMessage(it, action = "Try again", onAction = channel::reload) }
            ?: CenterProgress()
        return
    }

    var selected by retain("tab") { mutableIntStateOf(0) }
    val pagers = retain("pagers") { mutableStateMapOf<Int, Pager<InfoItem>>() }
    val tabs = info.tabs
    LaunchedEffect(selected) {
        tabs.getOrNull(selected)?.let { tab ->
            pagers.getOrPut(selected) {
                Pager(app.scope) { page -> Extraction.channelTab(screen.serviceId, tab, page) }
            }
        }
    }

    val header = @Composable {
        Column(Modifier.padding(bottom = 8.dp), Arrangement.spacedBy(12.dp)) {
            info.banners.bestFor(200)?.let {
                AsyncImage(
                    it,
                    null,
                    Modifier.fillMaxWidth().height(140.dp).clip(RoundedCornerShape(12.dp)),
                    contentScale = ContentScale.Crop
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                Arrangement.spacedBy(16.dp),
                Alignment.CenterVertically
            ) {
                Avatar(info.avatars.bestFor(80), 72.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        info.name.orEmpty(),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    if (info.subscriberCount >= 0) {
                        Text(
                            plural(info.subscriberCount, "subscriber"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                OutlinedButton({ app.openInBrowser(info.url) }) { Text("Open in browser") }
                SubscribeButton(info.serviceId, info.url, info.name.orEmpty(), info.avatars.bestFor(80))
            }
            if (tabs.size > 1) {
                PrimaryScrollableTabRow(selected, edgePadding = 8.dp) {
                    tabs.forEachIndexed { index, tab ->
                        Tab(
                            selected == index,
                            { selected = index },
                            text = { Text(readable(tab.contentFilters.firstOrNull().orEmpty())) }
                        )
                    }
                }
            }
        }
    }
    if (tabs.isEmpty()) {
        Column {
            Box(Modifier.padding(16.dp)) { header() }
            CenterMessage("This channel has no content")
        }
    } else {
        pagers[selected]?.let { PagedGrid(it, emptyText = "This tab is empty", header = header) }
    }
}

@Composable
fun RemotePlaylistScreen(screen: Screen.RemotePlaylist) {
    val app = LocalApp.current
    val playlist = retain("playlist") {
        Loader(app.scope) { Extraction.playlist(screen.serviceId, screen.url) }
    }
    val info = playlist.value
    if (info == null) {
        playlist.error?.let { CenterMessage(it, action = "Try again", onAction = playlist::reload) }
            ?: CenterProgress()
        return
    }
    val pager = retain("pager") {
        Pager<InfoItem>(app.scope) { page ->
            if (page == null) {
                Chunk(info.relatedItems, info.nextPage.takeIf { info.hasNextPage() })
            } else {
                Extraction.playlistPage(screen.serviceId, screen.url, page)
            }
        }
    }
    val videos = { pager.items.filterIsInstance<StreamInfoItem>().map { Video(it) } }
    val key = ItemKey(info.serviceId, info.url)
    val bookmarked by libraryState(key) { isBookmarked(key) }

    PagedGrid(
        pager,
        emptyText = "This playlist is empty",
        onVideoClick = { video ->
            // The rest of the playlist is what most people want to see next
            val queue = videos()
            app.watch(queue, queue.indexOfFirst { it.key == video.key }.coerceAtLeast(0))
        }
    ) {
        Row(
            Modifier.fillMaxWidth().padding(8.dp),
            Arrangement.spacedBy(16.dp),
            Alignment.CenterVertically
        ) {
            Thumbnail(info.thumbnails.bestFor(200), Modifier.width(200.dp), Res.drawable.ic_playlist_play)
            Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
                Text(
                    info.name.orEmpty(),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val count = if (info.streamCount >= 0) plural(info.streamCount, "video") else ""
                Text(
                    listOf(info.uploaderName.orEmpty(), count).filter { it.isNotEmpty() }
                        .joinToString(" · "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ app.watch(videos()) }, enabled = pager.items.isNotEmpty()) { Text("Play all") }
                    when (bookmarked) {
                        null -> Unit
                        true -> FilledTonalButton({ app.run { app.library.removeBookmark(key) } }) {
                            Text("Bookmarked")
                        }
                        false -> OutlinedButton({ app.run { app.library.bookmark(info) } }) { Text("Bookmark") }
                    }
                    OutlinedButton({ app.addingToPlaylist = videos() }) { Text("Add to playlist…") }
                    OutlinedButton({ app.download(info) }) { Text("Download all") }
                    info.uploaderUrl?.ifEmpty { null }?.let { url ->
                        OutlinedButton({ app.openChannel(info.serviceId, url, info.uploaderName.orEmpty()) }) {
                            Text("Channel")
                        }
                    }
                }
            }
        }
    }
}
