package com.tulipskun.droidime

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Turns a screen bitmap into text, so a canvas game that exposes no
 * accessibility nodes can still be read as data instead of a picture.
 *
 * Runs ML Kit's bundled Latin OCR model on the device. Results are reported in
 * device pixels so they line up with `tap`; the caller can pass a smaller
 * [maxEdge] crop for speed and the coordinates are still absolute.
 */
class ScreenReader {

    data class Word(
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val centreX: Int get() = (left + right) / 2
        val centreY: Int get() = (top + bottom) / 2

        fun toJson(): JSONObject = JSONObject()
            .put("text", text)
            .put("x", centreX)
            .put("y", centreY)
            .put("left", left)
            .put("top", top)
            .put("right", right)
            .put("bottom", bottom)
    }

    /**
     * Recognises [bitmap] and returns words grouped by line. Coordinates are
     * scaled by [scale] because OCR runs on the (possibly downscaled) bitmap
     * while the caller taps in device pixels.
     */
    fun read(bitmap: Bitmap, scale: Float = 1f, minConfidence: Float = 0.0f): List<Word> {
        val recognizer = com.google.mlkit.vision.text.TextRecognition
            .getClient(com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val image = com.google.mlkit.vision.common.InputImage.fromBitmap(bitmap, 0)
            var words: List<Word> = emptyList()
            var error: Throwable? = null
            val latch = CountDownLatch(1)

            recognizer.process(image)
                .addOnSuccessListener { text ->
                    words = collect(text, scale, minConfidence)
                    latch.countDown()
                }
                .addOnFailureListener { failure ->
                    error = failure
                    latch.countDown()
                }

            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw IllegalStateException("OCR timed out")
            }
            error?.let { throw IllegalStateException("OCR failed: " + it.message, it) }
            return words
        } finally {
            recognizer.close()
        }
    }

    private fun collect(
        text: com.google.mlkit.vision.text.Text,
        scale: Float,
        minConfidence: Float
    ): List<Word> {
        val out = ArrayList<Word>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                for (element in line.elements) {
                    val value = element.text.trim()
                    if (value.isEmpty()) continue
                    val box = element.boundingBox ?: continue
                    out.add(
                        Word(
                            text = value,
                            left = (box.left * scale).toInt(),
                            top = (box.top * scale).toInt(),
                            right = (box.right * scale).toInt(),
                            bottom = (box.bottom * scale).toInt()
                        )
                    )
                }
            }
        }
        return out
    }

    companion object {
        /** JSON for one line of text: the joined words plus the line's bounds. */
        fun toJson(words: List<Word>): JSONArray {
            val array = JSONArray()
            for (word in words) array.put(word.toJson())
            return array
        }

        /** Groups words that share a vertical band into readable lines. */
        fun lines(words: List<Word>, tolerance: Int = 18): List<JSONObject> {
            val sorted = words.sortedWith(compareBy({ it.top }, { it.left }))
            val rows = ArrayList<MutableList<Word>>()
            for (word in sorted) {
                val row = rows.lastOrNull()
                if (row != null && kotlin.math.abs(row.first().centreY - word.centreY) <= tolerance) {
                    row.add(word)
                } else {
                    rows.add(mutableListOf(word))
                }
            }
            return rows.map { row ->
                val ordered = row.sortedBy { it.left }
                JSONObject()
                    .put("text", ordered.joinToString(" ") { it.text })
                    .put("x", ordered.first().left)
                    .put("y", ordered.minOf { it.top })
                    .put("right", ordered.maxOf { it.right })
                    .put("bottom", ordered.maxOf { it.bottom })
            }
        }
    }
}
