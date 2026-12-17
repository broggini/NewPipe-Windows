/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.ui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.data.bestFor
import net.newpipe.desktop.extract.Chunk
import net.newpipe.desktop.extract.Extraction
import net.newpipe.desktop.player.PlayerState
import newpipe.desktopapp.generated.resources.Res
import newpipe.desktopapp.generated.resources.ic_close
import newpipe.desktopapp.generated.resources.ic_file_download
import newpipe.desktopapp.generated.resources.ic_heart
import newpipe.desktopapp.generated.resources.ic_pin
import newpipe.desktopapp.generated.resources.ic_playlist_add
import newpipe.desktopapp.generated.resources.ic_public
import newpipe.desktopapp.generated.resources.ic_share
import newpipe.desktopapp.generated.resources.ic_shuffle
import newpipe.desktopapp.generated.resources.ic_thumb_up
import org.jetbrains.compose.resources.DrawableResource
import org.schabi.newpipe.extractor.comments.CommentsInfoItem
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

private val TWO_COLUMNS_WIDTH = 980.dp
private val SIDE_WIDTH = 400.dp
private const val COLLAPSED_LINES = 4

@Composable
fun WatchScreen() {
    val app = LocalApp.current
    val state by app.player.state.collectAsState()
    val video = state.current
    if (video == null) {
        CenterMessage("Nothing is being played")
        return
    }
    val info = state.info
    val key = "${video.key}"
    // Comments are not loaded before someone scrolls down to them
    var wanted by retain("wanted$key") { mutableStateOf(false) }
    val comments = if (wanted && info != null) {
        retain("comments$key") {
            Pager(app.scope) { page ->
                Extraction.comments(info.serviceId, info.url, page) ?: Chunk(emptyList(), null)
            }
        }
    } else {
        null
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val twoColumns = maxWidth >= TWO_COLUMNS_WIDTH
        val mainWidth = if (twoColumns) maxWidth - SIDE_WIDTH else maxWidth
        val playerHeight = minOf((mainWidth - 32.dp) * 9 / 16, maxHeight * 0.8f)
        Row {
            Column(Modifier.width(mainWidth)) {
                MainColumn(video, state, playerHeight, comments, { wanted = true }) {
                    if (!twoColumns) side(app, state)
                }
            }
            if (twoColumns) {
                LazyColumn(
                    Modifier.fillMaxHeight().width(SIDE_WIDTH),
                    contentPadding = PaddingValues(end = 12.dp, top = 12.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) { side(app, state) }
            }
        }
    }
}

@Composable
private fun MainColumn(
    video: Video,
    state: PlayerState,
    playerHeight: Dp,
    comments: Pager<CommentsInfoItem>?,
    onCommentsVisible: () -> Unit,
    side: LazyListScope.() -> Unit
) {
    val app = LocalApp.current
    val info = state.info
    // Every video starts at the top
    val listState = remember(video.key) { androidx.compose.foundation.lazy.LazyListState() }
    OnEndReached(listState, comments)
    Box {
        LazyColumn(
            Modifier.fillMaxSize(),
            listState,
            PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item("player") {
                PlayerView(Modifier.fillMaxWidth().height(playerHeight).clip(MaterialTheme.shapes.medium))
            }
            item("title") {
                SelectionContainer {
                    Text(
                        video.title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            if (info == null) return@LazyColumn
            item("actions") { ChannelAndActions(info) }
            item("description") { DescriptionBox(info) }
            side()
            item("comments") {
                LaunchedEffect(video.key) { onCommentsVisible() }
                SectionTitle("Comments")
            }
            if (comments != null) {
                items(comments.items.size) { CommentView(info, comments.items[it]) }
                item("commentsEnd") {
                    Box(Modifier.fillMaxWidth().height(100.dp), Alignment.Center) {
                        val error = comments.error
                        when {
                            error != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(error, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                TextButton(comments::loadMore) { Text("Try again") }
                            }

                            comments.loading -> CircularProgressIndicator()
                            comments.items.isEmpty() -> Text(
                                "There are no comments, or they are turned off",
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
        VerticalScrollbar(
            rememberScrollbarAdapter(listState),
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(4.dp)
        )
    }
}

@Composable
private fun OnEndReached(state: androidx.compose.foundation.lazy.LazyListState, pager: Pager<*>?) {
    if (pager == null) return
    LaunchedEffect(state, pager) {
        androidx.compose.runtime.snapshotFlow {
            val layout = state.layoutInfo
            ((layout.visibleItemsInfo.lastOrNull()?.index ?: 0) >= layout.totalItemsCount - 4) to
                layout.totalItemsCount
        }.collect { (atEnd, _) -> if (atEnd && pager.error == null) pager.loadMore() }
    }
}

// region Below the video

@Composable
private fun ActionButton(icon: DrawableResource, text: String, onClick: () -> Unit) =
    FilledTonalButton(onClick, contentPadding = PaddingValues(horizontal = 14.dp)) {
        AppIcon(icon, null, Modifier.size(18.dp))
        Text(text, Modifier.padding(start = 8.dp))
    }

@Composable
private fun ChannelAndActions(info: StreamInfo) {
    val app = LocalApp.current
    val uploader = info.uploaderName.orEmpty()
    FlowRow(
        Modifier.fillMaxWidth(),
        Arrangement.spacedBy(16.dp),
        Arrangement.spacedBy(8.dp),
        Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f).width(260.dp).clip(MaterialTheme.shapes.medium)
                .clickable { app.openChannel(info.serviceId, info.uploaderUrl, uploader) }.padding(4.dp),
            Arrangement.spacedBy(12.dp),
            Alignment.CenterVertically
        ) {
            Avatar(info.uploaderAvatars.bestFor(48), 44.dp)
            Column(Modifier.weight(1f)) {
                Text(
                    uploader,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (info.uploaderSubscriberCount >= 0) {
                    Text(
                        plural(info.uploaderSubscriberCount, "subscriber"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            info.uploaderUrl?.ifEmpty { null }?.let {
                SubscribeButton(info.serviceId, it, uploader, info.uploaderAvatars.bestFor(80))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton(Res.drawable.ic_playlist_add, "Save") { app.addingToPlaylist = listOf(Video(info)) }
            if (!Video(info).isLive) {
                ActionButton(Res.drawable.ic_file_download, "Download") { app.download(listOf(Video(info))) }
            }
            ActionButton(Res.drawable.ic_share, "Copy link") { app.copy(info.url) }
            ActionButton(Res.drawable.ic_public, "Browser") { app.openInBrowser(info.url) }
        }
    }
}

@Composable
private fun DescriptionBox(info: StreamInfo) {
    var expanded by remember(info) { mutableStateOf(false) }
    val text = rememberRichText(info.description)
    var overflows by remember(info) { mutableStateOf(false) }
    Surface(
        Modifier.fillMaxWidth(),
        MaterialTheme.shapes.medium,
        MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
            val date = info.uploadDate?.offsetDateTime()?.toInstant()?.toEpochMilli()?.let(::formatDate)
                ?: info.textualUploadDate
            Row(Modifier, Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                val facts = listOfNotNull(
                    info.viewCount.takeIf { it >= 0 }?.let { "%,d views".format(it) },
                    date
                )
                facts.forEach { Text(it, fontWeight = FontWeight.Bold) }
                if (info.likeCount >= 0) {
                    Row(Modifier, Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
                        AppIcon(Res.drawable.ic_thumb_up, "Likes", Modifier.size(16.dp))
                        Text(formatCount(info.likeCount), fontWeight = FontWeight.Bold)
                    }
                }
            }
            if (text.isNotEmpty()) {
                SelectionContainer {
                    Text(
                        text,
                        maxLines = if (expanded) Int.MAX_VALUE else COLLAPSED_LINES,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow },
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                if (overflows) {
                    TextButton({ expanded = !expanded }) { Text(if (expanded) "Show less" else "Show more") }
                }
            }
        }
    }
}

@Composable
private fun CommentView(info: StreamInfo, comment: CommentsInfoItem, isReply: Boolean = false) {
    val app = LocalApp.current
    val replies = comment.replies
    var pager by remember(comment) { mutableStateOf<Pager<CommentsInfoItem>?>(null) }
    Row(
        Modifier.fillMaxWidth().padding(start = if (isReply) 0.dp else 4.dp),
        Arrangement.spacedBy(12.dp)
    ) {
        val openChannel = {
            app.openChannel(comment.serviceId, comment.uploaderUrl, comment.uploaderName.orEmpty())
        }
        Avatar(
            comment.uploaderAvatars.bestFor(40),
            if (isReply) 28.dp else 40.dp,
            Modifier.clickable(onClick = openChannel)
        )
        Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
            Row(Modifier, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                if (comment.isPinned) AppIcon(Res.drawable.ic_pin, "Pinned", Modifier.size(14.dp))
                Text(
                    comment.uploaderName.orEmpty(),
                    Modifier.clickable(onClick = openChannel),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    comment.textualUploadDate.orEmpty(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            SelectionContainer {
                Text(rememberRichText(comment.commentText), style = MaterialTheme.typography.bodyMedium)
            }
            Row(Modifier, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                if (comment.likeCount >= 0) {
                    AppIcon(Res.drawable.ic_thumb_up, "Likes", Modifier.size(14.dp))
                    Text(formatCount(comment.likeCount.toLong()), style = MaterialTheme.typography.labelMedium)
                }
                if (comment.isHeartedByUploader) {
                    AppIcon(Res.drawable.ic_heart, "Liked by the channel", Modifier.size(14.dp), Color(0xFFE53935))
                }
                if (replies != null && pager == null) {
                    TextButton({
                        pager = Pager(app.scope) { page ->
                            Extraction.comments(info.serviceId, info.url, page ?: replies)
                                ?: Chunk(emptyList(), null)
                        }
                    }) {
                        val count = comment.replyCount
                        Text(if (count > 0) plural(count.toLong(), "reply", "replies") else "Show replies")
                    }
                }
            }
            pager?.let { loaded ->
                loaded.items.forEach { CommentView(info, it, isReply = true) }
                when {
                    loaded.loading -> CircularProgressIndicator(Modifier.size(24.dp))
                    loaded.error != null -> TextButton(loaded::loadMore) { Text("${loaded.error} – try again") }
                    !loaded.complete -> TextButton(loaded::loadMore) { Text("More replies") }
                }
            }
        }
    }
}

// endregion
// region Queue and related videos

private fun LazyListScope.side(app: AppState, state: PlayerState) {
    if (state.queue.size > 1) {
        item("queue") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Queue (${state.index + 1} of ${state.queue.size})", Modifier.weight(1f))
                RepeatButton(
                    state.repeat,
                    MaterialTheme.colorScheme.onSurfaceVariant,
                    MaterialTheme.colorScheme.primary
                )
                IconAction(Res.drawable.ic_shuffle, "Shuffle") { app.player.shuffle() }
                IconAction(Res.drawable.ic_playlist_add, "Save as playlist") { app.addingToPlaylist = state.queue }
            }
        }
        items(state.queue.size) { index ->
            VideoRow(
                state.queue[index],
                highlighted = index == state.index,
                leading = {
                    IconAction(Res.drawable.ic_close, "Remove from queue", Modifier.size(24.dp)) {
                        app.player.removeFromQueue(index)
                    }
                }
            ) { app.player.jumpTo(index) }
        }
    }
    val related = state.info?.relatedItems.orEmpty().filterIsInstance<StreamInfoItem>()
    if (related.isNotEmpty()) {
        item("related") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Related", Modifier.weight(1f))
                var autoplay by remember { mutableStateOf(app.settings.autoplayRelated) }
                Text("Autoplay", style = MaterialTheme.typography.labelLarge)
                Switch(
                    autoplay,
                    {
                        autoplay = it
                        app.settings.autoplayRelated = it
                    },
                    Modifier.padding(start = 8.dp)
                )
            }
        }
        items(related.size) { index ->
            val video = remember(related[index]) { Video(related[index]) }
            VideoRow(video) { app.watch(video) }
        }
    }
}

// endregion
