package com.tulipskun.droidime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Holds the live picture stream's projection.
 *
 * A projection has to be held by a foreground service that declares the
 * `mediaProjection` type, and declaring that type means Android checks the
 * screen-capture permission every time the service is started — including the
 * MCP service, whose whole job is to run from boot without anybody having agreed
 * to anything. So the projection lives in its own service, started only after the
 * person has pressed "Share this screen live", and the MCP service is left alone.
 */
class ScreenShareService : Service() {
    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "DroidIME screen", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = notification()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (error: Throwable) {
            Log.e(TAG, "cannot hold a projection", error)
            stopSelf()
            return START_NOT_STICKY
        }
        // Both paths are started from the one consent: the video for a viewer that
        // can decode it, the pictures for a viewer that cannot.
        val video = ScreenVideo.start(this, code, data)
        val pictures = video || ScreenStreamer.start(this, code, data)
        Log.i(TAG, "projection accepted: video=" + video + " pictures=" + pictures)
        if (!pictures) {
            Log.w(TAG, "the projection was not accepted")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ScreenVideo.stop()
        ScreenStreamer.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
            else Notification.Builder(this)
        return builder
            .setContentTitle("DroidIME")
            .setContentText("Sharing this screen with its MCP endpoint")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "droid_screen"
        private const val NOTIFICATION_ID = 8788
        private const val TAG = "DroidIME-Screen"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"

        /** Starts the projection with the consent an Activity just received. */
        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenShareService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
