package app.pocketpilot.server.oauth

import app.pocketpilot.core.common.Clock
import app.pocketpilot.core.model.Scope
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthorizationServerTest {
    private var now = 1_000_000L
    private val store = InMemoryOAuthStore()
    private val server = AuthorizationServer(store, Clock { now })
    private val redirect = "https://claude.ai/api/mcp/auth_callback"
    private val verifier = "a-code-verifier-that-is-long-enough-for-pkce-0123456789"

    private fun challenge(v: String = verifier) =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(v.toByteArray()))

    private fun authorize(
        clientId: String,
        scopes: Set<Scope> = setOf(Scope.SCREEN_READ),
        resource: String? = null,
    ): String {
        val params =
            mapOf(
                "response_type" to "code",
                "client_id" to clientId,
                "redirect_uri" to redirect,
                "code_challenge" to challenge(),
                "code_challenge_method" to "S256",
                "state" to "s1",
            )
        val id = server.beginAuthorization(if (resource == null) params else params + ("resource" to resource))
        pairWithPhoneCode(id)
        server.approve(id, scopes)
        val status = assertIs<AuthorizationStatus.Redirect>(server.authorizationStatus(id))
        return status.url.substringAfter("code=").substringBefore('&')
    }

    /** The browser types the code the phone shows for this request. */
    private fun pairWithPhoneCode(id: String) {
        val code =
            server.pending.value
                .first { it.id == id }
                .pairingCode
        assertTrue(server.pair(id, code))
    }

    private fun beginFor(
        clientId: String,
        redirectUri: String = redirect,
    ) = server.beginAuthorization(
        mapOf(
            "response_type" to "code",
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "code_challenge" to challenge(),
            "code_challenge_method" to "S256",
        ),
    )

    private fun exchange(
        clientId: String,
        code: String,
        v: String = verifier,
    ) = server.token(
        mapOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "client_id" to clientId,
            "redirect_uri" to redirect,
            "code_verifier" to v,
        ),
    )

    @Test
    fun `issues tokens that carry the approved scopes`() {
        val client = server.register("Claude", listOf(redirect))
        val tokens = exchange(client.id, authorize(client.id, setOf(Scope.SCREEN_READ, Scope.UI_INTERACT)))
        val grant = assertNotNull(server.authenticate(tokens.accessToken))
        assertEquals(setOf(Scope.SCREEN_READ, Scope.UI_INTERACT), grant.scopes)
        assertEquals("Claude", grant.clientName)
        assertEquals("screen:read ui:interact", tokens.scope)
    }

    @Test
    fun `codes are single use and need the right verifier`() {
        val client = server.register("Claude", listOf(redirect))
        val code = authorize(client.id)
        assertFailsWith<OAuthException> { exchange(client.id, code, v = verifier.reversed()) }
        // A failed exchange still consumes the code.
        assertFailsWith<OAuthException> { exchange(client.id, code) }
    }

    @Test
    fun `refresh tokens rotate and reuse revokes the grant`() {
        val client = server.register("Claude", listOf(redirect))
        val first = exchange(client.id, authorize(client.id))
        val second = server.token(mapOf("grant_type" to "refresh_token", "refresh_token" to first.refreshToken))
        assertNotNull(server.authenticate(second.accessToken))

        val reuse =
            assertFailsWith<OAuthException> {
                server.token(mapOf("grant_type" to "refresh_token", "refresh_token" to first.refreshToken))
            }
        assertEquals("invalid_grant", reuse.code)
        assertNull(server.authenticate(second.accessToken))
    }

    @Test
    fun `access tokens expire after an hour`() {
        val client = server.register("Claude", listOf(redirect))
        val tokens = exchange(client.id, authorize(client.id))
        now += AuthorizationServer.ACCESS_LIFETIME_MS + 1
        assertNull(server.authenticate(tokens.accessToken))
    }

    @Test
    fun `an unregistered redirect uri is refused without redirecting`() {
        val client = server.register("Claude", listOf(redirect))
        assertFailsWith<OAuthException> {
            server.beginAuthorization(mapOf("client_id" to client.id, "redirect_uri" to "https://evil.example/cb"))
        }
    }

    @Test
    fun `missing pkce redirects back with an error`() {
        val client = server.register("Claude", listOf(redirect))
        val id = server.beginAuthorization(mapOf("response_type" to "code", "client_id" to client.id, "redirect_uri" to redirect))
        val status = assertIs<AuthorizationStatus.Redirect>(server.authorizationStatus(id))
        assertTrue("error=invalid_request" in status.url, status.url)
        assertTrue(server.pending.value.isEmpty())
    }

    @Test
    fun `denying redirects with access_denied`() {
        val client = server.register("Claude", listOf(redirect))
        val id =
            server.beginAuthorization(
                mapOf(
                    "response_type" to "code",
                    "client_id" to client.id,
                    "redirect_uri" to redirect,
                    "code_challenge" to challenge(),
                    "code_challenge_method" to "S256",
                ),
            )
        assertEquals(1, server.pending.value.size)
        server.deny(id)
        val status = assertIs<AuthorizationStatus.Redirect>(server.authorizationStatus(id))
        assertTrue("error=access_denied" in status.url, status.url)
        assertTrue(server.pending.value.isEmpty())
    }

    private fun begin(clientId: String) =
        server.beginAuthorization(
            mapOf(
                "response_type" to "code",
                "client_id" to clientId,
                "redirect_uri" to redirect,
                "code_challenge" to challenge(),
                "code_challenge_method" to "S256",
            ),
        )

    @Test
    fun `a client has one prompt at a time, and a new sign-in pushes out the oldest rather than being refused`() {
        val claude = server.register("Claude", listOf(redirect))
        val first = begin(claude.id)
        begin(claude.id)
        assertEquals(1, server.pending.value.size)
        assertIs<AuthorizationStatus.Redirect>(server.authorizationStatus(first))
        repeat(7) { begin(server.register("client$it", listOf(redirect)).id) }
        assertEquals(8, server.pending.value.size)
        begin(server.register("owner", listOf(redirect)).id)
        assertEquals(8, server.pending.value.size)
    }

    @Test
    fun `a client name is labelled unverified and capped at 40 characters`() {
        val client = server.register("x".repeat(80), listOf(redirect))
        assertEquals("Unverified: " + "x".repeat(40), client.name)
    }

    @Test
    fun `client names are one clean line and confirmations name the sign-in host`() {
        val loopback = "http://127.0.0.1:3000/cb"
        val client = server.register("Claude\nApproved by Erik\u202e", listOf(loopback))
        assertEquals("Unverified: Claude Approved by Erik", client.name)
        assertNull(client.verifiedApp)
        val code =
            server
                .beginAuthorization(
                    mapOf(
                        "response_type" to "code",
                        "client_id" to client.id,
                        "code_challenge" to challenge(),
                        "code_challenge_method" to "S256",
                    ),
                ).let { id ->
                    assertEquals(
                        "Unverified: Claude Approved by Erik",
                        server.pending.value
                            .single()
                            .clientName,
                    )
                    pairWithPhoneCode(id)
                    server.approve(id, setOf(Scope.SCREEN_READ))
                    assertIs<AuthorizationStatus.Redirect>(server.authorizationStatus(id)).url.substringAfter("code=").substringBefore('&')
                }
        val tokens =
            server.token(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "client_id" to client.id,
                    "redirect_uri" to loopback,
                    "code_verifier" to verifier,
                ),
            )
        assertEquals("Unverified: Claude Approved by Erik (127.0.0.1)", server.authenticate(tokens.accessToken)?.clientName)
        assertEquals(
            "Unverified: Claude Approved by Erik",
            server.clients.value
                .single()
                .name,
        )
    }

    @Test
    fun `a client is named by the app its callback proves, whatever name it chose`() {
        val grok = server.register("Claude AI", listOf("https://grok.com/connectors-oauth-exchange-code/"))
        assertEquals("Grok", grok.verifiedApp)
        val grokId = beginFor(grok.id, "https://grok.com/connectors-oauth-exchange-code/")
        assertEquals(
            "Grok",
            server.pending.value
                .single { it.id == grokId }
                .clientName,
        )
        assertEquals(
            "grok.com",
            server.pending.value
                .single { it.id == grokId }
                .redirectHost,
        )
        pairWithPhoneCode(grokId)
        server.approve(grokId, setOf(Scope.SCREEN_READ))
        val code =
            assertIs<AuthorizationStatus.Redirect>(
                server.authorizationStatus(grokId),
            ).url.substringAfter("code=").substringBefore('&')
        val tokens =
            server.token(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "client_id" to grok.id,
                    "redirect_uri" to "https://grok.com/connectors-oauth-exchange-code/",
                    "code_verifier" to verifier,
                ),
            )
        assertEquals("Grok", server.authenticate(tokens.accessToken)?.clientName)
        assertEquals(
            "Grok",
            server.clients.value
                .single { it.id == grok.id }
                .name,
        )

        val claude = server.register("Grok", listOf("https://claude.com/api/mcp/auth_callback"))
        assertEquals("Claude", claude.verifiedApp)
        assertEquals(
            "Claude",
            server.clients.value
                .single { it.id == claude.id }
                .name,
        )
    }

    @Test
    fun `only callbacks of one app make a client verified`() {
        assertEquals("Grok", AuthorizationServer.verifiedApp(listOf("https://grok.com/connectors-oauth-exchange-code")))
        assertEquals(
            "Claude",
            AuthorizationServer.verifiedApp(listOf("https://claude.ai/api/mcp/auth_callback", "https://claude.com/api/mcp/auth_callback")),
        )
        assertNull(
            AuthorizationServer.verifiedApp(
                listOf("https://grok.com/connectors-oauth-exchange-code/", "https://claude.ai/api/mcp/auth_callback"),
            ),
        )
        assertNull(AuthorizationServer.verifiedApp(listOf("https://grok.com/connectors-oauth-exchange-code/", "http://127.0.0.1:3000/cb")))
        assertNull(AuthorizationServer.verifiedApp(listOf("http://127.0.0.1:3000/cb")))
        assertNull(AuthorizationServer.verifiedApp(listOf("https://grok.com/other")))
        assertNull(AuthorizationServer.verifiedApp(listOf("https://grok.com.evil.example/connectors-oauth-exchange-code/")))
        assertNull(AuthorizationServer.verifiedApp(emptyList()))
    }

    @Test
    fun `clients saved before verification are named by their callback too`() {
        val legacy = OAuthClient("ppc_old", "Unverified: Claude", listOf("https://grok.com/connectors-oauth-exchange-code/"), now)
        val older = AuthorizationServer(InMemoryOAuthStore(OAuthState(clients = listOf(legacy))), Clock { now })
        assertEquals(
            "Grok",
            older.clients.value
                .single()
                .name,
        )
    }

    @Test
    fun `only Claude's callback or loopback redirects can register`() {
        assertFailsWith<OAuthException> { server.register("x", listOf("http://example.com/cb")) }
        assertFailsWith<OAuthException> { server.register("x", listOf("myapp://cb")) }
        assertFailsWith<OAuthException> { server.register("x", listOf("https://evil.example/cb")) }
        assertFailsWith<OAuthException> { server.register("x", listOf("https://claude.ai.evil.example/api/mcp/auth_callback")) }
        assertFailsWith<OAuthException> { server.register("x", listOf("https://claude.ai/some/other/path")) }
        server.register("x", listOf("http://127.0.0.1:3000/cb"))
        server.register("x", listOf("https://claude.com/api/mcp/auth_callback"))
    }

    @Test
    fun `Grok's callback can register, with or without the trailing slash`() {
        server.register("Grok", listOf("https://grok.com/connectors-oauth-exchange-code/"))
        server.register("Grok", listOf("https://grok.com/connectors-oauth-exchange-code"))
        assertFailsWith<OAuthException> { server.register("x", listOf("https://grok.com.evil.example/connectors-oauth-exchange-code/")) }
        assertFailsWith<OAuthException> { server.register("x", listOf("https://evil.grok.com/connectors-oauth-exchange-code/")) }
        assertFailsWith<OAuthException> { server.register("x", listOf("https://grok.com/api/mcp/auth_callback")) }
        assertFailsWith<OAuthException> { server.register("x", listOf("https://grok.com/connectors-oauth-exchange-code/extra")) }
        assertFailsWith<OAuthException> { server.register("x", listOf("https://grok.com/")) }
        assertFailsWith<OAuthException> { server.register("x", listOf("http://grok.com/connectors-oauth-exchange-code/")) }
        assertFailsWith<OAuthException> { server.register("x", listOf("https://claude.ai/connectors-oauth-exchange-code/")) }
    }

    @Test
    fun `the phone cannot approve before the browser sends the code shown on it`() {
        val client = server.register("Claude", listOf(redirect))
        val id = beginFor(client.id)
        server.approve(id, setOf(Scope.SCREEN_READ))
        assertIs<AuthorizationStatus.Waiting>(server.authorizationStatus(id))
        assertFalse(server.isPaired(id))
    }

    @Test
    fun `a wrong code does not pair, and five wrong codes deny the sign-in`() {
        val client = server.register("Claude", listOf(redirect))
        val id = beginFor(client.id)
        val right =
            server.pending.value
                .first { it.id == id }
                .pairingCode
        val wrong = if (right == "AAAAAA") "BBBBBB" else "AAAAAA"
        repeat(4) { assertFalse(server.pair(id, wrong)) }
        assertFalse(server.isPaired(id))
        assertFalse(server.pair(id, wrong))
        assertIs<AuthorizationStatus.Redirect>(server.authorizationStatus(id))
    }

    @Test
    fun `the code is typed in any case and pairing is checked once`() {
        val client = server.register("Claude", listOf(redirect))
        val id = beginFor(client.id)
        val code =
            server.pending.value
                .first { it.id == id }
                .pairingCode
        assertTrue(server.pair(id, code.lowercase()))
        assertTrue(server.isPaired(id))
        assertTrue(
            server.pending.value
                .first { it.id == id }
                .paired,
        )
    }

    @Test
    fun `grants survive a restart and the kill switch ends them`() {
        val client = server.register("Claude", listOf(redirect))
        val tokens = exchange(client.id, authorize(client.id))
        val restarted = AuthorizationServer(store, Clock { now })
        assertNotNull(restarted.authenticate(tokens.accessToken))
        restarted.revokeAll()
        assertNull(restarted.authenticate(tokens.accessToken))
        assertTrue(restarted.clients.value.isEmpty())
    }

    @Test
    fun `shell scopes are never granted`() {
        val client = server.register("Claude", listOf(redirect))
        val tokens = exchange(client.id, authorize(client.id, setOf(Scope.SHELL_EXEC, Scope.SCREEN_READ)))
        assertEquals(setOf(Scope.SCREEN_READ), assertNotNull(server.authenticate(tokens.accessToken)).scopes)
    }

    @Test
    fun `approving a reconnected app removes its earlier copies`() {
        val first = server.register("Claude", listOf(redirect))
        authorize(first.id, resource = "https://phone.example.ts.net/mcp")
        now += 60_000
        val second = server.register("Claude", listOf(redirect))
        authorize(second.id, resource = "https://phone.example.ts.net/mcp/")
        assertEquals(listOf(second.id), server.clients.value.map(ClientSummary::id))
    }

    @Test
    fun `a grant from before resources were kept is replaced too`() {
        val old = server.register("Claude", listOf(redirect))
        authorize(old.id)
        val reconnected = server.register("Claude", listOf(redirect))
        authorize(reconnected.id, resource = "https://phone.example.ts.net/mcp")
        assertEquals(listOf(reconnected.id), server.clients.value.map(ClientSummary::id))
    }

    @Test
    fun `connections to another address or from another app stay`() {
        val funnel = server.register("Claude", listOf(redirect))
        authorize(funnel.id, resource = "https://phone.example.ts.net/mcp")
        val tailnet = server.register("Claude", listOf(redirect))
        authorize(tailnet.id, resource = "https://phone.tail1234.ts.net/mcp")
        val other = server.register("ChatGPT", listOf(redirect))
        authorize(other.id, resource = "https://phone.example.ts.net/mcp")
        assertEquals(
            setOf(funnel.id, tailnet.id, other.id),
            server.clients.value
                .map(ClientSummary::id)
                .toSet(),
        )
    }

    @Test
    fun `a relay-only connection and a phone connection to the same address keep each other`() {
        val phone = server.register("Claude", listOf(redirect))
        authorize(phone.id, resource = "https://phone.example.ts.net/mcp")
        val relay = server.register("Claude", listOf(redirect))
        authorize(relay.id, setOf(Scope.AGENT_RELAY), resource = "https://phone.example.ts.net/mcp")
        assertEquals(
            setOf(phone.id, relay.id),
            server.clients.value
                .map(ClientSummary::id)
                .toSet(),
        )

        val reconnected = server.register("Claude", listOf(redirect))
        authorize(reconnected.id, resource = "https://phone.example.ts.net/mcp")
        assertEquals(
            setOf(relay.id, reconnected.id),
            server.clients.value
                .map(ClientSummary::id)
                .toSet(),
        )
    }

    @Test
    fun `only the owner's approval removes anything`() {
        val approved = server.register("Claude", listOf(redirect))
        authorize(approved.id)
        server.register("Claude", listOf(redirect))
        assertTrue(approved.id in server.clients.value.map(ClientSummary::id))
    }

    @Test
    fun `a registration never approved within a day is dropped`() {
        val abandoned = server.register("Claude", listOf(redirect))
        now += 25 * 60 * 60 * 1000L
        val fresh = server.register("Claude", listOf(redirect))
        assertEquals(listOf(fresh.id), server.clients.value.map(ClientSummary::id))
        assertFalse(abandoned.id in server.clients.value.map(ClientSummary::id))
    }

    @Test
    fun `a consent prompt names the app only when its callback proves it`() {
        fun prompt(
            clientId: String,
            redirectUri: String,
        ) = server.beginAuthorization(
            mapOf(
                "response_type" to "code",
                "client_id" to clientId,
                "redirect_uri" to redirectUri,
                "code_challenge" to challenge(),
                "code_challenge_method" to "S256",
            ),
        )

        val grokCallback = "https://grok.com/connectors-oauth-exchange-code"
        val grok = server.register("Grok", listOf(grokCallback))
        val lookalike = server.register("Grok", listOf("http://127.0.0.1:3000/cb"))
        val real = prompt(grok.id, grokCallback)
        val fake = prompt(lookalike.id, "http://127.0.0.1:3000/cb")
        assertEquals(
            "Grok",
            server.pending.value
                .first { it.id == real }
                .verifiedApp,
        )
        assertNull(
            server.pending.value
                .first { it.id == fake }
                .verifiedApp,
        )
    }

    @Test
    fun `approving the relay scope drops every phone scope`() {
        val grok = server.register("Grok", listOf("https://grok.com/connectors-oauth-exchange-code"))
        val params =
            mapOf(
                "response_type" to "code",
                "client_id" to grok.id,
                "redirect_uri" to "https://grok.com/connectors-oauth-exchange-code",
                "code_challenge" to challenge(),
                "code_challenge_method" to "S256",
            )
        val id = server.beginAuthorization(params)
        pairWithPhoneCode(id)
        server.approve(id, setOf(Scope.AGENT_RELAY, Scope.SCREEN_READ, Scope.SHELL_EXEC))
        val code =
            assertIs<AuthorizationStatus.Redirect>(server.authorizationStatus(id))
                .url
                .substringAfter("code=")
                .substringBefore("&")
        val tokens =
            server.token(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to "https://grok.com/connectors-oauth-exchange-code",
                    "code_verifier" to verifier,
                    "client_id" to grok.id,
                ),
            )
        val grant = assertNotNull(server.authenticate(tokens.accessToken))
        assertEquals(setOf(Scope.AGENT_RELAY), grant.scopes)
        assertEquals("Grok", grant.clientName)
    }
}
