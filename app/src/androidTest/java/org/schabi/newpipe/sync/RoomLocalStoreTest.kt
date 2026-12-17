/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.sync

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import net.newpipe.sync.ProfileApi
import net.newpipe.sync.ProfileSnapshot
import net.newpipe.sync.ProfileUpload
import net.newpipe.sync.SyncEngine
import net.newpipe.sync.SyncLocalPlaylist
import net.newpipe.sync.SyncProfile
import net.newpipe.sync.SyncRemotePlaylist
import net.newpipe.sync.SyncState
import net.newpipe.sync.SyncStateStore
import net.newpipe.sync.SyncStream
import net.newpipe.sync.SyncSubscription
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.schabi.newpipe.database.AppDatabase
import org.schabi.newpipe.database.playlist.model.PlaylistEntity
import org.schabi.newpipe.database.stream.model.StreamEntity
import org.schabi.newpipe.database.subscription.SubscriptionEntity
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.local.playlist.LocalPlaylistManager

class RoomLocalStoreTest {
    private lateinit var database: AppDatabase
    private lateinit var store: RoomLocalStore
    private val server = FakeServer()
    private val stateStore = MemoryStateStore()
    private val engine by lazy { SyncEngine(store, stateStore, { server }) }

    private class FakeServer : ProfileApi {
        var snapshot = ProfileSnapshot(0, SyncProfile.EMPTY)

        override fun fetch() = snapshot

        override fun upload(upload: ProfileUpload): Long {
            snapshot = ProfileSnapshot(upload.baseRevision + 1, upload.profile)
            return snapshot.revision
        }

        fun change(block: (SyncProfile) -> SyncProfile) {
            snapshot = ProfileSnapshot(snapshot.revision + 1, block(snapshot.profile))
        }
    }

    private class MemoryStateStore : SyncStateStore {
        private var state: SyncState? = SyncState("https://example.org", "me", "token", "test")
        override fun load() = state
        override fun save(state: SyncState?) {
            this.state = state
        }
    }

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).setDriver(BundledSQLiteDriver()).build()
        store = RoomLocalStore(database)
    }

    @After
    fun tearDown() = database.close()

    private fun url(name: String) = "https://www.youtube.com/watch?v=$name"

    private fun entity(name: String) = StreamEntity(
        serviceId = 0,
        url = url(name),
        title = name,
        streamType = StreamType.VIDEO_STREAM,
        duration = 100,
        uploader = "Channel"
    )

    private fun syncStream(name: String, title: String = name) = SyncStream(0, url(name), title, uploadDate = 1_700_000_000_000)

    private fun channel(id: String) = "https://www.youtube.com/channel/$id"

    private fun streams(playlist: String) = runBlocking {
        store.read().localPlaylists.single { it.name == playlist }
            .streams.map { it.url.substringAfter('=') }
    }

    private fun sync() = runBlocking { engine.sync() }

    @Test
    fun uploadsWhatIsStored() {
        database.subscriptionDAO()
            .insert(SubscriptionEntity(serviceId = 0, url = channel("one"), name = "One"))
        LocalPlaylistManager(database)
            .createPlaylist("Music", listOf(entity("a"), entity("b"), entity("a"))).blockingGet()
        sync()

        val profile = server.snapshot.profile
        assertEquals(listOf("One"), profile.subscriptions.map { it.name })
        val playlist = profile.localPlaylists.single()
        assertEquals("Music", playlist.name)
        assertEquals(listOf("a", "b", "a"), playlist.streams.map { it.title })
        assertEquals(1, sync().profile.localPlaylists.size)
        assertEquals(1, server.snapshot.revision)
    }

    @Test
    fun storesWhatOtherDevicesAdded() {
        server.change {
            SyncProfile(
                subscriptions = listOf(SyncSubscription(0, channel("one"), "One", "https://a/b")),
                remotePlaylists = listOf(SyncRemotePlaylist(0, "https://p", "Mix", null, "Me", 3)),
                localPlaylists = listOf(
                    SyncLocalPlaylist("id", "Music", listOf(syncStream("a"), syncStream("b"))),
                    SyncLocalPlaylist("empty", "Empty")
                )
            )
        }
        sync()

        val subscription = database.subscriptionDAO().getAll().blockingFirst().single()
        assertEquals("One", subscription.name)
        assertEquals("https://a/b", subscription.avatarUrl)
        assertEquals("Mix", database.playlistRemoteDAO().playlists.blockingFirst().single().orderingName)
        assertEquals(listOf("a", "b"), streams("Music"))
        val shown = database.playlistStreamDAO().getPlaylistMetadata().blockingFirst()
        assertEquals(mapOf("Music" to 2L, "Empty" to 0L), shown.associate { it.orderingName to it.streamCount })
        val stream = database.streamDAO().getStream(0, url("a")).blockingFirst().single()
        assertEquals(1_700_000_000L, stream.uploadDate!!.toEpochSecond())
    }

    @Test
    fun changesOfBothSidesAreMerged() {
        LocalPlaylistManager(database)
            .createPlaylist("Music", listOf(entity("a"), entity("b"))).blockingGet()
        sync()
        val uid = runBlocking { store.read() }.localPlaylists.single().uid
        database.playlistDAO().update(
            database.playlistDAO().getPlaylist(uid).blockingFirst().single().apply {
                isThumbnailPermanent = true
                thumbnailStreamId = database.streamDAO().getStream(0, url("b")).blockingFirst()[0].uid
            }
        )

        LocalPlaylistManager(database).renamePlaylist(uid, "Songs").blockingGet()
        server.change { profile ->
            val playlist = profile.localPlaylists.single()
            profile.copy(
                localPlaylists = listOf(
                    playlist.copy(streams = playlist.streams.drop(1) + syncStream("c"))
                )
            )
        }
        sync()
        assertEquals(listOf("b", "c"), streams("Songs"))
        assertEquals("Songs", server.snapshot.profile.localPlaylists.single().name)
        assertTrue(
            "The chosen thumbnail is kept",
            database.playlistDAO().getPlaylist(uid).blockingFirst().single().isThumbnailPermanent
        )

        server.change { it.copy(localPlaylists = emptyList()) }
        sync()
        assertTrue(runBlocking { store.read() }.localPlaylists.isEmpty())
    }

    /** `_` is a wildcard for LIKE, which the other queries for channels use. */
    @Test
    fun onlyTheExactChannelIsRemoved() {
        listOf("UC_1", "UCx1").forEach {
            database.subscriptionDAO()
                .insert(SubscriptionEntity(serviceId = 0, url = channel(it), name = it))
        }
        sync()
        server.change { profile ->
            profile.copy(subscriptions = profile.subscriptions.filter { it.name != "UC_1" })
        }
        sync()
        assertEquals(
            listOf("UCx1"),
            database.subscriptionDAO().getAll().blockingFirst().map { it.name }
        )
    }

    @Test
    fun knownStreamsKeepTheirDetails() {
        database.streamDAO().insert(entity("a").apply { title = "Good title" })
        server.change {
            SyncProfile(
                localPlaylists = listOf(
                    SyncLocalPlaylist("id", "Music", listOf(syncStream("a", "Other title")))
                )
            )
        }
        sync()
        val stream = database.streamDAO().getStream(0, url("a")).blockingFirst().single()
        assertEquals("Good title", stream.title)
    }

    @Test
    fun nothingIsAppliedOnTopOfOtherData() = runBlocking {
        val before = store.read()
        database.playlistDAO().insert(PlaylistEntity(0, "New", false, -1, -1))
        val changes = net.newpipe.sync.SyncChanges(
            addSubscriptions = listOf(SyncSubscription(0, channel("one"), "One")),
            removeSubscriptions = emptyList(),
            addRemotePlaylists = emptyList(),
            removeRemotePlaylists = emptyList(),
            createPlaylists = emptyList(),
            updatePlaylists = emptyList(),
            deletePlaylists = emptyList()
        )
        assertNull(store.apply(before, changes))
        assertTrue(store.read().subscriptions.isEmpty())
    }
}
