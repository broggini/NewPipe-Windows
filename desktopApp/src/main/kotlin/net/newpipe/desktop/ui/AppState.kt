/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.WinUser
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.newpipe.desktop.data.AppFolder
import net.newpipe.desktop.data.AppSettings
import net.newpipe.desktop.data.Backup
import net.newpipe.desktop.data.Library
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.download.AudioFormat
import net.newpipe.desktop.download.Downloads
import net.newpipe.desktop.download.MusicFetcher
import net.newpipe.desktop.download.YtDlp
import net.newpipe.desktop.extract.Chunk
import net.newpipe.desktop.extract.Extraction
import net.newpipe.desktop.extract.userMessage
import net.newpipe.desktop.player.PlayerController
import net.newpipe.desktop.sync.SyncManager
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService.LinkType
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

sealed interface Screen {
    data object Trending : Screen
    data object Feed : Screen
    data object Subscriptions : Screen
    data object Playlists : Screen
    data object History : Screen
    data object Downloads : Screen
    data object Settings : Screen
    data object About : Screen
    data object Watch : Screen
    data class Search(val serviceId: Int, val text: String) : Screen
    data class Channel(val serviceId: Int, val url: String, val name: String) : Screen
    data class RemotePlaylist(val serviceId: Int, val url: String, val name: String) : Screen
    data class LocalPlaylist(val uid: Long, val name: String) : Screen
}

/** One entry of the back stack. [retained] survives while other screens are on top of it. */
class StackEntry(val id: Long, val screen: Screen) {
    val retained = HashMap<String, Any>()
}

class Navigator {
    private var nextId = 0L
    val stack = mutableStateListOf(StackEntry(nextId++, Screen.Trending))
    val current: StackEntry get() = stack.last()
    val canGoBack: Boolean get() = stack.size > 1

    /** Opens a screen on top of the current one. */
    fun open(screen: Screen) {
        if (current.screen == screen) return
        // There is only one player, so do not stack several of its screens
        if (screen == Screen.Watch) stack.removeAll { it.screen == Screen.Watch }
        stack.add(StackEntry(nextId++, screen))
    }

    /** Opens a screen of the side bar. */
    fun openRoot(screen: Screen) {
        val entry = stack.first().takeIf { it.screen == screen } ?: StackEntry(nextId++, screen)
        stack.clear()
        stack.add(entry)
    }

    fun back() {
        if (canGoBack) stack.removeAt(stack.lastIndex)
        if (stack.isEmpty()) stack.add(StackEntry(nextId++, Screen.Trending))
    }
}

/** @param playlist the name of the folder for the songs, or null if they do not belong together */
class MusicRequest(val videos: List<Video>, val playlist: String?, val isAlbum: Boolean)

/** Everything the screens need, available as [LocalApp]. */
class AppState(
    val scope: CoroutineScope,
    val settings: AppSettings,
    val library: Library,
    val player: PlayerController,
    val sync: SyncManager,
    val ytDlp: YtDlp = YtDlp(AppFolder.path.resolve("tools")),
    val downloads: Downloads =
        Downloads(scope, AppFolder.path.resolve("downloading"), MusicFetcher(ytDlp)::fetch)
) {
    val navigator = Navigator()
    val snackbar = SnackbarHostState()
    val backup = Backup(library)

    var serviceId by mutableStateOf(settings.serviceId)
        private set
    var fullscreen by mutableStateOf(false)

    /** Increased to move the focus to the search field. */
    var searchRequests by mutableIntStateOf(0)

    /** Keyboard shortcuts are off while a text field has the focus. */
    var typing by mutableStateOf(false)

    /** The videos for which the user is choosing a playlist. */
    var addingToPlaylist by mutableStateOf<List<Video>>(emptyList())

    /** A download that has to wait until the necessary programs are there. */
    var waitingForSetup by mutableStateOf<MusicRequest?>(null)

    /** Whether the user is asked if the window should be closed in spite of unfinished downloads. */
    var confirmingClose by mutableStateOf(false)

    fun selectService(id: Int) {
        serviceId = id
        settings.serviceId = id
    }

    fun message(text: String) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(text, withDismissAction = true, duration = SnackbarDuration.Short)
        }
    }

    /** Runs something that blocks and shows a message if it fails. */
    fun run(success: String? = null, block: suspend () -> Unit): Job = scope.launch {
        try {
            withContext(Dispatchers.IO) { block() }
            success?.let(::message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message(e.userMessage())
        }
    }

    fun watch(video: Video) {
        player.play(video)
        navigator.open(Screen.Watch)
    }

    fun watch(videos: List<Video>, index: Int = 0) {
        player.play(videos, index)
        navigator.open(Screen.Watch)
    }

    fun openChannel(serviceId: Int, url: String?, name: String) {
        if (!url.isNullOrEmpty()) navigator.open(Screen.Channel(serviceId, url, name))
    }

    /** @return whether [text] is a link to something that can be shown here */
    fun openLink(text: String): Boolean {
        val url = text.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        try {
            val service = NewPipe.getServiceByUrl(url)
            when (service.getLinkTypeByUrl(url)) {
                LinkType.STREAM -> {
                    val link = service.streamLHFactory.fromUrl(url).url
                    player.play(Video(service.serviceId, link, link), startTime(url))
                    navigator.open(Screen.Watch)
                }

                LinkType.CHANNEL -> openChannel(
                    service.serviceId,
                    service.channelLHFactory.fromUrl(url).url,
                    ""
                )

                LinkType.PLAYLIST -> navigator.open(
                    Screen.RemotePlaylist(
                        service.serviceId,
                        service.playlistLHFactory.fromUrl(url).url,
                        ""
                    )
                )

                else -> return false
            }
            return true
        } catch (e: ExtractionException) {
            return false
        }
    }

    private fun startTime(url: String): Long? = START_TIME.find(url)?.destructured
        ?.let { (hours, minutes, seconds) ->
            listOf(hours, minutes, seconds).fold(0L) { sum, part -> sum * 60 + (part.toLongOrNull() ?: 0) }
        }
        ?.times(1000)

    fun search(text: String) {
        val query = text.trim()
        if (query.isEmpty() || openLink(query)) return
        if (settings.keepHistory) run { library.addSearch(serviceId, query) }
        val screen = Screen.Search(serviceId, query)
        // Refining a search should not need several clicks to get out of it again
        if (navigator.current.screen is Screen.Search && navigator.canGoBack) navigator.back()
        navigator.open(screen)
    }

    val musicFolder: Path
        get() = settings.musicFolder.ifEmpty { null }?.let { Path.of(it) } ?: Downloads.musicFolder

    fun download(videos: List<Video>, playlist: String? = null) =
        download(MusicRequest(videos, playlist, isAlbum = false))

    fun download(request: MusicRequest) {
        if (!ytDlp.isInstalled || ytDlp.ffmpeg == null) {
            waitingForSetup = request
            return
        }
        val format = AudioFormat.entries.find { it.name == settings.musicFormat } ?: AudioFormat.M4A
        val count = downloads.add(request.videos, format, musicFolder, request.playlist, request.isAlbum)
        message(
            when {
                count == 0 -> "There is nothing new to download"
                request.videos.size == 1 -> "Downloading ${request.videos.single().title}"
                else -> "Downloading ${plural(count.toLong(), "song")}"
            }
        )
    }

    /** Downloads all videos of a playlist, also those that are not shown yet. */
    fun download(playlist: PlaylistInfo) {
        message("Reading the playlist…")
        scope.launch {
            try {
                val items = playlist.relatedItems.toMutableList<InfoItem>()
                var page = playlist.nextPage.takeIf { playlist.hasNextPage() }
                // Mixes of YouTube have no end
                while (page != null && items.size < MAX_PLAYLIST_SIZE) {
                    val chunk = Extraction.playlistPage(playlist.serviceId, playlist.url, page)
                    items += chunk.items
                    page = chunk.next.takeIf { chunk.items.isNotEmpty() }
                }
                val videos = items.filterIsInstance<StreamInfoItem>().map { Video(it) }.take(MAX_PLAYLIST_SIZE)
                val isYouTubeAlbum = "list=OLAK5uy_" in playlist.url
                val name = playlist.name.orEmpty().let { if (isYouTubeAlbum) it.replace(ALBUM_PREFIX, "") else it }
                val isAlbum = isYouTubeAlbum || playlist.serviceId == ServiceList.Bandcamp.serviceId
                download(MusicRequest(videos, name, isAlbum))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message(e.userMessage())
            }
        }
    }

    fun openDownloadFolder() = run {
        val folder = musicFolder
        Files.createDirectories(folder)
        Desktop.getDesktop().open(folder.toFile())
    }

    fun openFile(file: Path) = run {
        if (!file.exists()) throw IOException("the file is not there any more")
        Desktop.getDesktop().open(file.toFile())
    }

    fun showInFolder(file: Path) = run {
        if (!file.exists()) throw IOException("the file is not there any more")
        val arguments = "/select,\"$file\""
        Shell32.INSTANCE.ShellExecute(null, "open", "explorer.exe", arguments, null, WinUser.SW_SHOWNORMAL)
    }

    fun openInBrowser(url: String) {
        // Links come from descriptions and comments: never hand anything but web pages to Windows
        if (!url.startsWith("https://") && !url.startsWith("http://")) return
        runCatching { Desktop.getDesktop().browse(URI(url)) }
            .onFailure { message("The browser could not be opened") }
    }

    fun copy(text: String) {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        message("Copied")
    }

    private companion object {
        const val MAX_PLAYLIST_SIZE = 1000

        /** As in "Album – Name" and "Single – Name", in the language of the app. */
        val ALBUM_PREFIX = Regex("""^\S+ [–-] """)

        /** As in "?t=90", "&t=90s" and "#t=1h2m3s". */
        val START_TIME = Regex("""[?&#](?:t|start)=(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s?)?(?=$|[&#])""")
    }
}

val LocalApp = staticCompositionLocalOf<AppState> { error("No AppState provided") }
val LocalEntry = staticCompositionLocalOf<StackEntry> { error("No StackEntry provided") }

/**
 * Like remember, but the value is kept while other screens are on top of this one.
 *
 * [create] must be noinline: otherwise the Compose compiler remembers the lambdas inside of it, but
 * only in those compositions where it is called, and everything after that ends up in wrong slots.
 */
@Composable
inline fun <reified T : Any> retain(key: String, noinline create: () -> T): T =
    LocalEntry.current.retained.getOrPut(key, create) as T

/** Reads from the library, and again whenever it changes. Null until the first result is there. */
@Composable
fun <T : Any> libraryState(vararg keys: Any?, read: Library.() -> T): State<T?> {
    val library = LocalApp.current.library
    val version by library.version.collectAsState()
    return produceState<T?>(null, version, *keys) {
        value = withContext(Dispatchers.IO) { library.read() }
    }
}

/** A list that is loaded page by page. */
class Pager<T : Any>(
    private val scope: CoroutineScope,
    private val load: suspend (Page?) -> Chunk<T>
) {
    val items = mutableStateListOf<T>()
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var complete by mutableStateOf(false)
        private set
    private var next: Page? = null
    private var job: Job? = null

    init {
        loadMore()
    }

    fun loadMore() {
        if (loading || complete) return
        loading = true
        error = null
        job = scope.launch {
            try {
                val chunk = load(next)
                items.addAll(chunk.items)
                next = chunk.next
                // Some services return empty pages at the end over and over again
                complete = chunk.next == null || chunk.items.isEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.userMessage()
            } finally {
                loading = false
            }
        }
    }

    fun reload() {
        job?.cancel()
        items.clear()
        next = null
        complete = false
        loading = false
        loadMore()
    }
}

/** Something that is loaded once. */
class Loader<T : Any>(private val scope: CoroutineScope, private val load: suspend () -> T) {
    var value by mutableStateOf<T?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    init {
        reload()
    }

    fun reload() {
        error = null
        scope.launch {
            try {
                value = load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.userMessage()
            }
        }
    }
}

fun serviceName(id: Int): String = Extraction.services.find { it.serviceId == id }?.serviceInfo?.name.orEmpty()
