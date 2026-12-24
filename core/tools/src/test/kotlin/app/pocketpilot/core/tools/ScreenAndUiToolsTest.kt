package app.pocketpilot.core.tools

import app.pocketpilot.capability.api.screen.Bounds
import app.pocketpilot.capability.api.screen.Element
import app.pocketpilot.capability.api.screen.ForegroundApp
import app.pocketpilot.capability.api.screen.Frame
import app.pocketpilot.capability.api.screen.Role
import app.pocketpilot.capability.api.screen.ScreenCapturer
import app.pocketpilot.core.audit.InMemoryAuditSink
import app.pocketpilot.core.imaging.ImagePipeline
import app.pocketpilot.core.model.ContentPart
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolException
import app.pocketpilot.core.model.ToolResult
import app.pocketpilot.core.orchestrator.CallDispatcher
import app.pocketpilot.core.orchestrator.SessionFactory
import app.pocketpilot.core.orchestrator.ToolHandler
import app.pocketpilot.core.orchestrator.ToolRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScreenAndUiToolsTest {
    private val reader = FakeReader()
    private val input = FakeInput()
    private val apps = FakeApps(reader)
    private var encodedFrame: Frame? = null
    private val capturer =
        object : ScreenCapturer {
            override val backendId = "fake"
            override val available = MutableStateFlow(true)

            override suspend fun capture() = Frame(1080, 2400, IntArray(1080 * 2400) { -1 })
        }
    private val pipeline =
        ImagePipeline { frame, _, _, _, _ ->
            encodedFrame = frame
            byteArrayOf(7)
        }

    private val handlers: Set<ToolHandler> =
        setOf(
            ScreenSnapshotTool(reader),
            ScreenFindTool(reader),
            ScreenWaitForTool(reader),
            ScreenWaitForChangeTool(reader),
            ScreenCaptureTool(capturer, pipeline, reader),
            UiTapTool(input, reader),
            UiLongPressTool(input, reader),
            UiSwipeTool(input, reader),
            UiTypeTextTool(input, reader),
            UiPressKeyTool(input, reader),
            UiGlobalActionTool(input, reader),
            AppListTool(apps),
            AppCurrentTool(reader),
            AppLaunchTool(apps, reader),
            AppOpenUrlTool(apps, reader),
        )
    private val dispatcher = CallDispatcher(ToolRegistry(handlers), InMemoryAuditSink(), allowingPolicy())

    private suspend fun call(
        tool: String,
        arguments: String = "{}",
    ): ToolResult = dispatcher.dispatch(SessionFactory().localTokenSession(), tool, Json.parseToJsonElement(arguments).jsonObject)

    private fun ToolResult.text() = content.filterIsInstance<ContentPart.Text>().joinToString("\n") { it.text }

    @Test
    fun `every M3 tool registers with a valid schema`() {
        assertEquals(15, ToolRegistry(handlers).specs.size)
    }

    @Test
    fun `snapshot is compact text, one indented line per element`() =
        runTest {
            val text = call("screen.snapshot").text()
            assertTrue(text.startsWith("snapshot s1 com.android.settings "), text)
            assertFalse(text.contains("null"))
            assertTrue(Regex("""(?m)^ +e3 text "Display" .*\[40,210,400,260]""").containsMatchIn(text), text)
        }

    @Test
    fun `find matches text and resource ID suffix`() =
        runTest {
            assertTrue(call("screen.find", """{"text":"display"}""").text().contains("\ne3 "))
            assertTrue(call("screen.find", """{"resourceId":"title"}""").text().contains("\ne3 "))
            assertEquals(ToolErrorCode.ELEMENT_NOT_FOUND, call("screen.find", """{"text":"Wi-Fi"}""").errorCode)
            assertEquals(ToolErrorCode.INVALID_ARGUMENTS, call("screen.find").errorCode)
        }

    @Test
    fun `find by text also matches a tile that only has a label`() =
        runTest {
            reader.snapshot =
                settingsSnapshot().copy(
                    elements =
                        settingsSnapshot().elements +
                            Element(
                                "e9",
                                "e1",
                                Role.BUTTON,
                                description = "Do not disturb, Off",
                                bounds = Bounds(0, 600, 270, 800),
                                clickable = true,
                            ),
                )
            assertTrue(call("screen.find", """{"text":"Do Not Disturb","role":"button"}""").text().contains("\ne9 "))
        }

    @Test
    fun `tap takes an element or a point and returns the settled screen`() =
        runTest {
            val result = call("ui.tap", """{"element":"e3"}""")
            assertFalse(result.isError, result.text())
            assertEquals("tap OnElement(elementId=e3, snapshotId=null)", input.calls.single())
            assertTrue(result.text().contains("Screen now:"))

            call("ui.tap", """{"x":10,"y":20,"returnSnapshot":false}""").also { assertFalse(it.text().contains("Screen now")) }
            assertEquals(ToolErrorCode.INVALID_ARGUMENTS, call("ui.tap", """{"x":10}""").errorCode)
            assertEquals(ToolErrorCode.INVALID_ARGUMENTS, call("ui.tap", """{"element":"e3","x":1,"y":2}""").errorCode)
        }

    @Test
    fun `an action still succeeds when the screen cannot be read afterwards`() =
        runTest {
            call("ui.tap", """{"element":"e3"}""")
            reader.failure = ToolException(ToolErrorCode.DEVICE_BUSY, "This screen keeps moving", "Use screen.capture")
            val result = call("ui.tap", """{"x":10,"y":20}""")
            assertFalse(result.isError, result.text())
            assertTrue(result.text().startsWith("Tapped"))
            assertTrue("could not be read afterwards: This screen keeps moving. Use screen.capture" in result.text(), result.text())
        }

    @Test
    fun `a touch on a hidden app sharing the screen is refused`() =
        runTest {
            // A banking app in the lower half of a split screen: the snapshot hides it and reports where it is.
            reader.snapshot = reader.snapshot.copy(hidden = listOf(Bounds(0, 1000, 1080, 2000)))
            assertEquals(ToolErrorCode.DENIED_BY_POLICY, call("ui.tap", """{"x":500,"y":1500}""").errorCode)
            assertEquals(ToolErrorCode.DENIED_BY_POLICY, call("ui.long_press", """{"x":500,"y":1500}""").errorCode)
            assertEquals(
                ToolErrorCode.DENIED_BY_POLICY,
                call("ui.swipe", """{"fromX":500,"fromY":100,"toX":500,"toY":1500}""").errorCode,
            )
            assertTrue(input.calls.isEmpty())
            assertFalse(call("ui.tap", """{"x":500,"y":500}""").isError)
        }

    @Test
    fun `swipe needs four coordinates or an element and direction`() =
        runTest {
            assertFalse(call("ui.swipe", """{"fromX":1,"fromY":2,"toX":3,"toY":4}""").isError)
            assertFalse(call("ui.swipe", """{"element":"e2","direction":"up"}""").isError)
            assertEquals(ToolErrorCode.INVALID_ARGUMENTS, call("ui.swipe", """{"element":"e2"}""").errorCode)
            assertEquals(listOf("swipe 1,2 3,4 300", "swipeOn e2 UP"), input.calls)
        }

    @Test
    fun `percent points scale to the screen`() =
        runTest {
            assertFalse(call("ui.swipe", """{"fromX":50,"fromY":21,"toX":50,"toY":75,"unit":"percent"}""").isError)
            assertEquals("swipe 540,504 540,1800 300", input.calls.single())
        }

    @Test
    fun `a direction alone swipes across the middle of the screen`() =
        runTest {
            assertFalse(call("ui.swipe", """{"direction":"up"}""").isError)
            assertEquals("swipe 540,2040 540,360 300", input.calls.single())
        }

    @Test
    fun `a swipe that needs the screen size reads the screen once`() =
        runTest {
            call("ui.swipe", """{"direction":"up","returnSnapshot":false}""")
            call("ui.swipe", """{"fromX":50,"fromY":21,"toX":50,"toY":75,"unit":"percent","returnSnapshot":false}""")
            assertEquals(2, input.calls.size, input.calls.toString())
            assertEquals(2, reader.snapshots)
            assertTrue(reader.options.all { it == WHOLE_SCREEN })
        }

    @Test
    fun `a direction swipe toward a hidden app is refused`() =
        runTest {
            reader.snapshot = reader.snapshot.copy(hidden = listOf(Bounds(0, 1000, 1080, 2000)))
            assertEquals(ToolErrorCode.DENIED_BY_POLICY, call("ui.swipe", """{"direction":"up"}""").errorCode)
            assertTrue(input.calls.isEmpty())
        }

    @Test
    fun `back is refused when the app in front cannot be read`() =
        runTest {
            reader.foregroundFailure = ToolException(ToolErrorCode.CAPABILITY_UNAVAILABLE, "cannot read")
            assertEquals(ToolErrorCode.DENIED_BY_POLICY, call("ui.global_action", """{"action":"back"}""").errorCode)
            assertFalse(call("ui.global_action", """{"action":"home","returnSnapshot":false}""").isError, "home stays the way out")
            assertEquals(listOf("global HOME"), input.calls)
        }

    @Test
    fun `back is refused when no app window is in front`() =
        runTest {
            reader.foregroundApp = null
            assertEquals(ToolErrorCode.DENIED_BY_POLICY, call("ui.global_action", """{"action":"back","returnSnapshot":false}""").errorCode)
            assertTrue(input.calls.isEmpty())
            reader.foregroundApp = ForegroundApp("com.android.settings", "SettingsActivity")
            assertFalse(call("ui.global_action", """{"action":"back","returnSnapshot":false}""").isError)
            assertEquals(listOf("global BACK"), input.calls)
        }

    @Test
    fun `find drops a guessed role when the text matches something else`() =
        runTest {
            val result = call("screen.find", """{"text":"display","role":"checkbox"}""")
            assertFalse(result.isError)
            assertTrue(result.text().startsWith("No element with role checkbox matched"), result.text())
            assertTrue(result.text().contains("\ne3 "))
        }

    @Test
    fun `type text, keys and global actions reach the input controller`() =
        runTest {
            call("ui.type_text", """{"text":"dark","submit":true}""")
            call("ui.press_key", """{"key":"BACK"}""")
            call("ui.global_action", """{"action":"quick_settings"}""")
            assertEquals(listOf("type dark null true", "key BACK", "global QUICK_SETTINGS"), input.calls)
            assertEquals(ToolErrorCode.INVALID_ARGUMENTS, call("ui.press_key", """{"key":"VOLUME_UP"}""").errorCode)
        }

    @Test
    fun `launch resolves a label and waits for the app`() =
        runTest {
            val result = call("app.launch", """{"label":"settings"}""")
            assertFalse(result.isError, result.text())
            assertEquals(listOf("com.android.settings"), apps.launched)
            assertEquals(ToolErrorCode.ELEMENT_NOT_FOUND, call("app.launch", """{"label":"Maps"}""").errorCode)
            assertTrue(call("app.launch", """{"label":"Note"}""").text().contains("Several apps match"))
            assertFalse(call("app.launch", """{"label":"notes"}""").isError, "an exact label wins over partial matches")
        }

    @Test
    fun `launch by package looks up that app only`() =
        runTest {
            assertFalse(call("app.launch", """{"package":"com.android.chrome"}""").isError)
            assertEquals(listOf("com.android.chrome"), apps.launched)
            assertEquals(ToolErrorCode.ELEMENT_NOT_FOUND, call("app.launch", """{"package":"com.example.maps"}""").errorCode)
            assertEquals(0, apps.listCalls, "a package needs no full app list")
        }

    @Test
    fun `list filters and open_url refuses other schemes`() =
        runTest {
            assertEquals(
                """[{"package":"com.example.notes","label":"Notes"},{"package":"com.example.notes.pro","label":"Notes Pro"}]""",
                call("app.list", """{"filter":"notes"}""").text(),
            )
            assertFalse(call("app.list", """{"includeSystem":false}""").text().contains("settings"))
            assertEquals(ToolErrorCode.INVALID_ARGUMENTS, call("app.open_url", """{"url":"intent://x#Intent;end"}""").errorCode)
            assertFalse(call("app.open_url", """{"url":"https://example.com"}""").isError)
            val chrome = call("app.open_url", """{"url":"https://example.com","package":"com.android.chrome","returnSnapshot":false}""")
            assertEquals("Opened https://example.com in com.android.chrome.", chrome.text())
            assertEquals(listOf("https://example.com", "https://example.com in com.android.chrome"), apps.launched)
            assertEquals(
                ToolErrorCode.INVALID_ARGUMENTS,
                call("app.open_url", """{"url":"https://example.com","package":"-p x"}""").errorCode,
            )
        }

    @Test
    fun `capture returns an image and the transform and blacks out password fields`() =
        runTest {
            val result = call("screen.capture", """{"maxEdge":1200}""")
            assertFalse(result.isError, result.text())
            val image = result.content.filterIsInstance<ContentPart.Image>().single()
            assertEquals("image/webp", image.mimeType)
            val info = Json.parseToJsonElement(result.text()).jsonObject
            assertEquals("540", info["imageWidth"].toString())
            assertEquals("2.0", (info["transform"] as JsonObject)["scaleX"].toString())
            assertEquals(0xFF000000.toInt(), encodedFrame!!.pixels[450 * 1080 + 500], "password field is redacted")
        }
}
