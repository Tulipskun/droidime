package com.tulipskun.droidime

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class McpServerEndpointsTest {
    private class FakeSocket(rawRequest: String) : Socket() {
        private val input = ByteArrayInputStream(rawRequest.toByteArray(StandardCharsets.UTF_8))
        val output = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = input
        override fun getOutputStream(): OutputStream = output
        override fun close() {}
    }

    private data class HttpResponse(val status: Int, val headers: Map<String, String>, val body: String)

    private fun newServer(endpointPath: String = "/pixel"): McpServer {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("mcp_endpoints_test", Context.MODE_PRIVATE)
        return McpServer(
            port = CloudflareTunnelConfig.LOCAL_PORT,
            executor = ShizukuBridge(context, prefs),
            endpointPath = endpointPath,
            authToken = TEST_TOKEN
        )
    }

    private fun send(server: McpServer, rawRequest: String): HttpResponse {
        val socket = FakeSocket(rawRequest)
        server.handle(socket)
        val raw = socket.output.toString(StandardCharsets.UTF_8.name())
        val split = raw.indexOf("\r\n\r\n")
        val head = if (split >= 0) raw.substring(0, split) else raw
        val body = if (split >= 0) raw.substring(split + 4) else ""
        val headLines = head.split("\r\n")
        val status = headLines.first().split(" ")[1].toInt()
        val headers = headLines.drop(1).associate {
            val idx = it.indexOf(":")
            it.substring(0, idx).trim().lowercase() to it.substring(idx + 1).trim()
        }
        return HttpResponse(status, headers, body)
    }

    @Test
    fun healthzReturnsOkAndEscapesDeviceName() {
        val server = newServer("/dev\"1\\a")
        val res = send(server, "GET /dev\"1\\a/healthz HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $TEST_TOKEN\r\nConnection: close\r\n\r\n")
        assertEquals(200, res.status)
        assertEquals("application/json; charset=utf-8", res.headers["content-type"])
        val json = JSONObject(res.body)
        assertTrue(json.getBoolean("ok"))
        assertEquals("dev\"1\\a", json.getString("device"))
    }

    @Test
    fun healthzRejectsPostWith405() {
        val res = send(newServer(), "POST /pixel/healthz HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $TEST_TOKEN\r\nConnection: close\r\n\r\n")
        assertEquals(405, res.status)
    }

    @Test
    fun screenRejectsPostWith405() {
        val res = send(newServer(), "POST /pixel/screen HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $TEST_TOKEN\r\nConnection: close\r\n\r\n")
        assertEquals(405, res.status)
    }

    @Test
    fun screenReturns500JsonWhenShizukuUnavailable() {
        val res = send(newServer(), "GET /pixel/screen HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $TEST_TOKEN\r\nConnection: close\r\n\r\n")
        assertEquals(500, res.status)
        assertEquals(-32603, JSONObject(res.body).getJSONObject("error").getInt("code"))
    }

    @Test
    fun toolRejectsInvalidJsonWith400() {
        val body = "{bad"
        val res = send(newServer(), "POST /pixel/tool HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $TEST_TOKEN\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")
        assertEquals(400, res.status)
        assertEquals(-32700, JSONObject(res.body).getJSONObject("error").getInt("code"))
    }

    @Test
    fun toolRejectsMissingNameWith400() {
        val body = "{\"arguments\":{}}"
        val res = send(newServer(), "POST /pixel/tool HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $TEST_TOKEN\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")
        assertEquals(400, res.status)
        assertEquals(-32602, JSONObject(res.body).getJSONObject("error").getInt("code"))
    }

    @Test
    fun toolRejectsUnknownToolWith400() {
        val body = "{\"name\":\"no_such_tool\",\"arguments\":{}}"
        val res = send(newServer(), "POST /pixel/tool HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $TEST_TOKEN\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")
        assertEquals(400, res.status)
        assertEquals(-32601, JSONObject(res.body).getJSONObject("error").getInt("code"))
    }

    @Test
    fun toolRejectsOversizedBodyWith400() {
        val res = send(newServer(), "POST /pixel/tool HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $TEST_TOKEN\r\nContent-Length: 2097152\r\nConnection: close\r\n\r\n")
        assertEquals(400, res.status)
        assertEquals(-32600, JSONObject(res.body).getJSONObject("error").getInt("code"))
    }

    @Test
    fun toolRejectsGetWith405() {
        val res = send(newServer(), "GET /pixel/tool HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $TEST_TOKEN\r\nConnection: close\r\n\r\n")
        assertEquals(405, res.status)
    }

    @Test
    fun requestsWithoutTokenAreRejected() {
        for (request in listOf(
            "GET /pixel/healthz HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
            "GET /pixel/screen HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
            "POST /pixel/tool HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        )) {
            val res = send(newServer(), request)
            assertEquals(401, res.status)
            assertEquals(-32001, JSONObject(res.body).getJSONObject("error").getInt("code"))
        }
    }

    @Test
    fun wrongTokenIsRejected() {
        val res = send(newServer(), "GET /pixel/healthz HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer wrong-token\r\nConnection: close\r\n\r\n")
        assertEquals(401, res.status)
    }

    @Test
    fun nonBearerAuthorizationIsRejected() {
        val res = send(newServer(), "GET /pixel/healthz HTTP/1.1\r\nHost: localhost\r\nAuthorization: Basic $TEST_TOKEN\r\nConnection: close\r\n\r\n")
        assertEquals(401, res.status)
    }

    @Test
    fun corsPreflightNeedsNoToken() {
        val res = send(newServer(), "OPTIONS /pixel HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
        assertEquals(204, res.status)
    }

    private companion object {
        const val TEST_TOKEN = "test-token"
    }
}
