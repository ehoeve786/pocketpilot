package app.pocketpilot.server.oauth

import app.pocketpilot.core.common.Clock
import app.pocketpilot.core.model.Scope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** An OAuth error, sent as `{"error": code, "error_description": description}`. */
class OAuthException(
    val code: String,
    val description: String,
    val status: Int = 400,
) : Exception("$code: $description")

/**
 * A request waiting for the owner's answer on the phone. The phone shows [pairingCode]; the browser must send it back
 * before the phone can approve, so only the browser that started the sign-in can finish it. [paired] is true after that.
 */
data class ConsentRequest(
    val id: String,
    val clientId: String,
    val clientName: String,
    /** The host the browser returns to, which tells the owner who is asking. */
    val redirectHost: String,
    /** Scopes the client asked for; empty means it left the choice to the owner. */
    val requestedScopes: Set<Scope>,
    val createdAtMillis: Long,
    val pairingCode: String = "",
    val paired: Boolean = false,
)

/** Where a browser waiting on `/authorize` stands. */
sealed interface AuthorizationStatus {
    data object Waiting : AuthorizationStatus

    /** Send the browser here: the client's redirect URI with a code, or with an error. */
    data class Redirect(
        val url: String,
    ) : AuthorizationStatus

    data object Unknown : AuthorizationStatus
}

/** A valid access token: who it belongs to and what it may do. */
data class AccessGrant(
    val clientId: String,
    val clientName: String,
    val grantId: String,
    val scopes: Set<Scope>,
)

/** One client as the Clients screen shows it. */
data class ClientSummary(
    val id: String,
    val name: String,
    val redirectHost: String,
    val scopes: Set<Scope>,
    val connected: Boolean,
    val lastUsedAtMillis: Long?,
)

data class TokenResponse(
    val accessToken: String,
    val refreshToken: String,
    val expiresInSeconds: Long,
    val scope: String,
)

/**
 * The phone's own OAuth 2.1 authorization server (spec section 8): dynamic client registration,
 * authorization code with PKCE (S256 only), rotating single-use refresh tokens with reuse detection,
 * and revocation per client or all at once. Approval happens on the phone: [beginAuthorization] adds a
 * [ConsentRequest] to [pending], and the app answers it with [approve] or [deny].
 */
class AuthorizationServer(
    private val store: OAuthStore,
    private val clock: Clock = Clock.System,
    private val random: SecureRandom = SecureRandom(),
) {
    private var state: OAuthState = store.load()

    /** Whether the saved state still holds access that was revoked: neither saving nor deleting it worked. */
    private var savedIsStale = false
    private val codes = HashMap<String, AuthorizationCode>()
    private val waiting = HashMap<String, PendingAuthorization>()

    private val mutablePending = MutableStateFlow<List<ConsentRequest>>(emptyList())
    val pending: StateFlow<List<ConsentRequest>> = mutablePending.asStateFlow()

    private val mutableClients = MutableStateFlow(summaries())
    val clients: StateFlow<List<ClientSummary>> = mutableClients.asStateFlow()

    init {
        dropRemovedRelayGrants()
        dropSupersededGrants()
    }

    /**
     * Until 2026-12-25 approving a client again kept its earlier grants. Only the newest of a client's grants stays (they
     * are kept in the order given), even if the client never fetched tokens for it: the owner's last answer counts, and
     * the client signs in again. This holds in memory even when the save fails.
     */
    private fun dropSupersededGrants() {
        val newest =
            state.grants
                // Still here if dropping them could not be saved; they must not win over a phone grant.
                .filterNot { REMOVED_RELAY_SCOPE in it.scopes }
                .associateBy(Grant::clientId)
                .values
                .map(Grant::id)
                .toSet()
        if (newest.size == state.grants.size) return
        // Not revoke: a cleanup that cannot be saved is tried again at the next start, not worth signing every app out.
        val next = state.withoutGrants { it.id !in newest }
        runCatching { store.save(next) }
        adopt(next)
    }

    /**
     * The agent relay was removed (2026-12-10). Grants made for it go with their tokens; a client left with no
     * grant goes too, while a client that also holds a phone grant keeps it. A failed save keeps the old state, in
     * memory as on disk, and the drop is tried again at the next start.
     */
    private fun dropRemovedRelayGrants() {
        val relay = state.grants.filter { REMOVED_RELAY_SCOPE in it.scopes }
        if (relay.isEmpty()) return
        val grantIds = relay.map(Grant::id).toSet()
        val clientIds = relay.map(Grant::clientId).toSet()
        runCatching {
            update { s ->
                val grants = s.grants.filterNot { it.id in grantIds }
                val emptied = clientIds - grants.map(Grant::clientId).toSet()
                s.copy(
                    clients = s.clients.filterNot { it.id in emptied },
                    grants = grants,
                    tokens = s.tokens.filterNot { it.grantId in grantIds },
                )
            }
        }
    }

    private class AuthorizationCode(
        val clientId: String,
        val redirectUri: String,
        /** Whether the authorization request named [redirectUri]; only then must the exchange name it (RFC 6749 4.1.3). */
        val redirectUriSent: Boolean,
        val codeChallenge: String,
        val grantId: String,
        val expiresAtMillis: Long,
    )

    private class PendingAuthorization(
        var request: ConsentRequest,
        val redirectUri: String,
        val redirectUriSent: Boolean,
        val state: String?,
        val codeChallenge: String,
        var result: AuthorizationStatus = AuthorizationStatus.Waiting,
        var failedPairings: Int = 0,
        val resource: String? = null,
    )

    // Registration (RFC 7591)

    /** Registers a public client. [redirectUris] must be an allowed https callback, or http on a loopback address. */
    @Synchronized
    fun register(
        name: String?,
        redirectUris: List<String>,
    ): OAuthClient {
        if (redirectUris.isEmpty()) throw OAuthException("invalid_redirect_uri", "redirect_uris is required")
        redirectUris.forEach { uri ->
            if (!isAllowedRedirect(uri)) {
                throw OAuthException(
                    "invalid_redirect_uri",
                    "Redirect URIs must be Claude's, Grok's or Gemini's callback, or http on localhost: $uri",
                )
            }
        }
        dropAbandonedClients()
        if (state.clients.size >= MAX_CLIENTS) {
            dropOldestUnusedClient() ?: throw OAuthException("invalid_client_metadata", "Too many clients are registered")
        }
        val client =
            OAuthClient(
                id = "ppc_" + randomToken(CLIENT_ID_BYTES),
                // The client chose this name itself, so it is labelled unverified wherever it is shown.
                name = "Unverified: " + (cleanName(name)?.take(MAX_CLIENT_NAME) ?: hostOf(redirectUris.first())),
                redirectUris = redirectUris,
                createdAtMillis = clock.nowMillis(),
                verifiedApp = verifiedApp(redirectUris),
            )
        update { it.copy(clients = it.clients + client) }
        return client
    }

    // Authorization

    /**
     * Validates an authorization request and puts it in front of the owner. Returns the id the
     * browser waits on. Errors about the client or redirect URI are thrown, since they must not
     * redirect; other errors redirect back to the client.
     */
    @Synchronized
    fun beginAuthorization(params: Map<String, String>): String {
        val client =
            state.clients.firstOrNull { it.id == params["client_id"] }
                ?: throw OAuthException("invalid_client", "Unknown client_id. Register the client first.")
        val redirectUri =
            params["redirect_uri"]
                ?: client.redirectUris.singleOrNull()
                ?: throw OAuthException("invalid_request", "redirect_uri is required")
        if (redirectUri !in client.redirectUris) {
            throw OAuthException("invalid_request", "redirect_uri does not match a registered URI")
        }
        // Clients registered before the redirect rule tightened are held to it too.
        if (!isAllowedRedirect(redirectUri)) throw OAuthException("invalid_request", "redirect_uri is not allowed")

        val id = "par_" + randomToken(REQUEST_ID_BYTES)
        val oauthState = params["state"]

        fun fail(
            code: String,
            description: String,
        ): String {
            waiting[id] =
                PendingAuthorization(
                    request = ConsentRequest(id, client.id, shownName(client), hostOf(redirectUri), emptySet(), clock.nowMillis()),
                    redirectUri = redirectUri,
                    redirectUriSent = params["redirect_uri"] != null,
                    state = oauthState,
                    codeChallenge = "",
                    result = AuthorizationStatus.Redirect(errorRedirect(redirectUri, code, description, oauthState)),
                )
            return id
        }

        if (params["response_type"] != "code") return fail("unsupported_response_type", "Only response_type=code is supported")
        val challenge = params["code_challenge"]
        if (challenge.isNullOrEmpty()) return fail("invalid_request", "PKCE is required: send code_challenge")
        if (params["code_challenge_method"] != "S256") return fail("invalid_request", "Only code_challenge_method=S256 is supported")

        val requested = parseScopes(params["scope"]).filter { it in GRANTABLE }.toSet()
        val request =
            ConsentRequest(
                id = id,
                clientId = client.id,
                clientName = shownName(client),
                redirectHost = hostOf(redirectUri),
                requestedScopes = requested,
                createdAtMillis = clock.nowMillis(),
                pairingCode = pairingCode(),
            )
        expireStale()
        // One prompt per client: a newer request replaces the older one, so retrying never stacks prompts.
        waiting.filterValues { it.request.clientId == client.id && it.result == AuthorizationStatus.Waiting }.keys.forEach(::deny)
        val waitingNow = waiting.filterValues { it.result == AuthorizationStatus.Waiting }
        if (waitingNow.size >= MAX_PENDING) {
            // The oldest prompt gives way, so a flood of requests from other clients cannot keep the owner's sign-in out.
            waitingNow.minByOrNull { it.value.request.createdAtMillis }?.key?.let(::deny)
        }
        val resource =
            params["resource"]
                ?.trim()
                ?.trimEnd('/')
                ?.take(MAX_RESOURCE)
                ?.takeIf { it.isNotEmpty() }
        waiting[id] = PendingAuthorization(request, redirectUri, params["redirect_uri"] != null, oauthState, challenge, resource = resource)
        mutablePending.update { it + request }
        return id
    }

    /**
     * The browser sent the code shown on the phone. A right code lets the owner approve; too many wrong ones deny
     * the request. Returns whether the code matched.
     */
    @Synchronized
    fun pair(
        requestId: String,
        code: String,
    ): Boolean {
        val pendingAuth = waiting[requestId] ?: return false
        if (pendingAuth.result != AuthorizationStatus.Waiting || pendingAuth.request.paired) return false
        val matches = MessageDigest.isEqual(code.trim().uppercase().toByteArray(), pendingAuth.request.pairingCode.toByteArray())
        if (!matches) {
            if (++pendingAuth.failedPairings >= MAX_PAIRING_TRIES) deny(requestId)
            return false
        }
        pendingAuth.request = pendingAuth.request.copy(paired = true)
        mutablePending.update { list -> list.map { if (it.id == requestId) it.copy(paired = true) else it } }
        return true
    }

    /** Whether the browser has sent the right code for [requestId], so the phone may approve it. */
    @Synchronized
    fun isPaired(requestId: String): Boolean = waiting[requestId]?.request?.paired == true

    /**
     * The owner approved [requestId] with [scopes]. This replaces whatever the same client was allowed before, for any
     * address (the client chooses the address it names), so approving fewer scopes takes the others away.
     */
    @Synchronized
    fun approve(
        requestId: String,
        scopes: Set<Scope>,
    ) {
        // A prompt the owner has left too long is gone, even if nothing else has cleared it yet.
        expireStale()
        val pendingAuth = waiting[requestId] ?: return
        // The owner can approve only after the browser sent the code shown on the phone.
        if (pendingAuth.result != AuthorizationStatus.Waiting || !pendingAuth.request.paired) return
        val now = clock.nowMillis()
        val grant =
            Grant(
                id = "ppg_" + randomToken(REQUEST_ID_BYTES),
                clientId = pendingAuth.request.clientId,
                scopes = scopes.filter { it in GRANTABLE }.map(Scope::value).toSet(),
                createdAtMillis = now,
                resource = pendingAuth.resource,
            )
        // First, so that when saving fails the earlier access has ended and no new access was given.
        endGrants(grant.clientId)
        update { it.copy(grants = it.grants + grant) }
        replaceOlderConnections(grant)
        val code = "ppac_" + randomToken(TOKEN_BYTES)
        codes.values.removeAll { it.expiresAtMillis < now }
        codes[code] =
            AuthorizationCode(
                clientId = pendingAuth.request.clientId,
                redirectUri = pendingAuth.redirectUri,
                redirectUriSent = pendingAuth.redirectUriSent,
                codeChallenge = pendingAuth.codeChallenge,
                grantId = grant.id,
                expiresAtMillis = now + CODE_LIFETIME_MS,
            )
        pendingAuth.result = AuthorizationStatus.Redirect(withQuery(pendingAuth.redirectUri, "code" to code, "state" to pendingAuth.state))
        mutablePending.update { list -> list.filterNot { it.id == requestId } }
    }

    @Synchronized
    fun deny(requestId: String) {
        val pendingAuth = waiting[requestId] ?: return
        if (pendingAuth.result != AuthorizationStatus.Waiting) return
        pendingAuth.result =
            AuthorizationStatus.Redirect(
                errorRedirect(pendingAuth.redirectUri, "access_denied", "The phone's owner declined", pendingAuth.state),
            )
        mutablePending.update { list -> list.filterNot { it.id == requestId } }
    }

    @Synchronized
    fun authorizationStatus(requestId: String): AuthorizationStatus {
        expireStale()
        return waiting[requestId]?.result ?: AuthorizationStatus.Unknown
    }

    // Tokens

    /** The token endpoint, for `authorization_code` and `refresh_token` grants. */
    @Synchronized
    fun token(params: Map<String, String>): TokenResponse =
        when (params["grant_type"]) {
            "authorization_code" -> exchangeCode(params)
            "refresh_token" -> refresh(params)
            else -> throw OAuthException("unsupported_grant_type", "Use authorization_code or refresh_token")
        }

    private fun exchangeCode(params: Map<String, String>): TokenResponse {
        val code = codes.remove(params["code"].orEmpty()) ?: throw OAuthException("invalid_grant", "Unknown or used code")
        if (code.expiresAtMillis < clock.nowMillis()) throw OAuthException("invalid_grant", "The code expired")
        if (params["client_id"] != null && params["client_id"] != code.clientId) {
            throw OAuthException("invalid_grant", "The code was issued to another client")
        }
        // RFC 6749 4.1.3: the exchange must name the authorization request's redirect URI if that request named one. A
        // request that left it out used the client's only registered URI; the exchange may then leave it out too.
        val sentUri = params["redirect_uri"]
        if (sentUri != code.redirectUri && (code.redirectUriSent || sentUri != null)) {
            throw OAuthException("invalid_grant", "redirect_uri does not match the authorization request")
        }
        val verifier = params["code_verifier"] ?: throw OAuthException("invalid_request", "code_verifier is required")
        if (!pkceMatches(verifier, code.codeChallenge)) throw OAuthException("invalid_grant", "code_verifier does not match")
        return issue(code.grantId)
    }

    private fun refresh(params: Map<String, String>): TokenResponse {
        val presented = params["refresh_token"] ?: throw OAuthException("invalid_request", "refresh_token is required")
        val hash = sha256(presented)
        val record =
            state.tokens.firstOrNull { it.hash == hash && it.kind == TokenKind.REFRESH }
                ?: throw OAuthException("invalid_grant", "Unknown refresh token")
        val grant = state.grants.firstOrNull { it.id == record.grantId } ?: throw OAuthException("invalid_grant", "The grant was revoked")
        if (params["client_id"] != null && params["client_id"] != grant.clientId) {
            throw OAuthException("invalid_grant", "The token was issued to another client")
        }
        if (record.used) {
            // Reuse means the token leaked: end the whole grant (spec section 8).
            revokeGrant(grant.id)
            throw OAuthException("invalid_grant", "Refresh token reuse; the grant is revoked")
        }
        if (record.expiresAtMillis < clock.nowMillis()) throw OAuthException("invalid_grant", "The refresh token expired")
        update { s -> s.copy(tokens = s.tokens.map { if (it.hash == hash) it.copy(used = true) else it }) }
        return issue(grant.id)
    }

    private fun issue(grantId: String): TokenResponse {
        val grant = state.grants.first { it.id == grantId }
        val now = clock.nowMillis()
        val access = "ppat_" + randomToken(TOKEN_BYTES)
        val refresh = "pprt_" + randomToken(TOKEN_BYTES)
        update { s ->
            s.copy(
                // A used refresh token stays until it expires, so its reuse revokes the grant for its whole life.
                tokens =
                    s.tokens.filter { it.expiresAtMillis > now } +
                        TokenRecord(sha256(access), grantId, TokenKind.ACCESS, now + ACCESS_LIFETIME_MS) +
                        TokenRecord(sha256(refresh), grantId, TokenKind.REFRESH, now + REFRESH_LIFETIME_MS),
                grants = s.grants.map { if (it.id == grantId) it.copy(lastUsedAtMillis = now) else it },
            )
        }
        return TokenResponse(access, refresh, ACCESS_LIFETIME_MS / MILLIS_PER_SECOND, grant.scopes.sorted().joinToString(" "))
    }

    /** Resolves a bearer access token, or null when it is unknown, expired or revoked. */
    @Synchronized
    fun authenticate(accessToken: String): AccessGrant? {
        val hash = sha256(accessToken)
        val record = state.tokens.firstOrNull { it.hash == hash && it.kind == TokenKind.ACCESS } ?: return null
        if (record.expiresAtMillis < clock.nowMillis()) return null
        val grant = state.grants.firstOrNull { it.id == record.grantId } ?: return null
        val client = state.clients.firstOrNull { it.id == grant.clientId } ?: return null
        return AccessGrant(client.id, principalName(client), grant.id, grant.scopes.map(::Scope).toSet())
    }

    // Revocation

    /** Revokes every grant of [clientId] and forgets the client, from the Clients screen. */
    @Synchronized
    fun revokeClient(clientId: String) {
        endGrants(clientId) { s -> s.copy(clients = s.clients.filterNot { it.id == clientId }) }
    }

    /** The kill switch: every client loses access at once. */
    @Synchronized
    fun revokeAll() {
        codes.clear()
        waiting.keys.toList().forEach(::deny)
        // Written even when memory is empty: the saved state may be one that could not be read at the start.
        savedIsStale = true
        revoke { OAuthState() }
    }

    /** RFC 7009: revoking either token of a grant ends the grant. Unknown tokens are ignored. */
    @Synchronized
    fun revokeToken(token: String) {
        val hash = sha256(token)
        state.tokens.firstOrNull { it.hash == hash }?.let { revokeGrant(it.grantId) }
    }

    private fun revokeGrant(grantId: String) = revoke { s -> s.withoutGrants { it.id == grantId } }

    /** Ends every grant of [clientId] with its tokens and codes not exchanged yet, and applies [andThen] in the same save. */
    private fun endGrants(
        clientId: String,
        andThen: (OAuthState) -> OAuthState = { it },
    ) {
        codes.values.removeAll { it.clientId == clientId }
        revoke { s -> andThen(s.withoutGrants { it.clientId == clientId }) }
    }

    /** This state without the grants that match [ended], and without their tokens. */
    private fun OAuthState.withoutGrants(ended: (Grant) -> Boolean): OAuthState {
        val ids = grants.filter(ended).map(Grant::id).toSet()
        return copy(grants = grants.filterNot { it.id in ids }, tokens = tokens.filterNot { it.grantId in ids })
    }

    // Internals

    /**
     * Saves the changed state, then adopts it, so a failed save leaves memory as it is on disk. For additions such as
     * registering and issuing tokens: nothing the client was told about is lost at the next start.
     */
    private fun update(change: (OAuthState) -> OAuthState) {
        val next = change(state)
        save(next)
        adopt(next)
    }

    /**
     * Adopts a revocation even when its save fails (full storage), so the revoked access ends now. What was saved before
     * is then deleted, or the access would come back at the next start, and that may make room to save again. Until a
     * save succeeds, a restart signs every app out. Throws only when deleting fails too; the next revocation tries again.
     */
    private fun revoke(change: (OAuthState) -> OAuthState) {
        val next = change(state)
        // Nothing to take away, such as a new app's first approval, so nothing worth deleting the saved state for.
        if (next == state && !savedIsStale) return
        adopt(next)
        savedIsStale = true
        val failure = runCatching { save(next) }.exceptionOrNull() ?: return
        runCatching { store.clear() }.onFailure { throw failure }
        savedIsStale = false
        runCatching { save(next) }
    }

    private fun save(next: OAuthState) {
        store.save(next)
        savedIsStale = false
    }

    private fun adopt(next: OAuthState) {
        state = next
        mutableClients.value = summaries()
    }

    private fun summaries(): List<ClientSummary> =
        state.clients.map { client ->
            val grants = state.grants.filter { it.clientId == client.id }
            ClientSummary(
                id = client.id,
                name = shownName(client),
                redirectHost = hostOf(client.redirectUris.first()),
                scopes = grants.flatMap { it.scopes }.map(::Scope).toSet(),
                connected = grants.isNotEmpty(),
                lastUsedAtMillis = grants.maxOfOrNull { it.lastUsedAtMillis },
            )
        }

    /**
     * How the client shows next to its sign-in host, on the consent prompt and the Clients screen. A client whose
     * redirect URIs are all one known app's callback is that app ("Claude", "Grok", "Gemini"): only that app can receive its
     * codes, whatever name it chose. Any other client shows its self-chosen name, labelled unverified.
     */
    private fun shownName(client: OAuthClient): String = client.verifiedApp ?: verifiedApp(client.redirectUris) ?: client.name

    /**
     * How the client shows in confirmations, the activity log and the control pill: the app it is proven to be, or
     * else its unverified name with the host it signed in from, so a client calling itself "Claude" from elsewhere
     * cannot pass for Claude.
     */
    private fun principalName(client: OAuthClient): String {
        (client.verifiedApp ?: verifiedApp(client.redirectUris))?.let { return it }
        val host = hostOf(client.redirectUris.first())
        return if (client.name == host) host else "${client.name} ($host)"
    }

    /**
     * Reconnecting an app registers it again, so the owner's approval of the new one removes the earlier copies of
     * the same connection: the same self-chosen name and redirect URIs, signed in for the same MCP address (or one
     * that is not known). It runs only on the owner's approval, so registering a look-alike cannot remove anything,
     * and a second connector that signs in to a different address (Funnel and tailnet, say) keeps its own.
     */
    private fun replaceOlderConnections(grant: Grant) {
        val client = state.clients.firstOrNull { it.id == grant.clientId } ?: return
        val older =
            state.clients
                .filter { it.id != client.id && it.name == client.name && it.redirectUris.toSet() == client.redirectUris.toSet() }
                .filter { other ->
                    val grants = state.grants.filter { it.clientId == other.id }
                    grants.isEmpty() || grants.any { it.resource == null || grant.resource == null || it.resource == grant.resource }
                }
        older.forEach { revokeClient(it.id) }
    }

    /** Registrations the owner never approved within a day were abandoned sign-ins; they go. */
    private fun dropAbandonedClients() {
        val cutoff = clock.nowMillis() - ABANDONED_CLIENT_MS
        val withGrants = state.grants.map(Grant::clientId).toSet()
        val waitingFor = waiting.values.map { it.request.clientId }.toSet()
        val abandoned =
            state.clients
                .filter { it.id !in withGrants && it.id !in waitingFor && it.createdAtMillis < cutoff }
                .map(OAuthClient::id)
                .toSet()
        if (abandoned.isNotEmpty()) update { s -> s.copy(clients = s.clients.filterNot { it.id in abandoned }) }
    }

    private fun dropOldestUnusedClient(): Unit? {
        val withGrants = state.grants.map(Grant::clientId).toSet()
        val victim = state.clients.filter { it.id !in withGrants }.minByOrNull(OAuthClient::createdAtMillis) ?: return null
        update { s -> s.copy(clients = s.clients.filterNot { it.id == victim.id }) }
        return Unit
    }

    private fun expireStale() {
        val cutoff = clock.nowMillis() - PENDING_LIFETIME_MS
        val stale = waiting.filterValues { it.request.createdAtMillis < cutoff }.keys
        if (stale.isEmpty()) return
        waiting.keys.removeAll(stale)
        mutablePending.update { list -> list.filterNot { it.id in stale } }
        codes.values.removeAll { it.expiresAtMillis < clock.nowMillis() }
    }

    private fun randomToken(bytes: Int): String {
        val buffer = ByteArray(bytes)
        random.nextBytes(buffer)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buffer)
    }

    /** A short code the owner reads off the phone and types into the browser. No look-alike characters. */
    private fun pairingCode() = (1..PAIRING_CODE_LENGTH).map { PAIRING_ALPHABET[random.nextInt(PAIRING_ALPHABET.length)] }.joinToString("")

    companion object {
        /** Scopes a remote client can be granted; shell and Termux stay behind their own toggles. */
        val GRANTABLE: Set<Scope> = Scope.KNOWN - setOf(Scope.SHELL_EXEC, Scope.TERMUX_RUN)

        private const val REMOVED_RELAY_SCOPE = "agent:relay"

        const val ACCESS_LIFETIME_MS = 60 * 60 * 1000L
        const val REFRESH_LIFETIME_MS = 30 * 24 * 60 * 60 * 1000L
        const val CODE_LIFETIME_MS = 60 * 1000L

        /** How long a browser may wait for the owner to answer. */
        const val PENDING_LIFETIME_MS = 5 * 60 * 1000L

        private const val TOKEN_BYTES = 32
        private const val CLIENT_ID_BYTES = 16
        private const val REQUEST_ID_BYTES = 16
        private const val MAX_CLIENTS = 50
        private const val MAX_RESOURCE = 300
        private const val ABANDONED_CLIENT_MS = 24 * 60 * 60 * 1000L
        private const val MAX_NAME_LENGTH = 80

        /** Sign-ins that may wait for the owner at once, across all clients. */
        private const val MAX_PENDING = 8
        private const val MAX_CLIENT_NAME = 40
        private const val MAX_PAIRING_TRIES = 5
        private const val PAIRING_CODE_LENGTH = 6
        private const val PAIRING_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

        /** An app's https sign-in callback: the paths that may receive a code. */
        private class Callback(
            val app: String,
            val path: Regex,
        )

        private val CLAUDE = Callback("Claude", Regex("/api/mcp/auth_callback"))

        /** Grok (web) sends its callback with a trailing slash, so both forms are allowed. */
        private val GROK = Callback("Grok", Regex("/connectors-oauth-exchange-code/?"))

        /**
         * Gemini signs in through Google's OAuth relay, which passes a code on to whichever Google project the path
         * names. So only the ids of Gemini's custom apps are allowed: 24 hex digits, or an id and the server's name.
         */
        private val GEMINI = Callback("Gemini", Regex("/[ra]/user_bound_custom-mcp-[A-Za-z0-9_-]{1,128}"))

        /** The https callbacks that may receive a code, by host. Gemini registers its live, sandbox and test hosts together. */
        private val HTTPS_CALLBACKS =
            mapOf(
                "claude.ai" to CLAUDE,
                "claude.com" to CLAUDE,
                "grok.com" to GROK,
                "oauth-redirect.googleusercontent.com" to GEMINI,
                "oauth-redirect-sandbox.googleusercontent.com" to GEMINI,
                "oauth-redirect-test.googleusercontent.com" to GEMINI,
            )

        /** The app whose https callback [uri] is, or null. Nothing but host and path may be there: no port, user or query. */
        private fun callbackApp(uri: URI): String? {
            if (uri.scheme != "https" || uri.rawQuery != null || uri.rawFragment != null) return null
            return HTTPS_CALLBACKS[uri.rawAuthority?.lowercase()]?.takeIf { it.path.matches(uri.rawPath) }?.app
        }

        /** The app every one of [redirectUris] belongs to, by its exact callback; null when they do not all name one app. */
        fun verifiedApp(redirectUris: List<String>): String? =
            redirectUris
                .map { uri ->
                    val parsed = runCatching { URI(uri) }.getOrNull() ?: return null
                    callbackApp(parsed) ?: return null
                }.distinct()
                .singleOrNull()

        /** A client's name on one line, without control characters, or null when nothing is left. */
        fun cleanName(name: String?): String? =
            name
                ?.map { if (it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()) ' ' else it }
                ?.joinToString("")
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.take(MAX_NAME_LENGTH)
                ?.takeIf(String::isNotEmpty)

        private const val MILLIS_PER_SECOND = 1000L
        private const val MIN_VERIFIER = 43
        private const val MAX_VERIFIER = 128

        fun parseScopes(value: String?): Set<Scope> =
            value
                .orEmpty()
                .split(' ')
                .filter(String::isNotBlank)
                .mapNotNull { runCatching { Scope(it) }.getOrNull() }
                .toSet()

        fun sha256(value: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(value.toByteArray())
                .joinToString("") { "%02x".format(it) }

        fun pkceMatches(
            verifier: String,
            challenge: String,
        ): Boolean {
            if (verifier.length !in MIN_VERIFIER..MAX_VERIFIER) return false
            val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
            val computed = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            return MessageDigest.isEqual(computed.toByteArray(), challenge.toByteArray())
        }

        /** Claude's, Grok's or Gemini's own OAuth callback, or a loopback address for tools on this phone. Nothing else may receive a code. */
        fun isAllowedRedirect(uri: String): Boolean {
            val parsed = runCatching { URI(uri) }.getOrNull() ?: return false
            if (parsed.fragment != null || parsed.host.isNullOrEmpty()) return false
            return when (parsed.scheme) {
                "https" -> callbackApp(parsed) != null
                "http" -> parsed.host in setOf("localhost", "127.0.0.1", "[::1]", "::1")
                else -> false
            }
        }

        fun hostOf(uri: String): String = runCatching { URI(uri).host }.getOrNull() ?: uri

        private fun withQuery(
            uri: String,
            vararg params: Pair<String, String?>,
        ): String {
            val query =
                params
                    .filter { it.second != null }
                    .joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
            return uri + (if ('?' in uri) "&" else "?") + query
        }

        private fun errorRedirect(
            uri: String,
            code: String,
            description: String,
            state: String?,
        ) = withQuery(uri, "error" to code, "error_description" to description, "state" to state)
    }
}
