package com.tulipskun.droidime

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** Grid-based visual object locator backed by Gemini Decision 2. */
object VisionLocator {
    fun locate(
        bridge: ShizukuBridge,
        apiKey: String,
        target: String,
        region: IntArray?,
        gridInput: Int,
        refine: Boolean
    ): JSONObject {
        val grid = gridInput.coerceIn(2, 6)
        val (screenWidth, screenHeight) = bridge.screenDimensions()
        var bounds = if (region != null && region.size >= 4) {
            val rx = region[0].coerceIn(0, screenWidth - 1)
            val ry = region[1].coerceIn(0, screenHeight - 1)
            val rw = region[2].coerceAtLeast(1)
            val rh = region[3].coerceAtLeast(1)
            intArrayOf(
                rx,
                ry,
                (rx + rw).coerceAtMost(screenWidth),
                (ry + rh).coerceAtMost(screenHeight)
            )
        } else {
            intArrayOf(0, 0, screenWidth, screenHeight)
        }
        var visible = 0.0
        var cellKey = ""
        var cellConfidence = 0.0
        var found = false
        val passes = if (refine) 2 else 1

        for (pass in 0 until passes) {
            val frame = if (pass == 0 && region == null) {
                bridge.screenshotImage("jpeg", 1080, 70)
            } else {
                bridge.screenshotCrop(bounds[0], bounds[1], bounds[2], bounds[3], 900, 70)
            }
            val width = bounds[2] - bounds[0]
            val height = bounds[3] - bounds[1]
            val criteria = JSONObject()
            for (row in 1..grid) {
                for (col in 1..grid) {
                    val x1 = bounds[0] + width * (col - 1) / grid
                    val x2 = bounds[0] + width * col / grid
                    val y1 = bounds[1] + height * (row - 1) / grid
                    val y2 = bounds[1] + height * row / grid
                    criteria.put(
                        "r${row}c$col",
                        "row $row from top, column $col from left (x $x1..$x2, y $y1..$y2)"
                    )
                }
            }
            val questions = JSONObject()
                .put(
                    "visible",
                    JSONObject()
                        .put("type", "noul")
                        .put(
                            "instructions",
                            "Is this target visible in the image: $target? " +
                                "Answer yes only when you can actually see it."
                        )
                )
                .put(
                    "cell",
                    JSONObject()
                        .put("type", "choice")
                        .put(
                            "instructions",
                            "The image is divided into a $grid x $grid grid. Rows are " +
                                "numbered top to bottom 1..$grid and columns left to right 1..$grid. " +
                                "Which single cell best contains the target: $target? Choose the cell " +
                                "that contains the target's center."
                        )
                        .put("criteria", criteria)
                )
            val response = DecisionApi.post(
                apiKey,
                JSONObject()
                    .put("model", DecisionApi.MODEL)
                    .put(
                        "input",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("type", "text")
                                    .put(
                                        "text",
                                        "Android screen region ${bounds[0]},${bounds[1]} " +
                                            "to ${bounds[2]},${bounds[3]}."
                                    )
                            )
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
            visible = answers.getJSONObject("visible").optDouble("noul", 0.0)
            val cell = answers.getJSONObject("cell")
            cellKey = cell.optString("choice", "")
            cellConfidence = cell.optDouble("confidence", 0.0)
            val match = Regex("r(\\d+)c(\\d+)").matchEntire(cellKey)
            if (match != null) {
                val row = match.groupValues[1].toInt() - 1
                val col = match.groupValues[2].toInt() - 1
                val x1 = bounds[0] + width * col / grid
                val x2 = bounds[0] + width * (col + 1) / grid
                val y1 = bounds[1] + height * row / grid
                val y2 = bounds[1] + height * (row + 1) / grid
                bounds = intArrayOf(x1, y1, x2, y2)
            }
            if (pass == passes - 1) {
                found = visible >= 0.5 ||
                    (visible >= 0.15 && cellConfidence >= 0.45)
            }
        }
        val centerX = (bounds[0] + bounds[2]) / 2
        val centerY = (bounds[1] + bounds[3]) / 2
        return JSONObject()
            .put("target", target)
            .put("found", found)
            .put("visible", visible)
            .put("x", centerX)
            .put("y", centerY)
            .put("bounds", JSONArray(listOf(bounds[0], bounds[1], bounds[2], bounds[3])))
            .put("cell", cellKey)
            .put("confidence", cellConfidence)
            .put("grid", grid)
    }
}
