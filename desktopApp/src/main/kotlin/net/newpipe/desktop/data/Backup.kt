/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.data

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

data class ImportResult(val subscriptions: Int, val playlists: Int, val bookmarks: Int, val history: Int)

/** Exchanges backups with the Android app. */
class Backup(private val library: Library) {
    private val database get() = library.database

    @Serializable
    private class SubscriptionFile(val subscriptions: List<Entry> = emptyList()) {
        @Serializable
        class Entry(@SerialName("service_id") val serviceId: Int, val url: String, val name: String = "")
    }

    /**
     * Adds everything from a NewPipe backup (.zip) or a subscription export (.json). Nothing that
     * is already there is changed or removed.
     */
    fun import(file: Path): ImportResult {
        val result = if (file.extension.equals("json", ignoreCase = true)) {
            importSubscriptions(file)
        } else {
            importDatabase(file)
        }
        library.notifyImported()
        return result
    }

    private fun importSubscriptions(file: Path): ImportResult {
        val entries = try {
            JSON.decodeFromString(SubscriptionFile.serializer(), file.readText()).subscriptions
        } catch (e: SerializationException) {
            throw IOException("This is not a subscription export of NewPipe", e)
        }
        val added = database.transaction {
            entries.count { library.insertSubscription(it.serviceId, it.url, it.name, null) }
        }
        return ImportResult(added, 0, 0, 0)
    }

    private fun importDatabase(file: Path): ImportResult {
        val extracted = Files.createTempFile("newpipe-import", ".db")
        try {
            ZipFile(file.toFile()).use { zip ->
                val entry = zip.getEntry(DATABASE_NAME)
                    ?: throw IOException("This is not a NewPipe backup: it contains no database")
                zip.getInputStream(entry).use {
                    Files.copy(it, extracted, StandardCopyOption.REPLACE_EXISTING)
                }
            }
            DriverManager.getConnection("jdbc:sqlite:$extracted").use { source ->
                return database.transaction { importFrom(source) }
            }
        } finally {
            Files.deleteIfExists(extracted)
        }
    }

    private fun importFrom(source: Connection): ImportResult {
        val version = source.read("PRAGMA user_version") { it.getInt(1) }.single()
        if (version > Database.SCHEMA_VERSION) {
            throw IOException("This backup was made by a newer version of NewPipe")
        }
        if (version < OLDEST_VERSION) {
            throw IOException("This backup is too old. Please make a new one with a current NewPipe.")
        }

        val subscriptions = source.read("SELECT * FROM subscriptions WHERE url IS NOT NULL") {
            library.insertSubscription(
                it.getInt("service_id"),
                it.getString("url"),
                it.getString("name").orEmpty(),
                it.getString("avatar_url"),
                it.longOrNull("subscriber_count"),
                it.getString("description")
            )
        }.count { it }

        val bookmarks = source.read("SELECT * FROM remote_playlists WHERE url IS NOT NULL ORDER BY uid") {
            library.insertBookmark(
                it.getInt("service_id"),
                it.getString("url"),
                it.getString("name").orEmpty(),
                it.getString("thumbnail_url"),
                it.getString("uploader"),
                it.longOrNull("stream_count")
            )
        }.count { it }

        return ImportResult(subscriptions, importPlaylists(source), bookmarks, importHistory(source))
    }

    /** Playlists with the same name are combined, so that importing twice does no harm. */
    private fun importPlaylists(source: Connection): Int {
        val existing = library.playlists().associateBy { it.name }
        val playlists = source.read("SELECT uid, name FROM playlists ORDER BY uid") {
            it.getLong(1) to it.getString(2).orEmpty()
        }
        return playlists.count { (uid, name) ->
            val videos = source.read(
                """SELECT streams.* FROM playlist_stream_join
                    JOIN streams ON streams.uid = stream_id
                    WHERE playlist_id = $uid ORDER BY join_index"""
            ) { it.toVideo(hasProgress = false) }
            val playlist = existing[name]
            if (playlist == null) {
                library.insertPlaylist(name, videos)
                true
            } else {
                val present = library.playlistVideos(playlist.uid)
                val keys = present.mapTo(HashSet()) { it.key }
                val missing = videos.filter { it.key !in keys }
                if (missing.isNotEmpty()) library.replacePlaylistVideos(playlist.uid, present + missing)
                missing.isNotEmpty()
            }
        }
    }

    private fun importHistory(source: Connection): Int {
        source.read(
            """SELECT streams.*, progress_time AS progress FROM stream_state
                JOIN streams ON streams.uid = stream_id"""
        ) {
            database.update(
                "INSERT OR IGNORE INTO stream_state (stream_id, progress_time) VALUES (?, ?)",
                library.insertStream(it.toVideo(hasProgress = false)),
                it.getLong("progress")
            )
        }
        return source.read(
            """SELECT streams.*, access_date, repeat_count
                FROM stream_history JOIN streams ON streams.uid = stream_id"""
        ) {
            database.update(
                """INSERT OR IGNORE INTO stream_history (stream_id, access_date, repeat_count)
                    VALUES (?, ?, ?)""",
                library.insertStream(it.toVideo(hasProgress = false)),
                it.getLong("access_date"),
                it.getLong("repeat_count")
            )
        }.sum()
    }

    /** Writes a backup that the Android app can import. */
    fun export(file: Path) {
        val copy = Files.createTempFile("newpipe-export", ".db")
        try {
            database.copyTo(copy)
            ZipOutputStream(Files.newOutputStream(file).buffered()).use { zip ->
                zip.putNextEntry(ZipEntry(DATABASE_NAME))
                Files.copy(copy, zip)
                zip.closeEntry()
            }
        } finally {
            Files.deleteIfExists(copy)
        }
    }

    private fun <T> Connection.read(sql: String, read: (ResultSet) -> T): List<T> =
        createStatement().use { statement ->
            statement.executeQuery(sql).use { rows -> buildList { while (rows.next()) add(read(rows)) } }
        }

    private companion object {
        const val DATABASE_NAME = "newpipe.db"

        // Since then all the columns that are read here exist under the same name and meaning
        const val OLDEST_VERSION = 5
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
