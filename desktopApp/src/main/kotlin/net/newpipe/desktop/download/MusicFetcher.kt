/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.download

import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.CancellationException

/**
 * Downloads one song with yt-dlp, with the options that Seal uses for audio. If that fails, NewPipe
 * Extractor has a try: the two are developed independently, so a change of a website rarely breaks both.
 */
class MusicFetcher(private val ytDlp: YtDlp, private val fallback: ExtractorFetcher = ExtractorFetcher()) {
    /** @return the finished file */
    suspend fun fetch(download: Download, temporary: Path, onState: (DownloadState) -> Unit): Path {
        val ffmpeg = ytDlp.ffmpeg ?: throw IOException("FFmpeg is missing, see Settings › Downloads")
        return withFallback({ fetchWithYtDlp(download, temporary, ffmpeg, onState) }) {
            onState(DownloadState.Running())
            fallback.fetch(download, temporary.resolve("fallback"), ffmpeg, onState)
        }
    }

    private suspend fun fetchWithYtDlp(
        download: Download,
        temporary: Path,
        ffmpeg: Path,
        onState: (DownloadState) -> Unit
    ): Path {
        var file: Path? = null
        var error: String? = null
        val exitCode = ytDlp.run(arguments(download, temporary, ffmpeg, ytDlp.node)) { line ->
            when (val event = parse(line)) {
                is Event.Progress -> onState(event.state)
                Event.Downloaded -> onState(DownloadState.Finishing)
                is Event.Finished -> file = event.file
                is Event.Error -> error = event.message
                null -> Unit
            }
        }
        // The song can be there although something went wrong, for example if it has no cover
        return file ?: throw IOException(error ?: "yt-dlp has ended with the code $exitCode")
    }

    sealed interface Event {
        data class Progress(val state: DownloadState.Running) : Event
        data object Downloaded : Event
        data class Finished(val file: Path) : Event
        data class Error(val message: String) : Event
    }

    companion object {
        /** If nothing works, the error of [first] is the one to show. */
        suspend fun <T> withFallback(first: suspend () -> T, second: suspend () -> T): T = try {
            first()
        } catch (e: IOException) {
            try {
                second()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (other: Exception) {
                throw e.apply { addSuppressed(other) }
            }
        }

        private const val PROGRESS = "@progress|"
        private const val DOWNLOADED = "@downloaded"
        private const val FINISHED = "@finished|"

        fun arguments(download: Download, temporary: Path, ffmpeg: Path, node: Path?): List<String> = buildList {
            add("--ignore-config")
            add("--no-playlist")
            if (node != null) addAll(listOf("--js-runtimes", "node:$node"))
            addAll(listOf("--ffmpeg-location", "$ffmpeg"))

            add("--extract-audio")
            when (download.format) {
                AudioFormat.M4A -> {
                    addAll(listOf("--format", "bestaudio[ext=m4a]/bestaudio/best"))
                    // Converting MP3 would only make it worse
                    addAll(listOf("--audio-format", "mp3>mp3/m4a"))
                }

                AudioFormat.MP3 -> {
                    addAll(listOf("--format", "bestaudio/best"))
                    addAll(listOf("--audio-format", "mp3"))
                }
            }
            addAll(listOf("--audio-quality", "0"))

            add("--embed-metadata")
            addAll(listOf("--parse-metadata", "%(album,title)s:%(meta_album)s"))
            addAll(listOf("--parse-metadata", "%(release_year,upload_date)s:%(meta_date)s"))
            download.trackNumber?.let {
                addAll(listOf("--parse-metadata", "%(track_number|$it)s:%(meta_track)s"))
            }
            // Covers are square. The comma has to survive both yt-dlp and FFmpeg.
            add("--embed-thumbnail")
            addAll(listOf("--convert-thumbnails", "jpg"))
            val side = """min(iw\\,ih)"""
            addAll(listOf("--ppa", "ThumbnailsConvertor+ffmpeg_o:-c:v mjpeg -q:v 2 -vf crop=$side:$side"))

            addAll(listOf("--paths", "home:${download.folder}", "--paths", "temp:$temporary"))
            addAll(listOf("--output", "%(title)s [%(id)s].%(ext)s"))
            add("--windows-filenames")
            addAll(listOf("--trim-filenames", "150"))
            add("--no-mtime")

            add("--newline")
            add("--no-colors")
            add("--no-simulate")
            add("--progress")
            val size = "%(progress.total_bytes,progress.total_bytes_estimate)s"
            addAll(
                listOf(
                    "--progress-template",
                    "download:$PROGRESS%(progress.downloaded_bytes)s|$size|%(progress.speed)s"
                )
            )
            addAll(listOf("--print", "post_process:$DOWNLOADED"))
            addAll(listOf("--print", "after_move:$FINISHED%(filepath)s"))
            add("--")
            add(download.video.url)
        }

        fun parse(line: String): Event? = when {
            line.startsWith(PROGRESS) -> {
                val (done, total, speed) = line.removePrefix(PROGRESS).split('|').map { it.toDoubleOrNull() }
                    .let { List(3) { index -> it.getOrNull(index) } }
                val progress = if (done != null && total != null && total > 0) {
                    (done / total).toFloat().coerceIn(0f, 1f)
                } else {
                    null
                }
                Event.Progress(DownloadState.Running(progress, speed?.toLong()))
            }

            line.startsWith(DOWNLOADED) -> Event.Downloaded
            line.startsWith(FINISHED) -> Event.Finished(Path.of(line.removePrefix(FINISHED)))
            line.startsWith("ERROR: ") -> Event.Error(readable(line.removePrefix("ERROR: ")))
            else -> null
        }

        private val SOURCE = Regex("""^\[[^]]+] (\S+: )?""")
        private val ADVICE = Regex("""[.;,]?\s+(please report this issue on|Use --|See +https?:|Confirm you are on).*""")

        /** Takes away what is only useful in a command prompt. */
        private fun readable(message: String): String =
            message.replace(SOURCE, "").replace(ADVICE, "").trim().ifEmpty { message }
    }
}
