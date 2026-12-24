package app.pocketpilot.server.http

import app.pocketpilot.core.model.Session
import app.pocketpilot.core.orchestrator.SessionFactory
import app.pocketpilot.server.oauth.AuthorizationServer
import app.pocketpilot.server.oauth.PROTECTED_RESOURCE_PATH
import app.pocketpilot.server.oauth.protectedResourceMetadataUrl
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

    /** OAuth for remote clients; without it only the local token works. */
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
 * - The local port, for apps on the phone, answers to localhost names only and accepts the local token
 *   or an OAuth access token.
 * - The remote port, fed only by a network provider's forwarder, answers to the provider's host names
 *   only and accepts OAuth access tokens only, so the local token never works from outside.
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
                    // 404 is how streamable HTTP says "no such session": the client opens a new one instead of signing in
                    // again, which a 401 would start. It answers an id another credential opened, and one with no binding: every
                    // session opened here is bound, so that id is made up, or its binding was dropped to keep the map small and
                    // any token could use it.
                    if (!config.bindings.allows(sessionId, caller.key)) {
                        call.respondText("Unknown session; start a new session", status = HttpStatusCode.NotFound)
                        return@onCall
                    }
                    if (call.request.httpMethod == HttpMethod.Delete) config.bindings.unbind(sessionId)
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
 * The key failed attempts and rate limits are counted under. Remote clients arrive through PocketPilot's own forwarder
 * (network/gonet), which replaces any X-Forwarded-For the client sent with the address it connected from, the Funnel
 * client's included. Remote clients are therefore counted by that address, IPv6 ones by their /64, so one remote client
 * cannot block the others. A remote request without a usable address (from an app on the phone that called the remote
 * port itself) shares one key. The remote port is loopback, so only an app on the phone could forge the header.
 */
internal fun ApplicationCall.clientAddress(remotePort: Int): String {
    if (!isRemote(remotePort)) return request.local.remoteAddress
    val forwarded = request.header(HttpHeaders.XForwardedFor)?.let(::forwardedClient) ?: return REMOTE_KEY
    return "$REMOTE_KEY:$forwarded"
}

/**
 * The group [clientAddress] keys share a second, total rate limit under: every remote caller, whatever its address, so
 * many addresses together still cannot flood the owner with sign-in prompts. Null for local callers.
 */
internal fun ApplicationCall.clientGroup(remotePort: Int): String? = if (isRemote(remotePort)) REMOTE_KEY else null

/** The one address [value] names, an IPv6 one cut to its /64; null for a list, a name or anything else. */
internal fun forwardedClient(value: String): String? {
    val text = value.trim()
    if (isIpv4Literal(text)) return text
    // Only a validated numeric literal reaches getByName, so it never looks up a name.
    if (!isIpv6Literal(text)) return null
    val address = runCatching { java.net.InetAddress.getByName(text) }.getOrNull() ?: return null
    val bytes = address.address
    if (bytes.size == IPV4_BYTES) return address.hostAddress
    return bytes.take(IPV6_PREFIX_BYTES).chunked(2).joinToString(":") { (a, b) ->
        "%x".format(((a.toInt() and 0xff) shl 8) or (b.toInt() and 0xff))
    } +
        "::/64"
}

private fun isIpv4Literal(text: String): Boolean =
    IPV4
        .matchEntire(text)
        ?.groupValues
        ?.drop(1)
        ?.all { it.toInt() <= MAX_OCTET } == true

/** A plain IPv6 literal: hex groups with at most one `::`, optionally ending in an IPv4 address; no zone or brackets. */
private fun isIpv6Literal(text: String): Boolean {
    if (text.length > MAX_IPV6_TEXT || ':' !in text) return false
    val halves = text.split("::")
    if (halves.size > 2) return false
    val groups = halves.map { half -> if (half.isEmpty()) emptyList() else half.split(':') }
    val all = groups.flatten()
    val last = all.lastOrNull()
    val ipv4Tail = last != null && '.' in last
    // An IPv4 part may only end the literal.
    if (ipv4Tail && (!isIpv4Literal(last) || !text.endsWith(last))) return false
    val hex = if (ipv4Tail) all.dropLast(1) else all
    if (!hex.all(IPV6_GROUP::matches)) return false
    val units = hex.size + if (ipv4Tail) 2 else 0
    return if (halves.size == 2) units < IPV6_GROUPS else units == IPV6_GROUPS
}

private val IPV4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
private val IPV6_GROUP = Regex("""^[0-9a-fA-F]{1,4}$""")
private const val MAX_OCTET = 255
private const val IPV6_GROUPS = 8
private const val MAX_IPV6_TEXT = 45
private const val IPV4_BYTES = 4
private const val IPV6_PREFIX_BYTES = 8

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
 */
private fun McpAuthConfig.callerFor(
    token: String,
    remote: Boolean,
): McpCaller? {
    if (!remote && constantTimeEquals(token, localToken())) {
        return McpCaller("local") { sessions.localTokenSession() }
    }
    val grant = oauth?.authenticate(token) ?: return null
    return McpCaller("oauth:${grant.clientId}:${grant.grantId}") { sessions.clientSession(grant.clientName, grant.scopes) }
}

private fun constantTimeEquals(
    a: String,
    b: String,
): Boolean = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
