package com.tulipskun.droidime

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Shared HTTP client for Gemini Decision 2 (v1beta Decisions API). */
object DecisionApi {
    const val MODEL = "gemini-decision-2"
    private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/decisions"

    fun post(apiKey: String, body: JSONObject): JSONObject {
        val connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20000
            readTimeout = 45000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        try {
            connection.outputStream.use {
                it.write(body.toString().toByteArray(Charsets.UTF_8))
            }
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
}
