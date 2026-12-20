package com.tulipskun.droidime

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Parcel
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ShizukuBridge(
    private val context: Context,
    private val preferences: SharedPreferences,
    private val overlay: PointerOverlay? = null
) {
    private val lock = Any()
    private val reader = ScreenReader()

    fun preferences(): SharedPreferences = preferences

    fun appContext(): Context = context.applicationContext

    fun deviceState(): JSONObject {
        val size = screenSize()
        val rotation = try {
            @Suppress("DEPRECATION")
            val value = if (android.os.Build.VERSION.SDK_INT >= 30) {
                context.display?.rotation ?: Surface.ROTATION_0
            } else {
                (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                    ?.defaultDisplay?.rotation ?: Surface.ROTATION_0
            }
            when (value) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
        } catch (_: Throwable) {
            0
        }
        val locked = try {
            (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)
                ?.isKeyguardLocked == true
        } catch (_: Throwable) {
            false
        }
        val foreground = try {
            val output = runCommand(
                "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | head -2"
            ).stdout.toString(StandardCharsets.UTF_8)
            Regex("([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+)/")
                .find(output)?.groupValues?.get(1).orEmpty()
        } catch (_: Throwable) {
            ""
        }
        return JSONObject()
            .put("width", size.width)
            .put("height", size.height)
            .put("rotation", rotation)
            .put("locked", locked)
            .put("foreground", foreground)
    }

    fun launchApp(query: String): JSONObject {
        val wanted = query.trim()
        require(wanted.isNotEmpty()) { "app or package name is required" }
        val packageManager = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val activities = packageManager.queryIntentActivities(launcherIntent, 0)
        val match = activities.firstOrNull {
            it.activityInfo.packageName.equals(wanted, ignoreCase = true)
        } ?: activities.firstOrNull {
            it.loadLabel(packageManager).toString().equals(wanted, ignoreCase = true)
        } ?: activities.firstOrNull {
            val label = it.loadLabel(packageManager).toString()
            label.contains(wanted, ignoreCase = true) ||
                it.activityInfo.packageName.contains(wanted, ignoreCase = true)
        } ?: throw IllegalArgumentException("No launchable app matched: $query")
        val info = match.activityInfo
        val component = ComponentName(info.packageName, info.name)
        val result = runCommand(
            "am start -n " + shellQuote(component.flattenToString())
        ).stdout.toString(StandardCharsets.UTF_8).trim()
        return JSONObject()
            .put("package", info.packageName)
            .put("activity", info.name)
            .put("component", component.flattenToString())
            .put("output", result)
    }

    fun screenDimensions(): Pair<Int, Int> {
        val size = screenSize()
        return size.width to size.height
    }

    /**
     * Installs an update APK silently through the privileged Shizuku shell.
     *
     * The APK is streamed to `pm install -r -S <size>` over stdin, so Shizuku
     * never needs permission to read the app's private cache directory. Returns
     * the package manager output on success.
     */
    fun installApk(apk: File): String {
        require(apk.isFile) { "Update APK is missing" }
        val length = apk.length()
        require(length > 0L) { "Update APK is empty" }
        ensureReady()

        synchronized(lock) {
            val process = newShizukuProcess("pm install -r -S $length")
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            val streamsClosed = CountDownLatch(2)

            val stdoutThread = Thread {
                try {
                    process.inputStream.use { it.copyTo(stdout) }
                } finally {
                    streamsClosed.countDown()
                }
            }
            val stderrThread = Thread {
                try {
                    process.errorStream.use { it.copyTo(stderr) }
                } finally {
                    streamsClosed.countDown()
                }
            }
            stdoutThread.start()
            stderrThread.start()

            try {
                apk.inputStream().use { input ->
                    process.outputStream.use { output -> input.copyTo(output) }
                }
                if (!streamsClosed.await(INSTALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroy()
                    throw IllegalStateException("Shizuku update install timed out")
                }
                val exitCode = process.waitFor()
                val out = stdout.toByteArray().toString(StandardCharsets.UTF_8).trim()
                val err = stderr.toByteArray().toString(StandardCharsets.UTF_8).trim()
                if (exitCode != 0 || out.contains("Failure", ignoreCase = true)) {
                    val detail = listOf(err, out).filter { it.isNotBlank() }.joinToString(" ")
                    throw IllegalStateException(
                        "Shizuku update install failed: " +
                            detail.ifBlank { "exit code $exitCode" }.take(300)
                    )
                }
                return out.ifBlank { "Success" }
            } finally {
                try {
                    process.destroy()
                } catch (_: Throwable) {
                }
                try {
                    stdoutThread.join(COMMAND_STREAM_JOIN_MILLIS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                try {
                    stderrThread.join(COMMAND_STREAM_JOIN_MILLIS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    fun checkConnection(): String {
        ensureReady()

        val output = runCommand("echo Droid-MCP").stdout
            .toString(StandardCharsets.UTF_8)
            .trim()

        if (output != "Droid-MCP") {
            throw IllegalStateException(
                "Shizuku shell test returned unexpected output"
            )
        }

        return "Shizuku connected"
    }

    private fun ensureReady() {
        if (!Shizuku.pingBinder()) {
            Log.e(TAG, "Shizuku binder not received in this process")
            throw IllegalStateException(
                "Shizuku is not running (binder not received in app process)"
            )
        }

        if (
            Shizuku.checkSelfPermission() !=
                PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "Shizuku permission denied for this app")
            throw SecurityException(
                "Droid-MCP is not authorized in Shizuku"
            )
        }
    }

    /**
     * Starts a privileged shell process through Shizuku. Reflection wraps any
     * server-side failure in InvocationTargetException, whose message is null,
     * which used to surface as the opaque "Tool execution failed". Unwrap it.
     */
    private fun newShizukuProcess(command: String): Process {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        method.isAccessible = true
        return try {
            method.invoke(
                null,
                arrayOf("sh", "-c", command),
                null,
                null
            ) as Process
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    private fun runCommand(command: String): CommandResult {
        ensureReady()

        synchronized(lock) {
            val process = newShizukuProcess(command)

            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            val streamsClosed = CountDownLatch(2)

            val stdoutThread = Thread {
                try {
                    process.inputStream.use { it.copyTo(stdout) }
                } finally {
                    streamsClosed.countDown()
                }
            }

            val stderrThread = Thread {
                try {
                    process.errorStream.use { it.copyTo(stderr) }
                } finally {
                    streamsClosed.countDown()
                }
            }

            stdoutThread.start()
            stderrThread.start()

            try {
                if (
                    !streamsClosed.await(
                        COMMAND_TIMEOUT_SECONDS,
                        TimeUnit.SECONDS
                    )
                ) {
                    process.destroy()
                    throw IllegalStateException(
                        "Shizuku command timed out"
                    )
                }

                // waitFor() returns the exit code directly; exitValue() can throw
                // "process hasn't exited" on Shizuku's process wrapper even after waitFor().
                val exitCode = try {
                    process.waitFor()
                } catch (error: Throwable) {
                    throw IllegalStateException(
                        error.message ?: "Unable to get Shizuku process exit code",
                        error
                    )
                }

                val stdoutBytes = stdout.toByteArray()
                val stderrBytes = stderr.toByteArray()

                if (exitCode != 0) {
                    val message = String(
                        stderrBytes,
                        StandardCharsets.UTF_8
                    ).trim()

                    throw IllegalStateException(
                        if (message.isNotEmpty()) {
                            message
                        } else {
                            "Shizuku command failed with exit code " + exitCode
                        }
                    )
                }

                return CommandResult(stdoutBytes, stderrBytes)
            } finally {
                try {
                    process.destroy()
                } catch (_: Throwable) {
                }
                try {
                    stdoutThread.join(COMMAND_STREAM_JOIN_MILLIS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                try {
                    stderrThread.join(COMMAND_STREAM_JOIN_MILLIS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    fun tap(x: String, y: String) {
        val size = screenSize()
        val px = toPixel(x, size.width)
        val py = toPixel(y, size.height)

        overlay?.showTap(px, py)

        // Direct binder injection: `input tap` costs a full shell process per tap.
        synchronized(lock) {
            ensureReady()
            val downTime = SystemClock.uptimeMillis()
            val pointerIds = intArrayOf(0)
            val positions = arrayOf(intArrayOf(px, py))

            injectMotionEvent(
                createMotionEvent(downTime, MotionEvent.ACTION_DOWN, pointerIds, positions)
            )
            try {
                Thread.sleep(TAP_HOLD_MILLIS)
            } finally {
                injectMotionEvent(
                    createMotionEvent(downTime, MotionEvent.ACTION_UP, pointerIds, positions)
                )
            }
        }
    }

    /**
     * Taps a fraction of the screen (0..1), so a caller that read a coordinate
     * off a downscaled screenshot does not have to rescale it into device
     * pixels itself. Device-pixel taps stay available through [tap].
     */
    fun tapRatio(x: Double, y: Double) {
        require(x in 0.0..1.0) { "x ratio must be between 0 and 1" }
        require(y in 0.0..1.0) { "y ratio must be between 0 and 1" }
        val size = screenSize()
        val px = (x * size.width).toInt().coerceIn(0, size.width - 1)
        val py = (y * size.height).toInt().coerceIn(0, size.height - 1)
        tap(px.toString(), py.toString())
    }

    /**
     * Taps a list of pixel coordinates back to back in one call, with a fixed gap
     * between taps. Mirrors ARTEMIS's click_sequence: the point is to collapse N
     * deterministic taps into a single MCP round trip.
     */
    fun clickSequence(points: List<Pair<String, String>>, delayMs: Long): List<String> {
        require(points.isNotEmpty()) { "sequence must not be empty" }
        require(delayMs >= 0) { "delay_ms must be >= 0" }

        val size = screenSize()
        val tapped = ArrayList<String>(points.size)

        points.forEachIndexed { index, (x, y) ->
            tap(x, y)
            tapped.add("[" + toPixel(x, size.width) + ", " + toPixel(y, size.height) + "]")

            if (index < points.size - 1 && delayMs > 0) {
                Thread.sleep(delayMs)
            }
        }

        return tapped
    }

    fun longPress(x: String, y: String, durationMs: Long) {
        require(durationMs >= 200) { "duration_ms must be >= 200" }
        val size = screenSize()
        val px = toPixel(x, size.width)
        val py = toPixel(y, size.height)

        overlay?.showLongPress(px, py, durationMs)

        synchronized(lock) {
            ensureReady()
            val downTime = SystemClock.uptimeMillis()
            injectMotionEvent(createMotionEvent(downTime, MotionEvent.ACTION_DOWN, intArrayOf(0), arrayOf(intArrayOf(px, py))))
            try {
                Thread.sleep(durationMs)
            } finally {
                injectMotionEvent(createMotionEvent(downTime, MotionEvent.ACTION_UP, intArrayOf(0), arrayOf(intArrayOf(px, py))))
            }
        }
    }

    fun swipe(
        x1: String,
        y1: String,
        x2: String,
        y2: String,
        durationMs: Long
    ) {
        require(durationMs >= 0) {
            "duration_ms must be >= 0"
        }

        val size = screenSize()
        val px1 = toPixel(x1, size.width)
        val py1 = toPixel(y1, size.height)
        val px2 = toPixel(x2, size.width)
        val py2 = toPixel(y2, size.height)

        overlay?.showSwipe(px1, py1, px2, py2)

        // Direct binder injection with interpolated MOVE events, so a swipe does
        // not wait on a shell process and keeps a smooth motion path.
        synchronized(lock) {
            ensureReady()
            val downTime = SystemClock.uptimeMillis()
            val pointerIds = intArrayOf(0)
            val positions = arrayOf(intArrayOf(px1, py1))

            injectMotionEvent(
                createMotionEvent(downTime, MotionEvent.ACTION_DOWN, pointerIds, positions)
            )

            val stepDelay = if (durationMs > 0) durationMs / SWIPE_STEPS else 0L

            try {
                for (step in 1..SWIPE_STEPS) {
                    val fraction = step.toFloat() / SWIPE_STEPS
                    positions[0][0] = (px1 + (px2 - px1) * fraction).toInt()
                    positions[0][1] = (py1 + (py2 - py1) * fraction).toInt()

                    injectMotionEvent(
                        createMotionEvent(downTime, MotionEvent.ACTION_MOVE, pointerIds, positions)
                    )

                    if (stepDelay > 0) {
                        Thread.sleep(stepDelay)
                    }
                }
            } finally {
                positions[0][0] = px2
                positions[0][1] = py2
                injectMotionEvent(
                    createMotionEvent(downTime, MotionEvent.ACTION_UP, pointerIds, positions)
                )
            }
        }
    }

    fun gesture(points: JSONArray, holdMs: Long = 0L) {
        require(points.length() >= 2) {
            "gesture requires at least 2 points"
        }
        require(holdMs >= 0L) {
            "hold_ms must be >= 0"
        }

        val size = screenSize()

        val xs = IntArray(points.length())
        val ys = IntArray(points.length())
        val delays = LongArray(points.length())

        for (i in 0 until points.length()) {
            val point = points.getJSONObject(i)
            xs[i] = toPixel(point.opt("x").toString(), size.width)
            ys[i] = toPixel(point.opt("y").toString(), size.height)
            delays[i] = point.optLong("delay_ms", 0L)

            require(delays[i] >= 0) {
                "delay_ms must be >= 0"
            }
        }

        overlay?.showSwipe(xs[0], ys[0], xs[points.length() - 1], ys[points.length() - 1])

        // Injected directly: the old version built an `input motionevent` shell
        // pipeline, which cost a process spawn per point.
        synchronized(lock) {
            ensureReady()

            val downTime = SystemClock.uptimeMillis()
            val pointerIds = intArrayOf(0)
            val positions = arrayOf(intArrayOf(xs[0], ys[0]))

            injectMotionEvent(
                createMotionEvent(downTime, MotionEvent.ACTION_DOWN, pointerIds, positions)
            )

            try {
                for (i in 1 until points.length()) {
                    if (delays[i] > 0) {
                        Thread.sleep(delays[i])
                    }

                    positions[0][0] = xs[i]
                    positions[0][1] = ys[i]

                    injectMotionEvent(
                        createMotionEvent(downTime, MotionEvent.ACTION_MOVE, pointerIds, positions)
                    )
                }
                if (holdMs > 0L) {
                    Thread.sleep(holdMs)
                }
            } finally {
                positions[0][0] = xs[points.length() - 1]
                positions[0][1] = ys[points.length() - 1]

                injectMotionEvent(
                    createMotionEvent(downTime, MotionEvent.ACTION_UP, pointerIds, positions)
                )
            }
        }
    }

    /**
     * Long-press then move: the only reliable way to pick up a card and drop it
     * somewhere else (drag-and-drop UIs ignore a tap or a quick swipe). Holds the
     * source for [pressMs] so the UI registers the grab, moves in [steps]
     * interpolated moves, then holds the target for [holdMs] before lifting.
     */
    fun drag(
        fromX: String,
        fromY: String,
        toX: String,
        toY: String,
        pressMs: Long = 800L,
        holdMs: Long = 400L,
        durationMs: Long = 600L
    ) {
        require(pressMs >= 200L) { "press_ms must be >= 200" }
        require(holdMs >= 0L) { "hold_ms must be >= 0" }
        require(durationMs >= 0L) { "duration_ms must be >= 0" }

        val size = screenSize()
        val x0 = toPixel(fromX, size.width)
        val y0 = toPixel(fromY, size.height)
        val x1 = toPixel(toX, size.width)
        val y1 = toPixel(toY, size.height)

        overlay?.showSwipe(x0, y0, x1, y1)

        synchronized(lock) {
            ensureReady()

            val downTime = SystemClock.uptimeMillis()
            val pointerIds = intArrayOf(0)
            val positions = arrayOf(intArrayOf(x0, y0))

            injectMotionEvent(
                createMotionEvent(downTime, MotionEvent.ACTION_DOWN, pointerIds, positions)
            )

            try {
                // The grab: a drag-and-drop surface needs the hold at the source,
                // otherwise the gesture is read as a scroll or a tap.
                Thread.sleep(pressMs)

                val stepDelay = if (durationMs > 0) durationMs / DRAG_STEPS else 0L
                for (step in 1..DRAG_STEPS) {
                    val fraction = step.toFloat() / DRAG_STEPS
                    positions[0][0] = (x0 + (x1 - x0) * fraction).toInt()
                    positions[0][1] = (y0 + (y1 - y0) * fraction).toInt()

                    injectMotionEvent(
                        createMotionEvent(downTime, MotionEvent.ACTION_MOVE, pointerIds, positions)
                    )
                    if (stepDelay > 0) Thread.sleep(stepDelay)
                }

                if (holdMs > 0L) Thread.sleep(holdMs)
            } finally {
                positions[0][0] = x1
                positions[0][1] = y1

                injectMotionEvent(
                    createMotionEvent(downTime, MotionEvent.ACTION_UP, pointerIds, positions)
                )
            }
        }
    }

    fun multiTouch(pointers: JSONArray) {
        require(pointers.length() > 0) {
            "pointers must not be empty"
        }

        synchronized(lock) {
            ensureReady()

            val count = pointers.length()
            val pointerIds = IntArray(count)
            val pointArrays = arrayOfNulls<JSONArray>(count)

            for (i in 0 until count) {
                val pointer = pointers.getJSONObject(i)
                val id = pointer.getInt("id")
                require(id >= 0) {
                    "pointer id must be >= 0"
                }

                val points = pointer.getJSONArray("points")
                require(points.length() > 0) {
                    "pointer points must not be empty"
                }

                pointerIds[i] = id
                pointArrays[i] = points
            }

            val size = screenSize()
            val positions = Array(count) { IntArray(2) }

            for (i in 0 until count) {
                val point = pointArrays[i]!!.getJSONObject(0)
                positions[i][0] = toPixel(point.opt("x").toString(), size.width)
                positions[i][1] = toPixel(point.opt("y").toString(), size.height)
            }

            val downTime = SystemClock.uptimeMillis()

            injectMotionEvent(
                createMotionEvent(
                    downTime,
                    MotionEvent.ACTION_DOWN,
                    pointerIds.copyOfRange(0, 1),
                    positions.copyOfRange(0, 1)
                )
            )

            for (i in 1 until count) {
                injectMotionEvent(
                    createMotionEvent(
                        downTime,
                        MotionEvent.ACTION_POINTER_DOWN or
                            (i shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        pointerIds.copyOfRange(0, i + 1),
                        positions.copyOfRange(0, i + 1)
                    )
                )
            }

            val maxPoints = (0 until count).maxOf {
                pointArrays[it]!!.length()
            }

            for (step in 1 until maxPoints) {
                var delayMs = 0L

                for (i in 0 until count) {
                    val points = pointArrays[i]!!
                    if (step >= points.length()) {
                        continue
                    }

                    val point = points.getJSONObject(step)
                    val delay = point.getLong("delay_ms")
                    require(delay >= 0) {
                        "delay_ms must be >= 0"
                    }

                    delayMs = maxOf(delayMs, delay)
                    positions[i][0] = toPixel(point.opt("x").toString(), size.width)
                    positions[i][1] = toPixel(point.opt("y").toString(), size.height)
                }

                if (delayMs > 0) {
                    Thread.sleep(delayMs)
                }

                injectMotionEvent(
                    createMotionEvent(
                        downTime,
                        MotionEvent.ACTION_MOVE,
                        pointerIds,
                        positions
                    )
                )
            }

            for (i in count - 1 downTo 1) {
                injectMotionEvent(
                    createMotionEvent(
                        downTime,
                        MotionEvent.ACTION_POINTER_UP or
                            (i shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                        pointerIds,
                        positions
                    )
                )
            }

            injectMotionEvent(
                createMotionEvent(
                    downTime,
                    MotionEvent.ACTION_UP,
                    pointerIds.copyOfRange(0, 1),
                    positions.copyOfRange(0, 1)
                )
            )
        }
    }

    private data class ScreenSize(val width: Int, val height: Int)

    // Only the `wm size` shell fallback is cached. The local display metrics are
    // read fresh because they change when the device rotates, and a stale size
    // would make every pixel coordinate land on the wrong element.
    @Volatile
    private var cachedFallbackScreenSize: ScreenSize? = null

    fun invalidateScreenSize() {
        cachedFallbackScreenSize = null
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): ScreenSize {
        // Read the display locally. This needs no Shizuku call, so coordinate
        // maths and the visible pointer keep working even when the privileged
        // shell bridge is unavailable.
        val local = try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE)
                as? WindowManager
            if (wm == null) {
                null
            } else if (android.os.Build.VERSION.SDK_INT >= 30) {
                val bounds = wm.currentWindowMetrics.bounds
                ScreenSize(bounds.width(), bounds.height())
            } else {
                val metrics = DisplayMetrics()
                wm.defaultDisplay.getRealMetrics(metrics)
                ScreenSize(metrics.widthPixels, metrics.heightPixels)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "local display metrics failed", error)
            null
        }

        if (local != null && local.width > 0 && local.height > 0) {
            return local
        }

        cachedFallbackScreenSize?.let { return it }

        val output = runCommand("wm size").stdout
            .toString(StandardCharsets.UTF_8)
        val match = Regex("[0-9]+x[0-9]+").findAll(output).lastOrNull()
            ?: throw IllegalStateException("Unable to determine screen size")
        val parts = match.value.split("x")
        val size = ScreenSize(parts[0].toInt(), parts[1].toInt())
        cachedFallbackScreenSize = size
        Log.d(TAG, "screenSize = " + size.width + "x" + size.height)
        return size
    }

    /**
     * Resolves a coordinate to a pixel offset.
     *
     * Pixels are the primary unit. A trailing "%" is still accepted so older
     * callers keep working, but it is resolved against the current screen size
     * and should not be used for new work.
     */
    private fun toPixel(value: String, size: Int): Int {
        val trimmed = value.trim()

        if (trimmed.endsWith("%")) {
            val percent = trimmed.dropLast(1).trim().toDoubleOrNull()
                ?: throw IllegalArgumentException(
                    "Coordinate '" + value + "' is not a valid percentage"
                )
            require(percent in 0.0..100.0) {
                "Coordinate percentage must be between 0% and 100%"
            }
            return kotlin.math.round(size * percent / 100.0).toInt().coerceIn(0, size - 1)
        }

        val pixel = trimmed.toDoubleOrNull()
            ?: throw IllegalArgumentException(
                "Coordinate '" + value + "' must be a pixel number, e.g. 540"
            )
        require(pixel >= 0.0) { "Coordinate must not be negative" }
        val rounded = kotlin.math.round(pixel).toInt()
        require(rounded in 0 until size) {
            "Coordinate $value is outside the screen (valid pixels 0..${size - 1})"
        }
        return rounded
    }

    private fun createMotionEvent(
        downTime: Long,
        action: Int,
        pointerIds: IntArray,
        positions: Array<IntArray>
    ): MotionEvent {
        val properties = Array(pointerIds.size) {
            MotionEvent.PointerProperties().apply {
                id = pointerIds[it]
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }

        val coords = Array(pointerIds.size) {
            MotionEvent.PointerCoords().apply {
                x = positions[it][0].toFloat()
                y = positions[it][1].toFloat()
                pressure = 1f
                size = 1f
            }
        }

        return MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            action,
            pointerIds.size,
            properties,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    }

    private fun injectKeyEvent(event: KeyEvent) {
        try {
            val service = SystemServiceHelper.getSystemService("input")
                ?: throw IllegalStateException("Android input service is unavailable")

            val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
            val asInterface = stubClass.getDeclaredMethod(
                "asInterface",
                android.os.IBinder::class.java
            )
            asInterface.isAccessible = true

            val inputManager = asInterface.invoke(
                null,
                ShizukuBinderWrapper(service)
            ) ?: throw IllegalStateException("Unable to create IInputManager proxy")

            val inject = inputManager.javaClass.getMethod(
                "injectInputEvent",
                android.view.InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
            inject.isAccessible = true

            val result = inject.invoke(
                inputManager,
                event,
                INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT
            ) as? Boolean ?: false

            if (!result) {
                throw IllegalStateException("Android rejected key event injection")
            }
        } catch (error: Throwable) {
            val cause = error.cause ?: error
            throw IllegalStateException(
                "IInputManager.injectInputEvent(key) failed: " +
                    (cause.message ?: cause.javaClass.name),
                cause
            )
        }
    }

    private fun injectMotionEvent(event: MotionEvent) {
        try {
            val service = SystemServiceHelper.getSystemService("input")
                ?: throw IllegalStateException(
                    "Android input service is unavailable"
                )

            val stubClass = Class.forName(
                "android.hardware.input.IInputManager\$Stub"
            )
            val asInterface = stubClass.getDeclaredMethod(
                "asInterface",
                android.os.IBinder::class.java
            )
            asInterface.isAccessible = true

            val inputManager = asInterface.invoke(
                null,
                ShizukuBinderWrapper(service)
            ) ?: throw IllegalStateException(
                "Unable to create IInputManager proxy"
            )

            val inject = inputManager.javaClass.getMethod(
                "injectInputEvent",
                android.view.InputEvent::class.java,
                Int::class.javaPrimitiveType
            )
            inject.isAccessible = true

            val result = inject.invoke(
                inputManager,
                event,
                INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT
            ) as? Boolean ?: false

            if (!result) {
                throw IllegalStateException(
                    "Android rejected input event injection"
                )
            }
        } catch (error: Throwable) {
            val cause = error.cause ?: error
            throw IllegalStateException(
                "IInputManager.injectInputEvent failed: " +
                    (cause.message ?: cause.javaClass.name),
                cause
            )
        } finally {
            event.recycle()
        }
    }

    fun keyEvent(keycode: Int) {
        keyChord(intArrayOf(keycode), 0L)
    }

    fun keyChord(keycodes: IntArray, holdMs: Long) {
        require(keycodes.isNotEmpty()) {
            "keycodes must not be empty"
        }
        require(holdMs >= 0) {
            "hold_ms must be >= 0"
        }

        synchronized(lock) {
            ensureReady()

            val downTime = SystemClock.uptimeMillis()
            var metaState = 0

            for (keycode in keycodes) {
                metaState = metaState or modifierMetaForKey(keycode)
                injectKeyEvent(
                    createKeyEvent(
                        downTime,
                        KeyEvent.ACTION_DOWN,
                        keycode,
                        metaState
                    )
                )
            }

            try {
                if (holdMs > 0) {
                    Thread.sleep(holdMs)
                }
            } finally {
                for (index in keycodes.indices.reversed()) {
                    val keycode = keycodes[index]
                    injectKeyEvent(
                        createKeyEvent(
                            downTime,
                            KeyEvent.ACTION_UP,
                            keycode,
                            metaState
                        )
                    )
                    metaState = metaState and modifierMetaForKey(keycode).inv()
                }
            }
        }
    }

    private fun modifierMetaForKey(keycode: Int): Int =
        when (keycode) {
            KeyEvent.KEYCODE_CTRL_LEFT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
            KeyEvent.KEYCODE_CTRL_RIGHT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_RIGHT_ON
            KeyEvent.KEYCODE_SHIFT_LEFT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
            KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_RIGHT_ON
            KeyEvent.KEYCODE_ALT_LEFT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            KeyEvent.KEYCODE_ALT_RIGHT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
            KeyEvent.KEYCODE_META_LEFT -> KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
            KeyEvent.KEYCODE_META_RIGHT -> KeyEvent.META_META_ON or KeyEvent.META_META_RIGHT_ON
            else -> 0
        }

    private fun createKeyEvent(
        downTime: Long,
        action: Int,
        keycode: Int,
        metaState: Int
    ): KeyEvent =
        KeyEvent(
            downTime,
            SystemClock.uptimeMillis(),
            action,
            keycode,
            0,
            metaState,
            KeyEvent.KEYCODE_UNKNOWN,
            0,
            KeyEvent.FLAG_FROM_SYSTEM,
            InputDevice.SOURCE_KEYBOARD
        )

    fun inputText(text: String) {
        if (text.isEmpty()) return

        val escaped = shellQuote(text)

        // `input text` only understands printable ASCII and turns control
        // characters such as newlines into no-ops. Anything else goes through
        // the clipboard and a paste key event instead.
        if (text.all { it.code in 32..126 }) {
            runCommand("input text " + escaped)
            return
        }

        setClipboardText(text)
        runCommand("input keyevent 279")
    }

    private fun setClipboardText(text: String) {
        val service = SystemServiceHelper.getSystemService("clipboard")
            ?: throw IllegalStateException("Android clipboard service is unavailable")

        val stubClass = Class.forName("android.content.IClipboard\$Stub")
        val asInterface = stubClass.getDeclaredMethod(
            "asInterface",
            android.os.IBinder::class.java
        )
        asInterface.isAccessible = true

        val clipboard = asInterface.invoke(
            null,
            ShizukuBinderWrapper(service)
        ) ?: throw IllegalStateException("Unable to create IClipboard proxy")

        val clipboardInterface = Class.forName("android.content.IClipboard")
        val setPrimaryClip = clipboardInterface.declaredMethods.firstOrNull {
            it.name == "setPrimaryClip"
        } ?: throw IllegalStateException("IClipboard.setPrimaryClip is unavailable")

        val clip = ClipData.newPlainText("Droid-MCP", text)
        val parameterCount = setPrimaryClip.parameterTypes.size

        try {
            when (parameterCount) {
                5 -> setPrimaryClip.invoke(
                    clipboard,
                    clip,
                    "com.android.shell",
                    null,
                    currentUserId(),
                    0
                )
                4 -> setPrimaryClip.invoke(
                    clipboard,
                    clip,
                    "com.android.shell",
                    null,
                    currentUserId()
                )
                3 -> setPrimaryClip.invoke(
                    clipboard,
                    clip,
                    "com.android.shell",
                    currentUserId()
                )
                2 -> setPrimaryClip.invoke(
                    clipboard,
                    clip,
                    "com.android.shell"
                )
                else -> throw IllegalStateException(
                    "Unsupported IClipboard.setPrimaryClip signature"
                )
            }
        } catch (error: Throwable) {
            val cause = error.cause ?: error
            throw IllegalStateException(
                "Unable to set clipboard text: " +
                    (cause.message ?: cause.javaClass.name),
                cause
            )
        }
    }

    private fun currentUserId(): Int =
        try {
            val method = android.os.UserHandle::class.java.getDeclaredMethod("myUserId")
            method.isAccessible = true
            method.invoke(null) as Int
        } catch (_: Throwable) {
            0
        }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    /**
     * Dumps the accessibility hierarchy as XML. A text tree is far cheaper to
     * ship to a model than a PNG, and it carries bounds + resource ids that a
     * screenshot does not, so agents can act without vision on every step.
     */
    fun uiHierarchy(): String {
        val remote = "/data/local/tmp/droid_mcp_ui_" + android.os.Process.myPid() + "_" +
            Thread.currentThread().id + "_" + System.nanoTime() + ".xml"

        // One shell process does dump, read and cleanup, saving two Shizuku
        // process starts per hierarchy call.
        val xml = runCommand(
            "uiautomator dump " + remote + " >/dev/null 2>&1 || true; " +
                "cat " + remote + " 2>/dev/null; " +
                "rm -f " + remote + " >/dev/null 2>&1 || true"
        ).stdout.toString(StandardCharsets.UTF_8)

        if (xml.isBlank()) {
            throw IllegalStateException(
                "uiautomator produced no hierarchy; the foreground app may block accessibility dumps"
            )
        }
        return xml
    }

    /**
     * Captures the display as raw screencap RGBA, which is much cheaper than
     * asking screencap to PNG-compress the frame inside the device shell.
     */
    private fun captureScreenBitmap(): Bitmap {
        val raw = runCommand("screencap").stdout
        if (raw.size < 16) {
            throw IllegalStateException("screencap returned an empty frame")
        }
        val header = ByteBuffer.wrap(raw, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
        val width = header.int
        val height = header.int
        val format = header.int
        if (width <= 0 || height <= 0) {
            throw IllegalStateException("screencap returned an invalid frame size")
        }
        if (format != 1) {
            throw IllegalStateException("Unsupported screencap pixel format: $format")
        }
        val pixelBytes = width.toLong() * height.toLong() * 4L
        if (pixelBytes > Int.MAX_VALUE || pixelBytes > raw.size - 12L) {
            throw IllegalStateException("screencap frame is incomplete")
        }
        val offset = raw.size - pixelBytes.toInt()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(raw, offset, pixelBytes.toInt()))
        return bitmap
    }

    private fun encodeBitmap(
        source: Bitmap,
        scaled: Bitmap,
        format: String,
        quality: Int
    ): ByteArray {
        val compressFormat = when (format.lowercase()) {
            "jpeg", "jpg" -> Bitmap.CompressFormat.JPEG
            "png" -> Bitmap.CompressFormat.PNG
            else -> throw IllegalArgumentException(
                "Unsupported screenshot format: $format (use jpeg or png)"
            )
        }
        val q = if (compressFormat == Bitmap.CompressFormat.PNG) 100 else quality.coerceIn(10, 100)
        val out = ByteArrayOutputStream()
        try {
            if (!scaled.compress(compressFormat, q, out)) {
                throw IllegalStateException("Unable to encode screenshot")
            }
        } finally {
            if (scaled !== source) scaled.recycle()
            source.recycle()
        }
        return out.toByteArray()
    }

    /**
     * A frame plus the exact scale it was produced at. Callers that measure a
     * coordinate on the returned image can multiply by [scale] (device pixels
     * per image pixel) instead of guessing, which is what produced off-by-60px
     * taps on a downscaled screenshot.
     */
    data class ScreenshotFrame(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val deviceWidth: Int,
        val deviceHeight: Int
    ) {
        val scale: Double
            get() = if (width == 0) 1.0 else deviceWidth.toDouble() / width.toDouble()
    }

    /** Fast screenshot for MCP vision: JPEG by default, bounded to [maxEdge]. */
    fun screenshotImage(
        format: String = "jpeg",
        maxEdge: Int = DEFAULT_SCREENSHOT_EDGE,
        quality: Int = DEFAULT_SCREENSHOT_QUALITY
    ): ByteArray = screenshotFrame(format, maxEdge, quality).bytes

    /**
     * Reads the screen as text. Canvas games expose no accessibility nodes, so
     * this is the only way to report them as structured data rather than an
     * image. Coordinates come back in device pixels, matching `tap`.
     */
    fun readScreen(maxEdge: Int = 1600): JSONObject {
        require(maxEdge in 320..4096) { "max_edge must be between 320 and 4096" }
        val source = captureScreenBitmap()
        val scale = if (maxOf(source.width, source.height) <= maxEdge) {
            1f
        } else {
            maxEdge.toFloat() / maxOf(source.width, source.height)
        }
        val scaled = if (scale == 1f) {
            source
        } else {
            Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true
            )
        }
        val backScale = source.width.toFloat() / scaled.width.toFloat()
        try {
            val words = reader.read(scaled, backScale)
            return JSONObject()
                .put("width", source.width)
                .put("height", source.height)
                .put("words", ScreenReader.toJson(words))
                .put("lines", JSONArray(ScreenReader.lines(words)))
        } finally {
            if (scaled !== source) scaled.recycle()
            source.recycle()
        }
    }

    fun screenshotFrame(
        format: String = "jpeg",
        maxEdge: Int = DEFAULT_SCREENSHOT_EDGE,
        quality: Int = DEFAULT_SCREENSHOT_QUALITY
    ): ScreenshotFrame {
        require(maxEdge in 160..4096) { "max_edge must be between 160 and 4096" }
        require(quality in 10..100) { "quality must be between 10 and 100" }
        val source = captureScreenBitmap()
        val deviceWidth = source.width
        val deviceHeight = source.height
        val longest = maxOf(source.width, source.height)
        val scaled = if (longest <= maxEdge) {
            source
        } else {
            val scale = maxEdge.toFloat() / longest
            Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true
            )
        }
        val width = scaled.width
        val height = scaled.height
        return ScreenshotFrame(
            bytes = encodeBitmap(source, scaled, format, quality),
            width = width,
            height = height,
            deviceWidth = deviceWidth,
            deviceHeight = deviceHeight
        )
    }

    /**
     * Wait until consecutive screen captures stop changing for [minStillMs].
     * Polls the screen on-device (no MCP round trips) and compares 32x32
     * grayscale signatures, so the caller can wait for a battle/result screen
     * to stabilize with one tool call instead of taking repeated screenshots.
     */
    fun waitStill(
        maxWaitMs: Long = 30_000L,
        minStillMs: Long = 1_500L,
        pollMs: Long = 300L,
        threshold: Double = 0.01
    ): JSONObject {
        val start = SystemClock.elapsedRealtime()
        var previous = imageSignature()
        var stillSince = start
        var polls = 0
        var lastDiff = 0.0
        val deadline = start + maxWaitMs.coerceIn(500L, 300_000L)
        val stillNeeded = minStillMs.coerceIn(120L, 60_000L)
        val pollInterval = pollMs.coerceIn(80L, 2_000L)
        while (SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(pollInterval)
            val current = imageSignature()
            polls++
            var diffSum = 0.0
            for (i in previous.indices) {
                diffSum += kotlin.math.abs(previous[i] - current[i])
            }
            lastDiff = diffSum / (previous.size * 255.0)
            val now = SystemClock.elapsedRealtime()
            if (lastDiff <= threshold) {
                if (now - stillSince >= stillNeeded) {
                    return JSONObject()
                        .put("status", "still")
                        .put("still_ms", now - stillSince)
                        .put("elapsed_ms", now - start)
                        .put("polls", polls)
                        .put("last_diff", lastDiff)
                }
            } else {
                stillSince = now
            }
            previous = current
        }
        return JSONObject()
            .put("status", "timeout")
            .put("elapsed_ms", SystemClock.elapsedRealtime() - start)
            .put("polls", polls)
            .put("last_diff", lastDiff)
    }

    private fun imageSignature(): IntArray {
        val source = captureScreenBitmap()
        val scaled = Bitmap.createScaledBitmap(source, 32, 32, true)
        if (scaled !== source) source.recycle()
        val pixels = IntArray(32 * 32)
        scaled.getPixels(pixels, 0, 32, 0, 0, 32, 32)
        scaled.recycle()
        return IntArray(pixels.size) { index ->
            val p = pixels[index]
            val r = (p shr 16) and 0xff
            val g = (p shr 8) and 0xff
            val b = p and 0xff
            (r * 299 + g * 587 + b * 114) / 1000
        }
    }

    /**
     * One frame for the live picture stream, as a JPEG [maxWidth] pixels wide.
     */
    fun screenshotJpeg(maxWidth: Int, quality: Int): ByteArray {
        val source = captureScreenBitmap()
        val width = minOf(maxWidth, source.width).coerceAtLeast(1)
        val height = (source.height.toLong() * width / source.width).toInt().coerceAtLeast(1)
        val scaled = if (width == source.width) source else Bitmap.createScaledBitmap(source, width, height, true)
        return encodeBitmap(source, scaled, "jpeg", quality)
    }

    fun screenshot(): ByteArray =
        screenshotImage("png", MAX_SCREENSHOT_EDGE, 100)

    /** Crops a screen region (in screen pixels) into a JPEG frame for visual detection. */
    fun screenshotCrop(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        maxEdge: Int = 900,
        quality: Int = 70
    ): ByteArray {
        val source = captureScreenBitmap()
        val l = left.coerceIn(0, source.width - 1)
        val t = top.coerceIn(0, source.height - 1)
        val r = right.coerceIn(l + 1, source.width)
        val b = bottom.coerceIn(t + 1, source.height)
        val crop = try {
            Bitmap.createBitmap(source, l, t, r - l, b - t)
        } finally {
            source.recycle()
        }
        val longest = maxOf(crop.width, crop.height)
        val scaled = if (longest <= maxEdge) {
            crop
        } else {
            val scale = maxEdge.toFloat() / longest
            Bitmap.createScaledBitmap(
                crop,
                (crop.width * scale).toInt().coerceAtLeast(1),
                (crop.height * scale).toInt().coerceAtLeast(1),
                true
            )
        }
        return encodeBitmap(crop, scaled, "jpeg", quality)
    }


    private fun parseUiNodes(xml: String): JSONArray {
        if (!xml.contains("<hierarchy")) {
            throw IllegalStateException("Unable to read Android UI hierarchy")
        }

        val result = JSONArray()
        val nodePattern = Regex("<node\\s+([^>]*?)/?>")
        val attributePattern = Regex("([A-Za-z_-]+)=\"([^\"]*)\"")

        for (match in nodePattern.findAll(xml)) {
            if (result.length() >= MAX_UI_NODES) break
            val attrs = attributePattern.findAll(match.groupValues[1])
                .associate { it.groupValues[1] to decodeXml(it.groupValues[2]) }
            val text = attrs["text"].orEmpty()
            val desc = attrs["content-desc"].orEmpty()
            val resource = attrs["resource-id"].orEmpty()
            val clickable = attrs["clickable"] == "true"
            val longClickable = attrs["long-clickable"] == "true"
            val scrollable = attrs["scrollable"] == "true"
            if (text.isBlank() && desc.isBlank() && resource.isBlank() &&
                !clickable && !longClickable && !scrollable
            ) {
                continue
            }
            result.put(
                JSONObject()
                    .put("text", text)
                    .put("contentDescription", desc)
                    .put("resourceId", resource)
                    .put("className", attrs["class"].orEmpty())
                    .put("clickable", clickable)
                    .put("longClickable", longClickable)
                    .put("scrollable", scrollable)
                    .put("enabled", attrs["enabled"] != "false")
                    .put("checked", attrs["checked"] == "true")
                    .put("selected", attrs["selected"] == "true")
                    .put("bounds", attrs["bounds"].orEmpty())
            )
        }
        return result
    }

    private fun decodeXml(value: String): String {
        if (!value.contains('&')) return value
        val named = Regex("&(amp|lt|gt|quot|apos);")
        val numeric = Regex("&#(\\d+);")
        val hexNumeric = Regex("&#x([0-9a-fA-F]+);")
        var decoded = named.replace(value) {
            when (it.groupValues[1]) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                else -> "'"
            }
        }
        decoded = numeric.replace(decoded) {
            it.groupValues[1].toInt().toChar().toString()
        }
        decoded = hexNumeric.replace(decoded) {
            it.groupValues[1].toInt(16).toChar().toString()
        }
        return decoded
    }

    fun inspectUi(): JSONArray = parseUiNodes(uiHierarchy())

    fun findAndTapUi(query: String): JSONObject {
        require(query.isNotBlank()) { "query must not be empty" }

        val nodes = inspectUi()
        val target = query.trim().lowercase()
        val boundsPattern = Regex("\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]")

        val candidates = (0 until nodes.length()).mapNotNull { index ->
            val node = nodes.getJSONObject(index)
            val text = node.optString("text")
            val desc = node.optString("contentDescription")
            val resource = node.optString("resourceId")
            val matchValue = listOf(text, desc, resource).joinToString(" ").lowercase()
            if (!matchValue.contains(target) || !node.optBoolean("enabled", true)) {
                return@mapNotNull null
            }
            val bounds = boundsPattern.find(node.optString("bounds")) ?: return@mapNotNull null
            val left = bounds.groupValues[1].toInt()
            val top = bounds.groupValues[2].toInt()
            val right = bounds.groupValues[3].toInt()
            val bottom = bounds.groupValues[4].toInt()
            if (right <= left || bottom <= top) return@mapNotNull null

            val score = (if (node.optBoolean("clickable")) 4 else 0) +
                (if (text.equals(query, true) ||
                    desc.equals(query, true) ||
                    resource.endsWith("/$query", ignoreCase = true)
                ) 8 else 0)
            Triple(node, intArrayOf(left, top, right, bottom), score)
        }.sortedByDescending { it.third }.firstOrNull()
            ?: throw IllegalArgumentException("No visible UI element matched: $query")

        val node = candidates.first
        val bounds = candidates.second
        val centerX = (bounds[0] + bounds[2]) / 2
        val centerY = (bounds[1] + bounds[3]) / 2

        tap(centerX.toString(), centerY.toString())

        return JSONObject()
            .put("matchedText", node.optString("text"))
            .put("contentDescription", node.optString("contentDescription"))
            .put("resourceId", node.optString("resourceId"))
            .put("bounds", node.optString("bounds"))
            .put("tapX", centerX.toString())
            .put("tapY", centerY.toString())
    }

    fun waitForUiText(query: String, timeoutMs: Long): JSONObject {
        require(timeoutMs in 0L..30_000L) { "timeout_ms must be between 0 and 30000" }
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            val nodes = inspectUi()
            for (i in 0 until nodes.length()) {
                val node = nodes.getJSONObject(i)
                val value = (node.optString("text") + " " +
                    node.optString("contentDescription") + " " +
                    node.optString("resourceId"))
                if (value.contains(query, ignoreCase = true)) {
                    return JSONObject().put("found", true).put("element", node)
                }
            }
            if (SystemClock.elapsedRealtime() < deadline) Thread.sleep(400)
        } while (SystemClock.elapsedRealtime() < deadline)
        return JSONObject().put("found", false).put("query", query)
    }

    fun close() {
    }

    private data class CommandResult(
        val stdout: ByteArray,
        val stderr: ByteArray
    )

    companion object {
        private const val TAG = "DroidIME-Bridge"
        private const val MAX_SCREENSHOT_EDGE = 1500
        private const val DEFAULT_SCREENSHOT_EDGE = 1080
        private const val DEFAULT_SCREENSHOT_QUALITY = 70
        private const val MAX_UI_NODES = 250
        private const val TAP_HOLD_MILLIS = 40L
        private const val SWIPE_STEPS = 12
        private const val DRAG_STEPS = 10
        private const val INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT = 1
        private const val COMMAND_TIMEOUT_SECONDS = 15L
        private const val INSTALL_TIMEOUT_SECONDS = 120L
        private const val COMMAND_STREAM_JOIN_MILLIS = 1000L
    }
}
