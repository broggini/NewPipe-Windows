/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.player

import kotlin.math.abs
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * The main playlist of an HLS stream. VLC would choose a quality by itself, so it gets a playlist
 * with nothing but the chosen one.
 */
class HlsPlaylist private constructor(val variants: List<Variant>, private val media: List<Media>) {

    class Variant internal constructor(
        val height: Int,
        val fps: Int,
        val codecs: String,
        internal val bandwidth: Long,
        internal val isHdr: Boolean,
        internal val audioGroup: String?,
        internal val line: String,
        val url: String
    )

    internal class Media(val attributes: Map<String, String>, val line: String, val url: String?)

    /** The sound in the language the video was made in, if it is separate from the picture. */
    private fun audioOf(variant: Variant): Media? {
        val candidates = media.filter {
            it.attributes["TYPE"] == "AUDIO" && it.attributes["GROUP-ID"] == variant.audioGroup
        }
        return candidates.find { "original" in it.attributes["NAME"].orEmpty().lowercase() }
            ?: candidates.find { it.attributes["DEFAULT"] == "YES" }
            ?: candidates.firstOrNull()
    }

    /** @return the content of a playlist with only [variant] and its sound */
    fun only(variant: Variant): String = buildString {
        appendLine("#EXTM3U")
        audioOf(variant)?.let { appendLine(it.line) }
        appendLine(variant.line)
        appendLine(variant.url)
    }

    /** @return the URL of the sound alone, or of the smallest variant if there is no such thing */
    fun audioUrl(): String? {
        val withBestSound = variants.maxByOrNull { it.bandwidth } ?: return null
        return audioOf(withBestSound)?.url ?: variants.minBy { it.bandwidth }.url
    }

    companion object {
        private const val SEGMENT = "#EXTINF:"
        private const val VARIANT = "#EXT-X-STREAM-INF:"
        private const val MEDIA = "#EXT-X-MEDIA:"
        private val ATTRIBUTE = Regex("""([A-Z0-9-]+)=("[^"]*"|[^",]*)""")
        private val URI = Regex("""URI="([^"]*)"""")

        private fun attributes(line: String): Map<String, String> =
            ATTRIBUTE.findAll(line.substringAfter(':')).associate { (it.groupValues[1]) to it.groupValues[2].trim('"') }

        /**
         * @param text the playlist of a single variant
         * @return when its segments begin, in milliseconds
         */
        fun segmentStarts(text: String): List<Long> {
            var start = 0.0
            return text.lines().filter { it.startsWith(SEGMENT) }.map { line ->
                val begin = (start * 1000).toLong()
                start += line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                begin
            }
        }

        /** @return the playlist, which has no variants if [text] is something else */
        fun parse(text: String, url: String): HlsPlaylist {
            val base = url.toHttpUrl()
            fun absolute(reference: String) = base.resolve(reference)?.toString() ?: reference

            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val media = lines.filter { it.startsWith(MEDIA) }.map { line ->
                val attributes = attributes(line)
                val target = attributes["URI"]?.let(::absolute)
                Media(attributes, URI.replace(line) { "URI=\"$target\"" }, target)
            }
            val variants = lines.withIndex().filter { it.value.startsWith(VARIANT) }.mapNotNull { (index, line) ->
                val attributes = attributes(line)
                val reference = lines.drop(index + 1).firstOrNull { !it.startsWith("#") }
                val height = attributes["RESOLUTION"]?.substringAfter('x')?.toIntOrNull()
                if (reference == null || height == null) return@mapNotNull null
                Variant(
                    height,
                    attributes["FRAME-RATE"]?.toDoubleOrNull()?.toInt() ?: 0,
                    attributes["CODECS"].orEmpty(),
                    attributes["BANDWIDTH"]?.toLongOrNull() ?: 0,
                    attributes["VIDEO-RANGE"].orEmpty() in setOf("PQ", "HLG"),
                    attributes["AUDIO"],
                    // Without these, VLC would look for media that is not in the playlist any more
                    line.replace(Regex(""",(?:SUBTITLES|CLOSED-CAPTIONS|VIDEO)=(?:"[^"]*"|[^",]*)"""), ""),
                    absolute(reference)
                )
            }
            return HlsPlaylist(variants, media)
        }
    }
}

/**
 * VLC can only continue at the beginning of a segment, and always takes the one before the wanted
 * position. A jump by a few seconds could therefore even lead into the wrong direction.
 *
 * @param starts when the segments begin, empty if every position can be reached
 * @return the best position that can be reached, or null if there is none in the wanted direction
 */
internal fun reachablePosition(starts: List<Long>, current: Long, target: Long): Long? {
    if (starts.isEmpty()) return target
    val possible = when {
        target > current -> starts.filter { it > current + SMALLEST_JUMP_MS }
        target < current -> starts.filter { it < current - SMALLEST_JUMP_MS }
        else -> starts
    }
    return possible.minByOrNull { abs(it - target) }
}

private const val SMALLEST_JUMP_MS = 500
