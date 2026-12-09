package app.pocketpilot

import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import app.pocketpilot.capability.accessibility.A11yBridge
import app.pocketpilot.di.InstrumentationAccess
import app.pocketpilot.server.PocketPilotService
import dagger.hilt.android.EntryPointAccessors
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.fail

/** The emulator, the app under test and its singletons. Orchestrator clears the app's data before each test. */
object TestDevice {
    init {
        // UiAutomator's default connection switches every other Accessibility service off, PocketPilot's included.
        Configurator.getInstance().uiAutomationFlags = UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES
    }

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    val context: Context get() = instrumentation.targetContext
    val device: UiDevice get() = UiDevice.getInstance(instrumentation)
    val packageName: String get() = context.packageName

    fun access(): InstrumentationAccess = EntryPointAccessors.fromApplication(context, InstrumentationAccess::class.java)

    /** Runs as the shell user, as adb would: grants, settings and dumpsys work; root does not. */
    fun shell(command: String): String = device.executeShellCommand(command)

    /** Starts MainActivity from the launcher's intent and waits for it to draw. */
    fun launchApp(skipOnboarding: Boolean = true) {
        if (skipOnboarding) access().onboarding().setFinished(true)
        shell("pm grant $packageName android.permission.POST_NOTIFICATIONS")
        val intent =
            assertNotNull(context.packageManager.getLaunchIntentForPackage(packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        context.startActivity(intent)
        device.wait(Until.hasObject(By.pkg(packageName).depth(0)), TIMEOUT_MS)
    }

    /** Waits for text on screen, from any app or overlay. */
    fun waitForText(
        text: String,
        timeoutMs: Long = TIMEOUT_MS,
    ): UiObject2 = device.wait(Until.findObject(By.text(text)), timeoutMs) ?: fail("\"$text\" did not appear in ${timeoutMs}ms")

    /** Waits for a label that may carry a count, such as "Proposals (1)". */
    fun waitForTextContaining(
        text: String,
        timeoutMs: Long = TIMEOUT_MS,
    ): UiObject2 = device.wait(Until.findObject(By.textContains(text)), timeoutMs) ?: fail("No text containing \"$text\" in ${timeoutMs}ms")

    fun waitGone(
        text: String,
        timeoutMs: Long = TIMEOUT_MS,
    ) {
        if (!device.wait(Until.gone(By.text(text)), timeoutMs)) fail("\"$text\" was still on screen after ${timeoutMs}ms")
    }

    /** Turns on PocketPilot's Accessibility service, as the owner would in Settings, and waits until it connects. */
    fun enableAccessibility() {
        val component = "$packageName/app.pocketpilot.capability.accessibility.PocketPilotA11yService"
        shell("settings put secure enabled_accessibility_services $component")
        shell("settings put secure accessibility_enabled 1")
        waitUntil("the Accessibility service connects") { A11yBridge.connected.value }
    }

    fun disableAccessibility() {
        shell("settings delete secure enabled_accessibility_services")
        shell("settings put secure accessibility_enabled 0")
    }

    /** Starts the MCP server the way the Home switch does, and waits until it answers. */
    fun startServer(): McpClient {
        launchApp()
        PocketPilotService.start(context)
        val client = McpClient(access().localTokens().current())
        waitUntil("the MCP server answers on ${McpClient.LOCAL_URL}") { runCatching { client.status(bearer = null) }.isSuccess }
        return client
    }

    fun waitUntil(
        what: String,
        timeoutMs: Long = TIMEOUT_MS,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(POLL_MS)
        }
        fail("Timed out after ${timeoutMs}ms waiting for $what")
    }

    const val TIMEOUT_MS = 20_000L
    private const val POLL_MS = 250L
}

/** Speaks MCP's streamable HTTP to the app's local port with the local token, as an on-phone AI app would. */
class McpClient(
    private val token: String,
) {
    private var session: String? = null
    private var nextId = 1

    /** The HTTP status of an initialize, or of a request with another bearer; throws while nothing listens. */
    fun status(bearer: String?): Int = post(initializeBody(), bearer).first

    fun initialize() {
        val connection = open(token)
        connection.outputStream.use { it.write(initializeBody().toByteArray()) }
        assertEquals(HttpURLConnection.HTTP_OK, connection.responseCode, connection.errorStream?.reader()?.readText())
        session = assertNotNull(connection.getHeaderField("Mcp-Session-Id"), "initialize returned no session id")
        connection.inputStream.close()
        post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", token)
    }

    /** The names of the tools the server lists, with "_" read as "." in case a client renamed them. */
    fun toolNames(): Set<String> {
        val tools: JSONArray = request("tools/list", JSONObject()).getJSONArray("tools")
        return (0 until tools.length()).map { tools.getJSONObject(it).getString("name").replace('_', '.') }.toSet()
    }

    /** Calls [tool] and returns its first text block, failing the test if the tool reported an error. */
    fun call(
        tool: String,
        arguments: JSONObject = JSONObject(),
    ): String = callResult(tool, arguments).getJSONArray("content").getJSONObject(0).getString("text")

    /** Calls [tool] and returns its structured result, or its text read as JSON when it has none. */
    fun callJson(
        tool: String,
        arguments: JSONObject = JSONObject(),
    ): JSONObject {
        val result = callResult(tool, arguments)
        return result.optJSONObject("structuredContent")
            ?: JSONObject(result.getJSONArray("content").getJSONObject(0).getString("text"))
    }

    private fun callResult(
        tool: String,
        arguments: JSONObject,
    ): JSONObject {
        val result = request("tools/call", JSONObject().put("name", tool).put("arguments", arguments))
        if (result.optBoolean("isError")) fail("$tool failed: $result")
        return result
    }

    private fun request(
        method: String,
        params: JSONObject,
    ): JSONObject {
        val body =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", ++nextId)
                .put("method", method)
                .put("params", params)
        val (code, text) = post(body.toString(), token)
        assertEquals(HttpURLConnection.HTTP_OK, code, text)
        val reply = JSONObject(text)
        reply.optJSONObject("error")?.let { fail("$method returned an error: $it") }
        return reply.getJSONObject("result")
    }

    private fun post(
        body: String,
        bearer: String?,
    ): Pair<Int, String> {
        val connection = open(bearer)
        connection.outputStream.use { it.write(body.toByteArray()) }
        val code = connection.responseCode
        val text = (if (code < 400) connection.inputStream else connection.errorStream)?.use { it.reader().readText() }.orEmpty()
        return code to text
    }

    private fun open(bearer: String?): HttpURLConnection =
        (URL(LOCAL_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5_000
            readTimeout = 15_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json, text/event-stream")
            bearer?.let { setRequestProperty("Authorization", "Bearer $it") }
            session?.let { setRequestProperty("Mcp-Session-Id", it) }
        }

    private fun initializeBody() =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",""" +
            """"capabilities":{},"clientInfo":{"name":"emulator-test","version":"1"}}}"""

    companion object {
        const val LOCAL_URL = "http://127.0.0.1:8765/mcp"
    }
}
