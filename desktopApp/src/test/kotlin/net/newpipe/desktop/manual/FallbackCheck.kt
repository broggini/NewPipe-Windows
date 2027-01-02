/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.manual

import com.russhwolf.settings.PropertiesSettings
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.fileSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.newpipe.desktop.data.AppSettings
import net.newpipe.desktop.data.Database
import net.newpipe.desktop.data.Library
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.download.AudioFormat
import net.newpipe.desktop.download.Download
import net.newpipe.desktop.download.ExtractorFetcher
import net.newpipe.desktop.download.YtDlp
import net.newpipe.desktop.extract.Extraction
import net.newpipe.desktop.player.PlayerController
import net.newpipe.desktop.player.PlayerState
import net.newpipe.desktop.player.VlcPlayer
import net.newpipe.desktop.player.selectSource
import org.schabi.newpipe.extractor.NewPipe

/** Plays real videos with yt-dlp, and downloads their sound without it. Needs network. */
fun main(args: Array<String>) = runBlocking {
    Extraction.init("en", "DE")
    val folder = Files.createTempDirectory("fallback-check")
    val ytDlp = YtDlp(folder.resolve("tools"))
    ytDlp.update {}
    println("yt-dlp ${ytDlp.version()}, ffmpeg ${ytDlp.ffmpeg}, node ${ytDlp.node}")
    val player = VlcPlayer.create()
    for ((index, url) in args.withIndex()) {
        println("== $url")
        val video = Video(NewPipe.getServiceByUrl(url).serviceId, url, url)
        try {
            val found = ytDlp.describe(url)
            val info = found.toInfo(video)
            println("${info.name} | ${info.uploaderName} | ${info.duration} s | ${found.usableFormats.size} formats")
            for (audioOnly in listOf(false, true)) {
                val source = found.selectSource(720, audioOnly)
                println("chosen ${source.quality?.label} of ${source.qualities.map { it.label }}")
                val position = player?.let { play(it) { it.play(source, 20_000) } }
                println("PLAYED audioOnly=$audioOnly position $position ms, ${player?.frames?.number?.value} frames")
                player?.stop()
            }
        } catch (e: Exception) {
            println("PLAYBACK FAILED $e")
        }
        try {
            val download = Download(index.toLong(), video, AudioFormat.M4A, folder.resolve("music"), null, null)
            val file = ExtractorFetcher().fetch(download, folder.resolve("$index"), ytDlp.ffmpeg!!) {}
            println("DOWNLOADED ${file.fileName}, ${file.fileSize()} bytes")
        } catch (e: Exception) {
            println("DOWNLOAD FAILED $e")
        }
    }
    player?.release()
    args.lastOrNull()?.let { switchOver(it, folder, ytDlp) }
    System.exit(0)
}

/** @return the position after some seconds */
private fun play(player: VlcPlayer, start: () -> Unit): Long {
    var last = 0L
    val done = CountDownLatch(1)
    player.listener = object : VlcPlayer.Listener {
        override fun onPlaying() = Unit
        override fun onPaused() = Unit
        override fun onBuffering(percent: Float) = Unit
        override fun onPosition(milliseconds: Long) {
            last = milliseconds
        }

        override fun onDuration(milliseconds: Long) = Unit
        override fun onFinished() = done.countDown()
        override fun onError() {
            println("ERROR")
            done.countDown()
        }
    }
    start()
    done.await(15, TimeUnit.SECONDS)
    return last
}

/** Lets the player fail in both ways it can fail, and waits until yt-dlp takes over. */
private suspend fun switchOver(url: String, folder: Path, ytDlp: YtDlp) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val settings = AppSettings(PropertiesSettings(Properties()))
    val library = Library(Database(folder.resolve("newpipe.db")))
    val vlc = VlcPlayer.create() ?: return println("VLC not found")
    val controller = PlayerController(scope, library, settings, vlc, ytDlp)

    suspend fun waitFor(what: String, condition: (PlayerState) -> Boolean) {
        val reached = withTimeoutOrNull(60_000) { controller.state.first { condition(it) || it.error != null } }
        val state = controller.state.value
        val result = if (reached != null && state.error == null) "OK" else "FAILED"
        println("SWITCH $result $what | ${state.info?.name} | ${controller.position.value} ms | ${state.error}")
    }

    val service = NewPipe.getServiceByUrl(url).serviceId
    Extraction.init("en", "DE") // Forgets what it has found before
    // The extractor of another website does not understand the link
    val wrong = NewPipe.getServices().first { it.serviceId != service }.serviceId
    withContext(Dispatchers.Main) { controller.play(Video(wrong, url, url)) }
    waitFor("nothing found") { it.playing && it.usesYtDlp }
    delay(2_000)

    withContext(Dispatchers.Main) { controller.play(Video(service, url, url), startAt = 60_000) }
    waitFor("normal start") { it.playing && !it.usesYtDlp && it.current?.serviceId == service }
    delay(5_000)
    vlc.listener?.onError()
    delay(1_000)
    waitFor("first error") { it.playing && !it.usesYtDlp }
    delay(5_000)
    vlc.listener?.onError()
    delay(1_000)
    waitFor("second error") { it.playing && it.usesYtDlp }
    delay(5_000)
    withContext(Dispatchers.Main) { controller.setMaxHeight(480) }
    delay(1_000)
    waitFor("other quality") { it.playing && it.usesYtDlp }
    println("SWITCH quality ${controller.state.value.quality?.label}")
    vlc.listener?.onError()
    delay(2_000)
    println("SWITCH end: ${controller.state.value.error}")
}
