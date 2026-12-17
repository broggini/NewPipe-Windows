/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Everything that is kept in the online profile. */
@Serializable
data class SyncProfile(
    val schema: Int = CURRENT_SCHEMA,
    val subscriptions: List<SyncSubscription> = emptyList(),
    val remotePlaylists: List<SyncRemotePlaylist> = emptyList(),
    val localPlaylists: List<SyncLocalPlaylist> = emptyList()
) {
    val isEmpty: Boolean
        get() = subscriptions.isEmpty() && remotePlaylists.isEmpty() && localPlaylists.isEmpty()

    val itemCount: Int
        get() = subscriptions.size + remotePlaylists.size + localPlaylists.size

    companion object {
        const val CURRENT_SCHEMA = 1
        val EMPTY = SyncProfile()
    }
}

/** Channels, playlists and streams are identified by service and URL, as in NewPipe's database. */
data class ItemKey(val serviceId: Int, val url: String)

@Serializable
data class SyncSubscription(
    val serviceId: Int,
    val url: String,
    val name: String = "",
    val avatarUrl: String? = null
) {
    val key get() = ItemKey(serviceId, url)
}

/** A bookmarked playlist that lives on a service. */
@Serializable
data class SyncRemotePlaylist(
    val serviceId: Int,
    val url: String,
    val name: String = "",
    val thumbnailUrl: String? = null,
    val uploader: String? = null,
    val streamCount: Long? = null
) {
    val key get() = ItemKey(serviceId, url)
}

/** A playlist created in NewPipe. [id] is shared by all devices, unlike the database row id. */
@Serializable
data class SyncLocalPlaylist(
    val id: String,
    val name: String,
    val streams: List<SyncStream> = emptyList()
)

@Serializable
data class SyncStream(
    val serviceId: Int,
    val url: String,
    val title: String = "",
    val streamType: String = "VIDEO_STREAM",
    val duration: Long = -1,
    val uploader: String = "",
    val uploaderUrl: String? = null,
    val thumbnailUrl: String? = null,
    /** Milliseconds since the epoch. */
    val uploadDate: Long? = null
) {
    val key get() = ItemKey(serviceId, url)
}

// region Wire format

@Serializable
data class Credentials(val username: String, val password: String, val device: String = "")

@Serializable
data class Session(val username: String, val token: String)

@Serializable
data class ServerStatus(
    val name: String = SERVER_NAME,
    val version: Int = 1,
    val registrationOpen: Boolean = false
) {
    companion object {
        const val SERVER_NAME = "newpipe-sync"
    }
}

/** [revision] is 0 as long as nothing has been uploaded. */
@Serializable
data class ProfileSnapshot(val revision: Long, val profile: SyncProfile)

/** Only accepted if [baseRevision] is still the newest revision on the server. */
@Serializable
data class ProfileUpload(val baseRevision: Long, val device: String, val profile: SyncProfile)

@Serializable
data class RevisionInfo(
    val revision: Long,
    val createdAt: Long,
    val device: String,
    val subscriptions: Int,
    val playlists: Int
)

@Serializable
data class RestoreRequest(val revision: Long, val device: String = "")

@Serializable
data class ApiError(val error: String)

// endregion

val SyncJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}
