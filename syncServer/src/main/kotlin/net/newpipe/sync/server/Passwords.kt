/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.sync.server

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal object Passwords {
    private const val ITERATIONS = 600_000
    private const val KEY_BITS = 256
    private val random = SecureRandom()
    private val base64 = Base64.getUrlEncoder().withoutPadding()

    /** Compared against when a user does not exist, so that this takes just as long. */
    private val dummy = hash("dummy")

    fun hash(password: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        return listOf(
            ITERATIONS.toString(),
            base64.encodeToString(salt),
            base64.encodeToString(derive(password, salt, ITERATIONS))
        ).joinToString("$")
    }

    fun verify(password: String, stored: String?): Boolean {
        val (iterations, salt, key) = (stored ?: dummy).split('$')
        val decoder = Base64.getUrlDecoder()
        val actual = derive(password, decoder.decode(salt), iterations.toInt())
        return MessageDigest.isEqual(actual, decoder.decode(key)) && stored != null
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun newToken(): String = base64.encodeToString(ByteArray(32).also(random::nextBytes))

    /** Tokens are random enough for a plain hash. Only the hash is stored. */
    fun hashToken(token: String): String =
        base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(token.toByteArray()))
}
