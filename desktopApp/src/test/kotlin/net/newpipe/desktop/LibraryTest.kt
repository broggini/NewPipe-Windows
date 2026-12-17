/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.zip.ZipFile
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.newpipe.desktop.data.Backup
import net.newpipe.desktop.data.Database
import net.newpipe.desktop.data.Library
import net.newpipe.desktop.data.Subscription
import net.newpipe.desktop.data.Video
import net.newpipe.sync.ItemKey

internal fun video(name: String, uploadDate: Long? = null) = Video(
    serviceId = 0,
    url = "https://www.youtube.com/watch?v=$name",
    title = "Video $name",
    uploader = "Channel",
    uploaderUrl = "https://www.youtube.com/channel/UC1",
    thumbnailUrl = "https://example.org/$name.jpg",
    duration = 100,
    uploadDate = uploadDate
)

private const val CHANNEL = "https://www.youtube.com/channel/UC1"

class LibraryTest {
    private val folder: Path = Files.createTempDirectory("newpipe-library-test")
    private val databases = mutableListOf<Database>()
    private val library = open("a.db")

    private fun open(name: String) =
        Library(Database(folder.resolve(name)).also(databases::add))

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        databases.forEach { it.close() }
        folder.deleteRecursively()
    }

    private fun Library.names(playlist: String) =
        playlistVideos(playlists().single { it.name == playlist }.uid).map { it.url.substringAfter('=') }

    @Test
    fun playlistsKeepOrderAndDuplicates() {
        val uid = library.createPlaylist("Music", listOf(video("a"), video("b"), video("a")))
        library.addToPlaylist(uid, listOf(video("c")))
        assertEquals(listOf("a", "b", "a", "c"), library.names("Music"))

        library.setPlaylistVideos(uid, library.playlistVideos(uid).reversed())
        assertEquals(listOf("c", "a", "b", "a"), library.names("Music"))
        assertEquals(4, library.playlists().single().videoCount)

        library.renamePlaylist(uid, "Songs")
        library.deletePlaylist(uid)
        assertTrue(library.playlists().isEmpty())
    }

    @Test
    fun subscriptionsAreUnique() {
        library.subscribe(0, CHANNEL, "Channel", null)
        library.subscribe(0, CHANNEL, "Channel", null)
        assertEquals(1, library.subscriptions().size)
        assertTrue(library.isSubscribed(ItemKey(0, CHANNEL)))
        library.unsubscribe(ItemKey(0, CHANNEL))
        assertTrue(library.subscriptions().isEmpty())
    }

    @Test
    fun theFeedIsSortedAndEndsWithTheSubscription() {
        library.subscribe(0, CHANNEL, "Channel", null)
        val now = System.currentTimeMillis()
        val subscription: Subscription = library.subscriptions().single()
        library.updateFeed(subscription, listOf(video("old", now - 86_400_000), video("new", now - 1000)))
        assertEquals(listOf("Video new", "Video old"), library.feed().map { it.title })
        library.unsubscribe(ItemKey(0, CHANNEL))
        assertTrue(library.feed().isEmpty())
    }

    @Test
    fun theHistoryRemembersPositions() {
        library.addToHistory(video("a"))
        library.addToHistory(video("b"))
        library.addToHistory(video("a"))
        library.saveProgress(video("a"), 42_000)
        assertEquals(2, library.history().size)
        assertEquals(42_000, library.progress(video("a").key))
        library.removeFromHistory(video("a").key)
        assertEquals(listOf("Video b"), library.history().map { it.title })
        library.clearHistory()
        assertTrue(library.history().isEmpty())
        assertNull(library.progress(video("a").key))
    }

    @Test
    fun aBackupCanBeImportedTwiceWithoutDuplicates() {
        library.subscribe(0, CHANNEL, "Channel", "https://example.org/avatar.jpg")
        library.createPlaylist("Music", listOf(video("a"), video("b")))
        library.addToHistory(video("a"))
        library.saveProgress(video("a"), 42_000)
        val file = folder.resolve("backup.zip")
        Backup(library).export(file)

        val other = open("b.db")
        other.createPlaylist("Music", listOf(video("x")))
        val result = Backup(other).import(file)
        assertEquals(1, result.subscriptions)
        assertEquals(1, result.playlists)
        assertEquals(1, result.history)
        assertEquals(listOf("x", "a", "b"), other.names("Music"))
        assertEquals(42_000, other.progress(video("a").key))

        val second = Backup(other).import(file)
        assertEquals(listOf(0, 0, 0), listOf(second.subscriptions, second.playlists, second.history))
        assertEquals(1, other.subscriptions().size)
        assertEquals(listOf("x", "a", "b"), other.names("Music"))
    }

    /** Room refuses to open a database whose identity hash does not fit. */
    @Test
    fun theAndroidAppRecognizesTheExportedDatabase() {
        val file = folder.resolve("backup.zip")
        Backup(library).export(file)
        val extracted = folder.resolve("extracted.db")
        ZipFile(file.toFile()).use { zip ->
            zip.getInputStream(zip.getEntry("newpipe.db")).use { Files.copy(it, extracted) }
        }
        DriverManager.getConnection("jdbc:sqlite:$extracted").use { connection ->
            val statement = connection.createStatement()
            val hash = statement.executeQuery("SELECT identity_hash FROM room_master_table").getString(1)
            val schema = Path.of("../app/schemas/org.schabi.newpipe.database.AppDatabase/9.json").toFile().readText()
            assertTrue("\"identityHash\": \"$hash\"" in schema)
            assertEquals(9, statement.executeQuery("PRAGMA user_version").getInt(1))
        }
    }

    /** With the file that the tests of the Android app use. */
    @Test
    fun aBackupOfTheAndroidAppIsImported() {
        val result = Backup(library).import(Path.of("../app/src/test/resources/settings/db_ser_json.zip"))
        println(result)
        assertEquals(result.subscriptions, library.subscriptions().size)
    }

    @Test
    fun subscriptionFilesAreImported() {
        val file = folder.resolve("subscriptions.json")
        file.writeText(
            """{"app_version":"0.27","app_version_int":997,"subscriptions":[
                {"service_id":0,"url":"$CHANNEL","name":"Channel"}]}"""
        )
        assertEquals(1, Backup(library).import(file).subscriptions)
        assertEquals("Channel", library.subscriptions().single().name)
    }

    @Test
    fun otherFilesAreRefused() {
        val file = folder.resolve("other.zip")
        file.writeText("This is no backup")
        assertFails { Backup(library).import(file) }
        assertTrue(library.subscriptions().isEmpty())
    }
}
