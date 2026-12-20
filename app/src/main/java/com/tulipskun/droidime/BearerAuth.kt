package com.tulipskun.droidime

/**
 * The endpoint's only client check: an `Authorization: Bearer <token>` header
 * whose token matches the one this install generated.
 *
 * Kept Android-free so the rule can be tested on a plain JVM.
 */
object BearerAuth {
    private const val SCHEME = "Bearer "

    fun authorized(header: String?, expected: String): Boolean {
        if (expected.isEmpty()) return false
        if (header == null) return false
        if (!header.regionMatches(0, SCHEME, 0, SCHEME.length, ignoreCase = true)) return false
        return AuthToken.matches(expected, header.substring(SCHEME.length).trim())
    }
}
