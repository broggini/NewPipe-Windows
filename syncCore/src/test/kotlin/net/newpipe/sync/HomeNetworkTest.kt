/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.sync

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Servers in the home network have a certificate of their own, which the user confirms once. */
class HomeNetworkTest {
    private val folder = Files.createTempDirectory("newpipe-sync-test")
    private val servers = mutableListOf<HttpsServer>()
    private val requests = AtomicInteger()

    @AfterTest
    fun stop() {
        servers.forEach { it.stop(0) }
        folder.toFile().deleteRecursively()
    }

    @Test
    fun aNewServerHasToBeConfirmed() {
        val url = startServer("first")
        val question = assertFailsWith<UnknownCertificateException> { SyncClient(url).status() }
        assertEquals(0, requests.get(), "Something was sent before the user agreed")
        assertTrue(Regex("([0-9A-F]{4}-){3}[0-9A-F]{4}").matches(question.checkCode))
        assertEquals(url, SyncClient.displayUrl(question.pinnedUrl))

        assertEquals(ServerStatus.SERVER_NAME, SyncClient(question.pinnedUrl).status().name)
        assertEquals(1, requests.get())
    }

    @Test
    fun anotherServerAtTheSameAddressGetsNothing() {
        val confirmed = assertFailsWith<UnknownCertificateException> {
            SyncClient(startServer("first")).status()
        }
        val fingerprint = confirmed.pinnedUrl.substringAfter('#')
        val other = SyncClient("${startServer("second")}#$fingerprint", "secret")
        assertFailsWith<SyncException> { other.fetch() }
        assertTrue(assertFailsWith<SyncException> { other.status() } !is UnknownCertificateException)
        assertFailsWith<SyncException> { SyncClient("http://127.0.0.1:1#$fingerprint", "secret").fetch() }
        assertEquals(0, requests.get())
    }

    private fun startServer(name: String): String {
        val store = KeyStore.getInstance("PKCS12")
        Files.newInputStream(createKey(name)).use { store.load(it, PASSWORD.toCharArray()) }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keys.init(store, PASSWORD.toCharArray())
        val context = SSLContext.getInstance("TLS")
        context.init(keys.keyManagers, null, null)

        val server = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.httpsConfigurator = HttpsConfigurator(context)
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            val answer = "{\"name\":\"${ServerStatus.SERVER_NAME}\"}".toByteArray()
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        server.start()
        servers += server
        return "https://127.0.0.1:${server.address.port}"
    }

    private fun createKey(name: String): Path {
        val file = folder.resolve("$name.p12")
        val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
        val process = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=$name", "-storetype", "PKCS12", "-storepass", PASSWORD, "-keystore", "$file"
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
        return file
    }

    private companion object {
        const val PASSWORD = "only for this test"
    }
}
