package com.tulipskun.droidime

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * The screen as a running picture, for a viewer that wants to watch it.
 *
 * `screencap` costs about three quarters of a second per frame through Shizuku —
 * a process, a PNG, a decode — which is why a stream built out of it moves at
 * just over one frame a second and does not read as watching. A projection is
 * the display's own output: the frames arrive at the display's rate, and turning
 * one into a JPEG here costs tens of milliseconds instead of hundreds.
 *
 * The catch is consent. Android asks the person once per session, so this runs
 * alongside the capture loop rather than replacing it: a phone that was never
 * asked, or that rebooted, still has a slow-but-working picture, and a phone
 * whose owner pressed "Share screen" has a live one.
 */
object ScreenStreamer {
    private const val TAG = "DroidIME-Screen"

    /** Width of a frame; the phone's own width when it is narrower than this. */
    const val FRAME_WIDTH = 432

    /** JPEG quality: a UI reads perfectly well at this, and every byte is sent. */
    private const val FRAME_QUALITY = 55

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var consumer: HandlerThread? = null
    private var frameWidth = FRAME_WIDTH
    private var frameHeight = 0

    /** The newest frame, and how many have been taken, so a reader knows what is new. */
    @Volatile private var latest: ByteArray? = null
    val count = AtomicLong(0)
    @Volatile private var running = false

    fun isRunning(): Boolean = running

    /** The newest frame, or null when nothing has been taken yet. */
    fun latestJpeg(): ByteArray? = latest

    /**
     * Starts mirroring the display into [reader]. [resultCode] and [data] are the
     * consent this Activity just asked for; without them there is nothing to
     * start, and the caller is told so rather than left with a dead switch.
     */
    fun start(context: Context, resultCode: Int, data: Intent, maxWidth: Int = FRAME_WIDTH): Boolean {
        stop()
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            ?: return false
        val metrics = context.resources.displayMetrics
        frameWidth = minOf(maxWidth, metrics.widthPixels).coerceAtLeast(1)
        frameHeight = (metrics.heightPixels.toLong() * frameWidth / metrics.widthPixels.toInt()).toInt()
            .coerceAtLeast(1)
        val media = try {
            manager.getMediaProjection(resultCode, data)
        } catch (error: Throwable) {
            Log.e(TAG, "no projection", error)
            return false
        } ?: return false

        val worker = HandlerThread("droidime-screen").also { it.start() }
        val handler = Handler(worker.looper)
        // The reader listens on its own thread: the display's callbacks and the
        // copy of a frame would otherwise take turns, and the display produces
        // frames far faster than one copy every third of a second.
        val consumer = HandlerThread("droidime-screen-frames").also { it.start() }
        val frames = Handler(consumer.looper)
        val images = ImageReader.newInstance(frameWidth, frameHeight, PixelFormat.RGBA_8888, 4)
        images.setOnImageAvailableListener({ source ->
            val image = try {
                source.acquireLatestImage()
            } catch (_: Throwable) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                val started = System.nanoTime()
                latest = encode(image)
                val took = (System.nanoTime() - started) / 1_000_000
                val taken = count.incrementAndGet()
                if (taken % 30L == 0L) Log.i(TAG, "frame " + taken + ": encode " + took + " ms")
            } catch (error: Throwable) {
                Log.w(TAG, "frame dropped: " + (error.message ?: "no reason"))
            } finally {
                image.close()
            }
        }, frames)

        // Android refuses to create a virtual display for a projection without a
        // registered callback — the callback is how a revoked projection is noticed
        // — so it is registered before the display exists, not after it.
        media.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "projection stopped by the system or the owner")
                stop()
            }
        }, handler)

        val created = try {
            media.createVirtualDisplay(
                "droidime-screen",
                frameWidth,
                frameHeight,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                images.surface,
                null,
                handler
            )
        } catch (error: Throwable) {
            Log.e(TAG, "no virtual display", error)
            images.close()
            worker.quitSafely()
            return false
        }

        projection = media
        display = created
        reader = images
        thread = worker
        this.consumer = consumer
        running = true
        return true
    }

    fun stop() {
        running = false
        latest = null
        try { display?.release() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        try { thread?.quitSafely() } catch (_: Throwable) {}
        try { consumer?.quitSafely() } catch (_: Throwable) {}
        display = null
        reader = null
        projection = null
        thread = null
        consumer = null
    }

    /**
     * One captured frame as JPEG.
     *
     * Three things are reused rather than remade for every frame, because at a
     * few frames a second none of them is free: the byte array the pixels are
     * copied into, the bitmap those pixels are drawn on, and the buffer the JPEG
     * is written to. A plane whose stride already matches the width is taken in
     * one read instead of a row at a time.
     */
    private var pixels = ByteArray(0)
    private var canvas: Bitmap? = null
    private var jpeg = ByteArrayOutputStream(96 * 1024)

    private fun encode(image: Image): ByteArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val width = image.width
        val height = image.height
        val needed = width * height * 4
        if (pixels.size != needed) pixels = ByteArray(needed)

        if (pixelStride == 4 && rowStride == width * 4) {
            buffer.position(0)
            buffer.get(pixels, 0, minOf(needed, buffer.remaining()))
        } else {
            val row = ByteArray(width * pixelStride)
            for (y in 0 until height) {
                buffer.position(y * rowStride)
                buffer.get(row, 0, minOf(row.size, buffer.remaining()))
                if (pixelStride == 4) {
                    System.arraycopy(row, 0, pixels, y * width * 4, width * 4)
                } else {
                    for (x in 0 until width) {
                        val from = x * pixelStride
                        val to = (y * width + x) * 4
                        pixels[to] = row[from]
                        pixels[to + 1] = row[from + 1]
                        pixels[to + 2] = row[from + 2]
                        pixels[to + 3] = row[from + 3]
                    }
                }
            }
        }

        val bitmap = canvas?.takeIf { it.width == width && it.height == height && !it.isRecycled }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { canvas = it }
        bitmap.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(pixels))
        jpeg.reset()
        bitmap.compress(Bitmap.CompressFormat.JPEG, FRAME_QUALITY, jpeg)
        return jpeg.toByteArray()
    }

    /** The intent an Activity asks consent with. */
    fun consentIntent(context: Context): Intent? =
        (context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager)
            ?.createScreenCaptureIntent()

    /** Result codes travel as plain ints; this keeps the Activity's reading honest. */
    fun accepted(resultCode: Int): Boolean = resultCode == Activity.RESULT_OK
}
