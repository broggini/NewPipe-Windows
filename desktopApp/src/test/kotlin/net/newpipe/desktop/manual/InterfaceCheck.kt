/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.manual

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.russhwolf.settings.PreferencesSettings
import java.io.File
import java.util.prefs.Preferences
import javax.imageio.ImageIO
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import net.newpipe.app.AppEnvironment
import net.newpipe.desktop.data.AppFolder
import net.newpipe.desktop.data.AppSettings
import net.newpipe.desktop.data.Database
import net.newpipe.desktop.data.Library
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.download.DownloadState
import net.newpipe.desktop.extract.Extraction
import net.newpipe.desktop.player.PlayerController
import net.newpipe.desktop.player.VlcPlayer
import net.newpipe.desktop.sync.FileStateStore
import net.newpipe.desktop.sync.SyncManager
import net.newpipe.desktop.sync.SyncStatus
import net.newpipe.desktop.ui.AppFrame
import net.newpipe.desktop.ui.AppState
import net.newpipe.desktop.ui.Screen
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.kiosk.KioskInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

/**
 * Walks through the app without a window and saves screenshots. Needs network and VLC. The data is
 * kept in NEWPIPE_DATA, which has to be set so that the real library is never touched.
 */
@OptIn(ExperimentalTestApi::class)
fun main(args: Array<String>) {
    checkNotNull(System.getenv("NEWPIPE_DATA")) { "NEWPIPE_DATA is not set" }
    val folder = File(args[0]).apply { mkdirs() }
    val (width, height) = (args.getOrNull(1) ?: "1280x800").split('x').map { it.toInt() }
    val only = args.drop(2).toSet()

    val node = Preferences.userRoot().node("net/newpipe/check")
    val settings = AppSettings(PreferencesSettings(node))
    settings.volume = 0
    settings.musicFolder = File(folder, "music").absolutePath // Never the real one
    Extraction.init("en", "DE")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val library = Library(Database(AppFolder.path.resolve("newpipe.db")))
    val app = AppState(
        scope,
        settings,
        library,
        PlayerController(scope, library, settings, VlcPlayer.create()),
        SyncManager(scope, library, FileStateStore(AppFolder.path.resolve("profile.json")))
    )

    try {
        runDesktopComposeUiTest(width, height, testTimeout = Duration.INFINITE) {
            mainClock.autoAdvance = false
            setContent { AppEnvironment { AppFrame(app) } }
            Walk(this, app, folder).run(only)
            app.player.shutdown()
            node.removeNode()
            exitProcess(0) // Skips waiting for coroutines that run as long as the app
        }
    } catch (e: Throwable) {
        e.printStackTrace()
    }
    node.removeNode()
    exitProcess(0)
}

@OptIn(ExperimentalTestApi::class)
private class Walk(private val test: ComposeUiTest, private val app: AppState, private val folder: File) {
    private fun pump(milliseconds: Long) {
        val end = System.currentTimeMillis() + milliseconds
        while (System.currentTimeMillis() < end) {
            test.mainClock.advanceTimeBy(32)
            Thread.sleep(32)
        }
    }

    private fun waitFor(what: String, seconds: Int = 30, condition: () -> Boolean) {
        val begin = System.currentTimeMillis()
        val end = begin + seconds * 1000
        while (!condition()) {
            if (System.currentTimeMillis() > end) {
                println("TIMEOUT waiting for $what")
                return
            }
            pump(100)
        }
        println("$what after ${System.currentTimeMillis() - begin} ms")
    }

    private fun shot(name: String) {
        pump(1500)
        // Menus and dialogs are roots of their own, drawn over the first one
        val roots = test.onAllNodes(isRoot())
        val count = roots.fetchSemanticsNodes().size
        for (i in 0 until count) {
            val image = roots[i].captureToImage().toAwtImage()
            ImageIO.write(image, "png", File(folder, if (i == 0) "$name.png" else "$name-$i.png"))
        }
        println("saved $name ($count roots)")
    }

    private fun count(text: String) = test.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    private fun open(screen: Screen) {
        app.navigator.openRoot(screen)
        pump(300)
    }

    private fun click(text: String) {
        test.onAllNodesWithText(text).onFirst().performClick()
        pump(300)
    }

    private fun clickIcon(description: String) {
        test.onAllNodesWithContentDescription(description).onFirst().performClick()
        pump(300)
    }

    private fun setUpDownloads() {
        if (app.waitingForSetup == null) return
        shot("42-setup")
        click("Download yt-dlp")
        waitFor("yt-dlp", 120) { app.waitingForSetup == null }
    }

    fun run(only: Set<String>) {
        fun step(name: String, block: () -> Unit) {
            if (only.isNotEmpty() && name !in only) return
            println("== $name")
            try {
                block()
            } catch (e: Throwable) {
                println("FAILED $name: $e")
                e.stackTrace.filter { "newpipe" in it.className }.take(5).forEach { println("    $it") }
                runCatching { shot("failed-$name") }
            }
        }

        step("trending") {
            waitFor("kiosk") { count(" watching") > 2 }
            pump(2000)
            shot("01-trending")
        }
        step("search") {
            test.onAllNodes(hasSetTextAction()).onFirst().performClick()
            test.onAllNodes(hasSetTextAction()).onFirst().performTextInput("big buck bunny")
            waitFor("suggestions") { count("big buck bunny") > 2 }
            shot("02-suggestions")
            app.search("big buck bunny")
            waitFor("results") { count(" views") > 2 }
            pump(2000)
            shot("03-search")
        }
        step("watch") {
            app.openLink("https://www.youtube.com/watch?v=aqz-KE-bpKQ&t=1m5s")
            waitFor("playback") { app.player.state.value.playing && (app.player.frames?.number?.value ?: 0) > 30 }
            shot("04-watch")
            println("position ${app.player.position.value}, retried ${app.player.state.value}".take(300) + ", aspect ${app.player.frames?.aspectRatio?.value}")
            pump(4000)
            shot("05-watch-controls-hidden")
            test.onAllNodes(isRoot()).onFirst().performMouseInput {
                moveTo(androidx.compose.ui.geometry.Offset(400f, 600f))
                scroll(12f)
            }
            waitFor("comments") { count("ago") > 3 }
            pump(1500)
            shot("06-comments")
        }
        step("fullscreen") {
            app.fullscreen = true
            shot("07-fullscreen")
            app.fullscreen = false
        }
        step("channel") {
            app.openLink("https://www.youtube.com/@BlenderOfficial")
            waitFor("channel") { count("subscribers") > 0 && count(" views") > 2 }
            pump(1500)
            if (count("Subscribed") == 0) click("Subscribe")
            waitFor("subscribed") { count("Subscribed") > 0 }
            shot("08-channel")
        }
        step("playlist") {
            app.openLink("https://www.youtube.com/playlist?list=PLFt_AvWsXl0eBW2EiBtl_sxmDtSgZBxB3")
            waitFor("playlist") { count("Play all") > 0 && count("Bookmark") > 0 }
            pump(2000)
            if (count("Bookmarked") == 0) click("Bookmark")
            click("Add to playlist…")
            click("New playlist")
            test.onNodeWithText("Name").performTextInput("Physics")
            pump(300)
            shot("09a-remote-playlist")
            val dialogs = test.onAllNodes(isDialog()).fetchSemanticsNodes().size
            println("dialogs: $dialogs")
            shot("09-remote-playlist")
            click("Create")
            waitFor("created") { app.library.playlists().isNotEmpty() }
            println("playlists: ${app.library.playlists()}")
        }
        step("feed") {
            open(Screen.Feed)
            waitFor("feed", 60) { count("Blender") > 1 }
            pump(1500)
            shot("10-feed")
        }
        step("subscriptions") {
            open(Screen.Subscriptions)
            waitFor("subscriptions") { count("Blender") > 0 }
            shot("11-subscriptions")
        }
        step("playlists") {
            open(Screen.Playlists)
            waitFor("playlists") { count("Physics") > 0 }
            shot("12-playlists")
            click("Physics")
            waitFor("videos") { count("Play all") > 0 }
            shot("13-local-playlist")
        }
        step("history") {
            open(Screen.History)
            waitFor("history") { count("Big Buck Bunny") > 0 }
            shot("14-history")
        }
        step("light") {
            open(Screen.Settings)
            click("Like Windows")
            click("Light")
            shot("19-light-settings")
            open(Screen.Trending)
            waitFor("kiosk") { count(" watching") > 2 }
            shot("19-light-trending")
            open(Screen.Settings)
            click("Light")
            click("Like Windows")
        }
        step("settings") {
            open(Screen.Settings)
            shot("15-settings")
            app.navigator.open(Screen.About)
            shot("16-about")
            app.navigator.back()
        }
        step("live") {
            val kiosk = ServiceList.YouTube.kioskList.getExtractorById("live", null).apply { fetchPage() }
            val live = KioskInfo.getInfo(kiosk).relatedItems
                .filterIsInstance<StreamInfoItem>().first { it.streamType == StreamType.LIVE_STREAM }
            println("${live.name}: ${live.url}")
            app.openLink(live.url)
            waitFor("live playback") { app.player.state.value.playing && (app.player.frames?.number?.value ?: 0) > 30 }
            pump(5000)
            println("position ${app.player.position.value}, ${app.player.state.value}".take(400))
            shot("30-live")
        }
        step("seek") {
            app.openLink("https://www.youtube.com/watch?v=8jPQjjsBbIc")
            waitFor("playback") { app.player.state.value.playing && (app.player.frames?.number?.value ?: 0) > 30 }
            println("subtitles: ${app.player.state.value}".take(1500))
            for (target in listOf(300_000L, 20_000L, 25_000L, 30_000L, 25_000L)) {
                app.player.seekTo(target)
                println("aims at ${app.player.position.value}")
                val frames = app.player.frames!!.number.value
                waitFor("frames after the jump") { app.player.frames!!.number.value > frames + 20 }
                println("wanted $target, at ${app.player.position.value}")
            }
            val subtitle = app.player.state.value.info!!.subtitles.first { it.languageTag.startsWith("en") }
            app.player.setSubtitle(subtitle)
            pump(6000)
            shot("31-seek")
        }
        step("music") {
            open(Screen.Downloads)
            shot("40-no-downloads")
            app.openLink("https://www.youtube.com/watch?v=529VgRXlmuI")
            waitFor("video") { count("Copy link") > 0 }
            shot("41-watch")
            click("Download")
            setUpDownloads()
            app.player.close()
            open(Screen.Downloads)
            waitFor("song", 120) { app.downloads.activeCount == 0 }
            app.openLink("https://music.youtube.com/playlist?list=OLAK5uy_lA9BpoDHBEOgkFkaE9G5A7MxqjdGpws5I")
            waitFor("playlist") { count("Download all") > 0 }
            shot("43-playlist")
            click("Download all")
            waitFor("downloads") { app.downloads.activeCount > 1 }
            app.download(listOf(Video(0, "https://www.youtube.com/watch?v=xxxxxxxxxxx", "Does not exist")))
            open(Screen.Downloads)
            waitFor("progress") { app.downloads.downloads.value.any { (it.state as? DownloadState.Running)?.progress != null } }
            shot("44-downloads")
            app.confirmingClose = true
            shot("45-close")
            click("Cancel")
            waitFor("all", 400) { app.downloads.activeCount == 0 }
            shot("46-done")
            app.downloads.downloads.value.forEach { println("${it.trackNumber} ${it.video.title}: ${it.state}") }
        }
        step("music-stop") {
            app.download(listOf(Video(0, "https://www.youtube.com/watch?v=aqz-KE-bpKQ", "Big Buck Bunny")))
            waitFor("progress", 60) { app.downloads.downloads.value.any { (it.state as? DownloadState.Running)?.progress != null } }
            app.downloads.stopAll()
            pump(8000)
            println("left: ${AppFolder.path.resolve("downloading").toFile().walk().toList()}")
            println("programs: ${ProcessHandle.current().descendants().toList().map { it.info().command() }}")
        }
        step("music-names") {
            // Umlauts, other writing systems, another service and an unusual name for the folder
            val url = "https://www.youtube.com/watch?v="
            val videos = listOf(
                Video(0, "${url}3UEI0yk3Sqw", "Barroom Ballet"),
                Video(0, "${url}kXYiU_JCYtU", "Numb"),
                Video(0, "${url}9bZkp7q19f0", "강남스타일"),
                Video(1, "https://soundcloud.com/forss/flickermood", "Flickermood")
            )
            app.download(videos, "Größe: 100% ♫ 音楽 \"B&B\"")
            setUpDownloads()
            open(Screen.Downloads)
            waitFor("all", 300) { app.downloads.activeCount == 0 }
            shot("48-names")
            app.settings.musicFormat = "MP3"
            app.download(videos.take(1), "Größe: 100% ♫ 音楽 \"B&B\"")
            waitFor("all", 300) { app.downloads.activeCount == 0 }
            app.downloads.downloads.value.forEach { println("${it.video.title}: ${it.state}") }
        }
        step("music-settings") {
            open(Screen.Settings)
            pump(5000)
            test.onAllNodes(isRoot()).onFirst().performMouseInput {
                moveTo(androidx.compose.ui.geometry.Offset(400f, 400f))
                scroll(25f)
            }
            pump(1500) // Until the page stands still
            click("Update")
            waitFor("answer", 60) { count("yt-dlp is up to date") + count("yt-dlp has been updated") > 0 }
            shot("47-settings")
        }
        step("backup") {
            val file = File(folder, "backup.zip")
            app.backup.export(file.toPath())
            println("exported ${file.length()} bytes")
        }
        System.getenv("NEWPIPE_TEST_SERVER")?.let { server ->
            step("profile") {
                open(Screen.Settings)
                if (count("Sync now") == 0) {
                    test.onNodeWithText("Server").performTextInput(server)
                    test.onNodeWithText("Username").performTextInput(System.getenv("NEWPIPE_TEST_USER"))
                    test.onNodeWithText("Password").performTextInput(System.getenv("NEWPIPE_TEST_PASSWORD"))
                    shot("17-sign-in")
                    click("Sign in")
                } else {
                    click("Sync now")
                }
                waitFor("sync") { (app.sync.status.value as? SyncStatus.SignedIn)?.let { !it.running && it.lastSync > 0 } == true }
                println("status: ${app.sync.status.value}")
                println("subscriptions: ${app.library.subscriptions().map { it.name }}")
                app.library.playlists().forEach { playlist ->
                    println("playlist ${playlist.name}: ${app.library.playlistVideos(playlist.uid).map { it.title }}")
                }
                println("bookmarks: ${app.library.bookmarks().map { it.name }}")
                shot("18-signed-in")
            }
        }
        for (id in 1..4) {
            step("service$id") {
                app.player.close()
                app.selectService(id)
                open(Screen.Trending)
                waitFor("front page of $id") { count("ago") + count("20") > 3 }
                pump(2000)
                shot("2$id-service")
                val first = app.navigator.current.retained.toString()
                println(first.take(200))
            }
        }
        app.selectService(0)
        step("menu") {
            open(Screen.History)
            waitFor("history") { count("Big Buck Bunny") > 0 }
            clickIcon("More")
            val found = test.onAllNodes(hasText("Play next")).fetchSemanticsNodes().size
            println("menu entries found: $found")
        }
    }
}
