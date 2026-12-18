package com.tulipskun.droidime

import org.junit.Assert.assertEquals
import org.junit.Test

/** What the tunnel is told the phone's MCP server answers at. */
class TunnelOriginTest {

    /**
     * `localhost` does not resolve for cloudflared on Android — it answers
     * "lookup localhost: no such host" — so a tunnel provisioned with it comes up
     * healthy and returns 502 to every caller, which reads as a phone that is off.
     */
    @Test
    fun the_origin_is_an_address_and_not_a_name() {
        assertEquals(
            "http://127.0.0.1:47837",
            CloudflareTunnelConfig.localOrigin(CloudflareTunnelConfig.LOCAL_PORT)
        )
    }
}
