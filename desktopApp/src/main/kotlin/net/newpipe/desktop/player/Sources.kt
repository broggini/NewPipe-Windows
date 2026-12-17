/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.player

import java.io.IOException
import java.util.Locale
import net.newpipe.desktop.extract.DesktopDownloader
import okhttp3.Request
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
    if (hls != null) {
        val userAgent = if (hls.contains(".youtube.com/") || hls.contains(".googlevideo.com/")) {
            YoutubeParsingHelper.getVisionOsUserAgent(null)
        } else {
            null
        }
        hlsSource(hls, userAgent, maxHeight, audioOnly)?.let { return it }
    }
    return fileSource(maxHeight, audioOnly)
        ?: (hls ?: dashMpdUrl?.ifEmpty { null })?.let { Source(it) }
        ?: throw NothingPlayableException()
}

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
        compareBy<AudioStream> {
            when (it.audioTrackType) {
                null, AudioTrackType.ORIGINAL -> 0
                AudioTrackType.SECONDARY -> 1
                AudioTrackType.DUBBED -> 2
                AudioTrackType.DESCRIPTIVE -> 3
            }
        }
            .thenBy { it.deliveryMethod != DeliveryMethod.PROGRESSIVE_HTTP }
            .thenByDescending { it.averageBitrate }
    )
    .firstOrNull()

private fun Stream.proxied() = StreamProxy.wrap(content, format?.mimeType)

// endregion
