/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.sync

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import java.time.Instant
import java.time.ZoneOffset
import net.newpipe.sync.LocalData
import net.newpipe.sync.LocalPlaylistRow
import net.newpipe.sync.LocalStore
import net.newpipe.sync.SyncChanges
import net.newpipe.sync.SyncRemotePlaylist
import net.newpipe.sync.SyncStream
import net.newpipe.sync.SyncSubscription
import org.schabi.newpipe.database.AppDatabase
import org.schabi.newpipe.database.playlist.model.PlaylistEntity
import org.schabi.newpipe.database.playlist.model.PlaylistRemoteEntity
import org.schabi.newpipe.database.playlist.model.PlaylistStreamEntity
import org.schabi.newpipe.database.stream.model.StreamEntity
import org.schabi.newpipe.database.subscription.SubscriptionEntity
import org.schabi.newpipe.extractor.stream.StreamType

/** Gives the sync engine access to the subscriptions and playlists in NewPipe's database. */
class RoomLocalStore(private val database: AppDatabase) : LocalStore {
    private val profileTable = database.profileDAO()
    private val subscriptionTable = database.subscriptionDAO()
    private val remotePlaylistTable = database.playlistRemoteDAO()
    private val playlistTable = database.playlistDAO()
    private val playlistStreamTable = database.playlistStreamDAO()
    private val streamTable = database.streamDAO()

    override suspend fun read(): LocalData = database.withReadTransaction { readAll() }

    private fun readAll() = LocalData(
        subscriptions = profileTable.getSubscriptions().map {
            SyncSubscription(it.serviceId, it.url!!, it.name.orEmpty(), it.avatarUrl)
        },
        remotePlaylists = profileTable.getRemotePlaylists().map {
            SyncRemotePlaylist(
                it.serviceId,
                it.url!!,
                it.orderingName.orEmpty(),
                it.thumbnailUrl,
                it.uploader,
                it.streamCount
            )
        },
        localPlaylists = profileTable.getPlaylists().map { playlist ->
            LocalPlaylistRow(
                playlist.uid,
                playlist.name.orEmpty(),
                profileTable.getPlaylistStreams(playlist.uid).map { it.toSyncStream() }
            )
        }
    )

    override suspend fun apply(expected: LocalData, changes: SyncChanges): Map<String, Long>? {
        return database.withWriteTransaction {
            if (readAll() != expected) return@withWriteTransaction null

            subscriptionTable.silentInsertAllInternal(
                changes.addSubscriptions.map {
                    SubscriptionEntity(
                        serviceId = it.serviceId,
                        url = it.url,
                        name = it.name,
                        avatarUrl = it.avatarUrl
                    )
                }
            )
            changes.removeSubscriptions.forEach {
                profileTable.deleteSubscription(it.serviceId, it.url)
            }
            changes.addRemotePlaylists.forEach {
                remotePlaylistTable.upsert(
                    PlaylistRemoteEntity(
                        serviceId = it.serviceId,
                        orderingName = it.name,
                        url = it.url,
                        thumbnailUrl = it.thumbnailUrl,
                        uploader = it.uploader,
                        streamCount = it.streamCount
                    )
                )
            }
            changes.removeRemotePlaylists.forEach {
                profileTable.deleteRemotePlaylist(it.serviceId, it.url)
            }
            changes.deletePlaylists.forEach { playlistTable.deletePlaylist(it) }
            if (changes.updatePlaylists.isNotEmpty()) {
                val stored = profileTable.getPlaylists().associateBy { it.uid }
                changes.updatePlaylists.forEach { row ->
                    updatePlaylist(stored.getValue(row.uid), row.name, row.streams)
                }
            }
            changes.createPlaylists.associate { it.id to createPlaylist(it.name, it.streams) }
        }
    }

    private fun createPlaylist(name: String, streams: List<SyncStream>): Long {
        val streamIds = streams.map { insertStream(it) }
        val uid = playlistTable.insert(
            PlaylistEntity(
                name = name,
                isThumbnailPermanent = false,
                thumbnailStreamId = streamIds.firstOrNull() ?: PlaylistEntity.DEFAULT_THUMBNAIL_ID,
                displayIndex = -1 // New playlists are shown on top, like those created by hand
            )
        )
        replaceStreams(uid, streamIds)
        return uid
    }

    private fun updatePlaylist(playlist: PlaylistEntity, name: String, streams: List<SyncStream>) {
        val streamIds = streams.map { insertStream(it) }
        playlist.name = name
        // The first stream is the thumbnail, unless the user has chosen another one
        if (!playlist.isThumbnailPermanent || playlist.thumbnailStreamId !in streamIds) {
            playlist.isThumbnailPermanent = false
            playlist.thumbnailStreamId =
                streamIds.firstOrNull() ?: PlaylistEntity.DEFAULT_THUMBNAIL_ID
        }
        playlistTable.update(playlist)
        replaceStreams(playlist.uid, streamIds)
    }

    private fun replaceStreams(playlistId: Long, streamIds: List<Long>) = playlistStreamTable.updatePlaylistStreams(
        playlistId,
        streamIds.mapIndexed { index, id -> PlaylistStreamEntity(playlistId, id, index) }
    )

    /** Streams that are known already are left alone, because their details are often better. */
    private fun insertStream(stream: SyncStream): Long {
        val uid = streamTable.silentInsertInternal(stream.toEntity())
        return if (uid != -1L) uid else profileTable.getStreamId(stream.serviceId, stream.url)
    }

    private fun StreamEntity.toSyncStream() = SyncStream(
        serviceId = serviceId,
        url = url,
        title = title,
        streamType = streamType.name,
        duration = duration,
        uploader = uploader,
        uploaderUrl = uploaderUrl,
        thumbnailUrl = thumbnailUrl,
        uploadDate = uploadDate?.toInstant()?.toEpochMilli()
    )

    private fun SyncStream.toEntity() = StreamEntity(
        serviceId = serviceId,
        url = url,
        title = title,
        streamType = StreamType.entries.firstOrNull { it.name == streamType }
            ?: StreamType.VIDEO_STREAM,
        duration = duration,
        uploader = uploader,
        uploaderUrl = uploaderUrl,
        thumbnailUrl = thumbnailUrl,
        uploadDate = uploadDate?.let { Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC) },
        // Lets NewPipe replace the date as soon as it learns a more precise one
        isUploadDateApproximation = uploadDate?.let { true }
    )
}
