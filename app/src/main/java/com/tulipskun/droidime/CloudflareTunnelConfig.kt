package com.tulipskun.droidime

import android.content.Context

object CloudflareTunnelConfig {
    const val LOCAL_PORT = 47837
    const val PORT_PREFS = "droid_mcp"
    const val PORT_KEY = "mcp_port"
    const val PUBLIC_HOST = "mcp.aixodia.dpdns.org"
    const val METRICS_PORT = 20241

    fun localPort(context: Context): Int =
        context.getSharedPreferences(PORT_PREFS, Context.MODE_PRIVATE)
            .getInt(PORT_KEY, LOCAL_PORT)
            .coerceIn(1024, 65535)

    fun localOrigin(port: Int): String = "http://127.0.0.1:$port"
}
