package app.pocketpilot.server.oauth

import app.pocketpilot.core.model.Scope
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.parseQueryString
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

private const val HOUR_MS = 60 * 60 * 1000L

// Per address, and for all addresses of one group (all remote clients) together.
private const val MAX_REGISTRATIONS_PER_HOUR = 5
private const val MAX_GROUP_REGISTRATIONS_PER_HOUR = 10
private const val MAX_AUTHORIZATIONS_PER_HOUR = 10
private const val MAX_GROUP_AUTHORIZATIONS_PER_HOUR = 20

/** Path of the MCP endpoint these routes protect. */
const val PROTECTED_RESOURCE_PATH = "/mcp"

/** The protected resource metadata URL that a 401 from the MCP endpoint points clients to. */
fun protectedResourceMetadataUrl(issuer: String) = "$issuer/.well-known/oauth-protected-resource"

/**
 * The OAuth endpoints (spec section 8): metadata (RFC 8414 and RFC 9728), registration (RFC 7591),
 * authorize, token and revocation (RFC 7009).
 *
 * [issuer] gives the public base URL a request arrived on, such as `https://pocketpilot-x.ts.net`, and
 * [clientAddress] the address used for lockout and rate limits. [clientGroup] names the group the caller's address belongs
 * to, such as all remote clients, which shares one cap on registration and authorize as well; null for none.
 */
fun Route.oauthRoutes(
    server: AuthorizationServer,
    lockout: Lockout,
    issuer: (ApplicationCall) -> String,
    clientAddress: (ApplicationCall) -> String,
    clientGroup: (ApplicationCall) -> String? = { null },
    registrations: RequestLimit = RequestLimit(MAX_REGISTRATIONS_PER_HOUR, HOUR_MS, MAX_GROUP_REGISTRATIONS_PER_HOUR),
    authorizations: RequestLimit = RequestLimit(MAX_AUTHORIZATIONS_PER_HOUR, HOUR_MS, MAX_GROUP_AUTHORIZATIONS_PER_HOUR),
) {
    val metadata: (ApplicationCall) -> JsonObject = { call -> authorizationServerMetadata(issuer(call)) }
    get("/.well-known/oauth-authorization-server") { call.respondJson(metadata(call)) }
    get("/.well-known/oauth-authorization-server/mcp") { call.respondJson(metadata(call)) }
    get("/.well-known/openid-configuration") { call.respondJson(metadata(call)) }
    get("/.well-known/oauth-protected-resource") { call.respondJson(protectedResourceMetadata(issuer(call))) }
    get("/.well-known/oauth-protected-resource/mcp") { call.respondJson(protectedResourceMetadata(issuer(call))) }

    post("/register") {
        if (!registrations.tryAcquire(clientAddress(call), clientGroup(call))) {
            call.respondOAuthError(OAuthException("invalid_client_metadata", "Too many registrations; try again later", 429))
            return@post
        }
        // JSON only, so a plain HTML form on another site cannot register without a CORS preflight.
        if (call.request.contentType().withoutParameters() != ContentType.Application.Json) {
            call.respondOAuthError(OAuthException("invalid_client_metadata", "Send the registration as application/json"))
            return@post
        }
        val text = call.boundedBody() ?: return@post
        val body = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
        if (body == null) {
            call.respondOAuthError(OAuthException("invalid_client_metadata", "The body must be a JSON object"))
            return@post
        }
        try {
            val redirectUris =
                body["redirect_uris"]?.let { element -> element.jsonArray.map { it.jsonPrimitive.content } }.orEmpty()
            val client = server.register(body["client_name"]?.jsonPrimitive?.content, redirectUris)
            call.respondJson(
                buildJsonObject {
                    put("client_id", client.id)
                    put("client_id_issued_at", client.createdAtMillis / MILLIS_PER_SECOND)
                    put("client_name", client.name)
                    put("redirect_uris", JsonArray(client.redirectUris.map(::JsonPrimitive)))
                    put("token_endpoint_auth_method", "none")
                    putJsonArray("grant_types") {
                        add(JsonPrimitive("authorization_code"))
                        add(JsonPrimitive("refresh_token"))
                    }
                    putJsonArray("response_types") { add(JsonPrimitive("code")) }
                },
                HttpStatusCode.Created,
            )
        } catch (e: OAuthException) {
            call.respondOAuthError(e)
        } catch (e: IllegalArgumentException) {
            call.respondOAuthError(OAuthException("invalid_client_metadata", "redirect_uris must be an array of strings"))
        }
    }

    get("/authorize") {
        if (!authorizations.tryAcquire(clientAddress(call), clientGroup(call))) {
            call.respondHtml(errorPage("Too many sign-in attempts. Try again later."), HttpStatusCode.TooManyRequests)
            return@get
        }
        val params =
            call.request.queryParameters
                .entries()
                .associate { it.key to it.value.first() }
        try {
            val id = server.beginAuthorization(params)
            call.respondWaitingOrRedirect(server, id)
        } catch (e: OAuthException) {
            call.respondHtml(errorPage(e.description), HttpStatusCode.BadRequest)
        }
    }

    get("/authorize/wait") {
        call.respondWaitingOrRedirect(server, call.request.queryParameters["request"].orEmpty())
    }

    // The browser sends the code the phone shows. Only then can the owner approve on the phone.
    post("/authorize/pair") {
        val form = call.boundedForm() ?: return@post
        val requestId = form["request"].orEmpty()
        if (server.pair(requestId, form["code"].orEmpty())) {
            call.respondRedirect("/authorize/wait?request=${java.net.URLEncoder.encode(requestId, "UTF-8")}", permanent = false)
        } else {
            call.respondWaitingOrRedirect(server, requestId, wrongCode = true)
        }
    }

    post("/token") {
        val params = (call.boundedForm() ?: return@post).entries().associate { it.key to it.value.first() }
        // A failing client is counted by its own client_id, so a client behind a shared address (the remote port without
        // a forwarded address, or one NAT) does not lock out the others there. A client_id
        // is public, so a blocked client still gets its valid grants: anyone can send bad ones, but only the owner's
        // client holds a code or refresh token that succeeds. The block refuses failures only.
        val address = params["client_id"]?.let { "client:$it" } ?: clientAddress(call)
        val blocked = lockout.isBlocked(address)
        try {
            val tokens = server.token(params)
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondJson(
                buildJsonObject {
                    put("access_token", tokens.accessToken)
                    put("token_type", "Bearer")
                    put("expires_in", tokens.expiresInSeconds)
                    put("refresh_token", tokens.refreshToken)
                    put("scope", tokens.scope)
                },
            )
        } catch (e: OAuthException) {
            if (e.code == "invalid_grant") lockout.recordFailure(address)
            if (blocked) {
                call.respondOAuthError(OAuthException("invalid_client", "Too many failed attempts; try again in an hour", 429))
            } else {
                call.respondOAuthError(e)
            }
        }
    }

    post("/revoke") {
        (call.boundedForm() ?: return@post)["token"]?.let(server::revokeToken)
        call.respondText("", status = HttpStatusCode.OK)
    }
}

// These endpoints answer anyone who can reach the phone, so a body is read only up to this size.
private const val MAX_BODY_BYTES = 64 * 1024

/** The request body, or null after answering 413 when it is longer than [MAX_BODY_BYTES]. */
private suspend fun ApplicationCall.boundedBody(): String? {
    val bytes = receiveChannel().readRemaining(MAX_BODY_BYTES + 1L).readByteArray()
    if (bytes.size > MAX_BODY_BYTES) {
        respondText("The request body is too large", status = HttpStatusCode.PayloadTooLarge)
        return null
    }
    return bytes.decodeToString()
}

/** A form body read with [boundedBody]; empty when the body is not a form. */
private suspend fun ApplicationCall.boundedForm(): Parameters? {
    val text = boundedBody() ?: return null
    return if (request.contentType().withoutParameters() ==
        ContentType.Application.FormUrlEncoded
    ) {
        parseQueryString(text)
    } else {
        Parameters.Empty
    }
}

/** RFC 8414 metadata for [issuer]. */
fun authorizationServerMetadata(issuer: String): JsonObject =
    buildJsonObject {
        put("issuer", issuer)
        put("authorization_endpoint", "$issuer/authorize")
        put("token_endpoint", "$issuer/token")
        put("registration_endpoint", "$issuer/register")
        put("revocation_endpoint", "$issuer/revoke")
        putJsonArray("response_types_supported") { add(JsonPrimitive("code")) }
        putJsonArray("grant_types_supported") {
            add(JsonPrimitive("authorization_code"))
            add(JsonPrimitive("refresh_token"))
        }
        putJsonArray("code_challenge_methods_supported") { add(JsonPrimitive("S256")) }
        putJsonArray("token_endpoint_auth_methods_supported") { add(JsonPrimitive("none")) }
        put("scopes_supported", scopesJson())
    }

/** RFC 9728 metadata for the MCP endpoint behind [issuer]. */
fun protectedResourceMetadata(issuer: String): JsonObject =
    buildJsonObject {
        put("resource", issuer + PROTECTED_RESOURCE_PATH)
        putJsonArray("authorization_servers") { add(JsonPrimitive(issuer)) }
        putJsonArray("bearer_methods_supported") { add(JsonPrimitive("header")) }
        put("scopes_supported", scopesJson())
        put("resource_name", "PocketPilot")
    }

private fun scopesJson() =
    JsonArray(
        AuthorizationServer.GRANTABLE
            .map(Scope::value)
            .sorted()
            .map(::JsonPrimitive),
    )

private suspend fun ApplicationCall.respondWaitingOrRedirect(
    server: AuthorizationServer,
    requestId: String,
    wrongCode: Boolean = false,
) {
    when (val status = server.authorizationStatus(requestId)) {
        is AuthorizationStatus.Redirect -> {
            respondRedirect(status.url, permanent = false)
        }

        AuthorizationStatus.Waiting -> {
            response.header(HttpHeaders.CacheControl, "no-store")
            respondHtml(waitingPage(requestId, server.isPaired(requestId), wrongCode))
        }

        AuthorizationStatus.Unknown -> {
            respondHtml(errorPage("This request expired. Go back to your app and connect again."), HttpStatusCode.NotFound)
        }
    }
}

private suspend fun ApplicationCall.respondJson(
    body: JsonObject,
    status: HttpStatusCode = HttpStatusCode.OK,
) = respondText(body.toString(), ContentType.Application.Json, status)

private suspend fun ApplicationCall.respondOAuthError(e: OAuthException) =
    respondJson(
        buildJsonObject {
            put("error", e.code)
            put("error_description", e.description)
        },
        HttpStatusCode.fromValue(e.status),
    )

private suspend fun ApplicationCall.respondHtml(
    html: String,
    status: HttpStatusCode = HttpStatusCode.OK,
) {
    // The pages need only their own style and a form back to this server. Nothing may frame them (clickjacking).
    response.header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'")
    response.header("X-Frame-Options", "DENY")
    respondText(html, ContentType.Text.Html.withParameter("charset", "utf-8"), status)
}

private fun page(
    title: String,
    body: String,
    head: String = "",
) = """
    <!doctype html>
    <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
    <title>$title</title>$head
    <style>
    body{font-family:system-ui,sans-serif;max-width:28rem;margin:4rem auto;padding:0 1rem;line-height:1.5;color:#1b1b1f;background:#fbfbfe}
    h1{font-size:1.4rem}p{color:#46464f}
    @media (prefers-color-scheme:dark){body{color:#e4e1e6;background:#1b1b1f}p{color:#c7c5d0}}
    </style></head><body>$body</body></html>
    """.trimIndent()

private fun waitingPage(
    requestId: String,
    paired: Boolean,
    wrongCode: Boolean,
): String {
    val id = requestId.htmlEscape()
    if (!paired) {
        // No refresh here: it would clear the code being typed.
        return page(
            title = "Enter the code",
            body =
                "<h1>Enter the code from your phone</h1>" +
                    "<p>Tap the PocketPilot notification on the phone to see the code. " +
                    "Type it here. On this same phone, tap Copy code on the notification and paste it. " +
                    "No notification? Open PocketPilot on the phone.</p>" +
                    (if (wrongCode) "<p><strong>That code is not right. Check the phone and try again.</strong></p>" else "") +
                    "<form method=\"post\" action=\"/authorize/pair\">" +
                    "<input type=\"hidden\" name=\"request\" value=\"$id\">" +
                    "<label for=\"code\">Code</label> " +
                    "<input id=\"code\" name=\"code\" autocomplete=\"one-time-code\" autocapitalize=\"characters\" " +
                    "maxlength=\"6\" required autofocus> " +
                    "<button type=\"submit\">Continue</button></form>",
        )
    }
    return page(
        title = "Approve on your phone",
        head = """<meta http-equiv="refresh" content="2;url=/authorize/wait?request=${java.net.URLEncoder.encode(id, "UTF-8")}">""",
        body =
            "<h1>Approve on your phone</h1>" +
                "<p>PocketPilot is asking the phone's owner to approve this connection. " +
                "If the approval did not open, tap the notification or open PocketPilot, check the app and permissions, and tap Allow.</p><p>This page continues by itself.</p>",
    )
}

private fun errorPage(message: String) =
    page(title = "Cannot connect", body = "<h1>Cannot connect to PocketPilot</h1><p>${message.htmlEscape()}</p>")

private fun String.htmlEscape(): String =
    replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

private const val MILLIS_PER_SECOND = 1000L
