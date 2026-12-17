/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.download.AudioFormat
import net.newpipe.desktop.download.Download
import net.newpipe.desktop.download.DownloadState
import net.newpipe.desktop.download.Downloads
import net.newpipe.desktop.download.MusicFetcher
import net.newpipe.desktop.download.MusicFetcher.Event
import org.schabi.newpipe.extractor.stream.StreamType

class DownloadsTest {
    private val folder: Path = Files.createTempDirectory("newpipe-downloads-test")
    private val music = folder.resolve("music").createDirectories()
    private val temporary = folder.resolve("temporary")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        scope.cancel()
        folder.deleteRecursively()
    }

    private fun downloads(fetch: suspend (Download, Path, (DownloadState) -> Unit) -> Path) =
        Downloads(scope, temporary, fetch)

    private suspend fun Downloads.await(condition: (List<Download>) -> Boolean): List<Download> =
        withTimeout(10_000) { downloads.first(condition) }

    /** Ids of YouTube have eleven characters. */
    private fun song(number: Int) = video("song%07d".format(number))

    @Test
    fun onlyTwoSongsAreLoadedAtOnceAndDuplicatesOnlyOnce() = runBlocking {
        val running = AtomicInteger()
        val most = AtomicInteger()
        val downloads = downloads { download, _, _ ->
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            delay(50)
            running.decrementAndGet()
            download.folder.resolve("${download.trackNumber}.m4a")
        }
        val live = song(9).copy(streamType = StreamType.LIVE_STREAM)
        val songs = listOf(song(1), song(2), song(1), live, song(3), song(4))
        assertEquals(4, downloads.add(songs, AudioFormat.M4A, music, "AC/DC: Live?", isAlbum = true))
        assertEquals(0, downloads.add(songs, AudioFormat.M4A, music, "AC/DC: Live?", isAlbum = true))

        val done = downloads.await { list -> list.none { it.isActive } }
        assertEquals(2, most.get())
        val files = done.map { (it.state as DownloadState.Done).file.fileName.toString() }
        assertEquals(listOf("1.m4a", "2.m4a", "5.m4a", "6.m4a"), files)
        assertEquals(music.resolve("AC_DC_ Live_"), done.first().folder)
    }

    @Test
    fun songsThatAreAlreadyThereAreFound() = runBlocking {
        val file = music.resolve("Old title [song0000001].m4a").apply { writeText("") }
        val downloads = downloads { _, _, _ -> music.resolve("new.mp3") }
        downloads.add(listOf(song(1)), AudioFormat.M4A, music, "Playlist")
        downloads.add(listOf(song(1)), AudioFormat.MP3, music, "Playlist")
        val (first, second) = downloads.await { list -> list.none { it.isActive } }
        assertEquals(DownloadState.Done(file, existed = true), first.state)
        assertEquals(DownloadState.Done(music.resolve("new.mp3")), second.state)
    }

    @Test
    fun failedDownloadsCanBeRepeated() = runBlocking {
        val attempts = AtomicInteger()
        val downloads = downloads { _, _, _ ->
            if (attempts.incrementAndGet() == 1) throw IOException("No connection")
            music.resolve("song.m4a")
        }
        downloads.add(listOf(song(1)), AudioFormat.M4A, music)
        val failed = downloads.await { list -> list.none { it.isActive } }.single()
        assertEquals(DownloadState.Failed("No connection"), failed.state)

        downloads.retry(failed.id)
        assertIs<DownloadState.Done>(downloads.await { list -> list.none { it.isActive } }.single().state)
        downloads.removeFinished()
        assertTrue(downloads.downloads.value.isEmpty())
    }

    @Test
    fun stoppedDownloadsLeaveNothingBehind() = runBlocking {
        val started = CompletableDeferred<Path>()
        val downloads = downloads { _, folder, _ ->
            folder.resolve("song.part").writeText("half")
            started.complete(folder)
            awaitCancellation()
        }
        downloads.add(listOf(song(1)), AudioFormat.M4A, music)
        val unfinished = withTimeout(10_000) { started.await() }
        assertTrue(unfinished.exists())
        downloads.stopAll()
        assertTrue(downloads.downloads.value.isEmpty())
        withTimeout(10_000) { while (unfinished.exists()) delay(20) }
    }

    @Test
    fun playlistNamesBecomeFolderNames() {
        assertEquals("Rock _ Pop", Downloads.folderName(" Rock / Pop.. "))
        assertEquals("Für Élise ♫ 音楽", Downloads.folderName("Für Élise ♫ 音楽"))
        assertEquals("_CON", Downloads.folderName("CON"))
        assertEquals("_nul.txt", Downloads.folderName("nul.txt"))
        assertEquals("Playlist", Downloads.folderName("..."))
        assertEquals("_.._x", Downloads.folderName("\\..\\x"))
        assertEquals(100, Downloads.folderName("a".repeat(300)).length)
    }

    @Test
    fun theOutputIsUnderstood() {
        assertEquals(
            Event.Progress(DownloadState.Running(0.25f, 1000)),
            MusicFetcher.parse("@progress|250|1000|1000.7")
        )
        assertEquals(Event.Progress(DownloadState.Running(null, null)), MusicFetcher.parse("@progress|250|NA|NA"))
        assertEquals(Event.Downloaded, MusicFetcher.parse("@downloaded"))
        assertEquals(Event.Finished(Path.of("C:\\a|b.m4a".replace('|', '_'))), MusicFetcher.parse("@finished|C:\\a_b.m4a"))
        assertEquals(
            Event.Error("This video is unavailable"),
            MusicFetcher.parse("ERROR: [youtube] xxxxxxxxxxx: This video is unavailable")
        )
        assertEquals(
            Event.Error("Sign in to confirm you’re not a bot"),
            MusicFetcher.parse(
                "ERROR: [youtube] abc: Sign in to confirm you’re not a bot. Use --cookies-from-browser or " +
                    "--cookies for the authentication. See  https://github.com/yt-dlp/yt-dlp/wiki/FAQ"
            )
        )
        assertNull(MusicFetcher.parse("WARNING: something"))
    }

    @Test
    fun theLinkIsNeverTakenForAnOption() {
        val odd = Video(0, "--exec=calc", "")
        val download = Download(1, odd, AudioFormat.MP3, music, null, 7)
        val arguments = MusicFetcher.arguments(download, temporary, Path.of("ffmpeg.exe"), null)
        assertEquals(listOf("--", "--exec=calc"), arguments.takeLast(2))
        assertContains(arguments, "%(track_number|7)s:%(meta_track)s")
        assertFalse("--js-runtimes" in arguments)
    }
}
