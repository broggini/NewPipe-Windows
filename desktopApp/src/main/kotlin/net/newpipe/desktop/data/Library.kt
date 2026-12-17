/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.data

import java.sql.ResultSet
import java.time.Duration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import net.newpipe.sync.ItemKey
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.StreamType

/** Subscriptions, playlists, history and feed. All functions block and must not be called from the UI thread. */
class Library(internal val database: Database) {
    private val mutableVersion = MutableStateFlow(0L)

    /** Changes whenever something in the library may have changed. */
    val version: StateFlow<Long> = mutableVersion.asStateFlow()

    private val mutableSyncedDataVersion = MutableStateFlow(0L)

    /** Like [version], but only for what is kept in the online profile. */
    val syncedDataVersion: StateFlow<Long> = mutableSyncedDataVersion.asStateFlow()

    private fun changed(synced: Boolean = false) {
        mutableVersion.update { it + 1 }
        if (synced) mutableSyncedDataVersion.update { it + 1 }
    }

    // region Subscriptions

    fun subscriptions(): List<Subscription> = database.query(
        "SELECT * FROM subscriptions WHERE url IS NOT NULL ORDER BY name COLLATE NOCASE"
    ) {
        Subscription(
            it.getLong("uid"),
            it.getInt("service_id"),
            it.getString("url"),
            it.getString("name").orEmpty(),
            it.getString("avatar_url")
        )
    }

    fun isSubscribed(key: ItemKey): Boolean = database.query(
        "SELECT 1 FROM subscriptions WHERE service_id = ? AND url = ?",
        key.serviceId,
        key.url
    ) { true }.isNotEmpty()

    fun subscribe(serviceId: Int, url: String, name: String, avatarUrl: String?) {
        insertSubscription(serviceId, url, name, avatarUrl)
        changed(synced = true)
    }

    internal fun insertSubscription(
        serviceId: Int,
        url: String,
        name: String,
        avatarUrl: String?,
        subscriberCount: Long? = null,
        description: String? = null
    ): Boolean = database.insert(
        """INSERT OR IGNORE INTO subscriptions
            (service_id, url, name, avatar_url, subscriber_count, description, notification_mode)
            VALUES (?, ?, ?, ?, ?, ?, 0)""",
        serviceId,
        url,
        name,
        avatarUrl,
        subscriberCount,
        description
    ) != null

    fun unsubscribe(key: ItemKey) {
        deleteSubscription(key)
        changed(synced = true)
    }

    internal fun deleteSubscription(key: ItemKey) = database.update(
        "DELETE FROM subscriptions WHERE service_id = ? AND url = ?",
        key.serviceId,
        key.url
    )

    /** Keeps name and image of a subscribed channel up to date. */
    fun refreshSubscription(info: ChannelInfo) {
        val updated = database.update(
            """UPDATE subscriptions SET name = ?, avatar_url = COALESCE(?, avatar_url),
                subscriber_count = ?, description = ? WHERE service_id = ? AND url = ?""",
            info.name,
            info.avatars.bestFor(AVATAR_HEIGHT),
            info.subscriberCount,
            info.description,
            info.serviceId,
            info.url
        )
        if (updated > 0) changed()
    }

    // endregion
    // region Feed

    fun feed(limit: Int = 500): List<Video> = database.query(
        """SELECT streams.*, progress_time FROM streams
            LEFT JOIN stream_state ON stream_id = uid
            WHERE uid IN (SELECT stream_id FROM feed)
            ORDER BY upload_date IS NULL DESC, upload_date DESC LIMIT ?""",
        limit
    ) { it.toVideo() }

    fun updateFeed(subscription: Subscription, videos: List<Video>) {
        val oldest = System.currentTimeMillis() - FEED_AGE.toMillis()
        database.transaction {
            val exists = query("SELECT 1 FROM subscriptions WHERE uid = ?", subscription.uid) { true }
            if (exists.isEmpty()) return@transaction
            videos.filter { it.uploadDate == null || it.uploadDate >= oldest }.forEach { video ->
                update(
                    "INSERT OR IGNORE INTO feed (stream_id, subscription_id) VALUES (?, ?)",
                    upsertStream(video),
                    subscription.uid
                )
            }
            update(
                """DELETE FROM feed WHERE stream_id IN
                    (SELECT uid FROM streams WHERE upload_date IS NOT NULL AND upload_date < ?)""",
                oldest
            )
            update(
                """INSERT OR REPLACE INTO feed_last_updated (subscription_id, last_updated)
                    VALUES (?, ?)""",
                subscription.uid,
                System.currentTimeMillis()
            )
        }
        changed()
    }

    fun feedLastUpdated(): Map<Long, Long> = database.query(
        "SELECT subscription_id, last_updated FROM feed_last_updated WHERE last_updated IS NOT NULL"
    ) { it.getLong(1) to it.getLong(2) }.toMap()

    // endregion
    // region Playlists

    fun playlists(): List<LocalPlaylist> = database.query(
        """SELECT p.uid, p.name,
                (SELECT COUNT(*) FROM playlist_stream_join WHERE playlist_id = p.uid) AS video_count,
                COALESCE(
                    (SELECT thumbnail_url FROM streams WHERE uid = p.thumbnail_stream_id),
                    (SELECT thumbnail_url FROM streams JOIN playlist_stream_join ON stream_id = uid
                        WHERE playlist_id = p.uid ORDER BY join_index LIMIT 1)
                ) AS thumbnail_url
            FROM playlists p ORDER BY p.display_index, p.uid DESC"""
    ) {
        LocalPlaylist(
            it.getLong("uid"),
            it.getString("name").orEmpty(),
            it.getString("thumbnail_url"),
            it.getInt("video_count")
        )
    }

    fun playlistVideos(uid: Long): List<Video> = database.query(
        """SELECT streams.*, progress_time FROM playlist_stream_join j
            JOIN streams ON streams.uid = j.stream_id
            LEFT JOIN stream_state s ON s.stream_id = streams.uid
            WHERE playlist_id = ? ORDER BY join_index""",
        uid
    ) { it.toVideo() }

    fun createPlaylist(name: String, videos: List<Video> = emptyList()): Long {
        val uid = database.transaction { insertPlaylist(name, videos) }
        changed(synced = true)
        return uid
    }

    internal fun insertPlaylist(name: String, videos: List<Video>): Long {
        val uid = database.insert(
            """INSERT INTO playlists
                (name, is_thumbnail_permanent, thumbnail_stream_id, display_index)
                VALUES (?, 0, -1, -1)""",
            name
        )!!
        replacePlaylistVideos(uid, videos)
        return uid
    }

    fun addToPlaylist(uid: Long, videos: List<Video>) {
        database.transaction { replacePlaylistVideos(uid, playlistVideos(uid) + videos) }
        changed(synced = true)
    }

    fun setPlaylistVideos(uid: Long, videos: List<Video>) {
        database.transaction { replacePlaylistVideos(uid, videos) }
        changed(synced = true)
    }

    internal fun replacePlaylistVideos(uid: Long, videos: List<Video>) {
        val ids = videos.map { insertStream(it) }
        database.update("DELETE FROM playlist_stream_join WHERE playlist_id = ?", uid)
        ids.forEachIndexed { index, id ->
            database.update(
                "INSERT INTO playlist_stream_join (playlist_id, stream_id, join_index) VALUES (?, ?, ?)",
                uid,
                id,
                index
            )
        }
        // Like on Android: the first video is the thumbnail unless the user has chosen another one
        val permanent = database.query(
            "SELECT thumbnail_stream_id FROM playlists WHERE uid = ? AND is_thumbnail_permanent",
            uid
        ) { it.getLong(1) }.singleOrNull()
        if (permanent == null || permanent !in ids) {
            database.update(
                """UPDATE playlists SET is_thumbnail_permanent = 0, thumbnail_stream_id = ?
                    WHERE uid = ?""",
                ids.firstOrNull() ?: -1L,
                uid
            )
        }
    }

    fun renamePlaylist(uid: Long, name: String) {
        database.update("UPDATE playlists SET name = ? WHERE uid = ?", name, uid)
        changed(synced = true)
    }

    fun deletePlaylist(uid: Long) {
        database.update("DELETE FROM playlists WHERE uid = ?", uid)
        changed(synced = true)
    }

    fun bookmarks(): List<BookmarkedPlaylist> = database.query(
        "SELECT * FROM remote_playlists WHERE url IS NOT NULL ORDER BY display_index, uid DESC"
    ) {
        BookmarkedPlaylist(
            it.getLong("uid"),
            it.getInt("service_id"),
            it.getString("url"),
            it.getString("name").orEmpty(),
            it.getString("thumbnail_url"),
            it.getString("uploader"),
            it.longOrNull("stream_count")
        )
    }

    fun isBookmarked(key: ItemKey): Boolean = database.query(
        "SELECT 1 FROM remote_playlists WHERE service_id = ? AND url = ?",
        key.serviceId,
        key.url
    ) { true }.isNotEmpty()

    fun bookmark(info: PlaylistInfo) {
        insertBookmark(
            info.serviceId,
            info.url,
            info.name.orEmpty(),
            info.thumbnails.ifEmpty { info.uploaderAvatars }.bestFor(250),
            info.uploaderName,
            info.streamCount
        )
        changed(synced = true)
    }

    internal fun insertBookmark(
        serviceId: Int,
        url: String,
        name: String,
        thumbnailUrl: String?,
        uploader: String?,
        videoCount: Long?
    ): Boolean = database.insert(
        """INSERT OR IGNORE INTO remote_playlists
            (service_id, name, url, thumbnail_url, uploader, display_index, stream_count)
            VALUES (?, ?, ?, ?, ?, -1, ?)""",
        serviceId,
        name,
        url,
        thumbnailUrl,
        uploader,
        videoCount
    ) != null

    fun removeBookmark(key: ItemKey) {
        deleteBookmark(key)
        changed(synced = true)
    }

    internal fun deleteBookmark(key: ItemKey) = database.update(
        "DELETE FROM remote_playlists WHERE service_id = ? AND url = ?",
        key.serviceId,
        key.url
    )

    // endregion
    // region History

    fun history(limit: Int = 500): List<Video> = database.query(
        """SELECT streams.*, progress_time, MAX(access_date) AS last_access FROM stream_history h
            JOIN streams ON streams.uid = h.stream_id
            LEFT JOIN stream_state s ON s.stream_id = streams.uid
            GROUP BY streams.uid ORDER BY last_access DESC LIMIT ?""",
        limit
    ) { it.toVideo() }

    fun addToHistory(video: Video) {
        database.transaction {
            val id = upsertStream(video)
            val repeatCount = query(
                "SELECT SUM(repeat_count) FROM stream_history WHERE stream_id = ?",
                id
            ) { it.getLong(1) }.single()
            update("DELETE FROM stream_history WHERE stream_id = ?", id)
            update(
                "INSERT INTO stream_history (stream_id, access_date, repeat_count) VALUES (?, ?, ?)",
                id,
                System.currentTimeMillis(),
                repeatCount + 1
            )
        }
        changed()
    }

    fun removeFromHistory(key: ItemKey) {
        database.transaction {
            listOf("stream_history", "stream_state").forEach { table ->
                update(
                    """DELETE FROM $table WHERE stream_id IN
                        (SELECT uid FROM streams WHERE service_id = ? AND url = ?)""",
                    key.serviceId,
                    key.url
                )
            }
        }
        changed()
    }

    fun clearHistory() {
        database.transaction {
            update("DELETE FROM stream_history")
            update("DELETE FROM stream_state")
            update("DELETE FROM search_history")
        }
        changed()
    }

    fun progress(key: ItemKey): Long? = database.query(
        """SELECT progress_time FROM stream_state JOIN streams ON uid = stream_id
            WHERE service_id = ? AND url = ?""",
        key.serviceId,
        key.url
    ) { it.getLong(1) }.singleOrNull()

    fun saveProgress(video: Video, milliseconds: Long) {
        database.transaction {
            update(
                "INSERT OR REPLACE INTO stream_state (stream_id, progress_time) VALUES (?, ?)",
                insertStream(video),
                milliseconds
            )
        }
        changed()
    }

    fun addSearch(serviceId: Int, search: String) {
        database.transaction {
            update("DELETE FROM search_history WHERE service_id = ? AND search = ?", serviceId, search)
            update(
                "INSERT INTO search_history (creation_date, service_id, search) VALUES (?, ?, ?)",
                System.currentTimeMillis(),
                serviceId,
                search
            )
        }
    }

    fun searches(prefix: String, limit: Int = 5): List<String> = database.query(
        """SELECT search FROM search_history WHERE search LIKE ? || '%'
            GROUP BY search ORDER BY MAX(creation_date) DESC LIMIT ?""",
        prefix,
        limit
    ) { it.getString(1) }

    // endregion
    // region Streams

    /** Keeps what is stored already, which is often more complete. */
    internal fun insertStream(video: Video): Long =
        database.insert(
            """INSERT OR IGNORE INTO streams
                (service_id, url, title, stream_type, duration, uploader, uploader_url,
                    thumbnail_url, view_count, textual_upload_date, upload_date,
                    is_upload_date_approximation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            video.serviceId,
            video.url,
            video.title,
            video.streamType.name,
            video.duration,
            video.uploader,
            video.uploaderUrl,
            video.thumbnailUrl,
            video.viewCount,
            video.textualUploadDate,
            video.uploadDate,
            video.uploadDate?.let { if (video.uploadDateIsApproximate) 1 else 0 }
        ) ?: database.query(
            "SELECT uid FROM streams WHERE service_id = ? AND url = ?",
            video.serviceId,
            video.url
        ) { it.getLong(1) }.single()

    private fun upsertStream(video: Video): Long {
        val id = insertStream(video)
        database.update(
            """UPDATE streams SET title = ?, stream_type = ?,
                duration = CASE WHEN ? >= 0 THEN ? ELSE duration END,
                uploader = ?, uploader_url = COALESCE(?, uploader_url),
                thumbnail_url = COALESCE(?, thumbnail_url), view_count = COALESCE(?, view_count)
                WHERE uid = ?""",
            video.title,
            video.streamType.name,
            video.duration,
            video.duration,
            video.uploader,
            video.uploaderUrl,
            video.thumbnailUrl,
            video.viewCount,
            id
        )
        // An exact date replaces an approximate one like "2 weeks ago", but not the other way round
        if (video.uploadDate != null) {
            database.update(
                """UPDATE streams SET upload_date = ?, textual_upload_date = ?,
                    is_upload_date_approximation = ?
                    WHERE uid = ? AND (upload_date IS NULL OR ? = 0)""",
                video.uploadDate,
                video.textualUploadDate,
                if (video.uploadDateIsApproximate) 1 else 0,
                id,
                if (video.uploadDateIsApproximate) 1 else 0
            )
        }
        return id
    }

    fun deleteOrphans() = database.transaction {
        update(
            """DELETE FROM streams WHERE
                NOT EXISTS (SELECT 1 FROM stream_history WHERE stream_id = streams.uid)
                AND NOT EXISTS (SELECT 1 FROM playlist_stream_join WHERE stream_id = streams.uid)
                AND NOT EXISTS (SELECT 1 FROM feed WHERE stream_id = streams.uid)"""
        )
    }

    // endregion

    internal fun notifyImported() = changed(synced = true)

    /** For changes that came from the online profile and do not have to be sent there again. */
    internal fun notifySynced() = changed()

    private companion object {
        const val AVATAR_HEIGHT = 80
        val FEED_AGE: Duration = Duration.ofDays(13 * 7)
    }
}

/** @param hasProgress whether the query includes the column progress_time */
internal fun ResultSet.toVideo(hasProgress: Boolean = true) = Video(
    serviceId = getInt("service_id"),
    url = getString("url"),
    title = getString("title"),
    uploader = getString("uploader").orEmpty(),
    uploaderUrl = getString("uploader_url"),
    thumbnailUrl = getString("thumbnail_url"),
    streamType = StreamType.entries.find { it.name == getString("stream_type") }
        ?: StreamType.VIDEO_STREAM,
    duration = getLong("duration"),
    viewCount = longOrNull("view_count"),
    textualUploadDate = getString("textual_upload_date"),
    uploadDate = longOrNull("upload_date"),
    uploadDateIsApproximate = getBoolean("is_upload_date_approximation"),
    progress = if (hasProgress) longOrNull("progress_time") else null
)
