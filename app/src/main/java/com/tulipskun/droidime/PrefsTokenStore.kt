package com.tulipskun.droidime

import android.content.Context

/** Where the MCP token lives on this install. */
class PrefsTokenStore(context: Context) : AuthToken.TokenStore {
    private val prefs =
        context.getSharedPreferences(AuthToken.PREFS, Context.MODE_PRIVATE)

    override fun get(): String? = prefs.getString(AuthToken.KEY, null)

    override fun put(token: String) {
        prefs.edit().putString(AuthToken.KEY, token).apply()
    }
}
