/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.manual

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.fileSize
import kotlinx.coroutines.runBlocking
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.download.AudioFormat
import net.newpipe.desktop.download.Download
import net.newpipe.desktop.download.ExtractorFetcher
import net.newpipe.desktop.download.YtDlp
import net.newpipe.desktop.extract.Extraction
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
