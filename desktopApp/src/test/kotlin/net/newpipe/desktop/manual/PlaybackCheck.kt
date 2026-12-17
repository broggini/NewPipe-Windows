/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.manual

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import net.newpipe.desktop.extract.DesktopDownloader
import net.newpipe.desktop.player.VlcPlayer
import net.newpipe.desktop.player.selectSource
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.StreamInfo

/** Plays a few seconds of real videos without a window. Needs network, so it is not a unit test. */
fun main(args: Array<String>) {
    NewPipe.init(DesktopDownloader, Localization("en", "US"), ContentCountry("DE"))
    val player = VlcPlayer.create() ?: error("VLC not found")
    for (argument in args) {
        val (url, height, start) = argument.split(',') + listOf("1080", "0")
        println("== $url")
        try {
            val began = System.currentTimeMillis()
            val info = StreamInfo.getInfo(url)
            println("${info.name} | ${info.uploaderName} | ${info.duration}s | ${info.streamType}")
            println("extracted in ${System.currentTimeMillis() - began} ms")
            val source = info.selectSource(height.toInt(), audioOnly = height == "0")
            println("chosen ${source.quality?.label} of ${source.qualities.map { it.label }}, hls ${".m3u8" in source.url}")
            var last = 0L
            var first = 0L
            val done = CountDownLatch(1)
            player.listener = object : VlcPlayer.Listener {
                override fun onPlaying() = println("playing after ${System.currentTimeMillis() - began} ms")
                override fun onPaused() = Unit
                override fun onBuffering(percent: Float) = Unit
                override fun onPosition(milliseconds: Long) {
                    if (first == 0L) first = milliseconds
                    last = milliseconds
                }
                override fun onDuration(milliseconds: Long) = println("length $milliseconds")
                override fun onFinished() = done.countDown()
                override fun onError() {
                    println("ERROR")
                    done.countDown()
                }
            }
            player.play(source, start.toLong() * 1000)
            done.await(12, TimeUnit.SECONDS)
            println("position $first -> $last ms, ${player.frames.number.value} frames ratio ${player.frames.aspectRatio.value}")
            if (player.frames.number.value > 0) {
                val data = player.frames.read { Image.makeFromBitmap(it).encodeToData(EncodedImageFormat.JPEG, 80) }
                val file = File(System.getProperty("java.io.tmpdir"), "frame-${args.indexOf(argument)}.jpg")
                file.writeBytes(data!!.bytes)
                println(file)
            }
            player.stop()
        } catch (e: Exception) {
            println("FAILED $e")
        }
    }
    player.release()
    System.exit(0)
}
