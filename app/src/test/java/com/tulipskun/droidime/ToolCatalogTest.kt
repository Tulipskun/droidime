package com.tulipskun.droidime

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Tool schemas the MCP clients read. Robolectric provides org.json. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ToolCatalogTest {
    private fun tool(name: String): JSONObject {
        val tools = ToolCatalog.definitions()
        for (i in 0 until tools.length()) {
            val t = tools.getJSONObject(i)
            if (t.optString("name") == name) return t
        }
        throw AssertionError("tool $name is missing from the catalog")
    }

    private fun strings(array: JSONArray): List<String> =
        (0 until array.length()).map { array.getString(it) }

    @Test
    fun ratioTapIsAdvertisedWithFractions() {
        assertTrue(ToolCatalog.hasTool("tap_ratio"))
        val schema = tool("tap_ratio").getJSONObject("inputSchema")
        assertEquals(listOf("x", "y"), strings(schema.getJSONArray("required")))
        val x = schema.getJSONObject("properties").getJSONObject("x")
        assertEquals("number", x.getString("type"))
        assertEquals(0, x.getInt("minimum"))
        assertEquals(1, x.getInt("maximum"))
    }

    @Test
    fun dragIsAdvertisedWithSourceAndTarget() {
        assertTrue(ToolCatalog.hasTool("drag"))
        val schema = tool("drag").getJSONObject("inputSchema")
        assertEquals(
            listOf("from_x", "from_y", "to_x", "to_y"),
            strings(schema.getJSONArray("required"))
        )
        val props = schema.getJSONObject("properties")
        for (key in listOf("press_ms", "hold_ms", "duration_ms")) {
            assertEquals("integer", props.getJSONObject(key).getString("type"))
        }
    }

    @Test
    fun existingToolsStillHaveSchemas() {
        for (name in listOf("tap", "gesture", "swipe", "screenshot", "observe", "wait_still")) {
            assertTrue("$name missing", ToolCatalog.hasTool(name))
            assertEquals("object", tool(name).getJSONObject("inputSchema").getString("type"))
        }
    }
}
