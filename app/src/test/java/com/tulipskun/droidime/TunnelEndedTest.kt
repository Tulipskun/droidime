package com.tulipskun.droidime

import org.junit.Assert.assertEquals
import org.junit.Test

/** What a tunnel's ending is called, in words a reader can act on. */
class TunnelEndedTest {

    /**
     * The bug this pins: Shizuku's process wrapper can answer "process hasn't
     * exited" when it is asked for an exit code, and that sentence was reported
     * as the tunnel's own failure. A reader then saw a phone that was offline for
     * a reason that says nothing about the tunnel — and the service stopped.
     */
    @Test
    fun an_unknown_exit_code_is_not_called_a_failure() {
        val message = CloudflareTunnelService.tunnelEndedMessage(null, "2026-11-28 INF Registered tunnel connection")
        assertEquals("cloudflared ended: 2026-11-28 INF Registered tunnel connection", message)
    }

    @Test
    fun a_known_exit_code_is_named_with_the_lines_that_explain_it() {
        assertEquals(
            "cloudflared exited with code 1: invalid tunnel",
            CloudflareTunnelService.tunnelEndedMessage(1, "invalid tunnel")
        )
    }

    /** A run that left no words still says what ended, rather than nothing. */
    @Test
    fun a_silent_run_still_says_what_ended() {
        assertEquals("cloudflared ended", CloudflareTunnelService.tunnelEndedMessage(null, ""))
        assertEquals("cloudflared exited with code 0", CloudflareTunnelService.tunnelEndedMessage(0, ""))
    }
}
