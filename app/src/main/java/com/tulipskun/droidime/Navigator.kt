package com.tulipskun.droidime

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Walks toward a minimap marker with closed-loop position feedback and stuck
 * recovery. Each step locates the player arrow and marker, pushes the joystick
 * for a short burst, and verifies progress. When progress stalls it asks
 * Gemini Decision 2 for an avoidance maneuver (sidestep or camera turn).
 */
object Navigator {
    fun navigate(
        bridge: ShizukuBridge,
        apiKey: String,
        playerTarget: String,
        markerTarget: String,
        region: IntArray?,
        maxSteps: Int,
        timeoutMs: Long,
        stopDistance: Int,
        holdMs: Long
    ): JSONObject {
        val (screenWidth, screenHeight) = bridge.screenDimensions()
        val minimapRegion = region ?: intArrayOf(
            (screenWidth * 0.06f).toInt(),
            (screenHeight * 0.04f).toInt(),
            (screenWidth * 0.14f).toInt(),
            (screenHeight * 0.26f).toInt()
        )
        // Measured on-device: joystick base ring center sits at fractions
        // (0.217, 0.772). Starting off-center biases drag direction.
        val joystickX = (screenWidth * 0.217f).toInt()
        val joystickY = (screenHeight * 0.772f).toInt()
        val joystickRadius = (minOf(screenWidth, screenHeight) * 0.16f).toInt()
        val cameraY = (screenHeight * 0.42f).toInt()
        val trace = JSONArray()
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs

        var arrow = VisionLocator.locate(
            bridge, apiKey, playerTarget, minimapRegion, 3, true
        )
        if (!arrow.optBoolean("found")) {
            arrow = VisionLocator.locate(
                bridge, apiKey, playerTarget, minimapRegion, 4, true
            )
        }
        if (!arrow.optBoolean("found")) {
            return JSONObject()
                .put("status", "player_not_found")
                .put("steps", 0)
                .put("trace", trace)
        }
        var arrowX = arrow.getInt("x")
        var arrowY = arrow.getInt("y")
        var previousDistance = Int.MAX_VALUE
        var noProgressCount = 0
        var steps = 0
        var marker = JSONObject()
        var finalDistance = Int.MAX_VALUE

        while (steps < maxSteps && android.os.SystemClock.elapsedRealtime() < deadline) {
            steps++
            marker = VisionLocator.locate(
                bridge, apiKey, markerTarget, minimapRegion, 3, true
            )
            if (!marker.optBoolean("found")) {
                // Retry once with a finer grid, then rotate the camera and scan again.
                marker = VisionLocator.locate(
                    bridge, apiKey, markerTarget, minimapRegion, 4, true
                )
            }
            if (!marker.optBoolean("found")) {
                for (attempt in 0 until 2) {
                    val rotateRight = attempt == 0
                    val x1 = (screenWidth * if (rotateRight) 0.75f else 0.54f).toInt()
                    val x2 = (screenWidth * if (rotateRight) 0.58f else 0.71f).toInt()
                    bridge.swipe(x1.toString(), cameraY.toString(), x2.toString(), cameraY.toString(), 320L)
                    marker = VisionLocator.locate(
                        bridge, apiKey, markerTarget, minimapRegion, 4, true
                    )
                    trace.put(
                        JSONObject()
                            .put("step", steps)
                            .put("action", "scan_marker")
                            .put("rotate", if (rotateRight) "right" else "left")
                            .put("found", marker.optBoolean("found"))
                    )
                    if (marker.optBoolean("found")) break
                }
            }
            if (!marker.optBoolean("found")) {
                trace.put(
                    JSONObject()
                        .put("step", steps)
                        .put("action", "marker_lost")
                )
                break
            }
            val markerX = marker.getInt("x")
            val markerY = marker.getInt("y")
            val dx = markerX - arrowX
            val dy = markerY - arrowY
            val distance = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toInt()
            finalDistance = distance
            val markerBounds = marker.optJSONArray("bounds")
            val closeByCell = markerBounds != null &&
                markerBounds.length() == 4 &&
                arrowX in markerBounds.getInt(0)..markerBounds.getInt(2) &&
                arrowY in markerBounds.getInt(1)..markerBounds.getInt(3)
            if (distance <= stopDistance || closeByCell) {
                trace.put(
                    JSONObject()
                        .put("step", steps)
                        .put("action", "reached")
                        .put("distance", distance)
                )
                return JSONObject()
                    .put("status", "reached")
                    .put("steps", steps)
                    .put("distance", distance)
                    .put("marker", marker)
                    .put("trace", trace)
            }

            val madeProgress = previousDistance == Int.MAX_VALUE ||
                distance <= previousDistance - 2
            if (madeProgress) {
                noProgressCount = 0
                val heading = playerHeading(bridge, apiKey, minimapRegion)
                val (hx, hy) = headingVector(heading)
                // Map-vector -> camera-relative joystick vector.
                val forward = dx * hx + dy * hy
                val right = dx * (-hy) + dy * hx
                val moveX = right.toInt()
                val moveY = (-forward).toInt()
                moveDirection(bridge, moveX, moveY, joystickX, joystickY, joystickRadius, holdMs)
                trace.put(
                    JSONObject()
                        .put("step", steps)
                        .put("action", "move")
                        .put("distance_before", previousDistance.takeIf { it != Int.MAX_VALUE })
                        .put("distance", distance)
                        .put("dx", dx)
                        .put("dy", dy)
                        .put("heading", heading)
                        .put("move_x", moveX)
                        .put("move_y", moveY)
                )
                previousDistance = distance
            } else {
                noProgressCount++
                val avoid = chooseAvoidance(bridge, apiKey)
                val action = avoid.optString("action", "right")
                trace.put(
                    JSONObject()
                        .put("step", steps)
                        .put("action", "stuck")
                        .put("avoid", action)
                        .put("avoid_confidence", avoid.optDouble("confidence", 0.0))
                        .put("distance", distance)
                )
                if (action == "rotate_left" || action == "rotate_right") {
                    val x1: Int
                    val x2: Int
                    if (action == "rotate_left") {
                        x1 = (screenWidth * 0.54f).toInt()
                        x2 = (screenWidth * 0.71f).toInt()
                    } else {
                        x1 = (screenWidth * 0.75f).toInt()
                        x2 = (screenWidth * 0.58f).toInt()
                    }
                    bridge.swipe(x1.toString(), cameraY.toString(), x2.toString(), cameraY.toString(), 320L)
                } else {
                    val (vx, vy) = when (action) {
                        "left" -> -1 to 0
                        "right" -> 1 to 0
                        "back" -> 0 to 1
                        else -> 0 to -1
                    }
                    moveDirection(
                        bridge, vx, vy, joystickX, joystickY, joystickRadius,
                        holdMs.coerceAtLeast(700L) * 2
                    )
                }
                // Re-anchor the player arrow after an avoidance maneuver.
                val refreshedArrow = VisionLocator.locate(
                    bridge, apiKey, playerTarget, minimapRegion, 3, true
                )
                if (refreshedArrow.optBoolean("found")) {
                    arrowX = refreshedArrow.getInt("x")
                    arrowY = refreshedArrow.getInt("y")
                }
                if (noProgressCount >= 4) {
                    // Force a different side-step if Decision keeps suggesting the same blocked move.
                    val fallback = if (action == "left") "right" else "left"
                    val (vx, vy) = if (fallback == "left") -1 to 0 else 1 to 0
                    moveDirection(bridge, vx, vy, joystickX, joystickY, joystickRadius, 1600L)
                    noProgressCount = 0
                }
                previousDistance = Int.MAX_VALUE
            }
        }

        val status = if (android.os.SystemClock.elapsedRealtime() >= deadline) "timeout" else "max_steps"
        return JSONObject()
            .put("status", status)
            .put("steps", steps)
            .put("distance", finalDistance.takeIf { it != Int.MAX_VALUE })
            .put("marker", marker)
            .put("trace", trace)
    }

    private fun moveDirection(
        bridge: ShizukuBridge,
        dx: Int,
        dy: Int,
        joystickX: Int,
        joystickY: Int,
        radius: Int,
        holdMs: Long
    ) {
        val length = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).coerceAtLeast(1.0)
        val (screenWidth, screenHeight) = bridge.screenDimensions()
        val ux = dx / length
        val uy = dy / length
        val endX = (joystickX + ux * radius).toInt().coerceIn(0, screenWidth - 1)
        val endY = (joystickY + uy * radius).toInt().coerceIn(0, screenHeight - 1)
        val points = JSONArray()
            .put(JSONObject().put("x", joystickX).put("y", joystickY).put("delay_ms", 0))
            .put(JSONObject().put("x", endX).put("y", endY).put("delay_ms", 60))
        bridge.gesture(points, holdMs)
    }

    private fun playerHeading(
        bridge: ShizukuBridge,
        apiKey: String,
        region: IntArray
    ): String {
        return try {
            val frame = bridge.screenshotCrop(
                region[0],
                region[1],
                region[0] + region[2],
                region[1] + region[3],
                400,
                70
            )
            val response = DecisionApi.post(
                apiKey,
                JSONObject()
                    .put("model", DecisionApi.MODEL)
                    .put(
                        "input",
                        JSONArray()
                            .put(JSONObject().put("type", "text").put("text", "Circular minimap of an Android game."))
                            .put(
                                JSONObject()
                                    .put("type", "image")
                                    .put("data", Base64.encodeToString(frame, Base64.NO_WRAP))
                                    .put("mime_type", "image/jpeg")
                                    .put("resolution", "low")
                            )
                    )
                    .put(
                        "questions",
                        JSONObject().put(
                            "facing",
                            JSONObject()
                                .put("type", "choice")
                                .put(
                                    "instructions",
                                    "Which direction is the blue triangular player arrow pointing on the minimap?"
                                )
                                .put(
                                    "criteria",
                                    JSONObject()
                                        .put("up", "pointing up")
                                        .put("down", "pointing down")
                                        .put("left", "pointing left")
                                        .put("right", "pointing right")
                                        .put("up_left", "pointing up-left")
                                        .put("up_right", "pointing up-right")
                                        .put("down_left", "pointing down-left")
                                        .put("down_right", "pointing down-right")
                                )
                        )
                    )
            )
            response.getJSONObject("answers")
                .getJSONObject("facing")
                .optString("choice", "up")
        } catch (error: Throwable) {
            Log.w("DroidIME-Navigator", "heading decision failed", error)
            "up"
        }
    }

    private fun headingVector(heading: String): Pair<Double, Double> =
        when (heading) {
            "right" -> 1.0 to 0.0
            "down" -> 0.0 to 1.0
            "left" -> -1.0 to 0.0
            "up_right" -> 0.7071 to -0.7071
            "up_left" -> -0.7071 to -0.7071
            "down_right" -> 0.7071 to 0.7071
            "down_left" -> -0.7071 to 0.7071
            else -> 0.0 to -1.0
        }

    private fun chooseAvoidance(bridge: ShizukuBridge, apiKey: String): JSONObject {
        return try {
            val frame = bridge.screenshotImage("jpeg", 1080, 70)
            val questions = JSONObject()
                .put(
                    "blocked",
                    JSONObject()
                        .put("type", "noul")
                        .put(
                            "instructions",
                            "Is the player character blocked by a wall, crate, or obstacle while trying to move?"
                        )
                )
                .put(
                    "avoid",
                    JSONObject()
                        .put("type", "choice")
                        .put(
                            "instructions",
                            "The character is trying to walk toward a tracked treasure marker but is stuck " +
                                "against an obstacle. Choose the best immediate maneuver to get around it. " +
                                "Prefer sidestepping left or right if a wall/crate blocks the path; use a camera " +
                                "rotation only when the way forward is unclear."
                        )
                        .put(
                            "criteria",
                            JSONObject()
                                .put("left", "Sidestep or move toward the left of the screen.")
                                .put("right", "Sidestep or move toward the right of the screen.")
                                .put("back", "Move backward / away from the obstacle to find space.")
                                .put("rotate_left", "Rotate the camera left to reveal another path.")
                                .put("rotate_right", "Rotate the camera right to reveal another path.")
                        )
                )
            val response = DecisionApi.post(
                apiKey,
                JSONObject()
                    .put("model", DecisionApi.MODEL)
                    .put(
                        "input",
                        JSONArray()
                            .put(JSONObject().put("type", "text").put("text", "Android game navigation, camera view."))
                            .put(
                                JSONObject()
                                    .put("type", "image")
                                    .put("data", Base64.encodeToString(frame, Base64.NO_WRAP))
                                    .put("mime_type", "image/jpeg")
                                    .put("resolution", "low")
                            )
                    )
                    .put("questions", questions)
            )
            val answers = response.getJSONObject("answers")
            val choice = answers.getJSONObject("avoid")
            JSONObject()
                .put("action", choice.optString("choice", "right"))
                .put("confidence", choice.optDouble("confidence", 0.0))
        } catch (error: Throwable) {
            Log.w("DroidIME-Navigator", "avoidance decision failed", error)
            JSONObject().put("action", "right").put("confidence", 0.0)
        }
    }
}
