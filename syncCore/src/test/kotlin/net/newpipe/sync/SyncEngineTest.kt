/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.sync

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class SyncEngineTest {

    private class FakeServer : ProfileApi {
        var snapshot = ProfileSnapshot(0, SyncProfile.EMPTY)
        var beforeUpload: (() -> Unit)? = null

        override fun fetch() = snapshot

        override fun upload(upload: ProfileUpload): Long? {
            beforeUpload?.also { beforeUpload = null }?.invoke()
            if (upload.baseRevision != snapshot.revision) return null
            snapshot = ProfileSnapshot(snapshot.revision + 1, upload.profile)
            return snapshot.revision
        }
    }

    /** A device with an auto-increment table for playlists, like the real database. */
    private class Device(server: FakeServer, name: String) : LocalStore, SyncStateStore {
        var data = LocalData()
        var state: SyncState? = SyncState("http://localhost", "me", "token-$name", name)
        var beforeApply: (() -> Unit)? = null
        private var nextUid = Random(name.hashCode()).nextLong(1, 1000)
        private val engine = SyncEngine(this, this, { server })

        override fun load() = state
        override fun save(state: SyncState?) {
            this.state = state
        }

        override suspend fun read() = data

        override suspend fun apply(expected: LocalData, changes: SyncChanges): Map<String, Long>? {
            beforeApply?.also { beforeApply = null }?.invoke()
            if (data != expected) return null
            val created = changes.createPlaylists.associate { it.id to nextUid++ }
            val updates = changes.updatePlaylists.associateBy { it.uid }
            data = LocalData(
                data.subscriptions.filter { it.key !in changes.removeSubscriptions } +
                    changes.addSubscriptions,
                data.remotePlaylists.filter { it.key !in changes.removeRemotePlaylists } +
                    changes.addRemotePlaylists,
                data.localPlaylists.filter { it.uid !in changes.deletePlaylists }
                    .map { updates[it.uid] ?: it } +
                    changes.createPlaylists.map {
                        LocalPlaylistRow(created.getValue(it.id), it.name, it.streams)
                    }
            )
            return created
        }

        suspend fun sync() = engine.sync()

        fun subscribe(vararg names: String) {
            data = data.copy(subscriptions = data.subscriptions + names.map(::channel))
        }

        fun unsubscribe(name: String) {
            data = data.copy(subscriptions = data.subscriptions.filter { it.name != name })
        }

        fun create(name: String, vararg videos: String): Long {
            val row = LocalPlaylistRow(nextUid++, name, videos.map(::video))
            data = data.copy(localPlaylists = data.localPlaylists + row)
            return row.uid
        }

        fun edit(name: String, change: (LocalPlaylistRow) -> LocalPlaylistRow?) {
            data = data.copy(
                localPlaylists = data.localPlaylists.mapNotNull { if (it.name == name) change(it) else it }
            )
        }

        fun setVideos(name: String, vararg videos: String) =
            edit(name) { it.copy(streams = videos.map(::video)) }

        val channels get() = data.subscriptions.map { it.name }.sorted()
        fun videos(name: String) =
            data.localPlaylists.single { it.name == name }.streams.map { it.title }
    }

    private val server = FakeServer()
    private val phone = Device(server, "phone")
    private val pc = Device(server, "pc")

    private suspend fun syncAll() {
        phone.sync()
        pc.sync()
        phone.sync()
    }

    @Test
    fun firstSyncMergesBothDevices() = runTest {
        phone.subscribe("a", "b")
        pc.subscribe("b", "c")
        syncAll()
        assertEquals(listOf("a", "b", "c"), phone.channels)
        assertEquals(listOf("a", "b", "c"), pc.channels)
    }

    @Test
    fun deletionsAndAdditionsTravelInBothDirections() = runTest {
        phone.subscribe("a", "b", "c")
        syncAll()
        phone.unsubscribe("a")
        pc.unsubscribe("b")
        pc.subscribe("d")
        syncAll()
        assertEquals(listOf("c", "d"), phone.channels)
        assertEquals(listOf("c", "d"), pc.channels)
    }

    @Test
    fun playlistsWithTheSameNameAreJoinedOnFirstSyncOnly() = runTest {
        phone.create("Mix", "1", "2")
        pc.create("Mix", "2", "3")
        syncAll()
        assertEquals(1, pc.data.localPlaylists.size)
        assertEquals(setOf("1", "2", "3"), pc.videos("Mix").toSet())
        assertEquals(pc.videos("Mix"), phone.videos("Mix"))

        // From now on a second playlist of that name is a different playlist
        pc.create("Mix", "9")
        syncAll()
        assertEquals(2, phone.data.localPlaylists.size)
    }

    @Test
    fun concurrentPlaylistEditsAreCombined() = runTest {
        phone.create("Mix", "1", "2", "3")
        syncAll()
        phone.setVideos("Mix", "1", "3", "4") // removed 2, added 4
        pc.setVideos("Mix", "3", "2", "1") // reversed
        syncAll()
        assertEquals(listOf("3", "4", "1"), phone.videos("Mix"))
        assertEquals(phone.videos("Mix"), pc.videos("Mix"))
    }

    @Test
    fun duplicatesInPlaylistsSurvive() = runTest {
        phone.create("Mix", "1", "2", "1")
        syncAll()
        assertEquals(listOf("1", "2", "1"), pc.videos("Mix"))
        pc.setVideos("Mix", "2", "1")
        syncAll()
        assertEquals(listOf("2", "1"), phone.videos("Mix"))
    }

    @Test
    fun renameAndDeletePlaylist() = runTest {
        phone.create("Mix", "1")
        phone.create("Old", "1")
        phone.subscribe("a", "b")
        syncAll()
        pc.edit("Mix") { it.copy(name = "Best") }
        pc.edit("Old") { null }
        syncAll()
        assertEquals(listOf("Best"), phone.data.localPlaylists.map { it.name })
    }

    @Test
    fun editedPlaylistIsNotLostWhenDeletedElsewhere() = runTest {
        phone.create("Mix", "1")
        phone.subscribe("a", "b")
        syncAll()
        pc.edit("Mix") { null }
        phone.setVideos("Mix", "1", "2")
        syncAll()
        assertEquals(listOf("1", "2"), pc.videos("Mix"))
    }

    @Test
    fun emptyDeviceDoesNotWipeTheProfile() = runTest {
        phone.subscribe("a", "b", "c")
        syncAll()
        pc.data = LocalData()
        pc.sync()
        assertEquals(listOf("a", "b", "c"), pc.channels)
    }

    @Test
    fun resetServerIsFilledAgain() = runTest {
        phone.subscribe("a", "b")
        syncAll()
        server.snapshot = ProfileSnapshot(0, SyncProfile.EMPTY)
        syncAll()
        assertEquals(listOf("a", "b"), phone.channels)
        assertEquals(2, server.snapshot.profile.subscriptions.size)
    }

    @Test
    fun restoredBackupDoesNotDeleteAnything() = runTest {
        phone.subscribe("a", "b")
        phone.create("Mix", "1", "2")
        syncAll()
        // The backup is older and uses other row ids
        phone.data = LocalData(
            listOf(channel("a")),
            emptyList(),
            listOf(LocalPlaylistRow(99_999, "Mix", listOf(video("1"))))
        )
        phone.state = phone.state!!.forgetLocalDatabase()
        syncAll()
        assertEquals(listOf("a", "b"), phone.channels)
        assertEquals(1, phone.data.localPlaylists.size)
        assertEquals(setOf("1", "2"), phone.videos("Mix").toSet())
    }

    @Test
    fun racesAreRetried() = runTest {
        phone.subscribe("a")
        server.beforeUpload = {
            server.snapshot = ProfileSnapshot(1, SyncProfile(subscriptions = listOf(channel("x"))))
        }
        phone.beforeApply = { phone.subscribe("late") }
        phone.sync()
        assertEquals(listOf("a", "late", "x"), phone.channels)
        assertEquals(3, server.snapshot.profile.subscriptions.size)
    }

    @Test
    fun nothingIsUploadedWithoutChanges() = runTest {
        phone.subscribe("a")
        phone.create("Mix", "1", "2")
        syncAll()
        val revision = server.snapshot.revision
        // Other thumbnails must not cause uploads either
        phone.data = phone.data.copy(
            subscriptions = phone.data.subscriptions.map { it.copy(avatarUrl = "other") }
        )
        repeat(3) { syncAll() }
        assertEquals(revision, server.snapshot.revision)
    }

    @Test
    fun randomEditsAlwaysConverge() = runTest {
        repeat(300) { seed ->
            val random = Random(seed)
            val server = FakeServer()
            val devices = List(3) { Device(server, "device$it") }
            devices[0].subscribe("base1", "base2")
            repeat(40) { step ->
                val device = devices.random(random)
                val playlist = "p${random.nextInt(3)}"
                when (random.nextInt(9)) {
                    0 -> "c${random.nextInt(8)}".let { if (it !in device.channels) device.subscribe(it) }
                    1 -> device.unsubscribe("c${random.nextInt(8)}")
                    2 -> device.create(playlist, "v$step", "v${random.nextInt(6)}")
                    3 -> device.edit(playlist) { null }
                    4 -> device.edit(playlist) { it.copy(streams = it.streams.shuffled(random)) }
                    5 -> device.edit(playlist) { it.copy(streams = it.streams + video("v$step")) }
                    6 -> device.edit(playlist) { it.copy(streams = it.streams.drop(1)) }
                    7 -> device.edit(playlist) { it.copy(name = "p${random.nextInt(3)}") }
                    else -> device.sync()
                }
            }
            repeat(2) { devices.forEach { it.sync() } }

            val expected = server.snapshot.profile
            devices.forEach { device ->
                assertEquals(expected.subscriptions.map { it.name }.sorted(), device.channels)
                val ids = device.state!!.playlistUids.entries.associate { (id, uid) -> uid to id }
                assertEquals(
                    expected.localPlaylists.associate { it.id to (it.name to it.streams) },
                    device.data.localPlaylists.associate { ids.getValue(it.uid) to (it.name to it.streams) },
                    "seed $seed"
                )
            }
        }
    }

    @Test
    fun passwordsAreNotSentUnencryptedOverTheInternet() {
        assertEquals("http://localhost:8787", SyncClient.normalizeServerUrl("localhost:8787/"))
        assertEquals("http://192.168.1.5:8787", SyncClient.normalizeServerUrl(" 192.168.1.5:8787"))
        assertEquals("http://100.101.1.2:8787", SyncClient.normalizeServerUrl("100.101.1.2:8787"))
        assertEquals("https://pc.tail1.ts.net", SyncClient.normalizeServerUrl("pc.tail1.ts.net"))
        assertFailsWith<SyncException> { SyncClient.normalizeServerUrl("http://example.com") }
        assertFailsWith<SyncException> { SyncClient.normalizeServerUrl("http://100.1.1.1") }
        assertFailsWith<SyncException> { SyncClient.normalizeServerUrl("ftp://localhost") }
        assertFailsWith<SyncException> { SyncClient.normalizeServerUrl("") }
        assertTrue(!SyncClient.isPrivateHost("8.8.8.8"))
    }

    @Test
    fun addressesInTheHomeNetworkAreEncryptedOnAndroid() {
        fun url(input: String) = SyncClient.normalizeEncryptedServerUrl(input)
        assertEquals("https://192.168.1.5:8788", url(" 192.168.1.5 "))
        assertEquals("https://192.168.1.5:9000", url("192.168.1.5:9000/"))
        assertEquals("https://nas:8788", url("nas"))
        assertEquals("http://localhost:8787", url("localhost:8787"))
        assertEquals("https://pc.tail1.ts.net", url("pc.tail1.ts.net"))
        assertEquals("http://10.0.2.2:8787", url("http://10.0.2.2:8787"))
    }

    private companion object {
        fun channel(name: String) = SyncSubscription(0, "https://www.youtube.com/channel/$name", name)
        fun video(id: String) = SyncStream(0, "https://www.youtube.com/watch?v=$id", id)
    }
}
