/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop

import com.sun.jna.Native
import com.sun.jna.win32.StdCallLibrary
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.StandardWatchEventKinds
import kotlin.concurrent.thread
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Makes sure that only one NewPipe uses a data folder. If the program is started again, the running
 * one takes over. They talk through a file, so that no other computer or website can interfere.
 */
class SingleInstance(folder: Path) : AutoCloseable {
    private val lock: FileLock?
    private val requests = folder.resolve("requests")
    private val request = requests.resolve("open")

    /** Whether this is the first one. */
    val isFirst: Boolean get() = lock != null

    init {
        Files.createDirectories(requests)
        lock = FileChannel.open(folder.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            .tryLock()
        if (isFirst) request.deleteIfExists()
    }

    /** Asks the running program to come to the front and to open [link]. */
    fun handOver(link: String?) {
        // Windows only lets the program that the user has just started decide about the foreground
        runCatching { Foreground.INSTANCE.AllowSetForegroundWindow(ANY_PROCESS) }
        val temporary = requests.resolve("new-${ProcessHandle.current().pid()}")
        temporary.writeText(link.orEmpty())
        Files.move(temporary, request, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** @param onRequest gets the link to open, which may be empty; called in a thread of its own */
    fun listen(onRequest: (String) -> Unit) {
        val watcher = requests.fileSystem.newWatchService()
        requests.register(
            watcher,
            StandardWatchEventKinds.ENTRY_CREATE,
            StandardWatchEventKinds.ENTRY_MODIFY
        )
        thread(isDaemon = true, name = "requests") {
            while (true) {
                val key = watcher.take()
                key.pollEvents()
                try {
                    if (Files.exists(request)) {
                        val link = request.readText()
                        request.deleteIfExists()
                        onRequest(link)
                    }
                } catch (e: IOException) {
                    e.printStackTrace()
                }
                key.reset()
            }
        }
    }

    override fun close() {
        lock?.release()
    }

    private interface Foreground : StdCallLibrary {
        @Suppress("FunctionName")
        fun AllowSetForegroundWindow(processId: Int): Boolean

        companion object {
            val INSTANCE: Foreground = Native.load("user32", Foreground::class.java)
        }
    }

    private companion object {
        const val ANY_PROCESS = -1
    }
}
