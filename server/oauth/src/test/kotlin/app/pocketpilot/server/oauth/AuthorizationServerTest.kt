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
    private var server = AuthorizationServer(store, Clock { now })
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
    fun `connections approved for the removed agent relay are dropped on start`() {
        val relay = OAuthClient("ppc_relay", "Unverified: Claude", listOf(redirect), now)
        val phone = OAuthClient("ppc_phone", "Unverified: Claude", listOf(redirect), now)
        // A client that also holds a phone grant keeps it.
        val both = OAuthClient("ppc_both", "Unverified: Grok", listOf(redirect), now)
        val saved =
            OAuthState(
                clients = listOf(relay, phone, both),
                grants =
                    listOf(
                        Grant("g_relay", relay.id, setOf("agent:relay"), now),
                        Grant("g_phone", phone.id, setOf("screen:read"), now),
                        Grant("g_both_relay", both.id, setOf("agent:relay"), now),
                        Grant("g_both_phone", both.id, setOf("screen:read"), now),
                    ),
                tokens =
                    listOf(
                        TokenRecord("h_relay", "g_relay", TokenKind.ACCESS, now + 1000),
                        TokenRecord("h_both_relay", "g_both_relay", TokenKind.ACCESS, now + 1000),
                        TokenRecord("h_both_phone", "g_both_phone", TokenKind.ACCESS, now + 1000),
                    ),
            )
        val store = InMemoryOAuthStore(saved)
        val started = AuthorizationServer(store, Clock { now })
        assertEquals(
            setOf(phone.id, both.id),
            started.clients.value
                .map(ClientSummary::id)
                .toSet(),
        )
        assertEquals(listOf("g_phone", "g_both_phone"), store.load().grants.map(Grant::id))
        assertEquals(listOf("h_both_phone"), store.load().tokens.map(TokenRecord::hash))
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
    fun `Gemini's six callbacks register together and name it`() {
        val hosts = listOf("oauth-redirect", "oauth-redirect-sandbox", "oauth-redirect-test").map { "https://$it.googleusercontent.com" }
        val six = hosts.flatMap { host -> listOf("r", "a").map { "$host/$it/user_bound_custom-mcp-52daa21ec0e98956d5f21956" } }
        val gemini = server.register("Claude", six)
        assertEquals("Gemini", gemini.verifiedApp)
        val withServerName = "${hosts.first()}/r/user_bound_custom-mcp-52daa21ec0e98956d5f21956-phone_tail1_ts_net"
        assertEquals("Gemini", server.register("x", listOf(withServerName)).verifiedApp)
        assertNull(AuthorizationServer.verifiedApp(six + "https://claude.ai/api/mcp/auth_callback"))
    }

    @Test
    fun `other projects on Google's sign-in relay are refused`() {
        val relay = "https://oauth-redirect.googleusercontent.com"
        val id = "user_bound_custom-mcp-52daa21ec0e98956d5f21956"
        listOf(
            "$relay/r/some-project",
            "$relay/r/user_bound_custom-mcp-",
            "$relay/r/$id/extra",
            "$relay/r/x-$id",
            "$relay/x/$id",
            "$relay/r/$id?next=https://evil.example",
            "$relay/r/$id#x",
            "$relay/r/..%2F$id",
            "$relay:8443/r/$id",
            "https://user@oauth-redirect.googleusercontent.com/r/$id",
            "http://oauth-redirect.googleusercontent.com/r/$id",
            "https://oauth-redirect.googleusercontent.com.evil.example/r/$id",
            "https://evil.googleusercontent.com/r/$id",
        ).forEach { uri -> assertFailsWith<OAuthException>(uri) { server.register("Gemini", listOf(uri)) } }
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
    fun `approving the same client again replaces what it was allowed before`() {
        val client = server.register("Claude", listOf(redirect))
        val wide =
            exchange(client.id, authorize(client.id, setOf(Scope.SCREEN_READ, Scope.UI_INTERACT), "https://phone.example.ts.net/mcp"))
        // Another address does not keep the old grant: the client chooses what it names.
        val narrow = exchange(client.id, authorize(client.id, setOf(Scope.SCREEN_READ), "https://other.example/mcp"))
        assertNull(server.authenticate(wide.accessToken))
        assertFailsWith<OAuthException> {
            server.token(mapOf("grant_type" to "refresh_token", "refresh_token" to wide.refreshToken))
        }
        assertEquals(setOf(Scope.SCREEN_READ), assertNotNull(server.authenticate(narrow.accessToken)).scopes)
        assertEquals(
            setOf(Scope.SCREEN_READ),
            server.clients.value
                .single()
                .scopes,
        )
        assertNull(AuthorizationServer(store, Clock { now }).authenticate(wide.accessToken))
    }

    @Test
    fun `a new approval ends the earlier access even when it cannot be saved`() {
        val flaky = FlakyStore()
        server = AuthorizationServer(flaky, Clock { now })
        val client = server.register("Claude", listOf(redirect))
        val wide = exchange(client.id, authorize(client.id, setOf(Scope.SCREEN_READ, Scope.UI_INTERACT)))
        val id = beginFor(client.id)
        pairWithPhoneCode(id)
        flaky.full = true
        assertFailsWith<IllegalStateException> { server.approve(id, setOf(Scope.SCREEN_READ)) }
        assertNull(server.authenticate(wide.accessToken))
        assertNull(AuthorizationServer(flaky, Clock { now }).authenticate(wide.accessToken))
        // With room again the same request can be approved.
        flaky.full = false
        server.approve(id, setOf(Scope.SCREEN_READ))
        assertIs<AuthorizationStatus.Redirect>(server.authorizationStatus(id))
    }

    @Test
    fun `earlier grants saved next to a newer one are dropped on start`() {
        val twice = OAuthClient("ppc_twice", "Unverified: Claude", listOf(redirect), now)
        val once = OAuthClient("ppc_once", "Unverified: Grok", listOf(redirect), now)
        val saved =
            OAuthState(
                clients = listOf(twice, once),
                grants =
                    listOf(
                        Grant("g_wide", twice.id, setOf("screen:read", "ui:interact"), now),
                        Grant("g_once", once.id, setOf("screen:read"), now),
                        Grant("g_narrow", twice.id, setOf("screen:read"), now),
                    ),
                tokens =
                    listOf(
                        TokenRecord("h_wide", "g_wide", TokenKind.REFRESH, now + 1000),
                        TokenRecord("h_narrow", "g_narrow", TokenKind.REFRESH, now + 1000),
                    ),
            )
        val store = InMemoryOAuthStore(saved)
        AuthorizationServer(store, Clock { now })
        assertEquals(listOf("g_once", "g_narrow"), store.load().grants.map(Grant::id))
        assertEquals(listOf("h_narrow"), store.load().tokens.map(TokenRecord::hash))
        assertEquals(saved.clients, store.load().clients)
    }

    @Test
    fun `a code from before a new approval is refused`() {
        val client = server.register("Claude", listOf(redirect))
        val old = authorize(client.id, setOf(Scope.SCREEN_READ, Scope.UI_INTERACT))
        val new = authorize(client.id)
        assertEquals("invalid_grant", assertFailsWith<OAuthException> { exchange(client.id, old) }.code)
        assertNotNull(server.authenticate(exchange(client.id, new).accessToken))
    }

    @Test
    fun `an approval leaves other clients and a declined sign-in leaves the grant`() {
        val claude = server.register("Claude", listOf(redirect))
        val tokens = exchange(claude.id, authorize(claude.id))
        val other = server.register("ChatGPT", listOf(redirect))
        authorize(other.id)
        server.deny(beginFor(claude.id))
        assertNotNull(server.authenticate(tokens.accessToken))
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
    fun `a failed save leaves the state as it was`() {
        val flaky = FlakyStore()
        val server = AuthorizationServer(flaky, Clock { now })
        val kept = server.register("Claude", listOf(redirect))
        flaky.full = true
        assertFailsWith<IllegalStateException> { server.register("Claude", listOf(redirect)) }
        flaky.full = false
        // The client whose save failed is not kept in memory either, so the next save does not write it.
        server.register("Claude", listOf(redirect))
        assertEquals(2, flaky.load().clients.size)
        assertTrue(kept.id in flaky.load().clients.map(OAuthClient::id))
    }

    @Test
    fun `an exchange may leave out the redirect uri only if the authorization request did`() {
        val client = server.register("Claude", listOf(redirect))

        fun codeFor(params: Map<String, String>): String {
            val id = server.beginAuthorization(params)
            pairWithPhoneCode(id)
            server.approve(id, setOf(Scope.SCREEN_READ))
            return assertIs<AuthorizationStatus.Redirect>(server.authorizationStatus(id)).url.substringAfter("code=").substringBefore('&')
        }
        val base =
            mapOf(
                "response_type" to "code",
                "client_id" to client.id,
                "code_challenge" to challenge(),
                "code_challenge_method" to "S256",
            )

        fun exchangeWithout(code: String) =
            server.token(mapOf("grant_type" to "authorization_code", "code" to code, "client_id" to client.id, "code_verifier" to verifier))

        assertNotNull(server.authenticate(exchangeWithout(codeFor(base)).accessToken))
        assertNotNull(server.authenticate(exchange(client.id, codeFor(base)).accessToken))
        val named = assertFailsWith<OAuthException> { exchangeWithout(codeFor(base + ("redirect_uri" to redirect))) }
        assertEquals("invalid_grant", named.code)
    }

    @Test
    fun `a used refresh token still revokes the grant on reuse until it expires`() {
        val client = server.register("Claude", listOf(redirect))
        val first = exchange(client.id, authorize(client.id))
        val second = server.token(mapOf("grant_type" to "refresh_token", "refresh_token" to first.refreshToken))
        // Weeks of hourly refreshes later, the first token is still known as used.
        now += 20 * 24 * 60 * 60 * 1000L
        val third = server.token(mapOf("grant_type" to "refresh_token", "refresh_token" to second.refreshToken))
        val reuse =
            assertFailsWith<OAuthException> {
                server.token(mapOf("grant_type" to "refresh_token", "refresh_token" to first.refreshToken))
            }
        assertEquals("invalid_grant", reuse.code)
        assertNull(server.authenticate(third.accessToken))
    }

    @Test
    fun `used refresh tokens go once they expire`() {
        val client = server.register("Claude", listOf(redirect))
        val first = exchange(client.id, authorize(client.id))
        val second = server.token(mapOf("grant_type" to "refresh_token", "refresh_token" to first.refreshToken))
        now += AuthorizationServer.REFRESH_LIFETIME_MS - 1
        val third = server.token(mapOf("grant_type" to "refresh_token", "refresh_token" to second.refreshToken))
        now += 2
        server.token(mapOf("grant_type" to "refresh_token", "refresh_token" to third.refreshToken))
        val hashes = store.load().tokens.map(TokenRecord::hash)
        assertFalse(AuthorizationServer.sha256(first.refreshToken) in hashes)
        assertFalse(AuthorizationServer.sha256(second.refreshToken) in hashes)
        // Used, but not yet expired.
        assertTrue(AuthorizationServer.sha256(third.refreshToken) in hashes)
    }

    @Test
    fun `a revocation holds, also after a restart, when it cannot be saved`() {
        val flaky = FlakyStore()
        val server = AuthorizationServer(flaky, Clock { now })

        // Different names, so approving one does not replace the others as an earlier copy of the same connection.
        fun signIn(name: String): TokenResponse {
            val client = server.register(name, listOf(redirect))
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
            server.pair(
                id,
                server.pending.value
                    .first { it.id == id }
                    .pairingCode,
            )
            server.approve(id, setOf(Scope.SCREEN_READ))
            val code =
                assertIs<AuthorizationStatus.Redirect>(
                    server.authorizationStatus(id),
                ).url.substringAfter("code=").substringBefore('&')
            return server.token(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "client_id" to client.id,
                    "redirect_uri" to redirect,
                    "code_verifier" to verifier,
                ),
            )
        }
        val byToken = signIn("one")
        val byClient = signIn("two")
        val byAll = signIn("three")
        flaky.full = true
        server.revokeToken(byToken.refreshToken)
        assertNull(server.authenticate(byToken.accessToken))
        val clientId = assertNotNull(server.authenticate(byClient.accessToken)).clientId
        server.revokeClient(clientId)
        assertNull(server.authenticate(byClient.accessToken))
        assertNotNull(server.authenticate(byAll.accessToken))
        // Nothing of it comes back after a restart, and the next save that works writes what is left.
        assertTrue(AuthorizationServer(flaky, Clock { now }).clients.value.isEmpty())
        flaky.full = false
        server.register("four", listOf(redirect))
        assertNotNull(AuthorizationServer(flaky, Clock { now }).authenticate(byAll.accessToken))
        flaky.full = true
        server.revokeAll()
        assertNull(server.authenticate(byAll.accessToken))
        assertTrue(server.clients.value.isEmpty())
        assertTrue(AuthorizationServer(flaky, Clock { now }).clients.value.isEmpty())
    }

    @Test
    fun `a new app's approval that cannot be saved leaves the other apps signed in after a restart`() {
        val flaky = FlakyStore()
        server = AuthorizationServer(flaky, Clock { now })
        val claude = server.register("Claude", listOf(redirect))
        val tokens = exchange(claude.id, authorize(claude.id))
        val id = beginFor(server.register("Other", listOf(redirect)).id)
        pairWithPhoneCode(id)
        flaky.full = true
        assertFailsWith<IllegalStateException> { server.approve(id, setOf(Scope.SCREEN_READ)) }
        assertNotNull(AuthorizationServer(flaky, Clock { now }).authenticate(tokens.accessToken))
    }

    @Test
    fun `the kill switch clears a saved state that could not be read at the start`() {
        val client = server.register("Claude", listOf(redirect))
        val tokens = exchange(client.id, authorize(client.id))
        val unreadable =
            object : OAuthStore by store {
                override fun load() = OAuthState()
            }
        AuthorizationServer(unreadable, Clock { now }).revokeAll()
        assertNull(AuthorizationServer(store, Clock { now }).authenticate(tokens.accessToken))
    }

    @Test
    fun `a revocation that can be neither saved nor deleted ends access and says so`() {
        val flaky = FlakyStore()
        server = AuthorizationServer(flaky, Clock { now })
        val client = server.register("Claude", listOf(redirect))
        val tokens = exchange(client.id, authorize(client.id))
        flaky.full = true
        flaky.locked = true
        assertFailsWith<IllegalStateException> { server.revokeAll() }
        assertNull(server.authenticate(tokens.accessToken))
        // Trying again says so again while it still fails, and then removes what was saved.
        assertFailsWith<IllegalStateException> { server.revokeAll() }
        flaky.locked = false
        server.revokeAll()
        assertNull(AuthorizationServer(flaky, Clock { now }).authenticate(tokens.accessToken))
    }

    @Test
    fun `when deleting makes room, the other apps stay signed in after a restart`() {
        val flaky = FlakyStore()
        server = AuthorizationServer(flaky, Clock { now })
        val kept = server.register("Claude", listOf(redirect))
        val keptTokens = exchange(kept.id, authorize(kept.id))
        val removed = server.register("Other", listOf(redirect))
        val removedTokens = exchange(removed.id, authorize(removed.id))
        flaky.full = true
        flaky.clearMakesRoom = true
        server.revokeClient(removed.id)
        val restarted = AuthorizationServer(flaky, Clock { now })
        assertNotNull(restarted.authenticate(keptTokens.accessToken))
        assertNull(restarted.authenticate(removedTokens.accessToken))
    }

    /** A store whose saves fail while [full], and whose deletes fail while [locked]. */
    private class FlakyStore : OAuthStore {
        var full = false
        var locked = false
        var clearMakesRoom = false
        private val inner = InMemoryOAuthStore()

        override fun load() = inner.load()

        override fun save(state: OAuthState) {
            if (full) error("disk full")
            inner.save(state)
        }

        override fun clear() {
            if (locked) error("locked")
            inner.clear()
            if (clearMakesRoom) full = false
        }
    }
}
