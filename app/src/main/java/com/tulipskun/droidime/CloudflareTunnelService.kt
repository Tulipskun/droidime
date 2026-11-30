package com.tulipskun.droidime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executors

class CloudflareTunnelService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var process: Process? = null
    @Volatile private var stopping = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, notification("Starting Named Tunnel"))
        // A start clears the last failure: a reader looking at the page must see
        // the attempt in front of them, not the reason an earlier one ended.
        getSharedPreferences("droid_mcp", MODE_PRIVATE).edit()
            .remove("tunnel_error")
            .putString("tunnel_status", "Starting Named Tunnel…")
            .apply()
        executor.execute {
            try {
                ensureMcpServer()
                val deviceName = DeviceEndpoint.getOrCreateName(this)
                require(DeviceEndpoint.isValid(deviceName)) { "Enter a valid device name" }
                val prefs = getSharedPreferences("droid_mcp", MODE_PRIVATE)
                // The tunnel token is the credential that *runs* the tunnel. When
                // this device already holds one for its own name, that is the whole
                // job: provisioning again would make every start depend on a
                // Cloudflare API token — a credential the phone does not need once
                // the tunnel, its DNS record and its ingress exist.
                val savedToken = TunnelTokenStore.read(this)
                    ?.takeIf { it.isNotBlank() && prefs.getString("tunnel_token_device_name", null) == deviceName }
                val token = savedToken ?: provision(deviceName, prefs)
                superviseTunnel(token, deviceName)
            } catch (error: Throwable) {
                val message = error.message ?: "Cloudflare Named Tunnel failed"
                Log.e(LOG_TAG, "Tunnel startup failed: " + redact(message), error)
                if (!stopping) setState(false, null, message)
                stopSelf()
            }
        }
    }

    private fun provision(deviceName: String, prefs: android.content.SharedPreferences): String {
        val apiToken = CloudflareApiTokenStore.read(this)
            ?: throw IllegalStateException("Save CF_TOKEN to provision the Named Tunnel")
        require(apiToken.isNotBlank()) { "Save CF_TOKEN to provision the Named Tunnel" }
        val result = CloudflareProvisioner.provision(this, apiToken, deviceName)
        TunnelTokenStore.save(this, result.tunnelToken)
        prefs.edit()
            .putString("tunnel_token_device_name", deviceName)
            .putString("tunnel_status", "Cloudflare resources configured")
            .remove("tunnel_error")
            .apply()
        return result.tunnelToken
    }

    private fun ensureMcpServer() {
        if (McpService.isRunning) return
        val intent = Intent(this, McpService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        repeat(50) {
            if (McpService.isRunning) return
            Thread.sleep(100)
        }
        if (!McpService.isRunning) throw IllegalStateException("MCP server could not be started")
    }

    /**
     * Keeps the tunnel up for as long as the service is meant to be running.
     *
     * A tunnel that ends is started again, because the reasons it ends are the
     * ones a phone meets every day — a network that changed under it, an edge
     * connection that dropped — and coming back up on its own is the whole point
     * of running this as a foreground service. Only a run of failures is reported
     * and stops the service, so one bad minute is not a dead device.
     */
    private fun superviseTunnel(token: String, deviceName: String) {
        var attempt = 0
        while (!stopping) {
            attempt += 1
            val ended = try {
                runTunnel(token, deviceName)
            } catch (error: Throwable) {
                if (stopping) return
                val message = error.message ?: "Cloudflare Named Tunnel failed"
                Log.e(LOG_TAG, "tunnel start failed: " + redact(message), error)
                message
            }
            if (stopping) return
            if (attempt >= MAX_STARTS) {
                setState(false, null, ended)
                stopSelf()
                return
            }
            Log.w(LOG_TAG, redact("tunnel ended ($ended); starting it again (attempt " + (attempt + 1) + ")"))
            setState(false, DeviceEndpoint.endpoint(deviceName), null)
            try {
                Thread.sleep(START_BACKOFF_MS * attempt)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    /**
     * One run of cloudflared, until it ends. The return value says why it ended,
     * in words a reader can act on — never a number from a process wrapper.
     */
    private fun runTunnel(token: String, deviceName: String): String {
        val binary = TermuxCloudflaredInstaller.ensureInstalled(this)
        val shellHome = "/data/local/tmp/droidime-cloudflared/home"
        val shellTmp = "/data/local/tmp/droidime-cloudflared/tmp"
        val edgeAddresses = resolveEdgeAddresses()
        Log.i(LOG_TAG, "Android DNS resolved Cloudflare edge addresses: ${edgeAddresses.joinToString()}")
        val command = mutableListOf(
            binary.absolutePath,
            "tunnel",
            "--no-autoupdate",
            "--protocol", "http2",
            "--edge-ip-version", "4",
            "--metrics", "127.0.0.1:${CloudflareTunnelConfig.METRICS_PORT}"
        )
        edgeAddresses.forEach { address ->
            command.add("--edge")
            command.add(address)
        }
        command.addAll(listOf("run", "--token", token))
        // Launch through Shizuku's shell: the app cannot exec files in its own data directory.
        val setup = "mkdir -p ${ShizukuShell.quote(shellHome)} ${ShizukuShell.quote(shellTmp)}"
        val environment = "HOME=${ShizukuShell.quote(shellHome)} " +
            "TMPDIR=${ShizukuShell.quote(shellTmp)} GODEBUG=netdns=cgo"
        val shellCommand = "$setup; $environment " +
            command.joinToString(" ") { ShizukuShell.quote(it) } + " 2>&1"
        val started = ShizukuShell.newProcess(shellCommand)
        process = started
        val endpoint = DeviceEndpoint.endpoint(deviceName)
        setState(false, endpoint, null)
        val recent = ArrayDeque<String>()
        BufferedReader(InputStreamReader(started.inputStream)).use { reader ->
            while (!stopping) {
                val line = reader.readLine() ?: break
                if (line.isNotBlank()) {
                    val safeLine = redact(line).take(500)
                    recent.addLast(safeLine)
                    while (recent.size > MAX_OUTPUT_LINES) recent.removeFirst()
                    Log.i(LOG_TAG, safeLine)
                    val normalized = line.lowercase()
                    if (normalized.contains("registered tunnel connection") ||
                        normalized.contains("connection registered")) {
                        setState(true, endpoint, null)
                    } else if (normalized.contains("unable to establish") ||
                        normalized.contains("failed to connect") ||
                        normalized.contains("invalid tunnel")) {
                        setState(false, null, line.take(MAX_ERROR_CHARS))
                    }
                }
            }
        }
        val exitCode = try {
            started.waitFor()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (error: Throwable) {
            // Shizuku's process wrapper can throw "process hasn't exited" when it
            // is asked for a code, and this used to be reported as the tunnel's
            // own failure — the phone showed "Named Tunnel: process hasn't
            // exited" and stayed offline however healthy the tunnel had been. The
            // end of the stream is the fact; the code is only a detail.
            Log.w(LOG_TAG, "tunnel exit code unavailable: " + (error.message ?: "no reason"))
            null
        }
        process = null
        if (stopping) return "stopped"
        val detail = recent.joinToString(" | ").takeLast(MAX_ERROR_CHARS)
        val message = tunnelEndedMessage(exitCode, detail)
        Log.e(LOG_TAG, redact(message))
        return message
    }

    private fun resolveEdgeAddresses(): List<String> {
        val hosts = listOf(
            "region1.v2.argotunnel.com",
            "fed-region2.v2.argotunnel.com"
        )
        val addresses = linkedSetOf<String>()
        hosts.forEach { host ->
            try {
                InetAddress.getAllByName(host)
                    .filterIsInstance<Inet4Address>()
                    .forEach { addresses.add("${it.hostAddress}:7844") }
            } catch (error: Throwable) {
                Log.w(LOG_TAG, "Android DNS could not resolve $host: ${error.message}")
            }
        }
        check(addresses.isNotEmpty()) {
            "Android DNS could not resolve Cloudflare Tunnel edge addresses"
        }
        return addresses.take(8)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "DroidIME Named Tunnel", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun notification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
            else Notification.Builder(this)
        return builder.setContentTitle("DroidIME")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .build()
    }

    private fun setState(running: Boolean, url: String?, error: String?) {
        isRunning = running
        isStarting = !running && url != null && error == null
        tunnelUrl = url
        lastError = error
        status = error ?: if (running) "Named Tunnel connected" else if (url != null) "Connecting to Named Tunnel…" else "Stopped"
        getSharedPreferences("droid_mcp", MODE_PRIVATE).edit()
            .putBoolean("tunnel_running", running)
            .putString("tunnel_url", url)
            .putString("tunnel_error", error)
            .putString("tunnel_status", status)
            .apply()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(status))
    }

    override fun onDestroy() {
        stopping = true
        try { process?.destroy() } catch (_: Throwable) {}
        try { if (process?.isAlive == true) process?.destroyForcibly() } catch (_: Throwable) {}
        process = null
        isRunning = false
        isStarting = false
        tunnelUrl = null
        val savedError = lastError
        status = savedError ?: "Stopped"
        getSharedPreferences("droid_mcp", MODE_PRIVATE).edit()
            .putBoolean("tunnel_running", false)
            .putString("tunnel_url", null)
            .putString("tunnel_error", savedError)
            .putString("tunnel_status", status)
            .apply()
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "droidime_cloudflare"
        private const val LOG_TAG = "DroidIMECloudflared"

        private fun redact(value: String): String =
            value.replace(Regex("(?i)(--token\\s+|token[=: ]+)\\S+")) { it.groupValues[1] + "<REDACTED>" }
                .replace(Regex("eyJ[A-Za-z0-9+/=_-]{24,}"), "<REDACTED_TOKEN>")
        private const val NOTIFICATION_ID = 8788

        /** How many times one service start puts the tunnel back up before giving up. */
        private const val MAX_STARTS = 3

        /** How long the first restart waits; each later one waits this much longer. */
        private const val START_BACKOFF_MS = 3_000L

        /**
         * What to say when a tunnel ended. An unknown exit code is not a failure:
         * a wrapper that cannot answer for a process says nothing about whether
         * the tunnel was up, and this message outlives the moment it was written.
         */
        internal fun tunnelEndedMessage(exitCode: Int?, detail: String): String {
            val head = if (exitCode == null) "cloudflared ended" else "cloudflared exited with code $exitCode"
            return if (detail.isBlank()) head else "$head: $detail"
        }
        private const val MAX_OUTPUT_LINES = 12
        private const val MAX_ERROR_CHARS = 700

        @Volatile var isRunning = false
        @Volatile var isStarting = false
        @Volatile var tunnelUrl: String? = null
        @Volatile var lastError: String? = null
        @Volatile var status: String = "Stopped"
    }
}
