/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.sync

import com.sun.jna.platform.win32.Crypt32Util
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Base64
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.newpipe.desktop.data.Library
import net.newpipe.desktop.data.Video
import net.newpipe.sync.Credentials
import net.newpipe.sync.LocalData
import net.newpipe.sync.LocalPlaylistRow
import net.newpipe.sync.LocalStore
import net.newpipe.sync.SignedOutException
import net.newpipe.sync.SyncChanges
import net.newpipe.sync.SyncClient
import net.newpipe.sync.SyncEngine
import net.newpipe.sync.SyncJson
import net.newpipe.sync.SyncRemotePlaylist
import net.newpipe.sync.SyncState
import net.newpipe.sync.SyncStateStore
import net.newpipe.sync.SyncSubscription

/** The parts of the library that belong to the online profile. */
class DesktopLocalStore(private val library: Library) : LocalStore {

    override suspend fun read(): LocalData = library.database.transaction { readAll() }

    private fun readAll() = LocalData(
        subscriptions = library.subscriptions().map {
            SyncSubscription(it.serviceId, it.url, it.name, it.avatarUrl)
        },
        remotePlaylists = library.bookmarks().map {
            SyncRemotePlaylist(
                it.serviceId,
                it.url,
                it.name,
                it.thumbnailUrl,
                it.uploader,
                it.videoCount
            )
        },
        localPlaylists = library.playlists().map { playlist ->
            LocalPlaylistRow(
                playlist.uid,
                playlist.name,
                library.playlistVideos(playlist.uid).map { it.toSyncStream() }
            )
        }
    )

    override suspend fun apply(expected: LocalData, changes: SyncChanges): Map<String, Long>? {
        val created = library.database.transaction {
            if (readAll() != expected) return@transaction null
            changes.addSubscriptions.forEach {
                library.insertSubscription(it.serviceId, it.url, it.name, it.avatarUrl)
            }
            changes.removeSubscriptions.forEach { library.deleteSubscription(it) }
            changes.addRemotePlaylists.forEach {
                library.insertBookmark(
                    it.serviceId,
                    it.url,
                    it.name,
                    it.thumbnailUrl,
                    it.uploader,
                    it.streamCount
                )
            }
            changes.removeRemotePlaylists.forEach { library.deleteBookmark(it) }
            changes.updatePlaylists.forEach { playlist ->
                update("UPDATE playlists SET name = ? WHERE uid = ?", playlist.name, playlist.uid)
                library.replacePlaylistVideos(playlist.uid, playlist.streams.map { Video(it) })
            }
            changes.deletePlaylists.forEach { update("DELETE FROM playlists WHERE uid = ?", it) }
            changes.createPlaylists.associate { playlist ->
                playlist.id to library.insertPlaylist(playlist.name, playlist.streams.map { Video(it) })
            }
        }
        if (created != null) library.notifySynced()
        return created
    }
}

/** Keeps the state in a file. The token is encrypted for the current Windows user. */
class FileStateStore(private val file: Path) : SyncStateStore {

    @Synchronized
    override fun load(): SyncState? {
        if (!file.exists()) return null
        return try {
            val state = SyncJson.decodeFromString(SyncState.serializer(), file.readText())
            state.copy(token = unprotect(state.token))
        } catch (e: Exception) {
            null // Damaged or copied from another computer: the user has to sign in again
        }
    }

    @Synchronized
    override fun save(state: SyncState?) {
        if (state == null) {
            Files.deleteIfExists(file)
            return
        }
        Files.createDirectories(file.toAbsolutePath().parent)
        val temporary = file.resolveSibling("${file.fileName}.tmp")
        val protected = state.copy(token = protect(state.token))
        temporary.writeText(SyncJson.encodeToString(SyncState.serializer(), protected))
        Files.move(
            temporary,
            file,
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
    }

    private fun protect(token: String): String =
        Base64.getEncoder().encodeToString(Crypt32Util.cryptProtectData(token.toByteArray()))

    private fun unprotect(token: String): String =
        Crypt32Util.cryptUnprotectData(Base64.getDecoder().decode(token)).decodeToString()
}

sealed interface SyncStatus {
    data object SignedOut : SyncStatus

    data class SignedIn(
        val username: String,
        val serverUrl: String,
        val lastSync: Long,
        val running: Boolean = false,
        val error: String? = null
    ) : SyncStatus
}

/** Syncs at startup, shortly after every change, and regularly to notice changes made elsewhere. */
class SyncManager(
    private val scope: CoroutineScope,
    private val library: Library,
    private val stateStore: SyncStateStore
) {
    private val engine = SyncEngine(DesktopLocalStore(library), stateStore)
    private val mutex = Mutex()

    @Volatile
    private var syncedVersion = library.syncedDataVersion.value
    private val mutableStatus = MutableStateFlow(readStatus())
    val status: StateFlow<SyncStatus> = mutableStatus.asStateFlow()

    private fun readStatus(running: Boolean = false, error: String? = null): SyncStatus =
        stateStore.load()
            ?.let { SyncStatus.SignedIn(it.username, SyncClient.displayUrl(it.serverUrl), it.lastSync, running, error) }
            ?: SyncStatus.SignedOut

    @OptIn(FlowPreview::class)
    fun start() {
        scope.launch {
            while (isActive) {
                syncNow()
                delay(INTERVAL_MS)
            }
        }
        scope.launch {
            library.syncedDataVersion.drop(1).debounce(AFTER_CHANGE_MS).collect { syncNow() }
        }
    }

    suspend fun syncNow() = mutex.withLock {
        if (stateStore.load() == null) return@withLock
        mutableStatus.value = readStatus(running = true)
        val version = library.syncedDataVersion.value
        val error = withContext(Dispatchers.IO) {
            try {
                engine.sync()
                null
            } catch (e: SignedOutException) {
                "Please sign out and in again: ${e.message}"
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
        }
        if (error == null) syncedVersion = version
        mutableStatus.value = readStatus(error = error)
    }

    /** Uploads what has been changed in the last seconds before the program ends. */
    suspend fun finish() {
        if (library.syncedDataVersion.value == syncedVersion) return
        // Waiting for the result can be interrupted, but not the request itself
        val upload = scope.launch(Dispatchers.IO) { syncNow() }
        withTimeoutOrNull(FINISH_TIMEOUT_MS) { upload.join() }
    }

    suspend fun signIn(serverUrl: String, username: String, password: String, register: Boolean) {
        withContext(Dispatchers.IO) {
            val url = SyncClient.normalizeServerUrl(serverUrl)
            val client = SyncClient(url)
            val device = System.getenv("COMPUTERNAME") ?: "Windows"
            val credentials = Credentials(username.trim(), password, device)
            client.status() // Make sure that the password is sent to the right kind of server
            val session = if (register) client.register(credentials) else client.login(credentials)
            mutex.withLock {
                stateStore.save(SyncState(url, session.username, session.token, device))
                mutableStatus.value = readStatus()
            }
        }
        syncNow()
    }

    /** Everything stays on this computer, it is just not kept in sync any more. */
    suspend fun signOut() {
        val state = mutex.withLock {
            stateStore.load().also {
                stateStore.save(null)
                mutableStatus.value = SyncStatus.SignedOut
            }
        } ?: return
        withContext(Dispatchers.IO) {
            // The token is forgotten in any case, even if the server cannot be reached
            runCatching { SyncClient(state.serverUrl, state.token).logout() }
        }
    }

    private companion object {
        const val INTERVAL_MS = 5 * 60 * 1000L
        const val AFTER_CHANGE_MS = 3_000L
        const val FINISH_TIMEOUT_MS = 10_000L
    }
}
