package com.tulipskun.droidime

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

private const val STREAM_PATH = "/stream"
private const val HEALTHZ_PATH = "/healthz"
private const val SCREEN_PATH = "/screen"
private const val TOOL_PATH = "/tool"

/** A stream frame is smaller than a tool's picture: many of them are sent. */
private const val STREAM_WIDTH = 540
private const val STREAM_QUALITY = 60

/** The video stream's path, beside the picture one. */
private const val VIDEO_PATH = "/stream.h264"

/** A packet that cannot be written within eight of them is a packet dropped. */
private const val VIDEO_QUEUE_DEPTH = 8
private const val VIDEO_POLL_MILLIS = 200L

/** How fast a live frame may leave, and how often to look for a new one. */
private const val LIVE_MIN_GAP_MILLIS = 60L
private const val LIVE_IDLE_MILLIS = 10L

class McpServer(
    private val port: Int,
    private val executor: ShizukuBridge,
    private val endpointPath: String
) {
    private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var gameAgent: GameAgent? = null

    @Synchronized
    fun start() {
        if (running) return

        val socket = ServerSocket(port, 50, InetAddress.getByName("0.0.0.0"))
        serverSocket = socket
        running = true

        Thread {
            try {
                while (running) {
                    val client = socket.accept()
                    Thread { handle(client) }.start()
                }
            } catch (_: Throwable) {
            } finally {
                running = false
            }
        }.start()
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Throwable) {}
        gameAgent?.stop()
        gameAgent = null
        executor.close()
    }

    internal fun handle(socket: Socket) {
        socket.use { s ->
            val output = BufferedOutputStream(s.getOutputStream())

            try {
                // Idle keep-alive connections are dropped instead of pinning a thread.
                s.soTimeout = KEEP_ALIVE_TIMEOUT_MILLIS
                val input = BufferedInputStream(s.getInputStream())
                var firstRequest = true

                // Serve at least the first request even when a caller drives handle()
                // directly, then keep serving while the server is running.
                while (running || firstRequest) {
                    firstRequest = false
                    val requestLine = readLine(input) ?: return
                    if (requestLine.isBlank()) continue

                    val parts = requestLine.split(" ")

                    if (parts.size < 2) {
                        writeResponse(output, 400, "application/json", error(null, -32600, "Invalid HTTP request"))
                        return
                    }

                    val method = parts[0]
                    val path = parts[1].substringBefore('?')
                    val headers = readHeaders(input)
                    val keepAlive = headers["connection"]?.lowercase()?.contains("keep-alive") == true

                    // A picture stream, for a pane that wants to watch instead of
                    // asking again and again. One screenshot per request costs a
                    // whole round trip per frame; a multipart stream spends that
                    // once and then sends frames as fast as the phone can take
                    // them, which is what "see the screen" means.
                    if (path == endpointPath + STREAM_PATH) {
                        streamPictures(output)
                        return
                    }

                    if (path == endpointPath + VIDEO_PATH) {
                        streamVideo(output)
                        return
                    }

                    val isHealthz = path == endpointPath + HEALTHZ_PATH
                    val isScreen = path == endpointPath + SCREEN_PATH
                    val isTool = path == endpointPath + TOOL_PATH
                    val isMcp = path == endpointPath

                    if (!isMcp && !isHealthz && !isScreen && !isTool) {
                        writeResponse(output, 404, "application/json", error(null, -32601, "Not found"), keepAlive = keepAlive)
                        if (keepAlive) continue else return
                    }

                    if (method == "OPTIONS") {
                        writeResponse(output, 204, null, null, cors = true, keepAlive = keepAlive)
                        if (keepAlive) continue else return
                    }

                    if (isHealthz) {
                        if (method != "GET") {
                            writeResponse(output, 405, "application/json", error(null, -32601, "Method not allowed"), cors = true, keepAlive = keepAlive)
                        } else {
                            val device = endpointPath.trimStart('/')
                            val body = JSONObject().put("ok", true).put("device", device).toString()
                            writeResponse(output, 200, "application/json", body, cors = true, keepAlive = keepAlive)
                        }
                        if (keepAlive) continue else return
                    }

                    if (isScreen) {
                        if (method != "GET") {
                            writeResponse(output, 405, "application/json", error(null, -32601, "Method not allowed"), cors = true, keepAlive = keepAlive)
                        } else {
                            try {
                                val png = executor.screenshot()
                                if (png.isEmpty()) {
                                    writeResponse(output, 503, "application/json", error(null, -32603, "Screenshot unavailable"), cors = true, keepAlive = keepAlive)
                                } else {
                                    writeResponse(output, 200, "image/png", png, cors = true, keepAlive = keepAlive)
                                }
                            } catch (e: SecurityException) {
                                writeResponse(output, 403, "application/json", error(null, -32603, e.message ?: "Permission denied"), cors = true, keepAlive = keepAlive)
                            } catch (e: Throwable) {
                                writeResponse(output, 500, "application/json", error(null, -32603, e.message ?: "Screenshot unavailable"), cors = true, keepAlive = keepAlive)
                            }
                        }
                        if (keepAlive) continue else return
                    }

                    if (isTool) {
                        if (method != "POST") {
                            writeResponse(output, 405, "application/json", error(null, -32601, "Method not allowed"), cors = true, keepAlive = keepAlive)
                            if (keepAlive) continue else return
                        }
                        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                        if (contentLength < 0 || contentLength > MAX_BODY) throw ProtocolException("body too large", -32600)
                        val bodyBytes = if (contentLength > 0) readExactly(input, contentLength) else ByteArray(0)
                        try {
                            val req = try { JSONObject(String(bodyBytes, StandardCharsets.UTF_8)) } catch (e: org.json.JSONException) { throw ProtocolException(e.message ?: "invalid json", -32700) }
                            val name = req.optString("name").ifBlank { req.optString("tool") }
                            val id = req.opt("id")
                            if (name.isBlank()) {
                                writeResponse(output, 400, "application/json", error(id, -32602, "Missing tool name"), cors = true, keepAlive = keepAlive)
                            } else if (!ToolCatalog.hasTool(name)) {
                                throw ProtocolException("Unknown tool: $name", -32601)
                            } else {
                                val args = req.optJSONObject("arguments") ?: JSONObject()
                                val toolResult = callTool(name, args)
                                writeResponse(output, 200, "application/json", result(id, toolResult), cors = true, keepAlive = keepAlive)
                            }
                        } catch (e: ProtocolException) {
                            writeResponse(output, 400, "application/json", error(null, e.code, e.message ?: "Invalid tool request"), cors = true, keepAlive = keepAlive)
                        } catch (e: IllegalArgumentException) {
                            writeResponse(output, 400, "application/json", error(null, -32602, e.message ?: "Invalid tool request"), cors = true, keepAlive = keepAlive)
                        } catch (e: Throwable) {
                            writeResponse(output, 500, "application/json", error(null, -32603, e.message ?: "Tool execution failed"), cors = true, keepAlive = keepAlive)
                        }
                        if (keepAlive) continue else return
                    }

                    if (method != "POST") {
                        writeResponse(
                            output,
                            405,
                            "application/json",
                            error(null, -32601, "Method not allowed"),
                            cors = true,
                            keepAlive = keepAlive
                        )
                        if (keepAlive) continue else return
                    }

                    val origin = headers["origin"]
                    if (origin != null && origin != "null") {
                        writeResponse(
                            output,
                            403,
                            "application/json",
                            error(null, -32000, "Invalid Origin"),
                            cors = true,
                            keepAlive = keepAlive
                        )
                        if (keepAlive) continue else return
                    }

                    val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                    if (contentLength <= 0 || contentLength > MAX_BODY) {
                        writeResponse(
                            output,
                            400,
                            "application/json",
                            error(null, -32600, "Invalid Content-Length"),
                            cors = true,
                            keepAlive = keepAlive
                        )
                        if (keepAlive) continue else return
                    }

                    val request = JSONObject(
                        String(readExactly(input, contentLength), StandardCharsets.UTF_8)
                    )

                    val requestMethod = request.optString("method")

                    if (requestMethod.startsWith("notifications/")) {
                        writeResponse(output, 202, null, null, cors = true, keepAlive = keepAlive)
                        if (keepAlive) continue else return
                    }

                    val response = dispatch(request, headers)

                    writeResponse(
                        output,
                        200,
                        "application/json",
                        response.toString(),
                        cors = true,
                        keepAlive = keepAlive
                    )

                    if (!keepAlive) return
                }
            } catch (e: ProtocolException) {
                writeResponse(
                    output,
                    if (e.code == 401) 401 else 400,
                    "application/json",
                    error(
                        null,
                        if (e.code != 0) e.code else -32602,
                        e.message ?: "Protocol error",
                        e.data
                    ),
                    cors = true
                )
            } catch (e: Throwable) {
                writeResponse(
                    output,
                    500,
                    "application/json",
                    error(null, -32603, e.message ?: "Internal error"),
                    cors = true
                )
            }
        }
    }

    /**
     * Writes frames until the reader goes away.
     *
     * `multipart/x-mixed-replace` is the oldest browser trick there is and the
     * right one here: each part is a JPEG with its own length, so the reader
     * paints every part as it arrives and never asks for one. There is no rate
     * limit to tune — `screencap` takes about 200 ms, and that is the rate.
     */
    private fun streamPictures(output: BufferedOutputStream) {
        try {
            output.write(
                (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(StandardCharsets.US_ASCII)
            )
            output.flush()
            var sent = -1L
            var sentTotal = 0L
            var sentAt = System.currentTimeMillis()
            while (running) {
                // A projection hands over the display's own frames, tens of
                // milliseconds each; `screencap` costs about three quarters of a
                // second and is the rate only when nobody has agreed to share the
                // screen. Either way this is one loop, and the pane cannot tell.
                val live = ScreenStreamer.isRunning()
                val frame: ByteArray?
                if (live) {
                    val taken = ScreenStreamer.count.get()
                    if (taken == sent) {
                        Thread.sleep(LIVE_IDLE_MILLIS)
                        continue
                    }
                    sent = taken
                    frame = ScreenStreamer.latestJpeg()
                    if (frame == null) {
                        Thread.sleep(LIVE_IDLE_MILLIS)
                        continue
                    }
                    Thread.sleep(LIVE_MIN_GAP_MILLIS)
                } else {
                    frame = try {
                        executor.screenshotJpeg(STREAM_WIDTH, STREAM_QUALITY)
                    } catch (error: Throwable) {
                        Log.e("DroidIME-MCP", "stream frame failed", error)
                        break
                    }
                }
                output.write("--frame\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.write(
                    (
                        "Content-Type: image/jpeg\r\n" +
                            "Content-Length: " + frame.size + "\r\n\r\n"
                        ).toByteArray(StandardCharsets.US_ASCII)
                )
                output.write(frame)
                output.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.flush()
                sentTotal++
                if (sentTotal % 60L == 0L) {
                    val now = System.currentTimeMillis()
                    Log.i("DroidIME-MCP", "stream: 60 frames in " + (now - sentAt) + " ms")
                    sentAt = now
                }
            }
        } catch (_: Throwable) {
            // The reader closed the stream. That is how a stream ends, not a fault.
        }
    }

    /**
     * The screen as video: framed H.264 packets, sent as the phone makes them.
     *
     * This is the fast path. A picture a frame is a capture, a copy and a JPEG —
     * about a third of a second on this hardware — while the encoder is fed by the
     * display itself, so thirty packets a second is the encoder's business, not
     * this thread's. A reader that is slower than the encoder loses the oldest
     * packet rather than holding the encoder back, because a live picture that is
     * late is worth less than one that skips.
     */
    private fun streamVideo(output: BufferedOutputStream) {
        if (!ScreenVideo.isRunning()) {
            writeResponse(output, 409, "text/plain", "no projection")
            return
        }
        try {
            output.write(
                (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/x-droidime-h264\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(StandardCharsets.US_ASCII)
            )
            output.flush()
            val queue = ArrayBlockingQueue<ByteArray>(VIDEO_QUEUE_DEPTH)
            val listener: (ByteArray) -> Unit = { packet ->
                if (!queue.offer(packet)) {
                    queue.poll()
                    queue.offer(packet)
                }
            }
            ScreenVideo.addListener(listener)
            try {
                while (running && ScreenVideo.isRunning()) {
                    val packet = queue.poll(VIDEO_POLL_MILLIS, TimeUnit.MILLISECONDS) ?: continue
                    output.write(packet)
                    output.flush()
                }
            } finally {
                ScreenVideo.removeListener(listener)
            }
        } catch (_: Throwable) {
            // The reader closed the stream: that is the end of it, not a fault.
        }
    }

    private fun readHeaders(input: BufferedInputStream): Map<String, String> {
        val headers = linkedMapOf<String, String>()

        while (true) {
            val line = readLine(input) ?: throw ProtocolException("Unexpected end of headers")
            if (line.isEmpty()) break

            val index = line.indexOf(':')
            if (index > 0) {
                headers[line.substring(0, index).trim().lowercase()] =
                    line.substring(index + 1).trim()
            }
        }

        return headers
    }

    private fun validateProtocolHeader(headers: Map<String, String>) {
        val headerProtocol = headers["mcp-protocol-version"]
        if (headerProtocol !in SUPPORTED_PROTOCOL_VERSIONS) {
            throw ProtocolException(
                "Unsupported MCP protocol version: ${headerProtocol ?: "missing"}",
                UNSUPPORTED_PROTOCOL_VERSION,
                JSONObject()
                    .put("supported", JSONArray(SUPPORTED_PROTOCOL_VERSIONS))
                    .put("requested", headerProtocol ?: JSONObject.NULL)
            )
        }
    }

    private fun dispatch(
        request: JSONObject,
        headers: Map<String, String>
    ): JSONObject {
        val id = if (request.has("id")) request.opt("id") else JSONObject.NULL
        val method = request.optString("method")
        val params = request.optJSONObject("params") ?: JSONObject()

        return when (method) {
            "initialize" -> {
                val params = request.optJSONObject("params")
                    ?: throw ProtocolException("Missing params")
                val requested = params.optString("protocolVersion")
                val negotiated = if (requested in SUPPORTED_PROTOCOL_VERSIONS) {
                    requested
                } else {
                    PROTOCOL_VERSION
                }

                result(
                    id,
                    JSONObject()
                        .put("protocolVersion", negotiated)
                        .put(
                            "capabilities",
                            JSONObject()
                                .put(
                                    "tools",
                                    JSONObject().put("listChanged", false)
                                )
                                .put(
                                    "resources",
                                    JSONObject()
                                        .put("subscribe", false)
                                        .put("listChanged", false)
                                )
                        )
                        .put(
                            "serverInfo",
                            JSONObject()
                                .put("name", "Droid-MCP")
                                .put("version", VERSION)
                        )
                        .put(
                            "instructions",
                            "Droid-MCP drives a real Android device and follows observe-plan-act-verify. " +
                                "Coordinates are PIXELS, not percentages: x is the offset from the left edge " +
                                "and y from the top edge. Call screen_size once to learn the bounds, and read " +
                                "ui_hierarchy for exact node bounds before coordinate taps. " +
                                "To observe: inspect_ui (structured JSON with text, content descriptions, " +
                                "resource IDs, bounds and clickability), ui_hierarchy (XML, cheap), or screenshot " +
                                "(fast JPEG by default, bounded to 1080px; pass format=png only for fine detail). " +
                                "Prefer text UI inspection for exact labels and bounds when nodes exist; for canvas games " +
                                "or screens with no accessible nodes, use screenshot/decision as the primary visual observation. " +
                                "Prefer find_and_tap for semantic targets; use coordinate gestures only when no " +
                                "matching UI node exists. To act: tap, long_press, swipe, gesture, multi_touch, " +
                                "key_event, input_text, click_sequence. After every state-changing action, observe " +
                                "again with inspect_ui, ui_hierarchy, or screenshot to verify the expected result; " +
                                "do not claim success from an action response alone. If verification fails, " +
                                "re-observe and retry only when safe. observe combines device state, optional UI " +
                                "nodes and a screenshot in one call; device_state reports size, rotation and foreground " +
                                "package; launch_app opens an app by package or label. wait_for_ui can wait for a visible text, " +
                                "content description, or resource ID. gesture accepts hold_ms to hold the final point " +
                                "(e.g. a joystick). When a choice is ambiguous or needs " +
                                "verification, call decision to ask Gemini Decision 2 closed-ended questions about " +
                                "the current screen, then act on the probabilities. locate asks Decision to find a visual " +
                                "object on screen over a grid and returns its pixel center and bounds. autoplay runs the built-in Decision " +
                                "game loop locally. Call list_skills/get_skill (or read MCP resources droidime://skills/<name>) " +
                                "for bundled playbooks such as honkai-star-rail and aig. For a deterministic multi-step path, send " +
                                "click_sequence with all coordinates in one call instead of several tap calls. " +
                                "act_and_observe runs one action, waits for the UI to settle and returns a screenshot " +
                                "in a single call; use it only when you need the screen immediately after acting. " +
                                "A visible pointer is drawn on the device for every tap, hold and swipe, so a " +
                                "person watching can see exactly where the agent acted. All input execution " +
                                "remains routed through ShizukuBridge."
                        )
                )
            }

            "tools/list" -> {
                validateProtocolHeader(headers)
                result(
                    id,
                    JSONObject()
                        .put("tools", ToolCatalog.definitions())
                )
            }

            "tools/call" -> {
                validateProtocolHeader(headers)
                val name = params.optString("name")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                result(id, callTool(name, args))
            }

            "resources/list" -> {
                validateProtocolHeader(headers)
                result(id, JSONObject().put("resources", SkillCatalog.resources()))
            }

            "resources/read" -> {
                validateProtocolHeader(headers)
                val uri = params.optString("uri")
                val name = uri.removePrefix("droidime://skills/")
                if (uri == name || SkillCatalog.find(name) == null) {
                    throw ProtocolException("Unknown resource: $uri", -32602)
                }
                val text = SkillCatalog.read(executor.appContext(), name)
                result(
                    id,
                    JSONObject().put(
                        "contents",
                        JSONArray().put(
                            JSONObject()
                                .put("uri", uri)
                                .put("mimeType", "text/markdown")
                                .put("text", text)
                        )
                    )
                )
            }

            "server/discover" -> result(
                id,
                JSONObject()
                    .put("supportedVersions", JSONArray(SUPPORTED_PROTOCOL_VERSIONS))
            )

            else -> error(id, -32601, "Method not found: $method")
        }
    }

    private fun callTool(name: String, args: JSONObject): JSONObject {
        return try {
            when (name) {
                // --- Actuation only. No screenshot, no settle: the caller decides
                // when to observe, exactly like ARTEMIS's act-then-observe split.
                "tap" -> toolText("tap completed") {
                    executor.tap(args.optString("x"), args.optString("y"))
                }

                "long_press" -> toolText("long_press completed") {
                    executor.longPress(
                        args.optString("x"),
                        args.optString("y"),
                        args.optLong("duration_ms", DEFAULT_LONG_PRESS_DURATION_MILLIS)
                    )
                }

                "swipe" -> toolText("swipe completed") {
                    executor.swipe(
                        args.optString("x1"),
                        args.optString("y1"),
                        args.optString("x2"),
                        args.optString("y2"),
                        args.getLong("duration_ms")
                    )
                }

                "gesture" -> toolText("gesture completed") {
                    executor.gesture(
                        args.getJSONArray("points"),
                        args.optLong("hold_ms", 0L)
                    )
                }

                "multi_touch" -> toolText("multi_touch completed") {
                    executor.multiTouch(args.getJSONArray("pointers"))
                }

                "key_event" -> toolText("key_event completed") {
                    val keycodes = if (args.has("keycodes")) {
                        val array = args.getJSONArray("keycodes")
                        require(array.length() > 0) { "keycodes must not be empty" }
                        IntArray(array.length()) { array.getInt(it) }
                    } else {
                        intArrayOf(args.getInt("keycode"))
                    }

                    executor.keyChord(keycodes, args.optLong("hold_ms", 0L))
                }

                "input_text" -> toolText("input_text completed") {
                    executor.inputText(args.getString("text"))
                }

                "inspect_ui" -> {
                    val nodes = executor.inspectUi()

                    toolText(nodes.toString())
                }

                "find_and_tap" -> {
                    val match = executor.findAndTapUi(args.getString("query"))

                    toolJson("find_and_tap completed: " + match, match)
                }

                "wait_for_ui" -> {
                    val match = executor.waitForUiText(
                        args.getString("query"),
                        args.optLong("timeout_ms", DEFAULT_WAIT_FOR_UI_TIMEOUT_MILLIS)
                    )

                    toolJson(match.toString(), match)
                }

                // Atomic chained execution: N taps in one round trip. This is the
                // tool ARTEMIS treats as structurally required, because it is what
                // defeats turn latency on deterministic UI paths.
                "click_sequence" -> {
                    val sequence = args.getJSONArray("sequence")
                    require(sequence.length() > 0) { "sequence must not be empty" }
                    val delayMs = args.optLong("delay_ms", DEFAULT_SEQUENCE_DELAY_MILLIS)

                    val points = ArrayList<Pair<String, String>>(sequence.length())
                    for (i in 0 until sequence.length()) {
                        val entry = sequence.getJSONArray(i)
                        require(entry.length() >= 2) {
                            "sequence entry $i must be [x, y]"
                        }
                        points.add(entry.getInt(0).toString() to entry.getInt(1).toString())
                    }

                    val tapped = executor.clickSequence(points, delayMs)
                    toolText("Tapped in sequence at " + tapped.joinToString("; "))
                }

                // --- Observation only. ---
                "screen_size" -> {
                    val (width, height) = executor.screenDimensions()

                    toolJson(
                        "width=" + width + " height=" + height,
                        JSONObject().put("width", width).put("height", height)
                    )
                }

                "ui_hierarchy" -> {
                    val xml = executor.uiHierarchy()

                    JSONObject()
                        .put("resultType", "complete")
                        .put("content", JSONArray().put(toolTextItem(xml)))
                        .put("isError", false)
                }

                "device_state" -> {
                    val state = executor.deviceState()

                    toolJson(state.toString(), state)
                }

                "launch_app" -> {
                    val info = executor.launchApp(args.getString("app"))

                    toolJson("Launched " + info.optString("package"), info)
                }

                "observe" -> {
                    val state = executor.deviceState()
                    val summary = JSONObject().put("state", state)
                    if (args.optBoolean("include_ui", false)) {
                        summary.put("ui", executor.inspectUi())
                    }
                    val content = JSONArray().put(toolTextItem(summary.toString()))
                    if (args.optBoolean("include_image", true)) {
                        val format = args.optString("format", "jpeg").lowercase()
                        val bytes = executor.screenshotImage(
                            format = format,
                            maxEdge = args.optInt("max_edge", DEFAULT_SCREENSHOT_MAX_EDGE),
                            quality = args.optInt("quality", DEFAULT_SCREENSHOT_QUALITY)
                        )
                        content.put(
                            JSONObject()
                                .put("type", "image")
                                .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                                .put("mimeType", if (format == "png") "image/png" else "image/jpeg")
                        )
                    }
                    JSONObject()
                        .put("resultType", "complete")
                        .put("content", content)
                        .put("isError", false)
                }

                "autoplay" -> {
                    val action = args.optString("action", "status").lowercase()
                    when (action) {
                        "start" -> {
                            val context = executor.appContext()
                            val apiKey = GeminiKeyStore.read(context)
                                ?: throw IllegalStateException(
                                    "Gemini API key is not saved in DroidIME settings"
                                )
                            val maxSteps = args.optInt("max_steps", DEFAULT_AUTOPLAY_STEPS)
                                .coerceIn(1, 10_000)
                            val agent = GameAgent(context, executor, apiKey)
                            gameAgent?.stop()
                            gameAgent = agent
                            agent.start(maxSteps)
                            toolJson(
                                "autoplay started",
                                JSONObject()
                                    .put("running", true)
                                    .put("status", agent.status())
                                    .put("steps", agent.stepCount())
                            )
                        }
                        "stop" -> {
                            val agent = gameAgent
                            agent?.stop()
                            toolJson(
                                "autoplay stopped",
                                JSONObject()
                                    .put("running", false)
                                    .put("status", agent?.status() ?: "Stopped")
                                    .put("steps", agent?.stepCount() ?: 0)
                            )
                        }
                        "status" -> {
                            val agent = gameAgent
                            toolJson(
                                "autoplay status",
                                JSONObject()
                                    .put("running", agent?.isRunning() == true)
                                    .put("status", agent?.status() ?: "Stopped")
                                    .put("steps", agent?.stepCount() ?: 0)
                            )
                        }
                        else -> throw IllegalArgumentException(
                            "Unknown autoplay action: $action (use start, stop or status)"
                        )
                    }
                }

                "list_skills" -> {
                    val skills = JSONArray()
                    SkillCatalog.list().forEach { skill ->
                        skills.put(
                            JSONObject()
                                .put("name", skill.name)
                                .put("title", skill.title)
                                .put("description", skill.description)
                        )
                    }
                    toolJson(
                        skills.toString(),
                        JSONObject().put("skills", skills)
                    )
                }

                "get_skill" -> {
                    val name = args.getString("name")
                    val text = SkillCatalog.read(executor.appContext(), name)
                    toolJson(text, JSONObject().put("name", name).put("content", text))
                }

                "locate" -> {
                    val context = executor.appContext()
                    val apiKey = GeminiKeyStore.read(context)
                        ?: throw IllegalStateException(
                            "Gemini API key is not saved in DroidIME settings"
                        )
                    val target = args.getString("target")
                    val grid = args.optInt("grid", 4).coerceIn(2, 6)
                    val refine = args.optBoolean("refine", true)
                    val (screenWidth, screenHeight) = executor.screenDimensions()
                    val region = args.optJSONArray("region")
                    var bounds = if (region != null && region.length() >= 4) {
                        val rx = region.optInt(0, 0).coerceIn(0, screenWidth - 1)
                        val ry = region.optInt(1, 0).coerceIn(0, screenHeight - 1)
                        val rw = region.optInt(2, screenWidth - rx).coerceAtLeast(1)
                        val rh = region.optInt(3, screenHeight - ry).coerceAtLeast(1)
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
                            executor.screenshotImage("jpeg", 1080, 70)
                        } else {
                            executor.screenshotCrop(
                                bounds[0], bounds[1], bounds[2], bounds[3], 900, 70
                            )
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
                            val lastVisible = visible
                            val lastCellConfidence = cellConfidence
                            found = lastVisible >= 0.5 ||
                                (lastVisible >= 0.15 && lastCellConfidence >= 0.45)
                        }
                    }
                    val centerX = (bounds[0] + bounds[2]) / 2
                    val centerY = (bounds[1] + bounds[3]) / 2
                    val result = JSONObject()
                        .put("target", target)
                        .put("found", found)
                        .put("visible", visible)
                        .put("x", centerX)
                        .put("y", centerY)
                        .put(
                            "bounds",
                            JSONArray(listOf(bounds[0], bounds[1], bounds[2], bounds[3]))
                        )
                        .put("cell", cellKey)
                        .put("confidence", cellConfidence)
                        .put("grid", grid)
                    toolJson(result.toString(), result)
                }

                "decision" -> {
                    val context = executor.appContext()
                    val apiKey = GeminiKeyStore.read(context)
                        ?: throw IllegalStateException(
                            "Gemini API key is not saved in DroidIME settings"
                        )
                    val questions = args.getJSONObject("questions")
                    val includeImage = args.optBoolean("include_image", true)
                    val includeUi = args.optBoolean("include_ui", false)
                    val resolution = args.optString("resolution", "low")
                    val (width, height) = executor.screenDimensions()
                    val state = StringBuilder("Android screen ${width}x$height pixels.")
                    val note = args.optString("input", "")
                    if (note.isNotBlank()) state.append(" Context: ").append(note)
                    if (includeUi) {
                        state.append(" UI hierarchy JSON: ")
                            .append(executor.inspectUi().toString())
                    }
                    val input = JSONArray().put(
                        JSONObject().put("type", "text").put("text", state.toString())
                    )
                    if (includeImage) {
                        val frame = executor.screenshotImage(
                            "jpeg",
                            DEFAULT_SCREENSHOT_MAX_EDGE,
                            DEFAULT_SCREENSHOT_QUALITY
                        )
                        input.put(
                            JSONObject()
                                .put("type", "image")
                                .put("data", Base64.encodeToString(frame, Base64.NO_WRAP))
                                .put("mime_type", "image/jpeg")
                                .put("resolution", resolution)
                        )
                    }
                    val response = DecisionApi.post(
                        apiKey,
                        JSONObject()
                            .put("model", DecisionApi.MODEL)
                            .put("input", input)
                            .put("questions", questions)
                    )
                    toolJson(response.toString(), response)
                }

                "screenshot" -> {
                    val format = args.optString("format", "jpeg").lowercase()
                    val bytes = executor.screenshotImage(
                        format = format,
                        maxEdge = args.optInt("max_edge", DEFAULT_SCREENSHOT_MAX_EDGE),
                        quality = args.optInt("quality", DEFAULT_SCREENSHOT_QUALITY)
                    )
                    val mimeType = if (format == "png") "image/png" else "image/jpeg"

                    JSONObject()
                        .put("resultType", "complete")
                        .put(
                            "content",
                            JSONArray().put(
                                JSONObject()
                                    .put("type", "image")
                                    .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                                    .put("mimeType", mimeType)
                            )
                        )
                        .put("isError", false)
                }

                // --- Act then observe in one call, for callers that want the old
                // behaviour. Opt-in, so the default path stays fast.
                "act_and_observe" -> {
                    val action = args.getJSONObject("action")
                    val settleMs = args.optLong("settle_ms", DEFAULT_SETTLE_MILLIS)
                    val includeImage = args.optBoolean("include_image", true)

                    val actionResult = callTool(action.getString("name"), action)

                    if (actionResult.optBoolean("isError", false)) {
                        actionResult
                    } else {
                        Thread.sleep(settleMs.coerceAtLeast(0L))

                        val content = JSONArray()
                        content.put(toolTextItem("action completed, screen observed"))

                        if (includeImage) {
                            val frame = executor.screenshotImage(
                                "jpeg",
                                DEFAULT_SCREENSHOT_MAX_EDGE,
                                DEFAULT_SCREENSHOT_QUALITY
                            )
                            content.put(
                                JSONObject()
                                    .put("type", "image")
                                    .put("data", Base64.encodeToString(frame, Base64.NO_WRAP))
                                    .put("mimeType", "image/jpeg")
                            )
                        }

                        JSONObject()
                            .put("resultType", "complete")
                            .put("content", content)
                            .put("isError", false)
                    }
                }

                else -> JSONObject()
                    .put("resultType", "complete")
                    .put("content", JSONArray().put(toolTextItem("Unknown tool: $name")))
                    .put("isError", true)
            }
        } catch (e: Throwable) {
            Log.e("DroidIME-MCP", "tool '" + name + "' failed", e)

            // Report the whole exception chain, including wrapped reflection
            // causes, so a failure is diagnosable instead of opaque.
            val chain = StringBuilder()
            var current: Throwable? = e
            var depth = 0
            while (current != null && depth < 5) {
                if (depth > 0) chain.append(" <- ")
                chain.append(current.javaClass.simpleName)
                    .append(": ")
                    .append(current.message ?: "(no message)")
                current = current.cause
                depth++
            }

            JSONObject()
                .put("resultType", "complete")
                .put(
                    "content",
                    JSONArray().put(
                        toolTextItem("Tool execution failed: " + chain)
                    )
                )
                .put("isError", true)
        }
    }

    private fun toolText(
        text: String,
        action: () -> Unit
    ): JSONObject {
        action()

        return JSONObject()
            .put("resultType", "complete")
            .put("content", JSONArray().put(toolTextItem(text)))
            .put("isError", false)
    }

    private fun toolText(text: String): JSONObject =
        JSONObject()
            .put("resultType", "complete")
            .put("content", JSONArray().put(toolTextItem(text)))
            .put("isError", false)

    private fun toolJson(text: String, structured: JSONObject): JSONObject =
        toolText(text).put("structuredContent", structured)

    private fun toolTextItem(text: String): JSONObject =
        JSONObject()
            .put("type", "text")
            .put("text", text)

    private fun result(id: Any?, value: JSONObject): JSONObject =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("result", value.put("_meta", serverMeta()))

    private fun serverMeta(): JSONObject =
        JSONObject().put(
            "io.modelcontextprotocol/serverInfo",
            JSONObject()
                .put("name", "Droid-MCP")
                .put("version", VERSION)
        )

    private fun error(
        id: Any?,
        code: Int,
        message: String,
        data: JSONObject? = null
    ): JSONObject {
        val error = JSONObject()
            .put("code", code)
            .put("message", message)

        if (data != null) {
            error.put("data", data)
        }

        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put("error", error)
    }

    private fun readLine(input: BufferedInputStream): String? {
        val bytes = ArrayList<Byte>()

        while (true) {
            val value = input.read()

            if (value == -1) {
                return if (bytes.isEmpty()) null else {
                    String(bytes.toByteArray(), StandardCharsets.UTF_8)
                }
            }

            if (value == '\n'.code) break
            if (value != '\r'.code) bytes.add(value.toByte())

            if (bytes.size > 8192) {
                throw IllegalArgumentException("HTTP line too long")
            }
        }

        return String(bytes.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun readExactly(
        input: BufferedInputStream,
        length: Int
    ): ByteArray {
        val result = ByteArray(length)
        var offset = 0

        while (offset < length) {
            val count = input.read(result, offset, length - offset)
            if (count < 0) {
                throw IllegalArgumentException("Unexpected end of request body")
            }
            offset += count
        }

        return result
    }

    private fun writeResponse(
        output: BufferedOutputStream,
        status: Int,
        contentType: String?,
        body: Any?,
        cors: Boolean = false,
        keepAlive: Boolean = false
    ) {
        val bytes = when (body) {
            is ByteArray -> body
            null -> ByteArray(0)
            else -> body.toString().toByteArray(StandardCharsets.UTF_8)
        }

        val headers = buildString {
            append("HTTP/1.1 ")
                .append(status)
                .append(' ')
                .append(statusText(status))
                .append("\r\n")
            append(if (keepAlive) "Connection: keep-alive\r\n" else "Connection: close\r\n")
            if (cors) {
                append("Access-Control-Allow-Origin: null\r\n")
                append("Access-Control-Allow-Methods: POST, OPTIONS\r\n")
                append("Access-Control-Allow-Headers: Content-Type, Authorization, MCP-Protocol-Version, Mcp-Method, Mcp-Name\r\n")
            }
            if (contentType != null) {
                append("Content-Type: ").append(contentType)
                if (contentType == "application/json") append("; charset=utf-8")
                append("\r\n")
            }
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("\r\n")
        }.toByteArray(StandardCharsets.UTF_8)

        output.write(headers)
        output.write(bytes)
        output.flush()
    }

    private fun statusText(status: Int): String = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    private class ProtocolException(
        message: String,
        val code: Int = 0,
        val data: JSONObject? = null
    ) : RuntimeException(message)

    companion object {
        const val PROTOCOL_VERSION = "2025-11-25"
        const val VERSION = "0.2.0"
        private val SUPPORTED_PROTOCOL_VERSIONS = listOf(
            "2025-11-25",
            "2025-06-18",
            "2025-03-26"
        )
        private const val UNSUPPORTED_PROTOCOL_VERSION = -32602
        private const val MAX_BODY = 1024 * 1024
        // Only used by the opt-in act_and_observe tool. ARTEMIS settles 400ms
        // before observing; plain actions no longer pay this at all.
        private const val DEFAULT_SCREENSHOT_MAX_EDGE = 1080
        private const val DEFAULT_SCREENSHOT_QUALITY = 70
        private const val DEFAULT_AUTOPLAY_STEPS = 300
        private const val DEFAULT_SETTLE_MILLIS = 400L
        private const val DEFAULT_SEQUENCE_DELAY_MILLIS = 50L
        private const val DEFAULT_WAIT_FOR_UI_TIMEOUT_MILLIS = 10_000L
        private const val KEEP_ALIVE_TIMEOUT_MILLIS = 30_000
        private const val DEFAULT_LONG_PRESS_DURATION_MILLIS = 3000L
    }
}
