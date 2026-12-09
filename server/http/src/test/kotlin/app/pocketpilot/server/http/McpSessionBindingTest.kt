package app.pocketpilot.server.http

import app.pocketpilot.capability.api.DeviceInfo
import app.pocketpilot.core.audit.InMemoryAuditSink
import app.pocketpilot.core.model.PolicyProfile
import app.pocketpilot.core.orchestrator.CallDispatcher
import app.pocketpilot.core.orchestrator.SessionFactory
import app.pocketpilot.core.orchestrator.ToolRegistry
import app.pocketpilot.core.tools.DeviceInfoTool
import app.pocketpilot.server.mcp.McpServerFactory
import app.pocketpilot.server.relay.AgentPostTool
import app.pocketpilot.server.relay.AgentReadTool
import app.pocketpilot.server.relay.InMemoryRelayStore
import app.pocketpilot.server.relay.RelayPrincipals
import app.pocketpilot.server.relay.RelayQueue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Confirms that a live MCP session stays bound to the credential that opened it.
 * The SDK builds one server at initialize and reuses it for later requests that present that
 * session id, after this server has already accepted any valid token.
 */
class McpSessionBindingTest {
    private val local = "local-token-value"
    private val claudeToken = "claude-relay-token"
    private val grokToken = "grok-relay-token"
    private val relay =
        mapOf(
            claudeToken to RelayPrincipals.CLAUDE,
            grokToken to RelayPrincipals.GROK,
        )
    private val audit = InMemoryAuditSink()
    private val queue = RelayQueue(InMemoryRelayStore())
    private val bindings = McpSessionBindings()
    private lateinit var server: McpHttpServer
    private lateinit var url: String
    private val http = HttpClient.newHttpClient()

    @BeforeTest
    fun start() {
        val device =
            DeviceInfo(
                manufacturer = "Google",
                model = "Pixel 9",
                androidVersion = "16",
                sdkInt = 36,
                screen = DeviceInfo.Screen(1080, 2424, 420),
                battery = DeviceInfo.Battery(levelPercent = 64, charging = false),
                network = DeviceInfo.Network(connected = true, transport = "wifi"),
            )
        val registry =
            ToolRegistry(
                setOf(DeviceInfoTool { device }, AgentPostTool(queue), AgentReadTool(queue)),
                PolicyProfile.OSS,
            )
        val factory = McpServerFactory(registry, CallDispatcher(registry, audit, allowingPolicy()), appVersion = "0.1.0-test")
        server =
            McpHttpServer(
                factory,
                SessionFactory(),
                localToken = { local },
                relayToken = { presented -> relay[presented] },
                bindings = bindings,
            )
        server.start(port = 0)
        url = assertIs<ServerState.Running>(server.serverState.value).url
    }

    @AfterTest
    fun stop() = server.stop()

    @Test
    fun `a different valid token cannot use a session another credential opened`() {
        val openedByLocal = initialize(local)
        val mismatch =
            post(
                """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"device.info","arguments":{}}}""",
                sessionId = openedByLocal,
                bearer = claudeToken,
            )
        assertEquals(404, mismatch.statusCode(), mismatch.body())
        assertFalse(mismatch.body().contains("Pixel 9"))
        assertTrue(audit.recent.value.none { it.tool == "device.info" })

        val stillLocal =
            post(
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"device.info","arguments":{}}}""",
                sessionId = openedByLocal,
                bearer = local,
            )
        assertEquals(200, stillLocal.statusCode(), stillLocal.body())
        assertTrue(stillLocal.body().contains("Pixel 9"))
    }

    @Test
    fun `relay tokens see only the relay and cannot call a phone tool`() {
        val session = initialize(claudeToken)
        val tools = result(post("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""", session, claudeToken))
        val names =
            tools.getValue("tools").jsonArray.map {
                it.jsonObject
                    .getValue("name")
                    .jsonPrimitive.content
            }
        assertEquals(listOf("agent.post", "agent.read"), names.sorted())

        val phone =
            post(
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"device.info","arguments":{}}}""",
                session,
                claudeToken,
            )
        assertFalse(phone.body().contains("Pixel 9"), phone.body())

        val otherCredential = initialize(grokToken)
        val crossed =
            post(
                """{"jsonrpc":"2.0","id":4,"method":"tools/list"}""",
                sessionId = session,
                bearer = grokToken,
            )
        assertEquals(404, crossed.statusCode(), crossed.body())
        assertEquals(200, post("""{"jsonrpc":"2.0","id":5,"method":"tools/list"}""", otherCredential, grokToken).statusCode())
    }

    @Test
    fun `a relay post is delivered only to the other credential`() {
        val claude = initialize(claudeToken)
        val grok = initialize(grokToken)
        val posted =
            result(
                post(
                    """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"agent.post","arguments":{"text":"from claude","thread":"task-9"}}}""",
                    claude,
                    claudeToken,
                ),
            )
        assertFalse(posted["isError"]?.jsonPrimitive?.content == "true")

        val own =
            result(
                post(
                    """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"agent.read","arguments":{"channels":[]}}}""",
                    claude,
                    claudeToken,
                ),
            )
        assertEquals(
            0,
            own
                .getValue("structuredContent")
                .jsonObject
                .getValue("messages")
                .jsonArray.size,
        )

        val theirs =
            result(
                post(
                    """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"agent.read","arguments":{"channels":[]}}}""",
                    grok,
                    grokToken,
                ),
            )
        val message =
            theirs
                .getValue("structuredContent")
                .jsonObject
                .getValue("messages")
                .jsonArray
                .single()
                .jsonObject
        assertEquals("from claude", message.getValue("text").jsonPrimitive.content)
        assertEquals(RelayPrincipals.CLAUDE, message.getValue("from").jsonPrimitive.content)
        assertNull(message["sender"])
    }

    @Test
    fun `bindings reject a mismatched identity and ignore an unknown id`() {
        val bindings = McpSessionBindings()
        bindings.bind("s1", "relay:claude-dispatcher")
        assertEquals(true, bindings.allows("s1", "relay:claude-dispatcher"))
        assertEquals(false, bindings.allows("s1", "relay:grok-entry"))
        assertEquals(false, bindings.allows("s1", "local"))
        assertNull(bindings.allows("missing", "local"))
        bindings.bind("s1", "local")
        assertEquals(true, bindings.allows("s1", "relay:claude-dispatcher"))
        bindings.unbind("s1")
        assertNull(bindings.allows("s1", "relay:claude-dispatcher"))
    }

    @Test
    fun `only opening a session binds an id, so deleted and made-up ids do not pile up`() {
        val session = initialize(local)
        assertEquals(1, bindings.size())

        post("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""", sessionId = "made-up-id", bearer = local)
        assertEquals(1, bindings.size())

        val request =
            HttpRequest
                .newBuilder(URI.create(url))
                .header("Authorization", "Bearer $local")
                .header("Mcp-Session-Id", session)
                .DELETE()
                .build()
        http.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(0, bindings.size())
    }

    @Test
    fun `the optional get stream is refused, so no idle stream stays open, and post still works`() {
        val session = initialize(local)
        val get =
            HttpRequest
                .newBuilder(URI.create(url))
                .header("Accept", "text/event-stream")
                .header("Authorization", "Bearer $local")
                .header("Mcp-Session-Id", session)
                .GET()
                .build()
        val refused = http.send(get, HttpResponse.BodyHandlers.ofString())
        assertEquals(405, refused.statusCode(), refused.body())
        assertEquals("POST, DELETE", refused.headers().firstValue("Allow").orElse(null))

        val unauthenticated = http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(401, unauthenticated.statusCode(), "a client without a token still finds the sign-in")

        assertEquals(200, post("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""", session, local).statusCode())
    }

    @Test
    fun `served requests are counted and the refused get stream is not`() {
        val before = server.requestCount()
        val session = initialize(local)
        val afterInit = server.requestCount()
        assertTrue(afterInit > before, "initialize counted: $before -> $afterInit")

        val get =
            HttpRequest
                .newBuilder(URI.create(url))
                .header("Authorization", "Bearer $local")
                .header("Mcp-Session-Id", session)
                .GET()
                .build()
        http.send(get, HttpResponse.BodyHandlers.ofString())
        assertEquals(afterInit, server.requestCount(), "a refused GET is not work")
    }

    @Test
    fun `bindings keep at most their capacity and drop the oldest`() {
        val small = McpSessionBindings(capacity = 2)
        small.bind("a", "local")
        small.bind("b", "local")
        small.bind("c", "local")
        assertEquals(2, small.size())
        assertNull(small.allows("a", "local"))
        assertEquals(true, small.allows("c", "local"))
    }

    private fun initialize(bearer: String): String {
        val response =
            post(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",
                |"capabilities":{},"clientInfo":{"name":"test","version":"1"}}}
                """.trimMargin(),
                bearer = bearer,
            )
        assertEquals(200, response.statusCode(), response.body())
        val sessionId = assertNotNull(response.headers().firstValue("mcp-session-id").orElse(null))
        post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", sessionId, bearer)
        return sessionId
    }

    private fun post(
        body: String,
        sessionId: String? = null,
        bearer: String,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer $bearer")
                .apply { sessionId?.let { header("Mcp-Session-Id", it) } }
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun result(response: HttpResponse<String>): kotlinx.serialization.json.JsonObject {
        assertEquals(200, response.statusCode(), response.body())
        return Json
            .parseToJsonElement(response.body())
            .jsonObject
            .getValue("result")
            .jsonObject
    }
}
