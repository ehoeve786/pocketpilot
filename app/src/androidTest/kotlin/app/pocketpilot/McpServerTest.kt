package app.pocketpilot

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The MCP server on the app's local port, as an AI app on the phone reaches it. */
@RunWith(AndroidJUnit4::class)
class McpServerTest {
    @Test
    fun theServerListsItsTools() {
        val client = TestDevice.startServer().apply { initialize() }
        val names = client.toolNames()
        for (tool in listOf("device.info", "automation.list", "automation.catalog", "automation.propose")) {
            assertTrue(tool in names, "$tool missing from $names")
        }
    }

    @Test
    fun readOnlyToolsAnswer() {
        val client = TestDevice.startServer().apply { initialize() }
        val info = JSONObject(client.call("device.info"))
        assertEquals(Build.VERSION.SDK_INT, info.getInt("sdkInt"))
        assertTrue(client.call("automation.catalog").contains("battery.level"))
        assertTrue(JSONObject(client.call("automation.list")).has("automations"))
    }

    @Test
    fun aRequestWithoutTheTokenIsRefused() {
        val client = TestDevice.startServer()
        assertEquals(401, client.status(bearer = null))
        assertEquals(401, client.status(bearer = "pp_not-the-token-not-the-token-not-the-token"))
    }
}
