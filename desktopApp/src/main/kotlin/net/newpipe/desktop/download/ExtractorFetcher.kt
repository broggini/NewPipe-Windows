/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.download

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.format.DateTimeFormatter
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.newpipe.desktop.extract.DesktopDownloader
import net.newpipe.desktop.extract.Extraction
import net.newpipe.desktop.player.NothingPlayableException
import net.newpipe.desktop.player.Sound
import net.newpipe.desktop.player.SoundCodec
import net.newpipe.desktop.player.sounds
import okhttp3.Request
import org.schabi.newpipe.extractor.stream.StreamInfo

/**
 * Downloads one song without yt-dlp: NewPipe Extractor finds the sound, in the same way as for
 * playing it, and FFmpeg loads and converts it. The result is the same as the one of [MusicFetcher].
 */
class ExtractorFetcher {
    /** @return the finished file */
    suspend fun fetch(
        download: Download,
        temporary: Path,
        ffmpeg: Path,
        onState: (DownloadState) -> Unit
    ): Path {
        val info = Extraction.stream(download.video.serviceId, download.video.url, fresh = true)
        val sounds = withContext(Dispatchers.IO) { info.sounds() }
        Files.createDirectories(temporary)
        val cover = cover(info, temporary, ffmpeg)
        var error: IOException = IOException(NothingPlayableException().message)
        for (sound in sounds) {
            try {
                val file = convert(
                    sound, tags(info, download), cover, download.format, info.duration, temporary, ffmpeg, onState
                )
                val name = "${Downloads.folderName(info.name.orEmpty())} [${Downloads.folderName(info.id)}]"
                download.folder.createDirectories()
                val target = download.folder.resolve("$name.${file.fileName.toString().substringAfterLast('.')}")
                return Files.move(file, target, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                error = e
            }
        }
        throw error
    }

    /** @return a square picture, or null if there is none: a song without it is better than no song */
    private suspend fun cover(info: StreamInfo, temporary: Path, ffmpeg: Path): Path? {
        val url = info.thumbnails.maxByOrNull { it.height }?.url ?: return null
        val original = temporary.resolve("cover")
        val square = temporary.resolve("cover.jpg")
        return try {
            withContext(Dispatchers.IO) {
                DesktopDownloader.client.newCall(Request.Builder().url(url).build()).execute().use {
                    if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                    original.writeBytes(it.body.bytes())
                }
            }
            val filter = "crop='min(iw,ih)':'min(iw,ih)'"
            val exitCode = runProgram(
                listOf("$ffmpeg") + QUIET +
                    listOf("-i", "$original", "-vf", filter, "-frames:v", "1", "-q:v", "2", "$square")
            ) {}
            square.takeIf { exitCode == 0 }
        } catch (e: IOException) {
            null
        }
    }

    companion object {
        private val QUIET = listOf("-hide_banner", "-nostdin", "-y", "-loglevel", "error")
        private val PROGRESS = Regex("""([a-z_0-9]+)=\s*(\S*)\s*""")
        private const val TOPIC = " - Topic"

        /**
         * @param duration in seconds, to notice if only a part of the song has arrived
         * @return the finished file in [temporary]
         */
        suspend fun convert(
            sound: Sound,
            tags: Map<String, String>,
            cover: Path?,
            format: AudioFormat,
            duration: Long,
            temporary: Path,
            ffmpeg: Path,
            onState: (DownloadState) -> Unit
        ): Path {
            // In a file, because titles must not become a part of the command
            val metadata = temporary.resolve("tags.txt").apply { writeText(metadata(tags)) }
            // Converting MP3 would only make it worse
            val asMp3 = format == AudioFormat.MP3 || sound.codec == SoundCodec.MP3
            val copy = sound.codec == (if (asMp3) SoundCodec.MP3 else SoundCodec.AAC)
            val file = temporary.resolve(if (asMp3) "song.mp3" else "song.m4a")

            val command = buildList {
                add("$ffmpeg")
                addAll(QUIET)
                addAll(listOf("-progress", "pipe:1"))
                sound.userAgent?.let { addAll(listOf("-user_agent", it)) }
                addAll(listOf("-i", sound.url))
                addAll(listOf("-f", "ffmetadata", "-i", "$metadata"))
                cover?.let { addAll(listOf("-i", "$it")) }
                addAll(listOf("-map", "0:a:0", "-map_metadata", "1"))
                addAll(
                    when {
                        copy -> listOf("-c:a", "copy")
                        asMp3 -> listOf("-c:a", "libmp3lame", "-q:a", "0")
                        else -> listOf("-c:a", "aac", "-b:a", "192k")
                    }
                )
                if (cover != null) {
                    addAll(listOf("-map", "2:v:0", "-c:v", "copy", "-disposition:v:0", "attached_pic"))
                }
                if (asMp3) addAll(listOf("-id3v2_version", "3"))
                add("$file")
            }

            var seconds = 0.0
            var error: String? = null
            onState(DownloadState.Running())
            val exitCode = runProgram(command) { line ->
                val (key, value) = PROGRESS.matchEntire(line)?.destructured ?: run {
                    if (line.isNotBlank()) error = line
                    return@runProgram
                }
                when {
                    key == "out_time_us" -> value.toLongOrNull()?.let {
                        seconds = maxOf(seconds, it / 1e6)
                        val progress = if (duration > 0) (seconds / duration).toFloat().coerceIn(0f, 1f) else null
                        onState(DownloadState.Running(progress))
                    }

                    key == "progress" && value == "end" -> onState(DownloadState.Finishing)
                }
            }
            if (exitCode != 0) throw IOException(error ?: "FFmpeg has ended with the code $exitCode")
            // FFmpeg is content with whatever it gets
            if (seconds < duration - maxOf(5.0, duration * 0.02)) {
                throw IOException("Only a part of the song could be loaded")
            }
            return file
        }

        fun tags(info: StreamInfo, download: Download): Map<String, String> = buildMap {
            val title = info.name.orEmpty()
            put("title", title)
            put("artist", info.uploaderName.orEmpty().removeSuffix(TOPIC))
            put("album", download.playlist?.takeIf { download.trackNumber != null } ?: title)
            info.uploadDate?.let { put("date", DateTimeFormatter.BASIC_ISO_DATE.format(it.offsetDateTime().toLocalDate())) }
            download.trackNumber?.let { put("track", "$it") }
        }.filterValues { it.isNotBlank() }

        private val SPECIAL = Regex("""[=;#\\\n]""")

        /** See https://ffmpeg.org/ffmpeg-formats.html#Metadata-2 */
        fun metadata(tags: Map<String, String>): String = tags.entries.joinToString("\n", ";FFMETADATA1\n", "\n") {
            "${it.key}=${it.value.replace("\r", "").replace(SPECIAL) { special -> "\\" + special.value }}"
        }
    }
}
