/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.data

import net.newpipe.sync.ItemKey
import net.newpipe.sync.SyncStream
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

/** A stream in a list, no matter if it comes from a service or from the database. */
data class Video(
    val serviceId: Int,
    val url: String,
    val title: String,
    val uploader: String = "",
    val uploaderUrl: String? = null,
    val thumbnailUrl: String? = null,
    val streamType: StreamType = StreamType.VIDEO_STREAM,
    /** Seconds, or negative if unknown. */
    val duration: Long = -1,
    val viewCount: Long? = null,
    val textualUploadDate: String? = null,
    /** Milliseconds since the epoch. */
    val uploadDate: Long? = null,
    val uploadDateIsApproximate: Boolean = false,
    /** Where playback stopped last time, in milliseconds. */
    val progress: Long? = null
) {
    val key get() = ItemKey(serviceId, url)

    val isLive: Boolean
        get() = streamType == StreamType.LIVE_STREAM || streamType == StreamType.AUDIO_LIVE_STREAM

    val isAudio: Boolean
        get() = streamType == StreamType.AUDIO_STREAM ||
            streamType == StreamType.AUDIO_LIVE_STREAM ||
            streamType == StreamType.POST_LIVE_AUDIO_STREAM

    constructor(item: StreamInfoItem) : this(
        serviceId = item.serviceId,
        url = item.url,
        title = item.name.orEmpty(),
        uploader = item.uploaderName.orEmpty(),
        uploaderUrl = item.uploaderUrl?.ifEmpty { null },
        thumbnailUrl = item.thumbnails.bestFor(THUMBNAIL_HEIGHT),
        streamType = item.streamType,
        duration = item.duration,
        viewCount = item.viewCount.takeIf { it >= 0 },
        textualUploadDate = item.textualUploadDate,
        uploadDate = item.uploadDate?.offsetDateTime()?.toInstant()?.toEpochMilli(),
        uploadDateIsApproximate = item.uploadDate?.isApproximation ?: false
    )

    constructor(info: StreamInfo) : this(
        serviceId = info.serviceId,
        url = info.url,
        title = info.name.orEmpty(),
        uploader = info.uploaderName.orEmpty(),
        uploaderUrl = info.uploaderUrl?.ifEmpty { null },
        thumbnailUrl = info.thumbnails.bestFor(THUMBNAIL_HEIGHT),
        streamType = info.streamType,
        duration = info.duration,
        viewCount = info.viewCount.takeIf { it >= 0 },
        textualUploadDate = info.textualUploadDate,
        uploadDate = info.uploadDate?.offsetDateTime()?.toInstant()?.toEpochMilli(),
        uploadDateIsApproximate = info.uploadDate?.isApproximation ?: false
    )

    constructor(stream: SyncStream) : this(
        serviceId = stream.serviceId,
        url = stream.url,
        title = stream.title,
        uploader = stream.uploader,
        uploaderUrl = stream.uploaderUrl,
        thumbnailUrl = stream.thumbnailUrl,
        streamType = StreamType.entries.find { it.name == stream.streamType }
            ?: StreamType.VIDEO_STREAM,
        duration = stream.duration,
        uploadDate = stream.uploadDate
    )

    fun toSyncStream() = SyncStream(
        serviceId = serviceId,
        url = url,
        title = title,
        streamType = streamType.name,
        duration = duration,
        uploader = uploader,
        uploaderUrl = uploaderUrl,
        thumbnailUrl = thumbnailUrl,
        uploadDate = uploadDate
    )

    private companion object {
        const val THUMBNAIL_HEIGHT = 250
    }
}

/** The smallest image that is large enough, or else the largest one. */
fun List<Image>.bestFor(height: Int): String? {
    val known = filter { it.height > 0 }
    return (
        known.filter { it.height >= height }.minByOrNull { it.height }
            ?: known.maxByOrNull { it.height }
            ?: firstOrNull()
        )?.url
}

data class Subscription(
    val uid: Long,
    val serviceId: Int,
    val url: String,
    val name: String,
    val avatarUrl: String?
)

data class LocalPlaylist(
    val uid: Long,
    val name: String,
    val thumbnailUrl: String?,
    val videoCount: Int
)

data class BookmarkedPlaylist(
    val uid: Long,
    val serviceId: Int,
    val url: String,
    val name: String,
    val thumbnailUrl: String?,
    val uploader: String?,
    val videoCount: Long?
)
