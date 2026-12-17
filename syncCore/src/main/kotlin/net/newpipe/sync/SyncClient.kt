/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.sync

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException

open class SyncException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The session is no longer valid, the user has to sign in again. */
class SignedOutException(message: String) : SyncException(message)

interface ProfileApi {
    fun fetch(): ProfileSnapshot

    /** @return the new revision, or null if another device was faster */
    fun upload(upload: ProfileUpload): Long?
}

/** Blocking client for the sync server. Uses nothing that is not available on Android. */
class SyncClient(serverUrl: String, private val token: String? = null) : ProfileApi {
    private val baseUrl = normalizeServerUrl(serverUrl)

    fun status(): ServerStatus {
        val status = call("GET", "status", ServerStatus.serializer()).body
        if (status?.name != ServerStatus.SERVER_NAME) {
            throw SyncException("There is no NewPipe sync server at $baseUrl")
        }
        return status
    }

    fun register(credentials: Credentials): Session = authenticate("register", credentials)

    fun login(credentials: Credentials): Session = authenticate("login", credentials)

    private fun authenticate(path: String, credentials: Credentials): Session =
        call("POST", path, Session.serializer(), encode(Credentials.serializer(), credentials))
            .body!!

    fun logout() {
        call<Session>("POST", "logout", null)
    }

    override fun fetch(): ProfileSnapshot =
        call("GET", "profile", ProfileSnapshot.serializer()).body!!

    override fun upload(upload: ProfileUpload): Long? = call(
        "PUT",
        "profile",
        RevisionInfo.serializer(),
        encode(ProfileUpload.serializer(), upload),
        acceptConflict = true
    ).body?.revision

    private fun <T> encode(serializer: KSerializer<T>, value: T) =
        SyncJson.encodeToString(serializer, value).toByteArray()

    private class Reply<T>(val body: T?)

    private fun <T> call(
        method: String,
        path: String,
        serializer: KSerializer<T>?,
        body: ByteArray? = null,
        acceptConflict: Boolean = false
    ): Reply<T> {
        val connection = URI("$baseUrl/api/v1/$path").toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            // A redirect could carry the password or token to a place the user has not agreed to.
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null || method == "POST") {
                val content = body ?: ByteArray(0)
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(content.size)
                connection.outputStream.use { it.write(content) }
            }

            val code = connection.responseCode
            if (code in 200..299) {
                val text = connection.inputStream.use { it.readBytes().decodeToString() }
                return Reply(serializer?.let { SyncJson.decodeFromString(it, text) })
            }
            if (code == HttpURLConnection.HTTP_CONFLICT && acceptConflict) {
                return Reply(null)
            }
            val message = connection.errorStream?.use { it.readBytes().decodeToString() }
                ?.let { text ->
                    runCatching { SyncJson.decodeFromString(ApiError.serializer(), text).error }
                        .getOrNull()
                }
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED && token != null) {
                throw SignedOutException(message ?: "Please sign in again")
            }
            throw SyncException(message ?: "The server answered with HTTP $code")
        } catch (e: SyncException) {
            throw e
        } catch (e: SerializationException) {
            throw SyncException("There is no NewPipe sync server at $baseUrl", e)
        } catch (e: IOException) {
            throw SyncException("Cannot reach $baseUrl (${e.message ?: e.javaClass.simpleName})", e)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 60_000

        /**
         * Completes what the user typed and refuses to send a password unencrypted over the
         * internet. Plain HTTP is fine inside the home network or a VPN such as Tailscale, which
         * encrypts the connection itself.
         */
        fun normalizeServerUrl(input: String): String {
            val trimmed = input.trim().trimEnd('/')
            val withScheme = when {
                trimmed.contains("://") -> trimmed
                isPrivateHost(trimmed.substringBefore('/').substringBeforeLast(':')) ->
                    "http://$trimmed"
                else -> "https://$trimmed"
            }
            val uri = try {
                URI(withScheme)
            } catch (e: URISyntaxException) {
                throw SyncException("This is not a valid server address", e)
            }
            val host = uri.host
            if (host == null || uri.scheme?.lowercase() !in setOf("http", "https")) {
                throw SyncException("This is not a valid server address")
            }
            if (uri.scheme.equals("http", ignoreCase = true) && !isPrivateHost(host)) {
                throw SyncException("Use https:// for servers outside your own network")
            }
            return withScheme
        }

        internal fun isPrivateHost(host: String): Boolean {
            val name = host.lowercase().trim('[', ']')
            if (name == "localhost" || name == "::1" || name.endsWith(".local")) return true
            val parts = name.split('.')
            val octets = parts.mapNotNull { it.toIntOrNull()?.takeIf { octet -> octet in 0..255 } }
            if (parts.size != 4 || octets.size != 4) {
                // A name without a dot can only be a machine in the own network or tailnet.
                return parts.size == 1 && name.isNotEmpty() && ':' !in name
            }
            return octets[0] == 10 || octets[0] == 127 ||
                (octets[0] == 172 && octets[1] in 16..31) ||
                (octets[0] == 192 && octets[1] == 168) ||
                (octets[0] == 100 && octets[1] in 64..127) // Tailscale
        }
    }
}
