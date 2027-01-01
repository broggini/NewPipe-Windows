/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.request.crossfade
import java.awt.AWTEvent
import java.awt.Dimension
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.MouseEvent
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.newpipe.app.AppEnvironment
import net.newpipe.app.di.settings.provideSettings
import net.newpipe.desktop.data.AppFolder
import net.newpipe.desktop.data.AppSettings
import net.newpipe.desktop.data.Database
import net.newpipe.desktop.data.Library
import net.newpipe.desktop.download.YtDlp
import net.newpipe.desktop.extract.Extraction
import net.newpipe.desktop.player.PlayerController
import net.newpipe.desktop.player.VlcPlayer
import net.newpipe.desktop.sync.FileStateStore
import net.newpipe.desktop.sync.SyncManager
import net.newpipe.desktop.ui.AppFrame
import net.newpipe.desktop.ui.AppState
import net.newpipe.desktop.ui.Fullscreen
import net.newpipe.desktop.ui.Screen
import okio.Path.Companion.toOkioPath

private const val SEEK_MS = 10_000L
private const val VOLUME_STEP = 5
private const val MOUSE_BUTTON_BACK = 4
private const val IMAGE_CACHE_BYTES = 200L * 1024 * 1024

/** @param args optionally the link to a video, channel or playlist to open */
fun main(args: Array<String>) {
    Files.createDirectories(AppFolder.path)
    val instance = SingleInstance(AppFolder.path)
    if (!instance.isFirst) return instance.handOver(args.firstOrNull())
    SingletonImageLoader.setSafe { context ->
        ImageLoader.Builder(context)
            .diskCache {
                DiskCache.Builder().directory(AppFolder.path.resolve("images").toOkioPath())
                    .maxSizeBytes(IMAGE_CACHE_BYTES).build()
            }
            .crossfade(true)
            .build()
    }

    val errors = CoroutineExceptionHandler { _, error -> error.printStackTrace() }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + errors)
    val settings = AppSettings(provideSettings())
    Extraction.init(settings.language, settings.country)
    val library = Library(Database(AppFolder.path.resolve("newpipe.db")))
    val ytDlp = YtDlp(AppFolder.path.resolve("tools"))
    val app = AppState(
        scope = scope,
        settings = settings,
        library = library,
        player = PlayerController(scope, library, settings, VlcPlayer.create(), ytDlp),
        sync = SyncManager(scope, library, FileStateStore(AppFolder.path.resolve("profile.json"))),
        ytDlp = ytDlp
    )
    app.sync.start()
    args.firstOrNull()?.let { link -> scope.launch { app.openLink(link) } }
    val icon = BitmapPainter(
        ImageIO.read(AppState::class.java.getResource("/newpipe.png")).toComposeImageBitmap()
    )

    application(exitProcessOnExit = false) {
        val window = rememberWindowState(
            placement = if (settings.windowMaximized) WindowPlacement.Maximized else WindowPlacement.Floating,
            position = WindowPosition(Alignment.Center),
            size = DpSize(settings.windowWidth.dp, settings.windowHeight.dp)
        )
        val close = {
            if (!app.fullscreen) {
                settings.windowMaximized = window.placement == WindowPlacement.Maximized
                if (window.placement == WindowPlacement.Floating) {
                    settings.windowWidth = window.size.width.value.toInt()
                    settings.windowHeight = window.size.height.value.toInt()
                }
            }
            exitApplication()
        }
        Window(
            onCloseRequest = { if (app.downloads.activeCount > 0) app.confirmingClose = true else close() },
            state = window,
            title = "NewPipe",
            icon = icon,
            onPreviewKeyEvent = { app.onKey(it) }
        ) {
            val fullscreen = remember { Fullscreen(this@Window.window) }
            LaunchedEffect(app.fullscreen) {
                if (app.fullscreen) fullscreen.enter() else fullscreen.leave()
            }
            LaunchedEffect(Unit) {
                this@Window.window.minimumSize = Dimension(720, 480)
                instance.listen { link ->
                    scope.launch {
                        window.isMinimized = false
                        this@Window.window.toFront()
                        if (link.isNotBlank()) app.openLink(link)
                    }
                }
                Toolkit.getDefaultToolkit().addAWTEventListener(
                    AWTEventListener { event ->
                        if (event is MouseEvent && event.id == MouseEvent.MOUSE_PRESSED &&
                            event.button == MOUSE_BUTTON_BACK
                        ) {
                            app.goBack()
                        }
                    },
                    AWTEvent.MOUSE_EVENT_MASK
                )
            }
            AppEnvironment { AppFrame(app, close) }
        }
    }

    // The window is gone already, so nobody has to wait for this
    app.player.shutdown()
    app.downloads.stopAll()
    runBlocking { app.sync.finish() }
    library.database.close()
    instance.close()
    exitProcess(0) // VLC leaves threads behind
}

private fun AppState.goBack() {
    if (fullscreen) fullscreen = false else if (navigator.canGoBack) navigator.back()
}

/** Keyboard shortcuts. @return whether the key was used */
private fun AppState.onKey(event: KeyEvent): Boolean {
    if (event.type != KeyEventType.KeyDown || event.isMetaPressed) return false
    if (event.isAltPressed) {
        if (event.key != Key.DirectionLeft) return false
        goBack()
        return true
    }
    if (event.isCtrlPressed) {
        if (event.key != Key.F && event.key != Key.L) return false
        fullscreen = false
        searchRequests++
        return true
    }
    if (typing || addingToPlaylist.isNotEmpty() || waitingForSetup != null || confirmingClose) return false

    when (event.key) {
        Key.Escape -> {
            if (!fullscreen) return false
            fullscreen = false
            return true
        }

        Key.Slash -> {
            searchRequests++
            return true
        }
    }

    val state = player.state.value
    if (state.current == null) return false
    val watching = fullscreen || navigator.current.screen == Screen.Watch
    when (event.key) {
        Key.Spacebar, Key.K, Key.MediaPlayPause -> player.togglePlaying()
        Key.DirectionLeft, Key.J -> player.seekBy(-SEEK_MS)
        Key.DirectionRight, Key.L -> player.seekBy(SEEK_MS)
        Key.M -> player.toggleMuted()
        Key.N, Key.MediaNext -> player.next()
        Key.P, Key.MediaPrevious -> player.previous()
        Key.DirectionUp -> if (watching) player.setVolume(state.volume + VOLUME_STEP) else return false
        Key.DirectionDown -> if (watching) player.setVolume(state.volume - VOLUME_STEP) else return false
        Key.F -> {
            if (!fullscreen) navigator.open(Screen.Watch)
            fullscreen = !fullscreen
        }

        else -> return false
    }
    return true
}
