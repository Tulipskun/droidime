package com.tulipskun.droidime

import org.json.JSONArray
import org.json.JSONObject

object ToolCatalog {
    fun hasTool(name: String): Boolean {
        val tools = definitions()
        for (i in 0 until tools.length()) {
            if (tools.getJSONObject(i).optString("name") == name) return true
        }
        return false
    }

    fun definitions(): JSONArray = JSONArray().apply {
        put(tool("tap", "Tap a pixel coordinate on the current screen.", schema(
            "x" to pixel("horizontal pixel offset from the left edge, e.g. 540"),
            "y" to pixel("vertical pixel offset from the top edge, e.g. 600"),
            required = listOf("x", "y")
        )))
        put(tool("long_press", "Hold a screen coordinate for a duration. Defaults to 3 seconds.", schema(
            "x" to pixel("horizontal pixel offset from the left edge, e.g. 540"),
            "y" to pixel("vertical pixel offset from the top edge, e.g. 600"),
            "duration_ms" to integer("hold duration in milliseconds, default 3000, minimum 200"),
            required = listOf("x", "y")
        )))
        put(tool("swipe", "Swipe between pixel screen coordinates.", schema(
            "x1" to pixel("start horizontal pixel offset, e.g. 108"),
            "y1" to pixel("start vertical pixel offset, e.g. 1920"),
            "x2" to pixel("end horizontal pixel offset, e.g. 972"),
            "y2" to pixel("end vertical pixel offset, e.g. 480"),
            "duration_ms" to integer("duration in milliseconds"),
            required = listOf("x1", "y1", "x2", "y2", "duration_ms")
        )))
        put(tool("gesture", "Execute a custom touch path. Use hold_ms to keep the final point held down before lifting, e.g. dragging a joystick to a direction and holding it.", schema(
            "points" to pointArray(),
            "hold_ms" to integer("how long to hold the final point in milliseconds before lifting, default 0"),
            required = listOf("points")
        )))
        put(tool("tap_ratio", "Tap by screen fraction (0..1): x=0.5 is the horizontal centre, y=0.92 is near the bottom. Use this when a coordinate was read off a downscaled screenshot, so no pixel rescaling is needed. Prefer it over `tap` for canvas games.", schema(
            "x" to ratio("horizontal fraction of the screen width, 0..1, e.g. 0.5"),
            "y" to ratio("vertical fraction of the screen height, 0..1, e.g. 0.92"),
            required = listOf("x", "y")
        )))
        put(tool("drag", "Long-press at one point, move, and release at another — for drag-and-drop (picking up a card and dropping it on a slot). A tap or a quick swipe is ignored by such UIs. press_ms holds the grab at the source.", schema(
            "from_x" to pixel("source horizontal pixel offset, e.g. 870"),
            "from_y" to pixel("source vertical pixel offset, e.g. 880"),
            "to_x" to pixel("target horizontal pixel offset, e.g. 1295"),
            "to_y" to pixel("target vertical pixel offset, e.g. 400"),
            "press_ms" to integer("how long to hold the source before moving, default 800, minimum 200"),
            "hold_ms" to integer("how long to hold the target before releasing, default 400"),
            "duration_ms" to integer("travel time between the two points, default 600"),
            required = listOf("from_x", "from_y", "to_x", "to_y")
        )))
        put(tool("multi_touch", "Execute multiple concurrent touch paths.", schema(
            "pointers" to pointerArray(),
            required = listOf("pointers")
        )))
        put(tool("key_event", "Press, hold, or press multiple Android keys simultaneously. Use keycodes for chords such as Ctrl+A.", schema(
            "keycode" to integer("single Android keycode; backwards-compatible with the old form"),
            "keycodes" to integerArray("Android keycodes pressed together in order, e.g. [113, 29] for Ctrl+A"),
            "hold_ms" to integer("how long to hold the keys in milliseconds, default 0"),
            required = emptyList()
        )))
        put(tool("input_text", "Type text into the focused field.", schema(
            "text" to JSONObject().put("type", "string"),
            required = listOf("text")
        )))
        put(tool("inspect_ui", "Read the current Android UI hierarchy, including visible text, content descriptions, resource IDs, classes, bounds, and clickability. Canvas games and apps with no accessible nodes may return little; use screenshot for those.", schema()))
        put(tool("find_and_tap", "Find a visible Android UI element by text, content description, or resource ID and tap its center using Shizuku.", schema(
            "query" to JSONObject().put("type", "string"),
            required = listOf("query")
        )))
        put(tool("wait_for_ui", "Wait until visible UI hierarchy contains the requested text, description, or resource ID.", schema(
            "query" to JSONObject().put("type", "string"),
            "timeout_ms" to integer("maximum 30000 milliseconds, default 10000"),
            required = listOf("query")
        )))
        put(tool("wait_still", "Wait on-device until the screen stops changing for a duration, then return once. Works for canvas games with no UI nodes (e.g. wait for a battle/result screen to settle) and replaces repeated screenshot/observe polling. Compares low-res grayscale frames internally; make one MCP call per wait instead of many.", schema(
            "max_wait_ms" to integer("maximum wait in milliseconds, default 30000"),
            "min_still_ms" to integer("how long the screen must stay still to count as settled, default 1500"),
            "poll_ms" to integer("capture interval in milliseconds, default 300"),
            "threshold" to JSONObject().put("type", "number").put("description", "mean normalized pixel difference (0-1) below which a frame is considered unchanged, default 0.01")
        )))
        put(tool("screenshot", "Capture the current screen. Defaults to fast JPEG (max edge 1080, quality 70) to keep latency and vision tokens low. Prefer inspect_ui or ui_hierarchy for exact text, IDs and bounds when the app exposes nodes; for canvas games or apps with no accessible nodes, use screenshot (and decision) as the primary observation. Raise max_edge or use format=png only when fine visual detail is required.", schema(
            "format" to JSONObject()
                .put("type", "string")
                .put("enum", JSONArray(listOf("jpeg", "png")))
                .put("description", "image format, default jpeg"),
            "max_edge" to integer("longest image edge in pixels, default 1080, range 160-4096"),
            "quality" to integer("JPEG quality 10-100, default 70; ignored for PNG")
        )))
        put(tool("click_sequence", "Tap several screen coordinates back to back in ONE call, with a fixed gap between taps. Use this for deterministic multi-tap paths (open menu, pick item, confirm) instead of separate tap calls, so the whole path costs one round trip.", schema(
            "sequence" to JSONObject()
                .put("type", "array")
                .put("minItems", 1)
                .put("description", "ordered list of [x, y] pixel pairs, e.g. [[540, 600], [540, 1440]]")
                .put(
                    "items",
                    JSONObject()
                        .put("type", "array")
                        .put("minItems", 2)
                        .put("maxItems", 2)
                        .put(
                            "items",
                            JSONObject()
                                .put("type", "integer")
                                .put("minimum", 0)
                        )
                ),
            "delay_ms" to integer("gap between taps in milliseconds, default 50"),
            required = listOf("sequence")
        )))
        put(tool("act_and_observe", "Run one action, wait for the UI to settle, then return a screenshot. Use only when you need the screen right after acting; prefer a bare action plus a separate screenshot when you do not.", schema(
            "action" to JSONObject()
                .put("type", "object")
                .put("description", "the action to run, e.g. {\"name\":\"tap\",\"x\":540,\"y\":1200}"),
            "settle_ms" to integer("how long to wait before capturing, default 400"),
            "include_image" to JSONObject().put("type", "boolean").put("description", "return a screenshot, default true"),
            required = listOf("action")
        )))
        put(tool("screen_size", "Return the screen width and height in pixels. Call this once before choosing coordinates.", schema()))
        put(tool("device_state", "Return current device state in JSON: screen width/height, rotation degrees, lock state, and foreground package.", schema()))
        put(tool("launch_app", "Launch an installed app by package name or visible app label.", schema(
            "app" to JSONObject().put("type", "string").put("description", "package name or app label, e.g. com.aig.game or AIG"),
            required = listOf("app")
        )))
        put(tool("observe", "Observe the current screen in one call: returns screen/device state as JSON, optional accessibility UI nodes, and/or a screenshot image. Set include_image=true for canvas games; set include_ui=true for apps with accessible nodes. Prefer this over separate screen_size + inspect_ui + screenshot calls.", schema(
            "include_image" to JSONObject().put("type", "boolean").put("description", "include a screenshot image, default true"),
            "include_ui" to JSONObject().put("type", "boolean").put("description", "include parsed UI hierarchy nodes, default false"),
            "format" to JSONObject().put("type", "string").put("enum", JSONArray(listOf("jpeg", "png"))).put("description", "image format, default jpeg"),
            "max_edge" to integer("longest image edge in pixels, default 1080"),
            "quality" to integer("JPEG quality 10-100, default 70")
        )))
        put(tool("autoplay", "Start, stop, or query the built-in Gemini Decision 2 game agent on this device. It captures frames, decides direction/turn/jump/dash, and sends Shizuku input locally without MCP round trips. Requires a saved Gemini API key and Shizuku authorization.", schema(
            "action" to JSONObject().put("type", "string").put("enum", JSONArray(listOf("start", "stop", "status"))).put("description", "start, stop or status; default status"),
            "max_steps" to integer("maximum loop steps when starting, default 300")
        )))
        put(tool("ui_hierarchy", "Dump the accessibility hierarchy as XML: text, resource ids and pixel bounds for every visible node. Cheaper than a screenshot and precise enough to tap by bounds.", schema()))
        put(tool("list_skills", "List the operating skills/playbooks bundled in DroidIME for games and Android control.", schema()))
        put(tool("get_skill", "Read one bundled skill/playbook by name (see list_skills). Skills contain safe step-by-step guidance for specific games such as Honkai: Star Rail or AIG.", schema(
            "name" to JSONObject().put("type", "string").put("description", "skill name, e.g. honkai-star-rail, aig, general-android"),
            required = listOf("name")
        )))
        put(tool("locate", "Locate a visual object on the current screen using Gemini Decision 2 over a grid, returning its pixel center, bounds and confidence. Useful for canvas games, icons, chests or images where UI hierarchy has no nodes. Requires a saved Gemini API key.", schema(
            "target" to JSONObject().put("type", "string").put("description", "object to find, e.g. golden treasure chest or blue confirm button"),
            "grid" to integer("grid size per pass, 2-6, default 4"),
            "refine" to JSONObject().put("type", "boolean").put("description", "do a second zoomed pass inside the selected cell, default true"),
            "region" to JSONObject()
                .put("type", "array")
                .put("description", "optional search region [x, y, width, height] in screen pixels, e.g. minimap [0, 60, 450, 260]")
                .put("minItems", 4)
                .put("maxItems", 4)
                .put("items", JSONObject().put("type", "integer").put("minimum", 0)),
            required = listOf("target")
        )))
        put(tool("navigate", "Walk toward a tracked minimap marker using closed-loop vision localization with stuck recovery: locates the player arrow and marker on the minimap, pushes the joystick toward the marker, verifies progress, asks Decision 2 for a sidestep or camera turn when blocked, and repeats until near the marker or timeout. Returns final distance and a trace. Requires a saved Gemini API key.", schema(
            "marker_target" to JSONObject().put("type", "string").put("description", "marker description on minimap, default golden treasure chest marker"),
            "player_target" to JSONObject().put("type", "string").put("description", "player arrow description on minimap, default blue player position cursor arrow"),
            "region" to JSONObject()
                .put("type", "array")
                .put("description", "minimap search region [x, y, width, height] in screen pixels; default is relative top-left minimap area")
                .put("minItems", 4)
                .put("maxItems", 4)
                .put("items", JSONObject().put("type", "integer").put("minimum", 0)),
            "max_steps" to integer("maximum navigation steps, default 25"),
            "timeout_ms" to integer("maximum runtime in milliseconds, default 90000"),
            "stop_distance" to integer("stop when marker is this many minimap pixels from player, default 36"),
            "hold_ms" to integer("joystick hold per step in milliseconds, default 1000")
        )))
        put(tool("decision", "Ask Gemini Decision 2 closed-ended questions about the current screen and get calibrated answers back. Use it to choose or verify the next action, then act with tap, find_and_tap, input_text or another MCP tool. Optionally pass `images` (base64 [{data, mime_type}]) to judge caller-supplied image pairs — e.g. current minimap crop vs target minimap crop from a walkthrough video — instead of, or in addition to, the live screenshot. Requires a Gemini API key saved in DroidIME settings.", schema(
            "questions" to JSONObject()
                .put("type", "object")
                .put("description", "Map of question id to a question object. type is noul (yes/no), choice (pick one criteria key), or score (rubric array). Example: {\"is_installed\":{\"type\":\"noul\",\"instructions\":\"Is the app installed?\"}}"),
            "input" to JSONObject()
                .put("type", "string")
                .put("description", "Optional text context about the app, game or goal."),
            "images" to JSONObject()
                .put("type", "array")
                .put("description", "Optional caller-supplied images [{data: base64, mime_type}], appended after the live screenshot (if included). Set include_image=false to judge only these images, e.g. a pair of minimap crops."),
            "include_image" to JSONObject()
                .put("type", "boolean")
                .put("description", "Send a screenshot of the current screen, default true."),
            "include_ui" to JSONObject()
                .put("type", "boolean")
                .put("description", "Also include the accessibility UI hierarchy as text, default false."),
            "resolution" to JSONObject()
                .put("type", "string")
                .put("description", "Screenshot resolution: low, medium, high or ultra_high. Default low."),
            required = listOf("questions")
        )))
    }

    private fun pointArray(): JSONObject =
        JSONObject()
            .put("type", "array")
            .put(
                "items",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("x", pixel("horizontal pixel offset from the left edge, e.g. 540"))
                            .put("y", pixel("vertical pixel offset from the top edge, e.g. 600"))
                            .put("delay_ms", integer("delay after point"))
                    )
                    .put("required", JSONArray(listOf("x", "y")))
            )

    private fun pointerArray(): JSONObject =
        JSONObject()
            .put("type", "array")
            .put(
                "items",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("id", integer("pointer id"))
                            .put("points", pointArray())
                    )
                    .put("required", JSONArray(listOf("id", "points")))
            )

    private fun integer(description: String): JSONObject =
        JSONObject().put("type", "integer").put("description", description)

    private fun integerArray(description: String): JSONObject =
        JSONObject()
            .put("type", "array")
            .put("items", JSONObject().put("type", "integer"))
            .put("minItems", 1)
            .put("description", description)
    private fun pixel(description: String): JSONObject =
        JSONObject()
            .put("type", "integer")
            .put("minimum", 0)
            .put("description", description)

    private fun ratio(description: String): JSONObject =
        JSONObject()
            .put("type", "number")
            .put("minimum", 0)
            .put("maximum", 1)
            .put("description", description)

    private fun schema(
        vararg properties: Pair<String, JSONObject>,
        required: List<String> = emptyList()
    ): JSONObject {
        val result = JSONObject()
            .put("type", "object")
            .put("properties", JSONObject())

        val objectProperties = result.getJSONObject("properties")
        properties.forEach { objectProperties.put(it.first, it.second) }

        if (required.isNotEmpty()) {
            result.put("required", JSONArray(required))
        }

        return result
    }

    private fun tool(
        name: String,
        description: String,
        inputSchema: JSONObject
    ): JSONObject =
        JSONObject()
            .put("name", name)
            .put("description", description)
            .put("inputSchema", inputSchema)
}
