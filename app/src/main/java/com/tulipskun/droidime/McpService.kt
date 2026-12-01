package com.tulipskun.droidime

import android.app.Notification
import android.app.NotificationChannel
import android.os.Build
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log

class McpService : Service() {
    private var server: McpServer? = null
    private var overlay: PointerOverlay? = null

    override fun onCreate() {
        super.onCreate()

        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "DroidIME MCP", NotificationManager.IMPORTANCE_LOW)
        )

        startForeground(NOTIFICATION_ID, notification())

        val preferences = getSharedPreferences("droid_mcp", MODE_PRIVATE)
        // The switch in MainActivity writes to keyboard_settings, not droid_mcp.
        val uiPreferences = getSharedPreferences("keyboard_settings", MODE_PRIVATE)
        try {
            val deviceName = DeviceEndpoint.getOrCreateName(this)

            // The overlay is best-effort: without the draw-over-apps permission the
            // pointer is simply invisible and every tool still works.
            val pointerOverlay = PointerOverlay(this).also {
                it.setEnabled(uiPreferences.getBoolean("pointer_overlay", true))
                overlay = it
            }
            // Create the overlay window now, not lazily on the first action.
            pointerOverlay.attach()

            server = McpServer(
                CloudflareTunnelConfig.LOCAL_PORT,
                ShizukuBridge(this, preferences, pointerOverlay),
                DeviceEndpoint.path(deviceName)
            )
            server!!.start()
            isRunning = true
        } catch (_: Throwable) {
            isRunning = false
            server = null
            stopSelf()
        }
    }

    override fun onDestroy() {
        isRunning = false
        server?.stop()
        server = null
        overlay?.setEnabled(false)
        overlay = null
        super.onDestroy()
    }

    /**
     * Starts the live picture stream, after the person has agreed to it.
     *
     * The order matters: Android 14 refuses a projection whose holder is a
     * foreground service that does not declare the `mediaProjection` type, so the
     * service re-declares itself with that type first and only then asks for the
     * display. Doing it the other way is a SecurityException and no picture.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START_PROJECTION) {
            val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
            if (data == null) return START_STICKY
            try {
                val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIFICATION_ID, notification(), types)
                } else {
                    startForeground(NOTIFICATION_ID, notification())
                }
            } catch (error: Throwable) {
                Log.w(TAG, "could not declare the projection type: " + (error.message ?: "no reason"))
            }
            val started = ScreenStreamer.start(this, code, data)
            Log.i(TAG, if (started) "screen stream started" else "screen stream refused")
        }
        return START_STICKY
    }

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
            else Notification.Builder(this)
        return builder
            .setContentTitle("DroidIME")
            .setContentText("MCP endpoint /" + DeviceEndpoint.getOrCreateName(this))
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "droid_mcp"
        private const val NOTIFICATION_ID = 8787
        private const val TAG = "DroidIME-MCP"

        /** Ask the service to hold a projection: the consent it needs travels with it. */
        const val ACTION_START_PROJECTION = "com.tulipskun.droidime.START_PROJECTION"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"

        /** Opens the live picture stream on a service that is already running. */
        fun startProjection(context: android.content.Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, McpService::class.java)
                .setAction(ACTION_START_PROJECTION)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        @Volatile
        var isRunning: Boolean = false
    }
}
