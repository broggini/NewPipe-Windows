/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.sync.server

import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import net.newpipe.sync.Credentials
import net.newpipe.sync.ProfileUpload
import net.newpipe.sync.SignedOutException
import net.newpipe.sync.SyncClient
import net.newpipe.sync.SyncException
import net.newpipe.sync.SyncProfile
import net.newpipe.sync.SyncSubscription

class ServerTest {
    private val folder = Files.createTempDirectory("newpipe-sync-test")
    private val storage = Storage(folder.resolve("sync.db"))
    private var time = 0L
    private val server = Server(
        storage,
        Registration.FIRST,
        InetSocketAddress("127.0.0.1", 0),
        now = { time }
    ).apply { start() }
    private val url = "http://127.0.0.1:${server.port}"
    private val credentials = Credentials("me", "correct horse", "pc")

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        server.close()
        storage.close()
        folder.deleteRecursively()
    }

    private fun profile(vararg names: String) =
        SyncProfile(subscriptions = names.map { SyncSubscription(0, "https://example.org/$it", it) })

    @Test
    fun onlyTheFirstAccountCanBeRegistered() {
        assertEquals(true, SyncClient(url).status().registrationOpen)
        assertFailsWith<SyncException> { SyncClient(url).register(Credentials("me", "short")) }
        SyncClient(url).register(credentials)
        assertEquals(false, SyncClient(url).status().registrationOpen)
        assertFailsWith<SyncException> { SyncClient(url).register(Credentials("you", "long enough")) }
    }

    @Test
    fun uploadsAreOnlyAcceptedOnTopOfTheNewestRevision() {
        val client = SyncClient(url, SyncClient(url).register(credentials).token)
        assertEquals(0, client.fetch().revision)
        assertEquals(1, client.upload(ProfileUpload(0, "pc", profile("a"))))
        assertNull(client.upload(ProfileUpload(0, "phone", profile("b"))))
        assertEquals(profile("a"), client.fetch().profile)
        assertEquals(2, client.upload(ProfileUpload(1, "phone", profile("a", "ü"))))
        assertEquals(profile("a", "ü"), client.fetch().profile)
    }

    @Test
    fun accountsAreSeparateAndOldRevisionsCanBeRestored() {
        val client = SyncClient(url, SyncClient(url).register(credentials).token)
        client.upload(ProfileUpload(0, "pc", profile("a")))
        client.upload(ProfileUpload(1, "pc", profile()))
        assertNotNull(storage.createUser("you", "long enough"))
        val other = SyncClient(url, SyncClient(url).login(Credentials("you", "long enough")).token)
        assertEquals(0, other.fetch().revision)

        val user = storage.findUser("ME")!!.first
        assertEquals(listOf(2L, 1L), storage.history(user).map { it.revision })
        assertEquals(3, storage.restore(user, 1, "server")?.revision)
        assertEquals(profile("a"), client.fetch().profile)
    }

    @Test
    fun sessionsEndWithLogoutOrPasswordChange() {
        SyncClient(url).register(credentials)
        val first = SyncClient(url, SyncClient(url).login(credentials).token)
        val second = SyncClient(url, SyncClient(url).login(credentials).token)
        first.logout()
        assertFailsWith<SignedOutException> { first.fetch() }
        second.fetch()
        storage.setPassword("me", "another password")
        assertFailsWith<SignedOutException> { second.fetch() }
        assertFailsWith<SyncException> { SyncClient(url).login(credentials) }
        assertFailsWith<SignedOutException> { SyncClient(url, "invalid").fetch() }
    }

    @Test
    fun passwordGuessingIsStopped() {
        SyncClient(url).register(credentials)
        repeat(10) {
            assertFailsWith<SyncException> { SyncClient(url).login(Credentials("me", "guess $it")) }
        }
        assertFailsWith<SyncException> { SyncClient(url).login(credentials) }
        time += 15 * 60 * 1000
        SyncClient(url).login(credentials)
    }
}
