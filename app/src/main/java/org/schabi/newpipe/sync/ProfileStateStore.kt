/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.sync

import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import net.newpipe.sync.SyncJson
import net.newpipe.sync.SyncState
import net.newpipe.sync.SyncStateStore

/**
 * Keeps the sign-in and the last synced profile in a file of its own. They must not be part of the
 * preferences, because those end up in NewPipe's backup files, which people share.
 */
class ProfileStateStore(file: File) : SyncStateStore {
    private val file = AtomicFile(file)
    private var databaseReplaced = false

    @Synchronized
    override fun load(): SyncState? {
        if (!file.baseFile.exists()) return null
        return try {
            SyncJson.decodeFromString(SyncState.serializer(), file.readFully().decodeToString())
        } catch (e: IOException) {
            Log.e(TAG, "Cannot read the sync state", e)
            null
        } catch (e: SerializationException) {
            Log.e(TAG, "The sync state is damaged, the user has to sign in again", e)
            null
        }
    }

    @Synchronized
    override fun save(state: SyncState?) {
        when {
            state == null -> file.delete()

            // A sync that was still running knows nothing about the new database
            !databaseReplaced -> write(state)
        }
    }

    private fun write(state: SyncState) {
        val output = file.startWrite()
        try {
            output.write(SyncJson.encodeToString(SyncState.serializer(), state).toByteArray())
            file.finishWrite(output)
        } catch (e: IOException) {
            file.failWrite(output)
            throw e
        }
    }

    /** Has to be called before the database file is overwritten. The app must be restarted after. */
    @Synchronized
    fun onDatabaseReplaced() {
        load()?.let { write(it.forgetLocalDatabase()) }
        databaseReplaced = true
    }

    @get:Synchronized
    val isPaused: Boolean get() = databaseReplaced

    private companion object {
        const val TAG = "ProfileStateStore"
    }
}
