package com.tulipskun.droidime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plain JVM tests: no Robolectric, no native libraries. */
class AuthTokenTest {
    private class FakeStore(private var value: String? = null) : AuthToken.TokenStore {
        var writes = 0
        override fun get(): String? = value
        override fun put(token: String) {
            value = token
            writes++
        }
    }

    @Test
    fun tokenIsCreatedOnceAndReused() {
        val store = FakeStore()
        val first = AuthToken.getOrCreate(store)
        val second = AuthToken.getOrCreate(store)
        assertEquals(first, second)
        assertEquals(1, store.writes)
    }

    @Test
    fun tokenIsLongAndUrlSafe() {
        val token = AuthToken.newToken()
        assertTrue("token should be at least 32 chars, was ${token.length}", token.length >= 32)
        assertTrue(token.matches(Regex("^[A-Za-z0-9_-]+$")))
    }

    @Test
    fun tokensDifferPerCall() {
        assertNotEquals(AuthToken.newToken(), AuthToken.newToken())
    }

    @Test
    fun blankStoredTokenIsReplaced() {
        val store = FakeStore("  ")
        val token = AuthToken.getOrCreate(store)
        assertTrue(token.isNotBlank())
        assertEquals(token, store.get())
    }

    @Test
    fun rotateReplacesTheStoredToken() {
        val store = FakeStore()
        val first = AuthToken.getOrCreate(store)
        val rotated = AuthToken.rotate(store)
        assertNotEquals(first, rotated)
        assertEquals(rotated, store.get())
    }

    @Test
    fun readNeverCreatesAToken() {
        val store = FakeStore()
        assertNull(AuthToken.read(store))
        assertEquals(0, store.writes)
    }

    @Test
    fun bearerHeaderWithTheRightTokenIsAccepted() {
        val token = AuthToken.newToken()
        assertTrue(BearerAuth.authorized("Bearer $token", token))
        assertTrue(BearerAuth.authorized("bearer $token", token))
        assertTrue(BearerAuth.authorized("Bearer  $token  ", token))
    }

    @Test
    fun missingOrWrongAuthIsRejected() {
        val token = AuthToken.newToken()
        assertFalse(BearerAuth.authorized(null, token))
        assertFalse(BearerAuth.authorized("", token))
        assertFalse(BearerAuth.authorized("Bearer", token))
        assertFalse(BearerAuth.authorized("Bearer wrong", token))
        assertFalse(BearerAuth.authorized("Bearer ${token}x", token))
        assertFalse(BearerAuth.authorized("Basic $token", token))
        assertFalse(BearerAuth.authorized(token, token))
    }

    @Test
    fun emptyExpectedTokenNeverAuthorizes() {
        assertFalse(BearerAuth.authorized("Bearer anything", ""))
        assertFalse(BearerAuth.authorized("Bearer ", ""))
    }
}
