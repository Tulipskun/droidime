package com.tulipskun.droidime

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Plays a game on this device without showing the MCP endpoint to a model.
 *
 * Each step takes a screenshot, asks Gemini Decision 2 a fixed set of questions,
 * and feeds the winning answers to ShizukuBridge as joystick and button input.
 * The model returns probabilities only; all acting stays local.
 */
class GameAgent(
    private val context: Context,
    private val bridge: ShizukuBridge,
    private val apiKey: String
) {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    @Volatile private var status = "Stopped"
    @Volatile private var steps = 0
    @Volatile private var lastDecision = ""

    fun status(): String = status
    fun stepCount(): Int = steps

    @Synchronized
    fun start(maxSteps: Int) {
        if (running.get()) return
        running.set(true)
        steps = 0
        status = "Starting"

        thread = Thread {
            try {
                play(maxSteps)
                status = "Finished after $steps steps"
            } catch (error: Throwable) {
                Log.e(TAG, "game agent stopped", error)
                status = "Stopped: " + (error.message ?: error.javaClass.simpleName)
            } finally {
                running.set(false)
                saveTrace()
            }
        }.also { it.start() }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        thread?.interrupt()
        thread = null
        status = "Stopped"
    }

    fun isRunning(): Boolean = running.get()

    private fun play(maxSteps: Int) {
        val (width, height) = bridge.screenDimensions()
        val (jumpX, jumpY) = jumpButton(width, height)
        val (dashX, dashY) = dashButton(width, height)
        val trace = JSONArray()

        while (running.get() && steps < maxSteps) {
            val frame = bridge.screenshot()
            val decision = decide(frame, width, height)
            steps++
            lastDecision = formatDecision(decision)
            status = lastDecision
            trace.put(decision)

            val direction = decision.optString("direction")
            val confidence = decision.optDouble("directionConfidence", 0.0)
            if (direction != "stay" && confidence >= MIN_DIRECTION_CONFIDENCE) {
                bridge.gesture(joystickPoints(width, height, direction))
            }
            if (decision.optDouble("jump", 0.0) >= JUMP_THRESHOLD) {
                bridge.tap(jumpX.toString(), jumpY.toString())
            }
            if (decision.optDouble("dash", 0.0) >= DASH_THRESHOLD) {
                bridge.tap(dashX.toString(), dashY.toString())
            }

            Thread.sleep(LOOP_DELAY_MILLIS)
        }

        if (trace.length() > 0) lastTrace = trace
    }

    private fun decide(frame: ByteArray, width: Int, height: Int): JSONObject {
        val input = JSONArray()
            .put(
                JSONObject()
                    .put("type", "text")
                    .put(
                        "text",
                        "Game: Assume It's a Game on Android. Goal: collect golden star shards. " +
                            "Screen: ${width}x$height pixels. The image is the current frame."
                    )
            )
            .put(
                JSONObject()
                    .put("type", "image")
                    .put("data", Base64.encodeToString(frame, Base64.NO_WRAP))
                    .put("mime_type", "image/png")
                    .put("resolution", "low")
            )

        val questions = JSONObject()
            .put(
                "direction",
                JSONObject()
                    .put("type", "choice")
                    .put(
                        "instructions",
                        "This is one frame of a third-person Android game. The agent wants to " +
                            "collect golden star shards and make progress. Which direction should " +
                            "the joystick be pushed for the next short step? Pick the option that " +
                            "best moves the agent toward the nearest reachable goal while avoiding hazards."
                    )
                    .put(
                        "criteria",
                        JSONObject()
                            .put("forward", "Move toward the top of the screen: walking or climbing toward the goal.")
                            .put("back", "Move toward the bottom of the screen: retreat or back away.")
                            .put("left", "Move toward the left edge of the screen.")
                            .put("right", "Move toward the right edge of the screen.")
                            .put("stay", "No movement is better right now: wait or line up a jump.")
                    )
            )
            .put(
                "jump",
                JSONObject()
                    .put("type", "noul")
                    .put(
                        "instructions",
                        "Should the jump button be pressed in this step? Answer yes only when a " +
                            "jump would help cross a gap, climb an obstacle, or reach something above."
                    )
            )
            .put(
                "dash",
                JSONObject()
                    .put("type", "noul")
                    .put(
                        "instructions",
                        "Should the dash button be pressed in this step? Answer yes only when a " +
                            "burst of speed is safe and useful, not when it would run into a hazard."
                    )
            )

        val response = postDecision(
            JSONObject()
                .put("model", DECISION_MODEL)
                .put("input", input)
                .put("questions", questions)
        )

        val answers = response.getJSONObject("answers")
        val direction = answers.getJSONObject("direction")
        return JSONObject()
            .put("step", steps + 1)
            .put("direction", direction.optString("choice", "stay"))
            .put("directionConfidence", direction.optDouble("confidence", 0.0))
            .put("jump", answers.getJSONObject("jump").optDouble("noul", 0.0))
            .put("dash", answers.getJSONObject("dash").optDouble("noul", 0.0))
            .put(
                "tokens",
                response.optJSONObject("usage")?.optInt("total_tokens", 0) ?: 0
            )
    }

    private fun postDecision(body: JSONObject): JSONObject {
        val connection = (URL(DECISION_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20000
            readTimeout = 45000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            val text = String(bytes, Charsets.UTF_8)
            if (status !in 200..299) {
                throw IllegalStateException("Decision API HTTP $status: " + text.take(300))
            }
            return JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }

    private fun formatDecision(decision: JSONObject): String =
        "step=" + decision.optInt("step") +
            " direction=" + decision.optString("direction") +
            " (" + String.format("%.2f", decision.optDouble("directionConfidence")) + ")" +
            " jump=" + String.format("%.2f", decision.optDouble("jump")) +
            " dash=" + String.format("%.2f", decision.optDouble("dash"))

    private fun joystickPoints(width: Int, height: Int, direction: String): JSONArray {
        val centerX = (width * 0.115f).toInt()
        val centerY = (height * 0.76f).toInt()
        val radius = (minOf(width, height) * 0.12f).toInt()
        val (dx, dy) = when (direction) {
            "forward" -> 0 to -1
            "back" -> 0 to 1
            "left" -> -1 to 0
            "right" -> 1 to 0
            else -> return JSONArray()
        }
        val edgeX = (centerX + dx * radius).coerceIn(0, width - 1)
        val edgeY = (centerY + dy * radius).coerceIn(0, height - 1)

        return JSONArray()
            .put(JSONObject().put("x", centerX).put("y", centerY).put("delay_ms", 0))
            .put(JSONObject().put("x", edgeX).put("y", edgeY).put("delay_ms", 40))
            .put(JSONObject().put("x", edgeX).put("y", edgeY).put("delay_ms", 80))
            .put(JSONObject().put("x", edgeX).put("y", edgeY).put("delay_ms", 80))
    }

    private fun jumpButton(width: Int, height: Int): Pair<Int, Int> =
        (width * 0.912f).toInt() to (height * 0.785f).toInt()

    private fun dashButton(width: Int, height: Int): Pair<Int, Int> =
        (width * 0.808f).toInt() to (height * 0.875f).toInt()

    /**
     * Writes the last run next to the crash logs, so a short run that was not
     * watched from the settings screen can still be inspected afterwards.
     */
    private fun saveTrace() {
        val trace = lastTrace ?: return
        try {
            val name = "game-agent-" + System.currentTimeMillis() + ".json"
            val text = trace.toString(2)
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DroidIME")
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    values
                ) ?: return
                context.contentResolver.openOutputStream(uri)?.use {
                    it.write(text.toByteArray(Charsets.UTF_8))
                }
            } else {
                val dir = File(context.getExternalFilesDir(null), "game-agent")
                dir.mkdirs()
                FileOutputStream(File(dir, name)).use {
                    it.write(text.toByteArray(Charsets.UTF_8))
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "could not save game trace", error)
        }
    }

    companion object {
        private const val TAG = "DroidIME-Agent"
        const val DECISION_MODEL = "gemini-decision-2"
        private const val DECISION_URL = "https://generativelanguage.googleapis.com/v1beta/decisions"
        private const val MIN_DIRECTION_CONFIDENCE = 0.55
        private const val JUMP_THRESHOLD = 0.60
        private const val DASH_THRESHOLD = 0.65
        private const val LOOP_DELAY_MILLIS = 250L

        @Volatile
        private var lastTrace: JSONArray? = null
    }
}
