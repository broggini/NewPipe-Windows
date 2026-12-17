/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.ui

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.data.bestFor
import newpipe.desktopapp.generated.resources.Res
import newpipe.desktopapp.generated.resources.ic_more_vert
import newpipe.desktopapp.generated.resources.ic_person
import newpipe.desktopapp.generated.resources.ic_play_arrow
import newpipe.desktopapp.generated.resources.ic_playlist_play
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.stream.StreamInfoItem

// region Formatting

fun formatTime(seconds: Long): String {
    val hours = seconds / 3600
    val minutes = seconds / 60 % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds % 60)
    } else {
        "%d:%02d".format(minutes, seconds % 60)
    }
}

fun formatCount(count: Long): String = when {
    count >= 1_000_000_000 -> "%.1fB".format(Locale.ROOT, count / 1e9)
    count >= 1_000_000 -> "%.1fM".format(Locale.ROOT, count / 1e6)
    count >= 10_000 -> "${count / 1000}K"
    count >= 1_000 -> "%.1fK".format(Locale.ROOT, count / 1e3)
    else -> count.toString()
}.replace(".0", "")

fun plural(count: Long, one: String, many: String = one + "s"): String =
    if (count == 1L) "1 $one" else "${formatCount(count)} $many"

fun formatAge(milliseconds: Long): String {
    val age = Duration.between(Instant.ofEpochMilli(milliseconds), Instant.now())
    val days = age.toDays()
    return when {
        age.isNegative -> formatDate(milliseconds)
        age.toMinutes() < 1 -> "just now"
        age.toHours() < 1 -> "${plural(age.toMinutes(), "minute")} ago"
        days < 1 -> "${plural(age.toHours(), "hour")} ago"
        days < 7 -> "${plural(days, "day")} ago"
        days < 30 -> "${plural(days / 7, "week")} ago"
        days < 365 -> "${plural(days / 30, "month")} ago"
        else -> "${plural(days / 365, "year")} ago"
    }
}

fun formatDate(milliseconds: Long): String = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
    .format(Instant.ofEpochMilli(milliseconds).atZone(ZoneId.systemDefault()))

// endregion
// region Building blocks

@Composable
fun AppIcon(
    icon: DrawableResource,
    description: String?,
    modifier: Modifier = Modifier.size(24.dp),
    tint: Color = androidx.compose.material3.LocalContentColor.current
) = Icon(painterResource(icon), description, modifier, tint)

@Composable
fun IconAction(
    icon: DrawableResource,
    description: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = androidx.compose.material3.LocalContentColor.current,
    onClick: () -> Unit
) = IconButton(onClick, modifier, enabled) {
    AppIcon(icon, description, tint = if (enabled) tint else tint.copy(alpha = 0.38f))
}

/** Switches off the keyboard shortcuts while it has the focus. */
@Composable
fun AppTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None
) {
    val app = LocalApp.current
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { app.typing = false } }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.onFocusChanged { app.typing = it.isFocused },
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        singleLine = true,
        visualTransformation = visualTransformation
    )
}

class MenuEntry(val text: String, val icon: DrawableResource? = null, val onClick: () -> Unit)

@Composable
fun EntriesMenu(expanded: Boolean, entries: List<MenuEntry>, onDismiss: () -> Unit) {
    DropdownMenu(expanded, onDismiss) {
        entries.forEach { entry ->
            DropdownMenuItem(
                text = { Text(entry.text) },
                leadingIcon = entry.icon?.let { { AppIcon(it, null) } },
                onClick = {
                    onDismiss()
                    entry.onClick()
                }
            )
        }
    }
}

@Composable
fun MoreButton(entries: () -> List<MenuEntry>, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        IconAction(Res.drawable.ic_more_vert, "More") { expanded = true }
        if (expanded) EntriesMenu(true, entries()) { expanded = false }
    }
}

@Composable
fun CenterMessage(text: String, modifier: Modifier = Modifier, action: String? = null, onAction: () -> Unit = {}) {
    Column(
        modifier.fillMaxSize().padding(32.dp),
        Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        Alignment.CenterHorizontally
    ) {
        Text(
            text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center
        )
        if (action != null) Button(onAction) { Text(action) }
    }
}

@Composable
fun CenterProgress(modifier: Modifier = Modifier) =
    Box(modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }

@Composable
fun Avatar(url: String?, size: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest),
        Alignment.Center
    ) {
        AppIcon(
            Res.drawable.ic_person,
            null,
            Modifier.size(size * 0.6f),
            MaterialTheme.colorScheme.onSurfaceVariant
        )
        AsyncImage(url, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
fun Thumbnail(
    url: String?,
    modifier: Modifier = Modifier,
    icon: DrawableResource = Res.drawable.ic_play_arrow,
    overlay: @Composable BoxScope.() -> Unit = {}
) {
    Box(
        modifier.aspectRatio(16f / 9).clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
    ) {
        AppIcon(
            icon,
            null,
            Modifier.size(32.dp).align(Alignment.Center),
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        )
        AsyncImage(url, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        overlay()
    }
}

@Composable
private fun BoxScope.Badge(text: String, color: Color = Color.Black.copy(alpha = 0.75f)) {
    Text(
        text,
        Modifier.align(Alignment.BottomEnd).padding(6.dp)
            .background(color, RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 1.dp),
        color = Color.White,
        style = MaterialTheme.typography.labelSmall
    )
}

@Composable
fun VideoThumbnail(video: Video, modifier: Modifier = Modifier) = Thumbnail(video.thumbnailUrl, modifier) {
    when {
        video.isLive -> Badge("LIVE", Color(0xFFCC0000))
        video.duration >= 0 -> Badge(formatTime(video.duration))
    }
    if (video.progress != null && video.duration > 0) {
        val fraction = (video.progress / 1000f / video.duration).coerceIn(0f, 1f)
        Box(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp)
                .background(Color.White.copy(alpha = 0.4f))
        )
        Box(
            Modifier.align(Alignment.BottomStart).fillMaxWidth(fraction).height(3.dp)
                .background(Color(0xFFE53935))
        )
    }
}

// endregion
// region Items

private fun Video.details(): String = listOfNotNull(
    viewCount?.let { if (isLive) "${formatCount(it)} watching" else plural(it, "view") },
    if (uploadDate != null) formatAge(uploadDate) else textualUploadDate
).joinToString(" · ")

/** What can be done with any video. Screens add their own entries. */
fun AppState.videoMenu(video: Video, extra: List<MenuEntry> = emptyList()): List<MenuEntry> = listOfNotNull(
    MenuEntry("Play next") { player.enqueue(listOf(video), next = true) },
    MenuEntry("Add to queue") { player.enqueue(listOf(video)) },
    MenuEntry("Add to playlist…") { addingToPlaylist = listOf(video) },
    if (video.isLive) null else MenuEntry("Download as music") { download(listOf(video)) },
    video.uploaderUrl?.let { url ->
        MenuEntry("Go to channel") { openChannel(video.serviceId, url, video.uploader) }
    },
    MenuEntry("Copy link") { copy(video.url) },
    MenuEntry("Open in browser") { openInBrowser(video.url) }
) + extra

/** Shows the same menu on a right click and with the button that [content] places. */
@Composable
private fun WithContextMenu(entries: () -> List<MenuEntry>, content: @Composable () -> Unit) =
    ContextMenuArea(
        items = { entries().map { ContextMenuItem(it.text, it.onClick) } },
        content = content
    )

@Composable
private fun Card(onClick: () -> Unit, menu: (() -> List<MenuEntry>)?, content: @Composable () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val card = @Composable {
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(
                    if (hovered) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent
                )
                .hoverable(interaction)
                .clickable(onClick = onClick)
                .padding(8.dp)
        ) { content() }
    }
    if (menu != null) WithContextMenu(menu, card) else card()
}

@Composable
private fun CardText(title: String, lines: List<String>, menu: (() -> List<MenuEntry>)?) {
    Row(Modifier.padding(top = 8.dp, start = 4.dp)) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            lines.filter { it.isNotEmpty() }.forEach {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (menu != null) MoreButton(menu, Modifier.size(32.dp))
    }
}

@Composable
fun VideoCard(video: Video, extra: List<MenuEntry> = emptyList(), onClick: (() -> Unit)? = null) {
    val app = LocalApp.current
    val menu = { app.videoMenu(video, extra) }
    Card(onClick ?: { app.watch(video) }, menu) {
        Column {
            VideoThumbnail(video, Modifier.fillMaxWidth())
            CardText(video.title, listOf(video.uploader, video.details()), menu)
        }
    }
}

@Composable
fun PlaylistCard(
    name: String,
    thumbnailUrl: String?,
    count: Long?,
    details: String,
    menu: (() -> List<MenuEntry>)? = null,
    onClick: () -> Unit
) {
    Card(onClick, menu) {
        Column {
            Thumbnail(thumbnailUrl, Modifier.fillMaxWidth(), Res.drawable.ic_playlist_play) {
                Row(
                    Modifier.align(Alignment.BottomStart).fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 8.dp, vertical = 4.dp),
                    Arrangement.spacedBy(6.dp),
                    Alignment.CenterVertically
                ) {
                    AppIcon(Res.drawable.ic_playlist_play, null, Modifier.size(16.dp), Color.White)
                    Text(
                        if (count != null && count >= 0) plural(count, "video") else "Playlist",
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
            CardText(name, listOf(details), menu)
        }
    }
}

@Composable
fun ChannelCard(
    name: String,
    avatarUrl: String?,
    details: String,
    menu: (() -> List<MenuEntry>)? = null,
    onClick: () -> Unit
) {
    Card(onClick, menu) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            Arrangement.spacedBy(8.dp),
            Alignment.CenterHorizontally
        ) {
            Avatar(avatarUrl, 88.dp)
            Text(
                name,
                style = MaterialTheme.typography.titleSmall,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (details.isNotEmpty()) {
                Text(
                    details,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun InfoItemCard(item: InfoItem, onVideoClick: ((Video) -> Unit)? = null) {
    val app = LocalApp.current
    when (item) {
        is StreamInfoItem -> {
            val video = remember(item) { Video(item) }
            VideoCard(video, onClick = onVideoClick?.let { { it(video) } })
        }

        is ChannelInfoItem -> ChannelCard(
            item.name.orEmpty(),
            item.thumbnails.bestFor(88),
            if (item.subscriberCount >= 0) plural(item.subscriberCount, "subscriber") else ""
        ) { app.openChannel(item.serviceId, item.url, item.name.orEmpty()) }

        is PlaylistInfoItem -> PlaylistCard(
            item.name.orEmpty(),
            item.thumbnails.bestFor(200),
            item.streamCount,
            item.uploaderName.orEmpty()
        ) {
            app.navigator.open(Screen.RemotePlaylist(item.serviceId, item.url, item.name.orEmpty()))
        }
    }
}

/** A compact line for the queue and for related videos. */
@Composable
fun VideoRow(
    video: Video,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    extra: List<MenuEntry> = emptyList(),
    leading: @Composable () -> Unit = {},
    onClick: () -> Unit
) {
    val app = LocalApp.current
    val menu = { app.videoMenu(video, extra) }
    WithContextMenu(menu) {
        Row(
            modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .background(
                    if (highlighted) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
                )
                .clickable(onClick = onClick).padding(6.dp),
            Arrangement.spacedBy(10.dp),
            Alignment.CenterVertically
        ) {
            leading()
            VideoThumbnail(video, Modifier.width(136.dp))
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                Text(
                    video.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (highlighted) FontWeight.Bold else null,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                listOf(video.uploader, video.details()).filter { it.isNotEmpty() }.forEach {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            MoreButton(menu, Modifier.size(32.dp))
        }
    }
}

// endregion
// region Grids

val GRID_PADDING = PaddingValues(start = 16.dp, end = 20.dp, top = 8.dp, bottom = 24.dp)

fun LazyGridScope.fullWidth(key: Any? = null, content: @Composable () -> Unit) =
    item(key, span = { GridItemSpan(maxLineSpan) }) { content() }

@Composable
fun ItemGrid(
    modifier: Modifier = Modifier,
    minWidth: Dp = 230.dp,
    onEndReached: (() -> Unit)? = null,
    content: LazyGridScope.() -> Unit
) {
    val state = rememberLazyGridState()
    if (onEndReached != null) {
        LaunchedEffect(state, onEndReached) {
            snapshotFlow {
                val layout = state.layoutInfo
                val last = layout.visibleItemsInfo.lastOrNull()?.index ?: 0
                (last >= layout.totalItemsCount - 8) to layout.totalItemsCount
            }.collect { (atEnd, _) -> if (atEnd) onEndReached() }
        }
    }
    Box(modifier.fillMaxSize()) {
        LazyVerticalGrid(
            GridCells.Adaptive(minWidth),
            Modifier.fillMaxSize(),
            state,
            GRID_PADDING,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            content = content
        )
        VerticalScrollbar(
            rememberScrollbarAdapter(state),
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 4.dp, top = 4.dp, bottom = 4.dp)
        )
    }
}

/** The grid for everything that comes from a service. */
@Composable
fun PagedGrid(
    pager: Pager<InfoItem>,
    modifier: Modifier = Modifier,
    emptyText: String = "Nothing found",
    onVideoClick: ((Video) -> Unit)? = null,
    header: (@Composable () -> Unit)? = null
) {
    val loadMore = remember(pager) { { if (pager.error == null) pager.loadMore() } }
    if (header == null && pager.items.isEmpty()) {
        // Not inside the grid, because it would keep the footer in view when the items arrive
        val error = pager.error
        when {
            error != null -> CenterMessage(error, modifier, "Try again", pager::loadMore)
            pager.loading -> CenterProgress(modifier)
            else -> CenterMessage(emptyText, modifier)
        }
        return
    }
    ItemGrid(modifier, onEndReached = loadMore) {
        if (header != null) fullWidth("header") { header() }
        items(pager.items.size) { InfoItemCard(pager.items[it], onVideoClick) }
        fullWidth("footer") {
            Box(Modifier.fillMaxWidth().height(120.dp), Alignment.Center) {
                val error = pager.error
                when {
                    error != null -> CenterMessage(error, action = "Try again", onAction = pager::loadMore)
                    pager.loading -> CircularProgressIndicator()
                    pager.items.isEmpty() -> CenterMessage(emptyText)
                    else -> Spacer(Modifier)
                }
            }
        }
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) = Text(
    text,
    modifier.padding(start = 8.dp, top = 8.dp, bottom = 4.dp),
    style = MaterialTheme.typography.titleMedium,
    fontWeight = FontWeight.Bold
)

// endregion
