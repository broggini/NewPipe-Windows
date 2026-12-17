/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.sync.server

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import net.newpipe.sync.ProfileSnapshot
import net.newpipe.sync.RevisionInfo
import net.newpipe.sync.SyncJson
import net.newpipe.sync.SyncProfile

/** All access is serialized: a handful of devices of one household do not need more. */
class Storage(file: Path, private val now: () -> Long = System::currentTimeMillis) :
    AutoCloseable {

    data class User(val id: Long, val name: String)

    private val connection: Connection

    init {
        file.toAbsolutePath().parent?.let(Files::createDirectories)
        connection = DriverManager.getConnection("jdbc:sqlite:$file")
        connection.createStatement().use {
            it.execute("PRAGMA journal_mode = WAL")
            it.execute("PRAGMA synchronous = FULL")
            it.execute("PRAGMA foreign_keys = ON")
            it.execute("PRAGMA busy_timeout = 5000")
            it.execute(
                """CREATE TABLE IF NOT EXISTS users (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL UNIQUE COLLATE NOCASE,
                    password TEXT NOT NULL
                )"""
            )
            it.execute(
                """CREATE TABLE IF NOT EXISTS tokens (
                    hash TEXT PRIMARY KEY,
                    user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                    device TEXT NOT NULL,
                    created_at INTEGER NOT NULL
                )"""
            )
            it.execute(
                """CREATE TABLE IF NOT EXISTS revisions (
                    user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                    revision INTEGER NOT NULL,
                    created_at INTEGER NOT NULL,
                    device TEXT NOT NULL,
                    subscriptions INTEGER NOT NULL,
                    playlists INTEGER NOT NULL,
                    data TEXT NOT NULL,
                    PRIMARY KEY (user_id, revision)
                )"""
            )
        }
    }

    @Synchronized
    override fun close() = connection.close()

    @Synchronized
    fun hasUsers(): Boolean = query("SELECT 1 FROM users LIMIT 1") { true } != null

    /** @return null if the name is taken, or if [onlyIfFirst] is set and there are users already */
    @Synchronized
    fun createUser(name: String, password: String, onlyIfFirst: Boolean = false): User? {
        if (onlyIfFirst && hasUsers()) return null
        val created = update(
            "INSERT OR IGNORE INTO users (name, password) VALUES (?, ?)",
            name,
            Passwords.hash(password)
        )
        return if (created == 0) null else findUser(name)?.first
    }

    @Synchronized
    fun findUser(name: String): Pair<User, String>? =
        query("SELECT id, name, password FROM users WHERE name = ?", name) {
            User(it.getLong(1), it.getString(2)) to it.getString(3)
        }

    /** Also signs out all devices. */
    @Synchronized
    fun setPassword(name: String, password: String): Boolean {
        val user = findUser(name)?.first ?: return false
        update("UPDATE users SET password = ? WHERE id = ?", Passwords.hash(password), user.id)
        update("DELETE FROM tokens WHERE user_id = ?", user.id)
        return true
    }

    @Synchronized
    fun deleteUser(name: String): Boolean = update("DELETE FROM users WHERE name = ?", name) > 0

    @Synchronized
    fun createToken(user: User, device: String): String {
        val token = Passwords.newToken()
        update(
            "INSERT INTO tokens (hash, user_id, device, created_at) VALUES (?, ?, ?, ?)",
            Passwords.hashToken(token),
            user.id,
            device,
            now()
        )
        return token
    }

    @Synchronized
    fun userOfToken(token: String): User? = query(
        "SELECT u.id, u.name FROM tokens t JOIN users u ON u.id = t.user_id WHERE t.hash = ?",
        Passwords.hashToken(token)
    ) { User(it.getLong(1), it.getString(2)) }

    @Synchronized
    fun deleteToken(token: String) {
        update("DELETE FROM tokens WHERE hash = ?", Passwords.hashToken(token))
    }

    @Synchronized
    fun currentRevision(user: User): Long =
        query("SELECT MAX(revision) FROM revisions WHERE user_id = ?", user.id) { it.getLong(1) } ?: 0

    @Synchronized
    fun profile(user: User): ProfileSnapshot =
        profile(user, currentRevision(user)) ?: ProfileSnapshot(0, SyncProfile.EMPTY)

    private fun profile(user: User, revision: Long): ProfileSnapshot? = query(
        "SELECT data FROM revisions WHERE user_id = ? AND revision = ?",
        user.id,
        revision
    ) { ProfileSnapshot(revision, SyncJson.decodeFromString(it.getString(1))) }

    /** @return null if [baseRevision] is not the current revision */
    @Synchronized
    fun save(user: User, baseRevision: Long, device: String, profile: SyncProfile): RevisionInfo? {
        if (currentRevision(user) != baseRevision) return null
        val info = RevisionInfo(
            revision = baseRevision + 1,
            createdAt = now(),
            device = device,
            subscriptions = profile.subscriptions.size,
            playlists = profile.localPlaylists.size + profile.remotePlaylists.size
        )
        update(
            """INSERT INTO revisions
                (user_id, revision, created_at, device, subscriptions, playlists, data)
                VALUES (?, ?, ?, ?, ?, ?, ?)""",
            user.id,
            info.revision,
            info.createdAt,
            info.device,
            info.subscriptions,
            info.playlists,
            SyncJson.encodeToString(SyncProfile.serializer(), profile)
        )
        update(
            "DELETE FROM revisions WHERE user_id = ? AND revision <= ?",
            user.id,
            info.revision - KEPT_REVISIONS
        )
        return info
    }

    @Synchronized
    fun history(user: User): List<RevisionInfo> = statement(
        """SELECT revision, created_at, device, subscriptions, playlists FROM revisions
            WHERE user_id = ? ORDER BY revision DESC""",
        user.id
    ).use { statement ->
        statement.executeQuery().use { rows ->
            buildList {
                while (rows.next()) {
                    add(
                        RevisionInfo(
                            rows.getLong(1),
                            rows.getLong(2),
                            rows.getString(3),
                            rows.getInt(4),
                            rows.getInt(5)
                        )
                    )
                }
            }
        }
    }

    /** Saves an old revision as the newest one, so that a restore can be undone as well. */
    @Synchronized
    fun restore(user: User, revision: Long, device: String): RevisionInfo? {
        val old = profile(user, revision) ?: return null
        return save(user, currentRevision(user), device, old.profile)
    }

    private fun statement(sql: String, vararg args: Any): PreparedStatement =
        connection.prepareStatement(sql).apply {
            args.forEachIndexed { index, arg -> setObject(index + 1, arg) }
        }

    private fun update(sql: String, vararg args: Any): Int =
        statement(sql, *args).use { it.executeUpdate() }

    private fun <T> query(sql: String, vararg args: Any, read: (ResultSet) -> T): T? =
        statement(sql, *args).use { statement ->
            statement.executeQuery().use { if (it.next()) read(it) else null }
        }

    private companion object {
        const val KEPT_REVISIONS = 50
    }
}
