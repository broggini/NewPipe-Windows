/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.download

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.deleteIfExists
import kotlin.io.path.inputStream
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.newpipe.desktop.extract.DesktopDownloader
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/**
 * The program that does the downloads, the same one that the Android app Seal is built around. It is
 * not a part of this app, because it has to be updated whenever a website changes: it is fetched from
 * its project when it is needed for the first time.
 */
class YtDlp(private val folder: Path) {
    val program: Path = folder.resolve(FILE_NAME)
    val isInstalled get() = program.isRegularFile()

    /** Converts the audio and writes the tags and the cover. */
    val ffmpeg: Path? get() = find("ffmpeg.exe", "LOCALAPPDATA" to "Microsoft/WinGet/Links", "ProgramFiles" to "ffmpeg/bin")

    /** YouTube only gives all formats to programs that can run its JavaScript. */
    val node: Path? get() = find("node.exe", "ProgramFiles" to "nodejs")

    suspend fun version(): String? {
        if (!isInstalled) return null
        val lines = mutableListOf<String>()
        return try {
            run(listOf("--ignore-config", "--version"), lines::add)
            lines.firstOrNull()
        } catch (e: IOException) {
            null
        }
    }

    /**
     * Fetches the latest version, unless it is already there.
     * @return whether there was something new
     */
    suspend fun update(onProgress: (Float) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val expected = request("SHA2-256SUMS") { it.string() }.lineSequence()
            .map { it.trim().split(Regex("\\s+\\*?")) }
            .firstOrNull { it.size == 2 && it[1] == FILE_NAME }?.first()?.lowercase()
            ?: throw IOException("The checksum of yt-dlp is missing")
        if (isInstalled && sha256(program) == expected) return@withContext false

        Files.createDirectories(folder)
        val temporary = folder.resolve("$FILE_NAME.new")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            request(FILE_NAME) { body ->
                val total = body.contentLength()
                var done = 0L
                DigestOutputStream(temporary.outputStream(), digest).use { output ->
                    val input = body.byteStream()
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        ensureActive()
                        output.write(buffer, 0, count)
                        done += count
                        if (total > 0) onProgress(done.toFloat() / total)
                    }
                }
            }
            if (HexFormat.of().formatHex(digest.digest()) != expected) {
                throw IOException("yt-dlp has arrived damaged, please try again")
            }
            Files.move(temporary, program, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.deleteIfExists()
        }
        true
    }

    private fun <T> request(file: String, read: (okhttp3.ResponseBody) -> T): T =
        DesktopDownloader.client.newCall(Request.Builder().url("$RELEASE/$file").build()).execute().use {
            if (!it.isSuccessful) throw IOException("github.com answered with the error ${it.code}")
            read(it.body)
        }

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(file.inputStream(), digest).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(digest.digest())
    }

    /**
     * Runs the program until it ends or the coroutine is cancelled.
     * @param onLine gets everything it prints, in another thread
     * @return the exit code
     */
    suspend fun run(arguments: List<String>, onLine: (String) -> Unit): Int =
        runProgram(listOf(program.toString(), "--encoding", "utf-8") + arguments, ::stop, onLine)

    /** Finds out where the picture and the sound of a video are, without downloading them. */
    suspend fun describe(url: String): YtDlpVideo {
        val link = url.toHttpUrlOrNull() ?: throw IOException("yt-dlp cannot open this address")
        var answer: String? = null
        var error: String? = null
        val arguments = buildList {
            addAll(listOf("--ignore-config", "--no-playlist", "--no-colors", "--dump-single-json"))
            node?.let { addAll(listOf("--js-runtimes", "node:$it")) }
            addAll(listOf("--", "$link"))
        }
        val exitCode = withTimeoutOrNull(DESCRIBE_TIMEOUT_MS) {
            run(arguments) { line ->
                if (line.startsWith("{")) answer = line
                (MusicFetcher.parse(line) as? MusicFetcher.Event.Error)?.let { error = it.message }
            }
        } ?: throw IOException("yt-dlp did not answer in time")
        return answer?.let(YtDlpVideo::parse)
            ?: throw IOException(error ?: "yt-dlp has ended with the code $exitCode")
    }

    private companion object {
        const val FILE_NAME = "yt-dlp.exe"
        const val DESCRIBE_TIMEOUT_MS = 60_000L
        const val RELEASE = "https://github.com/yt-dlp/yt-dlp/releases/latest/download"

        fun find(name: String, vararg places: Pair<String, String>): Path? {
            val folders = System.getenv("PATH").orEmpty().split(File.pathSeparator).filter { it.isNotBlank() } +
                places.mapNotNull { (variable, path) -> System.getenv(variable)?.let { "$it/$path" } }
            return folders.firstNotNullOfOrNull { folder ->
                runCatching { Path.of(folder.trim('"'), name) }.getOrNull()?.takeIf { it.isRegularFile() }
            }
        }

        /**
         * The program first unpacks itself and then starts what it has unpacked. If only the second
         * process is stopped, the first one tidies up behind it.
         */
        fun stop(process: Process) {
            process.descendants().toList().asReversed().forEach { it.destroyForcibly() }
            thread(isDaemon = true, name = "yt-dlp-stop") {
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
            }
        }
    }
}
