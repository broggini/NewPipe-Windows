/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.download

import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import net.newpipe.desktop.data.Video
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.localization.DateWrapper
import org.schabi.newpipe.extractor.stream.Description
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamType

/** What yt-dlp finds out about a video. Almost everything can be missing. */
@Serializable
class YtDlpVideo(
    val id: String = "",
    val title: String? = null,
    val channel: String? = null,
    @SerialName("channel_url") val channelUrl: String? = null,
    val uploader: String? = null,
    @SerialName("uploader_url") val uploaderUrl: String? = null,
    val description: String? = null,
    val thumbnail: String? = null,
    val duration: Double? = null,
    @SerialName("view_count") val viewCount: Long? = null,
    @SerialName("like_count") val likeCount: Long? = null,
    val timestamp: Double? = null,
    @SerialName("upload_date") val uploadDate: String? = null,
    @SerialName("is_live") val isLive: Boolean? = null,
    private val formats: List<Format>? = null,
    // If there is only one format, it is not in a list
    private val url: String? = null,
    private val protocol: String? = null,
    private val ext: String? = null,
    @SerialName("http_headers") private val headers: Map<String, String>? = null
) {
    @Serializable
    class Format(
        @SerialName("format_id") val id: String = "",
        val url: String? = null,
        /** The main playlist if this is a part of an HLS stream. */
        @SerialName("manifest_url") val manifestUrl: String? = null,
        val protocol: String? = null,
        val ext: String? = null,
        /** "none" if there is no picture, null if unknown. */
        @SerialName("vcodec") val videoCodec: String? = null,
        @SerialName("acodec") val audioCodec: String? = null,
        @SerialName("audio_channels") val channels: Int? = null,
        val height: Int? = null,
        val fps: Double? = null,
        @SerialName("tbr") val bitrate: Double? = null,
        val filesize: Long? = null,
        /** Highest for the language that the video was made in. */
        @SerialName("language_preference") val languagePreference: Int? = null,
        @SerialName("has_drm") private val drm: JsonPrimitive? = null,
        @SerialName("http_headers") private val headers: Map<String, String>? = null
    ) {
        val hasPicture get() = videoCodec != NONE
        val hasSound get() = audioCodec != NONE
        val isFile get() = protocol == "https" || protocol == "http"
        val isHls get() = protocol.orEmpty().startsWith("m3u8")
        val userAgent get() = headers?.get("User-Agent")
        internal val isUsable
            get() = url != null && ext != "mhtml" && drm?.content != "true" && (hasPicture || hasSound)
    }

    /** Everything that is not encrypted. */
    val usableFormats: List<Format> by lazy {
        formats.orEmpty().ifEmpty { listOf(Format(url = url, protocol = protocol, ext = ext, headers = headers)) }
            .filter { it.isUsable }
    }

    /** @param video the entry of the queue, for what yt-dlp does not know */
    fun toInfo(video: Video): StreamInfo {
        val type = when {
            isLive == true -> if (video.isAudio) StreamType.AUDIO_LIVE_STREAM else StreamType.LIVE_STREAM
            video.isLive -> StreamType.VIDEO_STREAM
            else -> video.streamType
        }
        val name = title ?: video.title
        return StreamInfo(video.serviceId, video.url, video.url, type, id, name, 0).also { info ->
            info.uploaderName = channel ?: uploader ?: video.uploader
            info.uploaderUrl = channelUrl ?: video.uploaderUrl ?: uploaderUrl.orEmpty()
            info.duration = duration?.toLong() ?: video.duration
            info.description = Description.of(description, Description.Type.PLAIN_TEXT)
            (thumbnail ?: video.thumbnailUrl)?.let {
                val level = Image.ResolutionLevel.UNKNOWN
                info.thumbnails = listOf(Image(it, Image.HEIGHT_UNKNOWN, Image.WIDTH_UNKNOWN, level))
            }
            viewCount?.let { info.viewCount = it }
            likeCount?.let { info.likeCount = it }
            uploadInstant()?.let { info.uploadDate = DateWrapper(it, timestamp == null) }
        }
    }

    private fun uploadInstant(): Instant? = try {
        timestamp?.let { Instant.ofEpochSecond(it.toLong()) }
            ?: uploadDate?.let {
                LocalDate.parse(it, DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay().toInstant(ZoneOffset.UTC)
            }
    } catch (e: DateTimeParseException) {
        null
    }

    companion object {
        private const val NONE = "none"
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        fun parse(text: String): YtDlpVideo = try {
            json.decodeFromString(serializer(), text)
        } catch (e: SerializationException) {
            throw IOException("yt-dlp has given an answer that NewPipe does not understand", e)
        }
    }
}
