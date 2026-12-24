package app.pocketpilot.server.http

import app.pocketpilot.capability.api.DeviceInfo
import app.pocketpilot.core.audit.InMemoryAuditSink
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.orchestrator.CallDispatcher
import app.pocketpilot.core.orchestrator.SessionFactory
import app.pocketpilot.core.orchestrator.ToolRegistry
import app.pocketpilot.core.tools.DeviceInfoTool
import app.pocketpilot.server.mcp.McpServerFactory
import app.pocketpilot.server.oauth.AuthorizationServer
import app.pocketpilot.server.oauth.AuthorizationStatus
import app.pocketpilot.server.oauth.InMemoryOAuthStore
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Confirms that a live MCP session stays bound to the credential that opened it.
 * The SDK builds one server at initialize and reuses it for later requests that present that
 * session id, after this server has already accepted any valid token.
 */
class McpSessionBindingTest {
    private val local = "local-token-value"
    private val oauth = AuthorizationServer(InMemoryOAuthStore())
    private val audit = InMemoryAuditSink()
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
                setOf(DeviceInfoTool { device }),
            )
        val factory = McpServerFactory(registry, CallDispatcher(registry, audit, allowingPolicy()), appVersion = "0.1.0-test")
        server =
            McpHttpServer(
                factory,
                SessionFactory(),
                localToken = { local },
                oauth = oauth,
                bindings = bindings,
            )
        server.start(port = 0)
        url = assertIs<ServerState.Running>(server.serverState.value).url
    }

    @AfterTest
    fun stop() = server.stop()

    /** An OAuth access token for a client the owner approved, the second valid credential. */
    private fun oauthToken(): String {
        val redirect = "http://127.0.0.1:3000/cb"
        val verifier = "a-code-verifier-that-is-long-enough-for-pkce-0123456789"
        val challenge =
            Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val client = oauth.register("Test client", listOf(redirect))
        val id =
            oauth.beginAuthorization(
                mapOf(
                    "response_type" to "code",
                    "client_id" to client.id,
                    "redirect_uri" to redirect,
                    "code_challenge" to challenge,
                    "code_challenge_method" to "S256",
                ),
            )
        assertTrue(
            oauth.pair(
                id,
                oauth.pending.value
                    .first { it.id == id }
                    .pairingCode,
            ),
        )
        oauth.approve(id, setOf(Scope.SCREEN_READ))
        val code =
            assertIs<AuthorizationStatus.Redirect>(oauth.authorizationStatus(id))
                .url
                .substringAfter("code=")
                .substringBefore('&')
        return oauth
            .token(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to redirect,
                    "code_verifier" to verifier,
                    "client_id" to client.id,
                ),
            ).accessToken
    }

    @Test
    fun `a different valid token cannot use a session another credential opened`() {
        val other = oauthToken()
        val openedByLocal = initialize(local)
        val mismatch =
            post(
                """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"device.info","arguments":{}}}""",
                sessionId = openedByLocal,
                bearer = other,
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
    fun `bindings reject a mismatched identity and ignore an unknown id`() {
        val bindings = McpSessionBindings()
        bindings.bind("s1", "oauth:a")
        assertTrue(bindings.allows("s1", "oauth:a"))
        assertFalse(bindings.allows("s1", "oauth:b"))
        assertFalse(bindings.allows("s1", "local"))
        assertFalse(bindings.allows("missing", "local"))
        bindings.bind("s1", "local")
        assertTrue(bindings.allows("s1", "oauth:a"))
        bindings.unbind("s1")
        assertFalse(bindings.allows("s1", "oauth:a"))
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
    fun `a session whose binding was dropped is refused for every token`() {
        val session = initialize(local)
        // As when the capacity drops a binding that is still in use.
        bindings.unbind(session)
        val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"device.info","arguments":{}}}"""
        assertEquals(404, post(call, session, oauthToken()).statusCode())
        assertEquals(404, post(call, session, local).statusCode())
        assertTrue(audit.recent.value.none { it.tool == "device.info" })
    }

    @Test
    fun `bindings keep at most their capacity and drop the oldest`() {
        val small = McpSessionBindings(capacity = 2)
        small.bind("a", "local")
        small.bind("b", "local")
        small.bind("c", "local")
        assertEquals(2, small.size())
        assertFalse(small.allows("a", "local"))
        assertTrue(small.allows("c", "local"))
    }

    @Test
    fun `a binding in use is kept and the least recently used one is dropped`() {
        val small = McpSessionBindings(capacity = 2)
        small.bind("a", "local")
        small.bind("b", "local")
        // Using "a" makes "b" the least recently used.
        assertTrue(small.allows("a", "local"))
        small.bind("c", "local")
        assertTrue(small.allows("a", "local"))
        assertFalse(small.allows("b", "local"))
        assertTrue(small.allows("c", "local"))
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
}
