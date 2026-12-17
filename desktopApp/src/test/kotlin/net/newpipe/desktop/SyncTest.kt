/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop

import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.newpipe.desktop.data.Database
import net.newpipe.desktop.data.Library
import net.newpipe.desktop.sync.FileStateStore
import net.newpipe.desktop.sync.SyncManager
import net.newpipe.desktop.sync.SyncStatus
import net.newpipe.sync.ItemKey
import net.newpipe.sync.SyncException
import net.newpipe.sync.server.Registration
import net.newpipe.sync.server.Server
import net.newpipe.sync.server.Storage

/** Two computers with real databases and a real server. */
class SyncTest {
    private val folder: Path = Files.createTempDirectory("newpipe-desktop-sync-test")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val storage = Storage(folder.resolve("sync.db"))
    private val server = Server(storage, Registration.FIRST, InetSocketAddress("127.0.0.1", 0)).apply { start() }
    private val url = "http://127.0.0.1:${server.port}"

    private inner class Computer(val name: String) {
        private val database = Database(folder.resolve("$name.db"))
        val stateFile: Path = folder.resolve("$name.json")
        val library = Library(database)
        val sync = SyncManager(scope, library, FileStateStore(stateFile))

        val status get() = sync.status.value
        val playlists get() = library.playlists().associate { playlist ->
            playlist.name to library.playlistVideos(playlist.uid).map { it.url.substringAfter('=') }
        }
        val subscriptions get() = library.subscriptions().map { it.name }.sorted()

        fun subscribe(channel: String) = library.subscribe(0, "https://www.youtube.com/channel/$channel", channel, null)

        fun close() = database.close()
    }

    private val a = Computer("a")
    private val b = Computer("b")

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        scope.cancel()
        a.close()
        b.close()
        server.close()
        storage.close()
        folder.deleteRecursively()
    }

    @Test
    fun twoComputersEndUpWithTheSameLibrary() = runBlocking {
        a.subscribe("one")
        a.library.createPlaylist("Music", listOf(video("a"), video("b"), video("a")))
        b.subscribe("two")
        b.library.createPlaylist("Talks", listOf(video("x")))

        a.sync.signIn(url, "me", "correct horse", register = true)
        assertNull(assertIs<SyncStatus.SignedIn>(a.status).error)
        b.sync.signIn(url, "me", "correct horse", register = false)
        a.sync.syncNow()
        assertEquals(listOf("one", "two"), a.subscriptions)
        assertEquals(a.subscriptions, b.subscriptions)
        assertEquals(mapOf("Music" to listOf("a", "b", "a"), "Talks" to listOf("x")), a.playlists)
        assertEquals(a.playlists, b.playlists)

        // Different changes at the same time
        a.library.unsubscribe(ItemKey(0, "https://www.youtube.com/channel/two"))
        val music = a.library.playlists().single { it.name == "Music" }
        a.library.renamePlaylist(music.uid, "Songs")
        val musicOnB = b.library.playlists().single { it.name == "Music" }
        b.library.addToPlaylist(musicOnB.uid, listOf(video("c")))
        b.library.deletePlaylist(b.library.playlists().single { it.name == "Talks" }.uid)
        a.sync.syncNow()
        b.sync.syncNow()
        a.sync.syncNow()
        assertEquals(listOf("one"), a.subscriptions)
        assertEquals(a.subscriptions, b.subscriptions)
        assertEquals(mapOf("Songs" to listOf("a", "b", "a", "c")), a.playlists)
        assertEquals(a.playlists, b.playlists)
    }

    @Test
    fun changesAreUploadedByThemselves() = runBlocking {
        a.sync.signIn(url, "me", "correct horse", register = true)
        b.sync.signIn(url, "me", "correct horse", register = false)
        a.sync.start()
        delay(500)
        a.subscribe("one")
        withTimeout(15_000) {
            while (b.subscriptions.isEmpty()) {
                delay(500)
                b.sync.syncNow()
            }
        }
        assertEquals(listOf("one"), b.subscriptions)
    }

    @Test
    fun theLastChangesAreUploadedWhenTheProgramEnds() = runBlocking {
        a.sync.signIn(url, "me", "correct horse", register = true)
        a.subscribe("one")
        a.sync.finish()
        b.sync.signIn(url, "me", "correct horse", register = false)
        assertEquals(listOf("one"), b.subscriptions)
    }

    @Test
    fun signingOutKeepsEverythingAndForgetsTheToken() = runBlocking {
        a.subscribe("one")
        a.sync.signIn(url, "me", "correct horse", register = true)
        val stored = a.stateFile.readText()
        assertFalse("correct horse" in stored)
        val token = assertNotNull(FileStateStore(a.stateFile).load()).token
        assertFalse(token in stored)

        a.sync.signOut()
        assertEquals(SyncStatus.SignedOut, a.status)
        assertEquals(listOf("one"), a.subscriptions)
        assertFalse(Files.exists(a.stateFile))
    }

    @Test
    fun aWrongPasswordOrAnUnreachableServerIsReported() = runBlocking {
        a.sync.signIn(url, "me", "correct horse", register = true)
        assertFailsWith<SyncException> { b.sync.signIn(url, "me", "wrong horse", register = false) }
        assertEquals(SyncStatus.SignedOut, b.status)

        server.close()
        a.subscribe("one")
        a.sync.syncNow()
        val status = assertIs<SyncStatus.SignedIn>(a.status)
        assertNotNull(status.error)
        assertTrue(a.subscriptions.contains("one"))
    }
}
