package app.pocketpilot.server.http

import app.pocketpilot.core.model.Session
import app.pocketpilot.core.orchestrator.SessionFactory
import app.pocketpilot.server.oauth.AuthorizationServer
import app.pocketpilot.server.oauth.PROTECTED_RESOURCE_PATH
import app.pocketpilot.server.oauth.protectedResourceMetadataUrl
import app.pocketpilot.server.relay.RelayPrincipals
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.header
import io.ktor.server.request.host
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.util.AttributeKey
import java.security.MessageDigest

/** Who a request to the MCP endpoint acts as, once [McpAuth] has accepted it. */
internal val SessionStarter = AttributeKey<() -> Session>("pocketpilot.session")

/** The credential key bound to an MCP session. Not the display name: two grants can share a name. */
internal val CallerKey = AttributeKey<McpCaller>("pocketpilot.caller")

/** One accepted token: a stable key for session binding, and how to open its [Session]. */
internal class McpCaller(
    val key: String,
    val openSession: () -> Session,
)

class McpAuthConfig {
    /** The per-install local token, read on every request so rotation takes effect at once. */
    var localToken: () -> String = { error("McpAuth needs a local token provider") }

    /**
     * Resolves a relay bearer to `claude-dispatcher` or `grok-entry`, or null. Accepted on both ports.
     * These tokens are not the local token: the local token still never works from outside.
     */
    var relayToken: (String) -> String? = { null }

    /** OAuth for remote clients; without it only the local token and relay tokens work. */
    var oauth: AuthorizationServer? = null
    var sessions: SessionFactory = SessionFactory()
    var bindings: McpSessionBindings = McpSessionBindings()

    /** Called for each authenticated request to `/mcp` that is served, so the server can count them. */
    var onRequest: () -> Unit = {}

    /** Host names the remote port answers to, such as the Tailscale node's `*.ts.net` name. */
    var remoteHosts: () -> Set<String> = { emptySet() }
    var remotePort: Int = -1
}

/**
 * Guards both loopback ports (spec section 5).
 *
 * - The local port, for apps on the phone, answers to localhost names only and accepts the local token,
 *   a relay bearer, or an OAuth access token.
 * - The remote port, fed only by a network provider's forwarder, answers to the provider's host names
 *   only. It accepts OAuth access tokens and the two relay bearers. The local token never works from outside.
 *
 * A missing or bad token on `/mcp` gets 401 with the protected resource metadata URL, which is how
 * clients such as Claude find the authorization server.
 */
val McpAuth =
    createApplicationPlugin("McpAuth", ::McpAuthConfig) {
        val config = pluginConfig
        onCall { call ->
            val remote = call.isRemote(config.remotePort)
            val host = call.request.host().lowercase()
            val hostAllowed = if (remote) host in config.remoteHosts().map(String::lowercase) else host in LOCAL_HOSTS
            if (!hostAllowed) {
                call.respondText("Unknown host", status = HttpStatusCode.Forbidden)
                return@onCall
            }
            // MCP clients and OAuth redirects send no Origin; a web page in the phone's browser does.
            val origin = call.request.header(HttpHeaders.Origin)
            if (origin != null && originHost(origin) != host) {
                call.respondText("Cross-site requests are not allowed", status = HttpStatusCode.Forbidden)
                return@onCall
            }
            // Routing ignores empty segments and decodes each one, so `//mcp` and `/%6Dcp` reach `/mcp`: check that path.
            // Anything that cannot be decoded is checked too.
            val routed = runCatching { routedPath(call.request.path()) }.getOrNull()
            if (routed != null && !routed.startsWith(PROTECTED_RESOURCE_PATH)) return@onCall

            val presented =
                call.request
                    .header(HttpHeaders.Authorization)
                    ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                    ?.substring(BEARER_PREFIX_LENGTH)
                    ?.trim()

            val caller = presented?.let { config.callerFor(it, remote) }
            if (caller != null) {
                // No server-initiated messages are sent (tools are not listChanged), so the optional GET stream would only sit
                // open. A client that left such a stream half-closed kept Ktor's CIO selector spinning on every IO thread.
                // Streamable HTTP lets a server refuse it with 405; clients then use POST only.
                if (call.request.httpMethod == HttpMethod.Get) {
                    call.response.headers.append(HttpHeaders.Allow, "POST, DELETE")
                    call.respondText("This server sends no stream; use POST", status = HttpStatusCode.MethodNotAllowed)
                    return@onCall
                }
                // After the GET check: a client retrying the refused stream is not work, and must not hold off SpinWatchdog.
                config.onRequest()
                val sessionId = call.request.header(MCP_SESSION_HEADER)
                if (sessionId != null) {
                    when (config.bindings.allows(sessionId, caller.key)) {
                        false -> {
                            // 404 is how streamable HTTP says "no such session": the client opens a new one instead of
                            // signing in again, which a 401 would start.
                            call.respondText(
                                "This session was opened by another client; start a new session",
                                status = HttpStatusCode.NotFound,
                            )
                            return@onCall
                        }

                        true -> {
                            if (call.request.httpMethod == HttpMethod.Delete) config.bindings.unbind(sessionId)
                        }

                        null -> {
                            Unit
                        }
                    }
                }
                call.attributes.put(CallerKey, caller)
                call.attributes.put(SessionStarter, caller.openSession)
                // The SDK assigns the session id while handling initialize, then puts it on the response.
                // Bind it before the body is sent, so a later request can be checked against this credential.
                // Only a request without a session id opens one: binding the id a request carried would add back a
                // session just deleted, or any made-up id the SDK is about to answer 404 for.
                if (sessionId == null) {
                    call.response.pipeline.intercept(ApplicationSendPipeline.Before) {
                        call.response.headers[MCP_SESSION_HEADER]?.let { config.bindings.bind(it, caller.key) }
                    }
                }
                return@onCall
            }

            val metadata = protectedResourceMetadataUrl(call.issuer(config.remotePort))
            call.response.header(
                HttpHeaders.WWWAuthenticate,
                "Bearer realm=\"pocketpilot\", resource_metadata=\"$metadata\"" +
                    if (presented != null) ", error=\"invalid_token\"" else "",
            )
            call.respondText(
                if (presented == null) "Sign in required" else "Invalid or expired token",
                status = HttpStatusCode.Unauthorized,
            )
        }
    }

internal fun ApplicationCall.isRemote(remotePort: Int): Boolean = request.local.localPort == remotePort

/** `https://<host>` on the remote port, `http://<host:port>` on the local one. */
internal fun ApplicationCall.issuer(remotePort: Int): String =
    if (isRemote(remotePort)) {
        "https://" + request.host()
    } else {
        "http://" + request.host() + ":" + request.local.localPort
    }

/**
 * The key failed attempts and rate limits are counted under. Remote clients arrive through a forwarder, so
 * their connection address is always the forwarder's, and X-Forwarded-For is written by the client, so it
 * cannot tell clients apart. All remote clients therefore share one key: a remote attacker can block remote
 * clients for an hour, but cannot block the local token or the apps on the phone.
 */
internal fun ApplicationCall.clientAddress(remotePort: Int): String = if (isRemote(remotePort)) REMOTE_KEY else request.local.remoteAddress

/** [path] as routing sees it: empty and `.` segments dropped, `..` resolved, each segment decoded. */
internal fun routedPath(path: String): String {
    val segments = ArrayDeque<String>()
    for (raw in path.substringBefore('?').split('/')) {
        when (val segment = raw.decodeURLPart()) {
            "", "." -> Unit
            ".." -> segments.removeLastOrNull()
            else -> segments.addLast(segment)
        }
    }
    return "/" + segments.joinToString("/")
}

/** The host of an Origin header, lowercased; null for "null" or anything unparsable. */
internal fun originHost(origin: String): String? =
    runCatching {
        java.net
            .URI(origin)
            .host
            ?.lowercase()
    }.getOrNull()

private val LOCAL_HOSTS = setOf("127.0.0.1", "localhost", "[::1]", "::1")
private const val REMOTE_KEY = "remote"
private const val BEARER_PREFIX_LENGTH = 7
internal const val MCP_SESSION_HEADER = "Mcp-Session-Id"

/**
 * The credential [token] belongs to, or null. The local token is refused on the remote port.
 * A relay bearer is accepted on both ports and can only open a relay session.
 * An OAuth grant that is only `agent:relay` for Claude or Grok is that side's relay credential.
 */
private fun McpAuthConfig.callerFor(
    token: String,
    remote: Boolean,
): McpCaller? {
    if (!remote && constantTimeEquals(token, localToken())) {
        return McpCaller("local") { sessions.localTokenSession() }
    }
    relayToken(token)?.let { name ->
        if (name !in RelayPrincipals.ALL) return null
        return McpCaller("relay:$name") { sessions.relaySession(name) }
    }
    val grant = oauth?.authenticate(token) ?: return null
    val relay = RelayPrincipals.oauthRelay(grant.clientName, grant.scopes)
    val key = "oauth:${grant.clientId}:${grant.grantId}"
    return if (relay != null) {
        McpCaller(key) { sessions.relaySession(relay) }
    } else {
        McpCaller(key) { sessions.clientSession(grant.clientName, grant.scopes) }
    }
}

private fun constantTimeEquals(
    a: String,
    b: String,
): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
