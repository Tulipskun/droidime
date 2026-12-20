package com.tulipskun.droidime

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * The MCP endpoint's shared secret.
 *
 * The endpoint listens on every interface and has no other client check, so a
 * request without this token is refused. The token is random per install and
 * kept in the app's own preferences: it is never in the APK and never leaves the
 * phone except in the header the caller sends.
 *
 * Deliberately Android-free so it can be exercised by a plain JVM test.
 */
object AuthToken {
    const val PREFS = "droid_mcp"
    const val KEY = "auth_token"
    private const val BYTES = 32

    /** Reads the token without ever creating one, so callers can stay read-only. */
    fun read(store: TokenStore): String? = store.get()

    fun getOrCreate(store: TokenStore): String =
        store.get()?.takeIf { it.isNotBlank() } ?: rotate(store)

    fun rotate(store: TokenStore): String {
        val token = newToken()
        store.put(token)
        return token
    }

    fun newToken(): String {
        val bytes = ByteArray(BYTES)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Compares in constant time so a wrong guess cannot be narrowed down by timing. */
    fun matches(expected: String, provided: String?): Boolean {
        if (provided == null) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            provided.toByteArray(Charsets.UTF_8)
        )
    }

    /** The two calls the token needs, so the secret stays out of this file. */
    interface TokenStore {
        fun get(): String?
        fun put(token: String)
    }
}
