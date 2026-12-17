/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.sync.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import net.newpipe.sync.ApiError
import net.newpipe.sync.Credentials
import net.newpipe.sync.ProfileSnapshot
import net.newpipe.sync.ProfileUpload
import net.newpipe.sync.RestoreRequest
import net.newpipe.sync.RevisionInfo
import net.newpipe.sync.ServerStatus
import net.newpipe.sync.Session
import net.newpipe.sync.SyncJson

enum class Registration {
    /** Only the first account can be created over the network. The safe default. */
    FIRST,
    OPEN,
    CLOSED
}

class Server(
    private val storage: Storage,
    private val registration: Registration,
    address: InetSocketAddress,
    private val now: () -> Long = System::currentTimeMillis
) : AutoCloseable {

    private class HttpError(val code: Int, message: String) : Exception(message)

    private class Failures(val since: Long, val count: Int)

    private val failures = ConcurrentHashMap<String, Failures>()
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val http = HttpServer.create(address, 0)

    val port: Int
        get() = http.address.port

    init {
        http.executor = executor
        http.createContext("/", ::handle)
    }

    fun start() = http.start()

    override fun close() {
        http.stop(0)
        executor.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        try {
            route(exchange)
        } catch (e: HttpError) {
            exchange.reply(e.code, ApiError.serializer(), ApiError(e.message!!))
        } catch (e: SerializationException) {
            exchange.reply(400, ApiError.serializer(), ApiError("The request is not valid"))
        } catch (e: IOException) {
            // The device went away, there is nobody left to answer
        } catch (e: Exception) {
            e.printStackTrace()
            exchange.reply(500, ApiError.serializer(), ApiError("Internal server error"))
        } finally {
            exchange.close()
        }
    }

    private fun route(exchange: HttpExchange) {
        when (val route = "${exchange.requestMethod} ${exchange.requestURI.path}") {
            "GET /api/v1/status" -> exchange.reply(
                200,
                ServerStatus.serializer(),
                ServerStatus(registrationOpen = isRegistrationOpen())
            )

            "POST /api/v1/register" -> register(exchange)

            "POST /api/v1/login" -> login(exchange)

            "POST /api/v1/logout" -> {
                exchange.user()
                storage.deleteToken(exchange.token()!!)
                exchange.sendResponseHeaders(204, -1)
            }

            "GET /api/v1/profile" -> exchange.reply(
                200,
                ProfileSnapshot.serializer(),
                storage.profile(exchange.user())
            )

            "PUT /api/v1/profile" -> {
                val user = exchange.user()
                val upload = exchange.read(ProfileUpload.serializer())
                val device = upload.device.take(MAX_NAME)
                val saved = storage.save(user, upload.baseRevision, device, upload.profile)
                    ?: throw HttpError(409, "Another device has changed the profile")
                exchange.reply(200, RevisionInfo.serializer(), saved)
            }

            "GET /api/v1/history" -> exchange.reply(
                200,
                ListSerializer(RevisionInfo.serializer()),
                storage.history(exchange.user())
            )

            "POST /api/v1/restore" -> {
                val user = exchange.user()
                val request = exchange.read(RestoreRequest.serializer())
                val device = request.device.take(MAX_NAME)
                val restored = storage.restore(user, request.revision, device)
                    ?: throw HttpError(404, "There is no revision ${request.revision}")
                exchange.reply(200, RevisionInfo.serializer(), restored)
            }

            else -> throw HttpError(404, "Not found: $route")
        }
    }

    private fun isRegistrationOpen() = when (registration) {
        Registration.OPEN -> true
        Registration.CLOSED -> false
        Registration.FIRST -> !storage.hasUsers()
    }

    private fun register(exchange: HttpExchange) {
        if (!isRegistrationOpen()) {
            throw HttpError(403, "This server does not accept new accounts")
        }
        val credentials = exchange.read(Credentials.serializer())
        val name = credentials.username.trim()
        checkNewAccount(name, credentials.password)?.let { throw HttpError(400, it) }
        val onlyIfFirst = registration == Registration.FIRST
        val user = storage.createUser(name, credentials.password, onlyIfFirst)
            ?: throw HttpError(409, "This username is already taken")
        openSession(exchange, user, credentials.device)
    }

    private fun login(exchange: HttpExchange) {
        val credentials = exchange.read(Credentials.serializer())
        // Behind a proxy all requests come from one address, therefore the name is part of the key
        val source = "${exchange.remoteAddress.address.hostAddress} ${credentials.username.trim()}"
            .lowercase()
        val recent = failures[source]?.takeIf { now() - it.since < LOCK_MS }
        if (recent != null && recent.count >= MAX_FAILURES) {
            throw HttpError(429, "Too many failed attempts, please wait 15 minutes")
        }
        val found = storage.findUser(credentials.username.trim())
        if (!Passwords.verify(credentials.password, found?.second)) {
            failures.values.removeIf { now() - it.since >= LOCK_MS }
            failures.merge(source, Failures(now(), 1)) { old, _ -> Failures(old.since, old.count + 1) }
            throw HttpError(401, "Wrong username or password")
        }
        failures.remove(source)
        openSession(exchange, found!!.first, credentials.device)
    }

    private fun openSession(exchange: HttpExchange, user: Storage.User, device: String) {
        val token = storage.createToken(user, device.take(MAX_NAME))
        exchange.reply(200, Session.serializer(), Session(user.name, token))
    }

    private fun HttpExchange.token(): String? = requestHeaders.getFirst("Authorization")
        ?.takeIf { it.startsWith("Bearer ") }
        ?.removePrefix("Bearer ")

    private fun HttpExchange.user(): Storage.User = token()?.let(storage::userOfToken)
        ?: throw HttpError(401, "Please sign in again")

    private fun <T> HttpExchange.read(serializer: KSerializer<T>): T {
        val bytes = requestBody.readNBytes(MAX_BODY + 1)
        if (bytes.size > MAX_BODY) throw HttpError(413, "The profile is too large")
        return SyncJson.decodeFromString(serializer, bytes.decodeToString())
    }

    private fun <T> HttpExchange.reply(code: Int, serializer: KSerializer<T>, value: T) {
        val bytes = SyncJson.encodeToString(serializer, value).toByteArray()
        responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        responseHeaders.set("Cache-Control", "no-store")
        responseHeaders.set("X-Content-Type-Options", "nosniff")
        sendResponseHeaders(code, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    companion object {
        private const val MAX_BODY = 32 * 1024 * 1024
        private const val MAX_NAME = 64
        private const val MAX_FAILURES = 10
        private const val LOCK_MS = 15 * 60 * 1000L
        private const val MIN_PASSWORD = 8

        /** @return what is wrong, or null */
        fun checkNewAccount(name: String, password: String): String? = when {
            name.isEmpty() || name.length > MAX_NAME -> "Please choose a username"
            password.length < MIN_PASSWORD -> "The password needs at least $MIN_PASSWORD characters"
            password.length > 1024 -> "The password is too long"
            else -> null
        }
    }
}
