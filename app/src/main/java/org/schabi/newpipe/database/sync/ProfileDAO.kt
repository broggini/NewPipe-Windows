/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.database.sync

import androidx.room3.Dao
import androidx.room3.Query
import org.schabi.newpipe.database.playlist.model.PlaylistEntity
import org.schabi.newpipe.database.playlist.model.PlaylistRemoteEntity
import org.schabi.newpipe.database.stream.model.StreamEntity
import org.schabi.newpipe.database.subscription.SubscriptionEntity

/**
 * The parts of the database that belong to the online profile. In contrast to the other DAOs, all
 * functions return what is stored right now and compare URLs exactly: channel ids may contain
 * underscores, which are wildcards for `LIKE`.
 */
@Dao
interface ProfileDAO {
    @Query("SELECT * FROM subscriptions WHERE url IS NOT NULL ORDER BY uid")
    fun getSubscriptions(): List<SubscriptionEntity>

    @Query("DELETE FROM subscriptions WHERE service_id = :serviceId AND url = :url")
    fun deleteSubscription(serviceId: Int, url: String): Int

    @Query("SELECT * FROM remote_playlists WHERE url IS NOT NULL ORDER BY display_index, uid")
    fun getRemotePlaylists(): List<PlaylistRemoteEntity>

    @Query("DELETE FROM remote_playlists WHERE service_id = :serviceId AND url = :url")
    fun deleteRemotePlaylist(serviceId: Int, url: String): Int

    @Query("SELECT * FROM playlists ORDER BY display_index, uid")
    fun getPlaylists(): List<PlaylistEntity>

    @Query(
        """
        SELECT streams.* FROM playlist_stream_join

        INNER JOIN streams
        ON streams.uid = stream_id

        WHERE playlist_id = :playlistId
        ORDER BY join_index
        """
    )
    fun getPlaylistStreams(playlistId: Long): List<StreamEntity>

    @Query("SELECT uid FROM streams WHERE service_id = :serviceId AND url = :url")
    fun getStreamId(serviceId: Int, url: String): Long
}
