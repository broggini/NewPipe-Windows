/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.download

import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Runs a program until it ends or the coroutine is cancelled. Texts from the internet must not be
 * part of [command]: on Windows, quotation marks in them could turn into additional arguments.
 * @param stop ends the program if the coroutine is cancelled
 * @param onLine gets everything it prints, in another thread
 * @return the exit code
 */
internal suspend fun runProgram(
    command: List<String>,
    stop: (Process) -> Unit = { it.destroyForcibly() },
    onLine: (String) -> Unit
): Int = suspendCancellableCoroutine { continuation ->
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    continuation.invokeOnCancellation { stop(process) }
    process.outputStream.close()
    thread(isDaemon = true, name = "program-output") {
        try {
            process.inputStream.bufferedReader().forEachLine(onLine)
            continuation.resume(process.waitFor())
        } catch (e: Exception) {
            continuation.resumeWithException(e)
        }
    }
}
