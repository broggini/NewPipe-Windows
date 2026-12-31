/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.sync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.security.NetworkSecurityPolicy
import android.util.Log
import java.io.File
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.newpipe.sync.Credentials
import net.newpipe.sync.LocalData
import net.newpipe.sync.LocalStore
import net.newpipe.sync.SyncChanges
import net.newpipe.sync.SyncClient
import net.newpipe.sync.SyncEngine
import net.newpipe.sync.SyncException
import net.newpipe.sync.SyncState
import org.schabi.newpipe.NewPipeDatabase
import org.schabi.newpipe.R

sealed interface ProfileStatus {
    data object SignedOut : ProfileStatus

    data class SignedIn(
        val username: String,
        val serverUrl: String,
        /** Milliseconds since the epoch, 0 if there was no sync yet. */
        val lastSync: Long,
        val running: Boolean = false,
        val error: String? = null
    ) : ProfileStatus
}

/**
 * Keeps subscriptions and playlists in step with the online profile: when the app is opened, a few
 * seconds after every change, and every few minutes while the app is visible.
 */
class ProfileSync private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val stateStore = ProfileStateStore(File(context.noBackupFilesDir, STATE_FILE_NAME))
    private val visible = MutableStateFlow(false)
    private val mutableStatus = MutableStateFlow<ProfileStatus?>(null)

    /** Null until the stored sign-in was read. */
    val status: StateFlow<ProfileStatus?> = mutableStatus.asStateFlow()

    // Created on demand, so that the database is not opened for people without a profile
    private val localStore by lazy {
        val store = RoomLocalStore(NewPipeDatabase.getInstance(context))
        object : LocalStore by store {
            override suspend fun apply(
                expected: LocalData,
                changes: SyncChanges
            ): Map<String, Long>? {
                if (stateStore.isPaused) throw SyncException("The database was replaced")
                return store.apply(expected, changes)
            }
        }
    }
    private val engine by lazy { SyncEngine(localStore, stateStore) }

    init {
        scope.launch { mutableStatus.compareAndSet(null, readStatus()) }
    }

    private fun readStatus(running: Boolean = false, error: String? = null): ProfileStatus = stateStore.load()
        ?.let { ProfileStatus.SignedIn(it.username, SyncClient.displayUrl(it.serverUrl), it.lastSync, running, error) }
        ?: ProfileStatus.SignedOut

    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    fun start(application: Application) {
        application.registerActivityLifecycleCallbacks(VisibilityObserver { visible.value = it })
        val signedIn = status.map { it is ProfileStatus.SignedIn }.distinctUntilChanged()

        scope.launch {
            combine(signedIn, visible) { a, b -> a && b }.distinctUntilChanged().collectLatest {
                while (it) {
                    // Not cancelled when the app is left: a sync that has begun is completed
                    scope.launch { syncNow() }.join()
                    delay(INTERVAL_MS)
                }
            }
        }
        scope.launch {
            signedIn
                .flatMapLatest { if (it) changes() else emptyFlow() }
                .debounce(AFTER_CHANGE_MS)
                .collect { syncNow() }
        }
    }

    /** Emits when something that belongs to the profile has changed, also if a sync did it. */
    private fun changes() = NewPipeDatabase.getInstance(context).invalidationTracker
        .createFlow("subscriptions", "remote_playlists", "playlists", "playlist_stream_join")
        .map { localStore.read() } // Also numbers like the subscriber count are stored there
        .distinctUntilChanged()
        .drop(1)

    suspend fun syncNow() = mutex.withLock {
        if (stateStore.isPaused || stateStore.load() == null) return@withLock
        mutableStatus.value = readStatus(running = true)
        val error = withContext(Dispatchers.IO) {
            try {
                engine.sync()
                null
            } catch (e: SyncException) {
                Log.w(TAG, "Sync failed", e)
                e.message ?: e.toString()
            } catch (e: RuntimeException) {
                Log.e(TAG, "Sync failed", e)
                e.toString()
            }
        }
        mutableStatus.value = readStatus(error = error)
    }

    /**
     * @throws net.newpipe.sync.UnknownCertificateException if the user has to confirm the server first
     * @throws SyncException with a message for the user
     */
    suspend fun signIn(serverUrl: String, username: String, password: String, register: Boolean) {
        withContext(Dispatchers.IO) {
            val url = SyncClient.normalizeEncryptedServerUrl(serverUrl)
            requireAllowed(url)
            val client = SyncClient(url)
            client.status() // Make sure that the password is sent to the right kind of server
            val credentials = Credentials(username.trim(), password, Build.MODEL)
            val session = if (register) client.register(credentials) else client.login(credentials)
            mutex.withLock {
                stateStore.save(SyncState(url, session.username, session.token, Build.MODEL))
                mutableStatus.value = readStatus()
            }
        }
        scope.launch { syncNow() }
    }

    private fun requireAllowed(url: String) {
        val uri = URI(url)
        val policy = NetworkSecurityPolicy.getInstance()
        val permitted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            policy.isCleartextTrafficPermitted(uri.host)
        } else {
            policy.isCleartextTrafficPermitted
        }
        if (uri.scheme.equals("http", ignoreCase = true) && !permitted) {
            throw SyncException(context.getString(R.string.profile_https_required))
        }
    }

    /** Everything stays on this device, it is just not kept in sync any more. */
    suspend fun signOut() = withContext(Dispatchers.IO) {
        // Does not wait for a running sync, the engine notices that the sign-in is gone
        val state = stateStore.load()
        stateStore.save(null)
        mutableStatus.value = ProfileStatus.SignedOut
        if (state != null) {
            try {
                SyncClient(state.serverUrl, state.token).logout()
            } catch (e: SyncException) {
                Log.w(TAG, "The server does not know about the sign-out", e)
            }
        }
    }

    /** See [ProfileStateStore.onDatabaseReplaced]. */
    fun onDatabaseReplaced() = stateStore.onDatabaseReplaced()

    private class VisibilityObserver(
        private val onChange: (Boolean) -> Unit
    ) : Application.ActivityLifecycleCallbacks {
        private var started = 0

        override fun onActivityStarted(activity: Activity) {
            started++
            onChange(true)
        }

        override fun onActivityStopped(activity: Activity) {
            started--
            onChange(started > 0)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    companion object {
        private const val TAG = "ProfileSync"
        private const val STATE_FILE_NAME = "profile-sync.json"
        private const val INTERVAL_MS = 5 * 60 * 1000L
        private const val AFTER_CHANGE_MS = 3_000L

        @Volatile
        private var instance: ProfileSync? = null

        @JvmStatic
        fun getInstance(context: Context): ProfileSync = instance ?: synchronized(this) {
            instance ?: ProfileSync(context.applicationContext).also { instance = it }
        }
    }
}
