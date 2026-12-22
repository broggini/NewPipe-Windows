/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop

import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The sync server from syncServer (Node.js) in its own process, on a free port.
 * Needs Node.js 22.13 or newer on the PATH, which the music downloads need anyway.
 */
class NodeSyncServer(dataFolder: Path) : AutoCloseable {
    private val process: Process = ProcessBuilder("node", System.getProperty("syncServer.main"))
        .redirectErrorStream(true)
        .apply {
            environment()["NEWPIPE_SYNC_PORT"] = "0"
            environment()["NEWPIPE_SYNC_DATA"] = dataFolder.toString()
            environment()["NEWPIPE_SYNC_REGISTRATION"] = "first"
        }
        .start()

    val url: String

    init {
        val reader = process.inputStream.bufferedReader()
        val line = generateSequence { reader.readLine() }
            .firstOrNull { it.startsWith("NewPipe sync server listening on ") }
            ?: error("The sync server did not start")
        url = "http://" + line.substringAfterLast(' ')
        // Keep reading, so that a full pipe never blocks the server
        Thread { reader.forEachLine { } }.apply { isDaemon = true }.start()
    }

    override fun close() {
        process.destroy()
        if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
    }
}
