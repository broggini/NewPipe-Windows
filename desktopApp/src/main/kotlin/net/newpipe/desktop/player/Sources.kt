/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.player

import java.io.IOException
import java.util.Locale
import net.newpipe.desktop.download.YtDlpVideo
import net.newpipe.desktop.extract.DesktopDownloader
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.VideoStream

/** One entry of the quality menu. Frame rates are only distinguished if they are high. */
data class Quality(val label: String, val height: Int, val fps: Int) {
    constructor(height: Int, fps: Int) : this(
        if (fps > 30) "${height}p$fps" else "${height}p",
        height,
        fps.coerceAtLeast(30)
    )
}

/** What VLC has to open. */
data class Source(
    val url: String,
    val audioUrl: String? = null,
    val userAgent: String? = null,
    val quality: Quality? = null,
    /** Everything that [quality] could be instead, best first. */
    val qualities: List<Quality> = emptyList(),
    /** The playlist with the segments that VLC is going to load, if it is an HLS stream. */
    val segmentsUrl: String? = null
)

class NothingPlayableException : Exception("This video has no stream that can be played here")

/**
 * Finds out what to play. Blocks, because it may have to load a playlist.
 *
 * YouTube offers most videos both as HLS stream and as separate files for picture and sound. The
 * HLS stream is preferred: it starts and seeks faster, and about half of the time YouTube refuses to
 * deliver more than the beginning of the files.
 *
 * @param maxHeight the preferred resolution; a lower one is used if it is not available
 * @param audioOnly whether the picture is not needed
 */
fun StreamInfo.selectSource(maxHeight: Int, audioOnly: Boolean): Source {
    val hls = hlsUrl?.ifEmpty { null }
    if (hls != null) hlsSource(hls, hlsUserAgent(hls), maxHeight, audioOnly)?.let { return it }
    return fileSource(maxHeight, audioOnly)
        ?: (hls ?: dashMpdUrl?.ifEmpty { null })?.let { Source(it) }
        ?: throw NothingPlayableException()
}

private fun isYouTube(url: String) = url.contains(".youtube.com/") || url.contains(".googlevideo.com/")

private fun hlsUserAgent(url: String): String? =
    if (isYouTube(url)) YoutubeParsingHelper.getVisionOsUserAgent(null) else null

/** @return the best of [available] that is not larger than wanted, or the smallest one */
private fun <T> choose(available: List<T>, maxHeight: Int, quality: (T) -> Quality): T? =
    available.firstOrNull { quality(it).height <= maxHeight } ?: available.lastOrNull()

private val BEST_FIRST = compareByDescending<Quality> { it.height }.thenByDescending { it.fps }

/** H.264 is decoded in hardware everywhere, AV1 only by recent graphics cards. */
private fun codecRank(codec: String): Int = codec.lowercase(Locale.ROOT).let {
    when {
        it.startsWith("avc") -> 0
        it.isEmpty() -> 1
        it.startsWith("vp") -> 2
        else -> 3
    }
}

// region HLS

private fun download(url: String, userAgent: String?): Pair<String, String>? = try {
    val request = Request.Builder().url(url).header("User-Agent", userAgent ?: DesktopDownloader.USER_AGENT)
    DesktopDownloader.client.newCall(request.build()).execute().use {
        if (it.isSuccessful) it.request.url.toString() to it.body.string() else null
    }
} catch (e: IOException) {
    null
}

/** Blocks. @return see [reachablePosition] */
fun Source.segmentStarts(): List<Long> {
    val (_, text) = segmentsUrl?.let { download(it, userAgent) } ?: return emptyList()
    return HlsPlaylist.segmentStarts(text)
}

private fun hlsSource(url: String, userAgent: String?, maxHeight: Int, audioOnly: Boolean): Source? {
    val (finalUrl, text) = download(url, userAgent) ?: return null
    val playlist = HlsPlaylist.parse(text, finalUrl)
    val variants = playlist.variants.filter { !it.isHdr }.ifEmpty { playlist.variants }
        .groupBy { Quality(it.height, it.fps) }
        .mapValues { (_, same) ->
            same.sortedWith(compareBy<HlsPlaylist.Variant> { codecRank(it.codecs) }.thenByDescending { it.bandwidth })
                .first()
        }
        .toSortedMap(BEST_FIRST)
    if (audioOnly) {
        return playlist.audioUrl()?.let {
            Source(it, userAgent = userAgent, qualities = variants.keys.toList(), segmentsUrl = it)
        }
    }
    val (quality, variant) = choose(variants.entries.toList(), maxHeight) { it.key } ?: return null
    return Source(
        url = StreamProxy.servePlaylist(playlist.only(variant)),
        userAgent = userAgent,
        quality = quality,
        qualities = variants.keys.toList(),
        segmentsUrl = variant.url
    )
}

// endregion
// region Files

private fun StreamInfo.fileSource(maxHeight: Int, audioOnly: Boolean): Source? {
    val streams = (videoOnlyStreams.orEmpty() + videoStreams.orEmpty()).filter { it.isPlayable() }
        .mapNotNull { stream -> stream.quality()?.let { it to stream } }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, same) -> same.minBy { codecRank(it.codec.orEmpty()) } }
        .toSortedMap(BEST_FIRST)
    val audio = bestAudio()
    val qualities = streams.keys.toList()

    if (audioOnly || streams.isEmpty()) {
        if (audio != null) return Source(audio.proxied(), qualities = qualities)
    }
    val (quality, video) = choose(streams.entries.toList(), maxHeight) { it.key } ?: return null
    return Source(
        url = video.proxied(),
        audioUrl = if (video.isVideoOnly()) audio?.proxied() else null,
        quality = quality,
        qualities = qualities
    )
}

private val RESOLUTION = Regex("""(\d+)p.*""")

private fun VideoStream.quality(): Quality? {
    val lines = RESOLUTION.matchEntire(getResolution().orEmpty())?.groupValues?.get(1)?.toInt()
        ?: height.takeIf { it > 0 }
    return lines?.let { Quality(it, fps.coerceAtLeast(0)) }
}

private fun Stream.isPlayable() = isUrl && when (deliveryMethod) {
    DeliveryMethod.PROGRESSIVE_HTTP, DeliveryMethod.HLS, DeliveryMethod.DASH -> true
    else -> false
}

private fun StreamInfo.bestAudio(): AudioStream? = audioStreams.orEmpty()
    .filter { it.isPlayable() }
    .sortedWith(
        // The language the video was made in, not a dubbed version or an audio description
        compareBy<AudioStream> { it.trackRank() }
            .thenBy { it.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP }
            .thenByDescending { it.averageBitrate }
    )
    .firstOrNull()

private fun AudioStream.trackRank(): Int = when (audioTrackType) {
    null, AudioTrackType.ORIGINAL -> 0
    AudioTrackType.SECONDARY -> 1
    AudioTrackType.DUBBED -> 2
    AudioTrackType.DESCRIPTIVE -> 3
}

private fun Stream.proxied() = StreamProxy.wrap(content, format?.mimeType)

// endregion
// region Sound for downloads

enum class SoundCodec { AAC, MP3, OTHER }

/** Sound that FFmpeg can load. */
data class Sound(val url: String, val codec: SoundCodec, val userAgent: String? = null)

/** Blocks. @return where the sound of this video can be loaded from, in the order to try it */
fun StreamInfo.sounds(): List<Sound> = buildList {
    audioStreams.orEmpty()
        .filter { it.isPlayable() && it.deliveryMethod != DeliveryMethod.DASH }
        .sortedWith(
            compareBy<AudioStream> { it.trackRank() }
                .thenBy { it.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP }
                // Does not have to be converted
                .thenBy { it.codec() == SoundCodec.OTHER }
                .thenByDescending { it.averageBitrate }
        )
        .firstOrNull()
        ?.let { add(Sound(it.proxied(), it.codec(), DesktopDownloader.USER_AGENT)) }
    // YouTube often refuses to deliver more than the beginning of files, but not of this
    hlsUrl?.ifEmpty { null }?.let { hls ->
        val codec = if (isYouTube(hls)) SoundCodec.AAC else SoundCodec.OTHER
        hlsSource(hls, hlsUserAgent(hls), 0, audioOnly = true)?.let { add(Sound(it.url, codec, it.userAgent)) }
    }
}

private fun AudioStream.codec() = when (format) {
    MediaFormat.M4A -> SoundCodec.AAC
    MediaFormat.MP3 -> SoundCodec.MP3
    else -> SoundCodec.OTHER
}

// endregion
// region yt-dlp

/**
 * The same as for [StreamInfo], but with what yt-dlp has found. Here the files come first: yt-dlp
 * only mentions those that it expects to get, and the HLS stream may be what has just failed.
 */
fun YtDlpVideo.selectSource(maxHeight: Int, audioOnly: Boolean): Source {
    val files = if (isLive == true) null else fileSource(maxHeight, audioOnly)
    return files ?: hlsSource(maxHeight, audioOnly) ?: throw NothingPlayableException()
}

private fun YtDlpVideo.fileSource(maxHeight: Int, audioOnly: Boolean): Source? {
    val files = usableFormats.filter { it.isFile }
    val videos = files.filter { it.hasPicture && it.height != null }
        .groupBy { Quality(it.height!!, it.fps?.toInt() ?: 0) }
        .mapValues { (_, same) -> same.minBy { codecRank(it.videoCodec.orEmpty()) } }
        .toSortedMap(BEST_FIRST)
    val audio = files.filter { !it.hasPicture }.sortedWith(
        compareByDescending<YtDlpVideo.Format> { it.languagePreference ?: -1 }
            .thenBy { (it.channels ?: 2) > 2 } // Surround sound would only be mixed down again
            .thenBy { it.id.endsWith("-drc") } // With the loud and quiet parts evened out
            .thenByDescending { it.bitrate ?: 0.0 }
    ).firstOrNull()
    val qualities = videos.keys.toList()

    if (audioOnly || videos.isEmpty()) {
        val sound = audio ?: files.filter { it.height == null }.maxByOrNull { it.bitrate ?: 0.0 }
        if (sound != null) return Source(sound.proxied(), userAgent = sound.userAgent, qualities = qualities)
    }
    val (quality, video) = choose(videos.entries.toList(), maxHeight) { it.key } ?: return null
    return Source(
        url = video.proxied(),
        audioUrl = if (video.hasSound) null else audio?.proxied(),
        userAgent = video.userAgent,
        quality = quality,
        qualities = qualities
    )
}

private fun YtDlpVideo.hlsSource(maxHeight: Int, audioOnly: Boolean): Source? {
    val parts = usableFormats.filter { it.isHls }
    return parts.filter { it.manifestUrl != null }.distinctBy { it.manifestUrl }
        .firstNotNullOfOrNull { hlsSource(it.manifestUrl!!, it.userAgent, maxHeight, audioOnly) }
        ?: parts.maxByOrNull { it.bitrate ?: 0.0 }?.let { Source(it.url!!, userAgent = it.userAgent) }
}

private fun YtDlpVideo.Format.proxied(): String {
    val address = url!!.toHttpUrl()
    val size = filesize ?: address.queryParameter("clen")?.toLongOrNull()
    val agent = userAgent
    if (!address.host.endsWith(".googlevideo.com") || size == null || agent == null) return "$address"
    return StreamProxy.wrapParts("$address", size, "${if (hasPicture) "video" else "audio"}/$ext", agent)
}

// endregion
