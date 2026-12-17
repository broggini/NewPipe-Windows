/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.download

import com.sun.jna.platform.win32.KnownFolders
import com.sun.jna.platform.win32.Shell32Util
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import net.newpipe.desktop.data.Video
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.exceptions.ParsingException

enum class AudioFormat(val label: String) {
    /** What YouTube has, so nothing is lost by converting it. */
    M4A("M4A (original quality)"),
    MP3("MP3 (for old devices)");

    val extension = name.lowercase()
}

sealed interface DownloadState {
    data object Waiting : DownloadState

    /** @param progress from 0 to 1, or null while it is unknown */
    data class Running(val progress: Float? = null, val bytesPerSecond: Long? = null) : DownloadState

    /** Writes the tags and the cover, and converts if necessary. */
    data object Finishing : DownloadState

    /** @param existed whether the file was already there before */
    data class Done(val file: Path, val existed: Boolean = false) : DownloadState
    data class Failed(val message: String) : DownloadState
}

data class Download(
    val id: Long,
    val video: Video,
    val format: AudioFormat,
    /** The chosen folder for music. */
    val root: Path,
    /** The name of the folder in [root] for the songs of a playlist. */
    val playlist: String?,
    val trackNumber: Int?,
    val state: DownloadState = DownloadState.Waiting
) {
    val folder: Path get() = if (playlist == null) root else root.resolve(playlist)
    val isActive get() = state !is DownloadState.Done && state !is DownloadState.Failed
}

/** The list of downloads. It is only kept while the app is running, the files are what stays. */
class Downloads(
    private val scope: CoroutineScope,
    private val temporary: Path,
    private val fetch: suspend (Download, Path, (DownloadState) -> Unit) -> Path
) {
    private val list = MutableStateFlow<List<Download>>(emptyList())
    val downloads: StateFlow<List<Download>> get() = list
    val activeCount get() = list.value.count { it.isActive }

    private val jobs = HashMap<Long, Job>()
    private val slots = Semaphore(PARALLEL)
    private var nextId = 0L

    init {
        scope.launch(Dispatchers.IO) { delete(temporary) } // From a run that was interrupted
    }

    /**
     * Must be called in the thread of the interface, like all functions here.
     * @param playlist puts the songs into a folder with this name
     * @param isAlbum whether the order of the songs is the one of an album
     * @return how many songs were added; those that are already in progress are not added again
     */
    fun add(
        videos: List<Video>,
        format: AudioFormat,
        root: Path,
        playlist: String? = null,
        isAlbum: Boolean = false
    ): Int {
        val folder = playlist?.let(::folderName)
        val active = list.value.filter { it.isActive }.mapTo(HashSet()) { Triple(it.video.key, it.format, it.folder) }
        val new = videos.withIndex().filter { !it.value.isLive }.distinctBy { it.value.key }
            .map { (index, video) ->
                Download(nextId++, video, format, root, folder, if (isAlbum) index + 1 else null)
            }
            .filter { active.add(Triple(it.video.key, it.format, it.folder)) }
        list.update { it + new }
        new.forEach(::start)
        return new.size
    }

    fun retry(id: Long) {
        val download = list.value.find { it.id == id && it.state is DownloadState.Failed } ?: return
        setState(id, DownloadState.Waiting)
        start(download.copy(state = DownloadState.Waiting))
    }

    /** Stops the download if it is in progress, and takes it off the list. */
    fun remove(id: Long) {
        jobs.remove(id)?.cancel()
        list.update { all -> all.filter { it.id != id } }
    }

    fun removeFinished() = list.update { all -> all.filter { it.isActive } }

    fun stopAll() = list.value.filter { it.isActive }.forEach { remove(it.id) }

    private fun setState(id: Long, state: DownloadState) =
        list.update { all -> all.map { if (it.id == id) it.copy(state = state) else it } }

    private fun start(download: Download) {
        jobs[download.id] = scope.launch(Dispatchers.IO) {
            slots.withPermit {
                val folder = temporary.resolve("${download.id}")
                try {
                    val existing = findExisting(download)
                    val result = if (existing != null) {
                        DownloadState.Done(existing, existed = true)
                    } else {
                        setState(download.id, DownloadState.Running())
                        Files.createDirectories(folder)
                        DownloadState.Done(fetch(download, folder) { setState(download.id, it) })
                    }
                    setState(download.id, result)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    setState(download.id, DownloadState.Failed(e.message ?: e.javaClass.simpleName))
                } finally {
                    withContext(NonCancellable) { delete(folder) }
                }
            }
        }
    }

    companion object {
        private const val PARALLEL = 2
        private const val SEARCH_DEPTH = 3
        private const val MAX_NAME = 100
        private val FORBIDDEN = Regex("""[<>:"/\\|?*\p{Cntrl}]""")
        private val RESERVED = Regex("""(?i)(con|prn|aux|nul|com\d|lpt\d)(\..*)?""")

        val musicFolder: Path by lazy {
            runCatching { Path.of(Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_Music)) }
                .getOrElse { Path.of(System.getProperty("user.home"), "Music") }
        }

        /** Makes the name of a playlist usable as the name of a folder. */
        fun folderName(name: String): String {
            val usable = name.replace(FORBIDDEN, "_").trim().take(MAX_NAME).trimEnd(' ', '.')
            return when {
                usable.isEmpty() -> "Playlist"
                RESERVED.matches(usable) -> "_$usable"
                else -> usable
            }
        }

        /** The file names contain the id of the video, so songs are found even if the title has changed. */
        fun findExisting(download: Download): Path? {
            if (download.video.serviceId != ServiceList.YouTube.serviceId || !download.root.isDirectory()) return null
            val id = try {
                NewPipe.getService(download.video.serviceId).streamLHFactory.getId(download.video.url)
            } catch (e: ParsingException) {
                return null
            }
            val end = "[$id].${download.format.extension}"
            return try {
                Files.walk(download.root, SEARCH_DEPTH).use { files ->
                    files.filter { it.name.endsWith(end) }.findFirst().orElse(null)
                }
            } catch (e: IOException) {
                null
            } catch (e: java.io.UncheckedIOException) {
                null // A folder that may not be read
            }
        }

        @OptIn(ExperimentalPathApi::class)
        private suspend fun delete(folder: Path) {
            // Windows keeps files locked for a moment after a program was stopped
            repeat(10) {
                if (runCatching { folder.deleteRecursively() }.isSuccess) return
                delay(500)
            }
        }
    }
}
