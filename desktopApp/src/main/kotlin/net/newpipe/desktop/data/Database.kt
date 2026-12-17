/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.data

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The same database as in the Android app, created from the schema that Room exports there. This
 * way backups can be exchanged with every NewPipe installation.
 */
class Database(private val file: Path) : AutoCloseable {
    private val connection: Connection

    init {
        file.toAbsolutePath().parent?.let(Files::createDirectories)
        connection = DriverManager.getConnection("jdbc:sqlite:$file")
        execute("PRAGMA journal_mode = WAL")
        execute("PRAGMA foreign_keys = ON")
        execute("PRAGMA busy_timeout = 5000")
        val version = query("PRAGMA user_version") { it.getInt(1) }.single()
        when {
            version == 0 -> transaction { create() }
            version != SCHEMA_VERSION -> {
                connection.close()
                error("The database has version $version, but this app needs $SCHEMA_VERSION")
            }
        }
    }

    private fun create() {
        val schema = schema()
        schema.getValue("entities").jsonArray.map { it.jsonObject }.forEach { entity ->
            val table = entity.getValue("tableName").jsonPrimitive.content
            val indices = entity["indices"]?.jsonArray.orEmpty().map { it.jsonObject }
            (listOf(entity) + indices).forEach {
                execute(it.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
            }
        }
        // Contains the identity hash by which Room recognizes the schema
        schema.getValue("setupQueries").jsonArray.forEach { execute(it.jsonPrimitive.content) }
        execute("PRAGMA user_version = $SCHEMA_VERSION")
    }

    @Synchronized
    override fun close() = connection.close()

    @Synchronized
    fun <T> transaction(block: Database.() -> T): T {
        if (!connection.autoCommit) return block()
        connection.autoCommit = false
        try {
            val result = block()
            connection.commit()
            return result
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    @Synchronized
    fun execute(sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }

    @Synchronized
    fun update(sql: String, vararg args: Any?): Int = statement(sql, args).use { it.executeUpdate() }

    /** @return the id of the new row, or null if it was ignored because of a conflict */
    @Synchronized
    fun insert(sql: String, vararg args: Any?): Long? {
        if (update(sql, *args) == 0) return null
        return query("SELECT last_insert_rowid()") { it.getLong(1) }.single()
    }

    @Synchronized
    fun <T> query(sql: String, vararg args: Any?, read: (ResultSet) -> T): List<T> =
        statement(sql, args).use { statement ->
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(read(rows)) }
            }
        }

    private fun statement(sql: String, args: Array<out Any?>): PreparedStatement =
        connection.prepareStatement(sql).apply {
            args.forEachIndexed { index, arg -> setObject(index + 1, arg) }
        }

    /** Writes a consistent copy, no matter what is in the write-ahead log. */
    fun copyTo(target: Path) {
        Files.deleteIfExists(target)
        update("VACUUM INTO ?", target.toString())
    }

    companion object {
        val SCHEMA_VERSION: Int = schema().getValue("version").jsonPrimitive.int

        private fun schema(): JsonObject {
            val text = checkNotNull(Database::class.java.getResource("/newpipe-database.json")) {
                "The database schema is missing"
            }.readText()
            return Json.parseToJsonElement(text).jsonObject.getValue("database").jsonObject
        }
    }
}

fun ResultSet.longOrNull(column: String): Long? = getLong(column).takeUnless { wasNull() }
