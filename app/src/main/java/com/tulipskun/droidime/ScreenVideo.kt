package com.tulipskun.droidime

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The screen as video: the display's own frames, encoded by the hardware.
 *
 * A JPEG per frame cost tens of milliseconds to make and three hundred to deliver
 * through a mirrored display, which is why a picture stream moved at about three
 * frames a second. An H.264 encoder is fed by the display directly — no copy, no
 * bitmap, no JPEG — so what arrives is a packet every 33 ms and the phone's GPU
 * does the work.
 *
 * Packets are framed by [kind][length][payload]: SPS, PPS, a key frame or a delta.
 * A reader that joins mid-stream is given the parameter sets at once and starts
 * decoding at the next key frame, which is never more than a second away.
 */
object ScreenVideo {
    private const val TAG = "DroidIME-Video"
    const val KIND_SPS = 1
    const val KIND_PPS = 2
    const val KIND_KEY = 3
    const val KIND_DELTA = 4

    /** The encoded picture's size, as two big-endian ints, so a decoder can be built. */
    const val KIND_META = 5

    private const val MIME = "video/avc"
    private const val FRAME_RATE = 30
    private const val BITRATE = 2_000_000
    private const val KEY_INTERVAL_SECONDS = 1

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var thread: HandlerThread? = null

    @Volatile private var running = false
    @Volatile private var size: ByteArray? = null
    @Volatile private var sps: ByteArray? = null
    @Volatile private var pps: ByteArray? = null
    @Volatile private var lastKey: ByteArray? = null

    private val listeners = CopyOnWriteArrayList<(ByteArray) -> Unit>()

    fun isRunning(): Boolean = running

    /** Frames as framed packets, handed to every listener as they leave the encoder. */
    fun addListener(listener: (ByteArray) -> Unit) {
        listeners.add(listener)
        // A reader that arrives late needs the parameter sets and a key frame before
        // anything it is sent can be decoded.
        size?.let { listener(packet(KIND_META, it)) }
        sps?.let { listener(packet(KIND_SPS, it)) }
        pps?.let { listener(packet(KIND_PPS, it)) }
        lastKey?.let { listener(it) }
    }

    fun removeListener(listener: (ByteArray) -> Unit) {
        listeners.remove(listener)
    }

    fun start(context: Context, resultCode: Int, data: Intent, maxWidth: Int = 720): Boolean {
        stop()
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            ?: return false
        val metrics = context.resources.displayMetrics
        val width = even(minOf(maxWidth, metrics.widthPixels))
        val height = even((metrics.heightPixels.toLong() * width / metrics.widthPixels).toInt())
        val media = try {
            manager.getMediaProjection(resultCode, data)
        } catch (error: Throwable) {
            Log.e(TAG, "no projection", error)
            return false
        } ?: return false

        val worker = HandlerThread("droidime-video").also { it.start() }
        val handler = Handler(worker.looper)

        val codec = try {
            MediaCodec.createEncoderByType(MIME)
        } catch (error: Throwable) {
            Log.e(TAG, "no AVC encoder", error)
            worker.quitSafely()
            return false
        }
        val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_INTERVAL_SECONDS)
        }
        val surface = try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.createInputSurface()
        } catch (error: Throwable) {
            Log.e(TAG, "encoder would not take a surface", error)
            try { codec.release() } catch (_: Throwable) {}
            worker.quitSafely()
            return false
        }

        media.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "projection stopped")
                stop()
            }
        }, handler)

        val created = try {
            media.createVirtualDisplay(
                "droidime-video",
                width,
                height,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                handler
            )
        } catch (error: Throwable) {
            Log.e(TAG, "no virtual display", error)
            try { codec.release() } catch (_: Throwable) {}
            worker.quitSafely()
            return false
        }

        try {
            codec.start()
        } catch (error: Throwable) {
            Log.e(TAG, "encoder would not start", error)
            created.release()
            codec.release()
            worker.quitSafely()
            return false
        }

        size = ByteArray(8).also {
            putInt(it, 0, width)
            putInt(it, 4, height)
        }
        announce(packet(KIND_META, size!!))
        projection = media
        display = created
        encoder = codec
        thread = worker
        running = true
        Thread({ drain(codec) }, "droidime-video-drain").start()
        Log.i(TAG, "video started at " + width + "x" + height)
        return true
    }

    fun stop() {
        running = false
        try { display?.release() } catch (_: Throwable) {}
        try { encoder?.stop() } catch (_: Throwable) {}
        try { encoder?.release() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        try { thread?.quitSafely() } catch (_: Throwable) {}
        display = null
        encoder = null
        projection = null
        thread = null
        sps = null
        pps = null
        lastKey = null
        size = null
    }

    /** Takes packets out of the encoder for as long as it runs. */
    private fun drain(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var seen = 0L
        var lastPts = 0L
        var windowStart = System.currentTimeMillis()
        while (running) {
            val index = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (error: Throwable) {
                Log.e(TAG, "encoder stopped answering", error)
                return
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val changed = codec.outputFormat
                sps = changed.getByteBuffer("csd-0")?.let { bytesOf(it) }
                pps = changed.getByteBuffer("csd-1")?.let { bytesOf(it) }
                sps?.let { announce(packet(KIND_SPS, it)) }
                pps?.let { announce(packet(KIND_PPS, it)) }
                continue
            }
            if (index < 0) continue
            try {
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.get(bytes)
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config) {
                        val framed = packet(if (key) KIND_KEY else KIND_DELTA, bytes)
                        if (key) lastKey = framed
                        seen++
                        if (seen % 30L == 0L) {
                            val now = System.currentTimeMillis()
                            val pts = if (lastPts == 0L) 0L else (info.presentationTimeUs - lastPts) / 1000
                            Log.i(
                                TAG,
                                "30 packets in " + (now - windowStart) + " ms, last pts step " + pts +
                                    " ms, " + info.size + " bytes"
                            )
                            windowStart = now
                        }
                        lastPts = info.presentationTimeUs
                        announce(framed)
                    }
                }
            } catch (error: Throwable) {
                Log.w(TAG, "packet dropped: " + (error.message ?: "no reason"))
            } finally {
                try { codec.releaseOutputBuffer(index, false) } catch (_: Throwable) {}
            }
        }
    }

    private fun announce(packet: ByteArray) {
        for (listener in listeners) {
            try {
                listener(packet)
            } catch (_: Throwable) {
                listeners.remove(listener)
            }
        }
    }

    private fun packet(kind: Int, payload: ByteArray): ByteArray =
        ByteArray(5 + payload.size).also {
            it[0] = kind.toByte()
            it[1] = (payload.size ushr 24).toByte()
            it[2] = (payload.size ushr 16).toByte()
            it[3] = (payload.size ushr 8).toByte()
            it[4] = payload.size.toByte()
            System.arraycopy(payload, 0, it, 5, payload.size)
        }

    private fun bytesOf(buffer: java.nio.ByteBuffer): ByteArray {
        val copy = buffer.duplicate()
        val out = ByteArrayOutputStream(copy.remaining())
        val chunk = ByteArray(copy.remaining())
        copy.get(chunk)
        out.write(chunk)
        return out.toByteArray()
    }

    private fun putInt(bytes: ByteArray, at: Int, value: Int) {
        bytes[at] = (value ushr 24).toByte()
        bytes[at + 1] = (value ushr 16).toByte()
        bytes[at + 2] = (value ushr 8).toByte()
        bytes[at + 3] = value.toByte()
    }

    private fun even(value: Int): Int = if (value % 2 == 0) value else value - 1
}
