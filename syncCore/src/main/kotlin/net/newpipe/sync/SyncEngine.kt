/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.sync

import java.util.UUID
import kotlinx.serialization.Serializable

/** What a device remembers between syncs. Lives next to, not inside, NewPipe's database. */
@Serializable
data class SyncState(
    val serverUrl: String,
    val username: String,
    val token: String,
    val device: String,
    /** The profile this device and the server agreed on last time. */
    val base: SyncProfile = SyncProfile.EMPTY,
    val baseRevision: Long = 0,
    /** Shared playlist id to local database row id. */
    val playlistUids: Map<String, Long> = emptyMap(),
    val lastSync: Long = 0
) {
    /**
     * To be used when the local database was replaced, e.g. by restoring a backup. Row ids have no
     * meaning any more and missing items were not deleted on purpose, so start over with a union.
     */
    fun forgetLocalDatabase() =
        copy(base = SyncProfile.EMPTY, baseRevision = 0, playlistUids = emptyMap())
}

interface SyncStateStore {
    fun load(): SyncState?
    fun save(state: SyncState?)
}

data class LocalPlaylistRow(val uid: Long, val name: String, val streams: List<SyncStream>)

data class LocalData(
    val subscriptions: List<SyncSubscription> = emptyList(),
    val remotePlaylists: List<SyncRemotePlaylist> = emptyList(),
    val localPlaylists: List<LocalPlaylistRow> = emptyList()
) {
    val isEmpty: Boolean
        get() = subscriptions.isEmpty() && remotePlaylists.isEmpty() && localPlaylists.isEmpty()
}

data class SyncChanges(
    val addSubscriptions: List<SyncSubscription>,
    val removeSubscriptions: List<ItemKey>,
    val addRemotePlaylists: List<SyncRemotePlaylist>,
    val removeRemotePlaylists: List<ItemKey>,
    val createPlaylists: List<SyncLocalPlaylist>,
    val updatePlaylists: List<LocalPlaylistRow>,
    val deletePlaylists: List<Long>
) {
    val isEmpty: Boolean
        get() = count == 0

    val count: Int
        get() = addSubscriptions.size + removeSubscriptions.size +
            addRemotePlaylists.size + removeRemotePlaylists.size +
            createPlaylists.size + updatePlaylists.size + deletePlaylists.size
}

/** Access to the subscriptions and playlists stored on this device. */
interface LocalStore {
    suspend fun read(): LocalData

    /**
     * Applies [changes] in one transaction, but only if the database still contains [expected].
     *
     * @return the row ids of the created playlists by shared id, or null if the data was changed
     * in the meantime and nothing was applied
     */
    suspend fun apply(expected: LocalData, changes: SyncChanges): Map<String, Long>?
}

data class SyncResult(val uploaded: Boolean, val appliedLocally: Int, val profile: SyncProfile)

class SyncEngine(
    private val local: LocalStore,
    private val stateStore: SyncStateStore,
    private val api: (SyncState) -> ProfileApi = { SyncClient(it.serverUrl, it.token) },
    private val now: () -> Long = System::currentTimeMillis
) {
    /** Callers must make sure that only one sync runs at a time. */
    suspend fun sync(): SyncResult {
        repeat(MAX_ATTEMPTS) {
            attempt()?.let { return it }
        }
        throw SyncException("The profile kept changing while syncing, please try again")
    }

    /** @return null if something changed concurrently and the sync has to be repeated */
    private suspend fun attempt(): SyncResult? {
        val stored = stateStore.load() ?: throw SyncException("Not signed in")
        val client = api(stored)
        val data = local.read()
        val remote = client.fetch()
        if (remote.profile.schema > SyncProfile.CURRENT_SCHEMA) {
            throw SyncException("The profile was saved by a newer version, please update this app")
        }

        // A device that suddenly has nothing at all has most likely lost its data. Do not take that
        // as the wish to delete the whole profile. The same goes for a server that was reset.
        val lostLocalData = data.isEmpty && stored.base.itemCount >= SUSPICIOUS_DELETION
        val serverWasReset = remote.revision < stored.baseRevision
        val state = if (lostLocalData || serverWasReset) stored.forgetLocalDatabase() else stored

        val uidToId = assignIds(data, state, remote.profile)
        val localProfile = SyncProfile(
            subscriptions = data.subscriptions,
            remotePlaylists = data.remotePlaylists,
            localPlaylists = data.localPlaylists.map {
                SyncLocalPlaylist(uidToId.getValue(it.uid), it.name, it.streams)
            }
        )
        val merged = mergeProfiles(state.base, localProfile, remote.profile)

        val needsUpload = merged != remote.profile
        val revision = if (needsUpload) {
            client.upload(ProfileUpload(remote.revision, state.device, merged)) ?: return null
        } else {
            remote.revision
        }

        val changes = diff(data, merged, uidToId)
        val createdUids = if (changes.isEmpty) {
            emptyMap()
        } else {
            local.apply(data, changes) ?: return null
        }

        val mergedIds = merged.localPlaylists.mapTo(HashSet()) { it.id }
        val playlistUids = uidToId.entries.associate { (uid, id) -> id to uid } + createdUids
        // Signing out while a sync is running must not be undone by it.
        if (stateStore.load()?.token == stored.token) {
            stateStore.save(
                state.copy(
                    base = merged,
                    baseRevision = revision,
                    playlistUids = playlistUids.filterKeys { it in mergedIds },
                    lastSync = now()
                )
            )
        }
        return SyncResult(needsUpload, changes.count, merged)
    }

    /**
     * Finds the shared id of every local playlist. Playlists this device has not synced before are
     * matched by name with those on the server, so that the first sync of two devices which were
     * kept in step by hand does not duplicate everything.
     */
    private fun assignIds(data: LocalData, state: SyncState, remote: SyncProfile): Map<Long, String> {
        val known = state.playlistUids.entries.associate { (id, uid) -> uid to id }
        val result = data.localPlaylists.mapNotNull { row -> known[row.uid]?.let { row.uid to it } }
            .toMap(LinkedHashMap())

        val baseIds = state.base.localPlaylists.mapTo(HashSet()) { it.id }
        val unmatched = remote.localPlaylists
            .filterTo(ArrayList()) { it.id !in baseIds && it.id !in result.values }
        for (row in data.localPlaylists) {
            if (row.uid in result) continue
            val match = unmatched.firstOrNull { it.name == row.name }
            unmatched.remove(match)
            result[row.uid] = match?.id ?: UUID.randomUUID().toString()
        }
        return result
    }

    private fun diff(data: LocalData, merged: SyncProfile, uidToId: Map<Long, String>): SyncChanges {
        val localSubscriptions = data.subscriptions.mapTo(HashSet()) { it.key }
        val mergedSubscriptions = merged.subscriptions.mapTo(HashSet()) { it.key }
        val localRemotePlaylists = data.remotePlaylists.mapTo(HashSet()) { it.key }
        val mergedRemotePlaylists = merged.remotePlaylists.mapTo(HashSet()) { it.key }
        val rowsById = data.localPlaylists.associateBy { uidToId.getValue(it.uid) }
        val mergedIds = merged.localPlaylists.mapTo(HashSet()) { it.id }

        return SyncChanges(
            addSubscriptions = merged.subscriptions.filter { it.key !in localSubscriptions },
            removeSubscriptions = localSubscriptions.filter { it !in mergedSubscriptions },
            addRemotePlaylists = merged.remotePlaylists.filter { it.key !in localRemotePlaylists },
            removeRemotePlaylists = localRemotePlaylists.filter { it !in mergedRemotePlaylists },
            createPlaylists = merged.localPlaylists.filter { it.id !in rowsById },
            updatePlaylists = merged.localPlaylists.mapNotNull { playlist ->
                val row = rowsById[playlist.id] ?: return@mapNotNull null
                val unchanged = row.name == playlist.name &&
                    row.streams.map { it.key } == playlist.streams.map { it.key }
                if (unchanged) null else LocalPlaylistRow(row.uid, playlist.name, playlist.streams)
            },
            deletePlaylists = rowsById.filterKeys { it !in mergedIds }.values.map { it.uid }
        )
    }

    private companion object {
        const val MAX_ATTEMPTS = 5
        const val SUSPICIOUS_DELETION = 3
    }
}
