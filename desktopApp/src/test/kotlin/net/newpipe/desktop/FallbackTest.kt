/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.download.AudioFormat
import net.newpipe.desktop.download.DownloadState
import net.newpipe.desktop.download.ExtractorFetcher
import net.newpipe.desktop.download.MusicFetcher
import net.newpipe.desktop.download.YtDlp
import net.newpipe.desktop.download.YtDlpVideo
import net.newpipe.desktop.extract.mayWorkElsewhere
import net.newpipe.desktop.player.Attempt
import net.newpipe.desktop.player.NothingPlayableException
import net.newpipe.desktop.player.Sound
import net.newpipe.desktop.player.SoundCodec
import net.newpipe.desktop.player.StreamProxy
import net.newpipe.desktop.player.selectSource
import org.junit.Assume.assumeTrue
import org.schabi.newpipe.extractor.exceptions.ParsingException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.stream.StreamType

/** NewPipe Extractor and yt-dlp standing in for each other. */
class FallbackTest {
    private val folder: Path = Files.createTempDirectory("newpipe-fallback-test")
    private val servers = mutableListOf<HttpServer>()

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        servers.forEach { it.stop(0) }
        folder.deleteRecursively()
    }

    private val video = video("fallback001")

    private fun format(id: String, fields: String) =
        """{"format_id": "$id", "url": "https://example.com/$id", "protocol": "https", $fields}"""

    private val answer = """
        {"id": "fallback001", "title": "A \"title\"", "channel": "Someone", "duration": 61.4, "view_count": 12,
         "channel_url": "https://www.youtube.com/channel/UC1", "upload_date": "20200102", "is_live": false,
         "something_new": {"a": [1]},
         "formats": [
           {"format_id": "sb0", "url": "https://example.com/sb0", "protocol": "mhtml", "ext": "mhtml"},
           ${format("dub", """"vcodec": "none", "acodec": "mp4a", "tbr": 200.5, "language_preference": -1""")},
           ${format("low", """"vcodec": "none", "acodec": "opus", "tbr": 50, "language_preference": 10""")},
           ${format("5.1", """"vcodec": "none", "acodec": "mp4a", "tbr": 387, "language_preference": 10, "audio_channels": 6""")},
           ${format("unknown", """"vcodec": null, "acodec": null, "height": null, "tbr": 336""")},
           ${format("best-drc", """"vcodec": "none", "acodec": "opus", "tbr": 131, "language_preference": 10""")},
           ${format("best", """"vcodec": "none", "acodec": "opus", "tbr": 130, "language_preference": 10""")},
           ${format("18", """"vcodec": "avc1.42", "acodec": "mp4a", "height": 360, "fps": 25""")},
           ${format("av1", """"vcodec": "av01", "acodec": "none", "height": 1080, "fps": 60""")},
           ${format("avc", """"vcodec": "avc1", "acodec": "none", "height": 1080, "fps": 60""")},
           ${format("drm", """"vcodec": "avc1", "acodec": "none", "height": 2160, "fps": 60, "has_drm": true""")}
         ]}
    """.replace("\n", " ")

    @Test
    fun theBestOfWhatYtDlpFindsIsPlayed() {
        val found = YtDlpVideo.parse(answer)
        val large = found.selectSource(1440, audioOnly = false)
        assertEquals("https://example.com/avc", large.url)
        assertEquals("https://example.com/best", large.audioUrl)
        assertEquals("1080p60", large.quality?.label)
        assertEquals(listOf("1080p60", "360p"), large.qualities.map { it.label })

        val small = found.selectSource(480, audioOnly = false)
        assertEquals("https://example.com/18", small.url)
        assertNull(small.audioUrl) // It has sound of its own
        assertEquals("https://example.com/best", found.selectSource(1440, audioOnly = true).url)
    }

    @Test
    fun aSingleFormatIsEnough() {
        val found = YtDlpVideo.parse("""{"id": "1", "url": "https://example.com/a.mp4", "protocol": "https", "ext": "mp4"}""")
        assertEquals("https://example.com/a.mp4", found.selectSource(1080, audioOnly = false).url)
        assertFailsWith<NothingPlayableException> { YtDlpVideo.parse("{}").selectSource(1080, audioOnly = false) }
        assertFailsWith<IOException> { YtDlpVideo.parse("{oops") }
    }

    @Test
    fun whatYtDlpKnowsIsShown() {
        val info = YtDlpVideo.parse(answer).toInfo(video)
        assertEquals("A \"title\"", info.name)
        assertEquals("Someone", info.uploaderName)
        assertEquals("https://www.youtube.com/channel/UC1", info.uploaderUrl)
        assertEquals(61, info.duration)
        assertEquals(StreamType.VIDEO_STREAM, info.streamType)
        assertEquals(-1, info.likeCount)
        assertEquals(video.url, Video(info).url) // So that the history stays in one piece
        assertEquals(video.title, YtDlpVideo.parse("{}").toInfo(video).name)
    }

    @Test
    fun largeFilesAreLoadedInParts() {
        val content = ByteArray(20_000_000) { (it * 31 / 7).toByte() }
        val ranges = CopyOnWriteArrayList<String>()
        val agents = CopyOnWriteArrayList<String>()
        val url = serve { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            ranges += range
            agents += exchange.requestHeaders.getFirst("User-Agent")
            val (start, end) = range.removePrefix("bytes=").split('-').map { it.toInt() }
            206 to content.copyOfRange(start, end + 1)
        }
        val local = StreamProxy.wrapParts(url, content.size.toLong(), "audio/mp4", "test agent")
        assertContentEquals(content, URI(local).toURL().readBytes())
        assertEquals(listOf("bytes=0-8388607", "bytes=8388608-16777215", "bytes=16777216-19999999"), ranges)
        assertEquals(setOf("test agent"), agents.toSet())
    }

    @Test
    fun theWaysToPlayAreTriedInOrder() {
        assertEquals(Attempt.REFRESHED, Attempt.FIRST.next(hasYtDlp = false))
        assertNull(Attempt.REFRESHED.next(hasYtDlp = false))
        assertEquals(Attempt.YT_DLP, Attempt.REFRESHED.next(hasYtDlp = true))
        assertNull(Attempt.YT_DLP.next(hasYtDlp = true))

        assertTrue(ParsingException("changed").mayWorkElsewhere())
        assertTrue(NothingPlayableException().mayWorkElsewhere())
        assertFalse(PrivateContentException("private").mayWorkElsewhere())
        assertFalse(IOException("offline").mayWorkElsewhere())
    }

    @Test
    fun theFirstErrorIsShownIfNothingWorks() = runBlocking {
        assertEquals("a", MusicFetcher.withFallback({ "a" }) { error("not needed") })
        assertEquals("b", MusicFetcher.withFallback({ throw IOException("first") }) { "b" })
        val error = assertFailsWith<IOException> {
            MusicFetcher.withFallback<String>({ throw IOException("first") }) { throw ParsingException("second") }
        }
        assertEquals("first", error.message)
        // Stopping a download must not start another one
        assertFailsWith<CancellationException> {
            MusicFetcher.withFallback<String>({ throw CancellationException() }) { error("must not run") }
        }
        Unit
    }

    @Test
    fun namesCannotAddTags() {
        assertEquals(
            ";FFMETADATA1\ntitle=a\\=b\\;\\#\\\\\\\nartist\\=x\n",
            ExtractorFetcher.metadata(mapOf("title" to "a=b;#\\\nartist=x"))
        )
    }

    @Test
    fun songsAreCompleteOrFail() = runBlocking {
        val ffmpeg = YtDlp(folder).ffmpeg
        assumeTrue("FFmpeg is not installed", ffmpeg != null)
        val song = folder.resolve("source.m4a")
        val fragmented = "+frag_keyframe+empty_moov+default_base_moof"
        ffmpeg("-f", "lavfi", "-i", "sine=d=20", "-c:a", "aac", "-movflags", fragmented, "$song")
        val cover = folder.resolve("cover.jpg")
        ffmpeg("-f", "lavfi", "-i", "testsrc=s=64x64:d=1", "-frames:v", "1", "$cover")
        val bytes = song.readBytes()
        val whole = serve { 200 to bytes }
        val half = serve { 200 to bytes.copyOf(bytes.size / 2) }

        val title = "\"A\" -y = b; ü♫"
        suspend fun convert(url: String, format: AudioFormat, states: MutableList<DownloadState> = mutableListOf()) =
            ExtractorFetcher.convert(
                Sound(url, SoundCodec.AAC, "test agent"),
                mapOf("title" to title), cover, format, 20, folder, ffmpeg!!, states::add
            )

        val states = CopyOnWriteArrayList<DownloadState>()
        val m4a = convert(whole, AudioFormat.M4A, states)
        assertEquals("song.m4a", m4a.name)
        assertTrue(title.toByteArray() in m4a.readBytes())
        assertEquals(DownloadState.Finishing, states.last())
        val mp3 = convert(whole, AudioFormat.MP3)
        assertEquals("song.mp3", mp3.name)
        assertTrue(mp3.exists() && mp3.fileSize() > 10_000)

        val error = assertFailsWith<IOException> { convert(half, AudioFormat.M4A) }
        assertEquals("Only a part of the song could be loaded", error.message)
        assertFailsWith<IOException> { convert(serve { 403 to ByteArray(0) }, AudioFormat.M4A) }
        Unit
    }

    private operator fun ByteArray.contains(part: ByteArray): Boolean =
        part.toString(Charsets.ISO_8859_1) in toString(Charsets.ISO_8859_1)

    private fun ffmpeg(vararg arguments: String) {
        val command = listOf("${YtDlp(folder).ffmpeg}", "-nostdin", "-y", "-loglevel", "error") + arguments
        assertEquals(0, ProcessBuilder(command).inheritIO().start().waitFor())
    }

    private fun serve(answer: (com.sun.net.httpserver.HttpExchange) -> Pair<Int, ByteArray>): String {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                val (code, content) = answer(it)
                it.sendResponseHeaders(code, if (content.isEmpty()) -1 else content.size.toLong())
                it.responseBody.write(content)
            }
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}/file"
    }
}
