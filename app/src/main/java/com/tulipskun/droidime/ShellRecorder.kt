package com.tulipskun.droidime

import android.content.Context
import android.util.Log
import java.io.BufferedInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The screen as video, without asking anybody's permission.
 *
 * A projection needs a consent dialog every session, which after a reboot means
 * the phone has no picture worth watching until somebody taps. `screenrecord` is
 * an ordinary shell tool: the shell uid already holds the capture privilege, so it
 * records with no dialog and no root — the same door scrcpy uses. It records H.264
 * with the hardware encoder and writes to stdout, so the packets can be passed on
 * as they are made.
 *
 * It runs only while somebody is watching: a phone that is not being looked at
 * should not be encoding its own screen.
 */
object ShellRecorder {
    private const val TAG = "DroidIME-Recorder"

    /** How wide a frame is; the phone's own width when it is narrower. */
    private const val FRAME_WIDTH = 540

    /** Bits per second: a phone's UI compresses well, motion needs the rest. */
    private const val BIT_RATE = 2_000_000

    /** The longest session `screenrecord` will take; it is restarted when it ends. */
    private const val SESSION_SECONDS = 180

    /** How long to wait before trying again after the recorder stops by itself. */
    private const val RESTART_MS = 1_000L

    private var process: Process? = null
    @Volatile private var running = false
    private val wanted = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<(ByteArray) -> Unit>()

    @Volatile private var sps: ByteArray? = null
    @Volatile private var pps: ByteArray? = null
    @Volatile private var lastKey: ByteArray? = null
    @Volatile private var meta: ByteArray? = null

    fun isRunning(): Boolean = running

    /**
     * A viewer is watching: start recording if it is not already, and hand it
     * everything it needs to begin — the size, the parameter sets and the last key
     * frame, because a reader that joins between key frames cannot decode a delta.
     */
    fun addListener(context: Context, listener: (ByteArray) -> Unit) {
        listeners.add(listener)
        meta?.let { listener(it) }
        sps?.let { listener(VideoPackets.frame(VideoPackets.KIND_SPS, it)) }
        pps?.let { listener(VideoPackets.frame(VideoPackets.KIND_PPS, it)) }
        lastKey?.let { listener(it) }
        wanted.set(true)
        if (!running) start(context)
    }

    fun removeListener(listener: (ByteArray) -> Unit) {
        listeners.remove(listener)
        if (listeners.isEmpty()) {
            wanted.set(false)
            stop()
        }
    }

    /** Starts recording through the shell. False when the shell is not ours. */
    @Synchronized
    fun start(context: Context): Boolean {
        if (running) return true
        if (!ShizukuShell.available()) {
            Log.w(TAG, "no shell to record with: Shizuku is not authorized")
            return false
        }
        val metrics = context.resources.displayMetrics
        val width = even(minOf(FRAME_WIDTH, metrics.widthPixels))
        val height = even((metrics.heightPixels.toLong() * width / metrics.widthPixels).toInt())
        meta = VideoPackets.frame(VideoPackets.KIND_META, VideoPackets.size(width, height))
        // A time limit of 0 — "no limit" — writes the parameter sets and then goes
        // quiet on this ROM, so the recorder is given the longest session it will
        // take and restarted when it ends. Three minutes of picture beats none.
        val command = "screenrecord --time-limit $SESSION_SECONDS --size ${width}x$height " +
            "--bit-rate $BIT_RATE --output-format=h264 -"
        val started = try {
            ShizukuShell.newProcess(command)
        } catch (error: Throwable) {
            Log.e(TAG, "screenrecord would not start", error)
            return false
        }
        process = started
        running = true
        announce(meta!!)
        Thread({ read(started) }, "droidime-recorder").start()
        Log.i(TAG, "recording at ${width}x$height as the shell")
        return true
    }

    @Synchronized
    fun stop() {
        running = false
        val current = process
        process = null
        try { current?.destroy() } catch (_: Throwable) {}
        sps = null
        pps = null
        lastKey = null
    }

    /**
     * Reads the recorder's output for as long as it makes any, then starts it
     * again if somebody is still watching — `screenrecord` ends when the display
     * changes hands (a rotation, a user switch), and that is not a reason for a
     * viewer to lose the picture.
     */
    private fun read(current: Process) {
        val reader = AnnexBReader()
        val input = BufferedInputStream(current.inputStream, 64 * 1024)
        val chunk = ByteArray(32 * 1024)
        try {
            while (running) {
                val count = input.read(chunk)
                if (count <= 0) break
                reader.feed(chunk, count) { nal -> hand(reader, nal) }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "reading stopped: " + (error.message ?: "no reason"))
        } finally {
            try { input.close() } catch (_: Throwable) {}
        }
        running = false
        try { current.destroy() } catch (_: Throwable) {}
        if (!wanted.get()) return
        try {
            Thread.sleep(RESTART_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        if (wanted.get()) start(DroidImeApp.application())
    }

    private fun hand(reader: AnnexBReader, nal: ByteArray) {
        val kind = reader.kindOf(nal) ?: return
        if (kind == VideoPackets.KIND_SPS) sps = nal
        if (kind == VideoPackets.KIND_PPS) pps = nal
        val framed = VideoPackets.frame(kind, nal)
        if (kind == VideoPackets.KIND_KEY) lastKey = framed
        announce(framed)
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

    private fun even(value: Int): Int = if (value % 2 == 0) value else value - 1
}
