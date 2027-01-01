/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.player

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import net.newpipe.desktop.extract.DesktopDownloader
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper

/**
 * A server on the local machine from which VLC loads what it cannot get directly: playlists that
 * were changed here, and media files of YouTube. The latter are only delivered at full speed if they
 * are requested in the same way as the players of YouTube do it, in ranges given as URL parameter.
 * Counterpart of YoutubeHttpDataSource in the Android app.
 */
object StreamProxy {
    private const val CHUNK_SIZE = 8L * 1024 * 1024
    private const val MAX_STREAMS = 32
    private const val ATTEMPTS = 3
    private val POST_BODY = byteArrayOf(0x78, 0)
    private val RANGE = Regex("""bytes=(\d+)-(\d*)""")

    /** @param userAgent if given, parts are requested in the usual way, as yt-dlp does it */
    private class Source(val url: String, val size: Long, val mimeType: String, val userAgent: String? = null)

    private val sources: MutableMap<String, Source> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Source>() {
            override fun removeEldestEntry(eldest: Map.Entry<String, Source>) = size > MAX_STREAMS
        }
    )
    private val playlists: MutableMap<String, ByteArray> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ByteArray>() {
            override fun removeEldestEntry(eldest: Map.Entry<String, ByteArray>) = size > MAX_STREAMS
        }
    )
    private val requestNumber = AtomicLong()

    /** Called with the local URL if the service does not want to deliver a file (any more). */
    @Volatile
    var onRefused: (String) -> Unit = {}

    // The client used for pages decompresses and times out, both of which is wrong for media
    private val client by lazy { DesktopDownloader.client.newBuilder().apply { interceptors().clear() }.build() }

    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = Executors.newCachedThreadPool { Thread(it, "stream-proxy").apply { isDaemon = true } }
            createContext("/", ::handle)
            start()
        }
    }

    /** @return the URL to give to VLC, which is the original one for everything but YouTube */
    fun wrap(url: String, mimeType: String?): String {
        if (!url.toHttpUrl().encodedPath.startsWith("/videoplayback")) return url
        val size = url.toHttpUrl().queryParameter("clen")?.toLongOrNull() ?: return url
        return serve(Source(url, size, mimeType ?: "application/octet-stream"))
    }

    /** The same for a file that yt-dlp has found. YouTube slows down whoever asks for all of it at once. */
    fun wrapParts(url: String, size: Long, mimeType: String, userAgent: String): String =
        serve(Source(url, size, mimeType, userAgent))

    private fun serve(source: Source): String {
        // The name cannot be guessed, so web pages are not able to use this server
        val name = UUID.randomUUID().toString()
        sources[name] = source
        return "http://127.0.0.1:${server.address.port}/$name"
    }

    fun servePlaylist(content: String): String {
        val name = "${UUID.randomUUID()}.m3u8"
        playlists[name] = content.toByteArray()
        return "http://127.0.0.1:${server.address.port}/$name"
    }

    private fun handle(exchange: HttpExchange) {
        exchange.use {
            val name = exchange.requestURI.path.removePrefix("/")
            playlists[name]?.let { content ->
                exchange.responseHeaders.set("Content-Type", "application/vnd.apple.mpegurl")
                exchange.sendResponseHeaders(200, content.size.toLong())
                exchange.responseBody.write(content)
                return
            }
            val source = sources[name]
            if (source == null) {
                exchange.sendResponseHeaders(404, -1)
                return
            }
            val range = exchange.requestHeaders.getFirst("Range")?.let(RANGE::matchEntire)
            val start = range?.groupValues?.get(1)?.toLong() ?: 0
            val end = range?.groupValues?.get(2)?.toLongOrNull()?.coerceAtMost(source.size - 1)
                ?: (source.size - 1)
            if (start > end) {
                exchange.responseHeaders.set("Content-Range", "bytes */${source.size}")
                exchange.sendResponseHeaders(416, -1)
                return
            }

            exchange.responseHeaders.set("Content-Type", source.mimeType)
            exchange.responseHeaders.set("Accept-Ranges", "bytes")
            if (range != null) {
                exchange.responseHeaders.set("Content-Range", "bytes $start-$end/${source.size}")
            }
            val successCode = if (range != null) 206 else 200
            if (exchange.requestMethod == "HEAD") {
                exchange.sendResponseHeaders(successCode, -1)
                return
            }
            // Connect first to be able to pass on errors, for example because the URL has expired
            var response = open(source, start, end)
            if (!response.isSuccessful) {
                response.use { exchange.sendResponseHeaders(it.code, -1) }
                onRefused("http://127.0.0.1:${server.address.port}/$name")
                return
            }
            exchange.sendResponseHeaders(successCode, end - start + 1)

            var position = start
            var failures = 0
            val buffer = ByteArray(64 * 1024)
            while (true) {
                try {
                    response.use {
                        if (!it.isSuccessful) throw UpstreamException("HTTP ${it.code}")
                        val input = it.body.byteStream()
                        while (true) {
                            val count = try {
                                input.read(buffer)
                            } catch (e: IOException) {
                                throw UpstreamException("Connection lost", e)
                            }
                            if (count < 0) break
                            // Fails when VLC is not interested any more, for example after seeking
                            exchange.responseBody.write(buffer, 0, count)
                            position += count
                            failures = 0
                        }
                    }
                } catch (e: UpstreamException) {
                    if (++failures >= ATTEMPTS) throw e
                }
                if (position > end) break
                response = open(source, position, end)
            }
        }
    }

    private class UpstreamException(message: String, cause: Throwable? = null) :
        IOException(message, cause)

    private fun open(source: Source, start: Long, end: Long): Response {
        val last = minOf(end, start + CHUNK_SIZE - 1)
        if (source.userAgent != null) {
            val request = Request.Builder().url(source.url)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=$start-$last")
                .header("User-Agent", source.userAgent)
            return client.newCall(request.build()).execute()
        }
        val request = Request.Builder()
            .url("${source.url}&rn=${requestNumber.incrementAndGet()}&range=$start-$last")
            .post(POST_BODY.toRequestBody())
            .header("Accept-Encoding", "identity")
            .header("TE", "trailers")
        if (YoutubeParsingHelper.isVisionOsStreamingUrl(source.url)) {
            request.header("User-Agent", YoutubeParsingHelper.getVisionOsUserAgent(null))
        } else {
            request.header("User-Agent", DesktopDownloader.USER_AGENT)
        }
        if (YoutubeParsingHelper.isWebStreamingUrl(source.url)) {
            request.header("Origin", "https://www.youtube.com")
                .header("Referer", "https://www.youtube.com")
                .header("Sec-Fetch-Dest", "empty")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Site", "cross-site")
        }
        return client.newCall(request.build()).execute()
    }
}
