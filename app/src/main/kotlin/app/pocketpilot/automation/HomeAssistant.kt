package app.pocketpilot.automation

import app.pocketpilot.agent.providers.api.keyMayBeSentTo
import app.pocketpilot.capability.api.BackendIds
import app.pocketpilot.capability.api.home.HomeControl
import app.pocketpilot.capability.api.home.HomeEntity
import app.pocketpilot.core.automation.AutomationFailure
import app.pocketpilot.core.automation.AutomationJson
import app.pocketpilot.core.automation.PickOption
import app.pocketpilot.core.automation.RuleStore
import app.pocketpilot.network.api.SecretStore
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.logging.Logger

/**
 * The owner's Home Assistant: its address is in the automation settings and its long-lived access token
 * in the encrypted secret store. Actions and conditions use the REST API; "entity changes" triggers keep
 * one websocket open, subscribed to just the entities rules watch.
 */
class HomeAssistant(
    private val store: RuleStore,
    private val secrets: SecretStore,
    http: HttpClient,
    private val scope: CoroutineScope,
) : HomeControl {
    private val client = http.config { install(WebSockets) { pingIntervalMillis = PING_MS } }
    private var watcher: Job? = null
    private var watched: Set<String> = emptySet()
    private var onChange: (String, String, String) -> Unit = { _, _, _ -> }
    private val log = Logger.getLogger("PocketPilot")

    val configured: Boolean get() = baseUrl() != null && token() != null

    override val backendId: String = BackendIds.HOME_ASSISTANT

    /** Changes when a token is saved or removed, which the secret store does not announce. */
    private val tokenChanges = MutableStateFlow(0)

    /** True once the address and a token are set; until then the `home.*` tools say how to set it up. */
    override val available: StateFlow<Boolean> =
        // Only the address and the token matter; a run or a variable change must not read the token from the Keystore again.
        combine(store.data.map { it.settings.homeAssistantUrl }.distinctUntilChanged(), tokenChanges) { _, _ -> configured }
            .stateIn(scope, SharingStarted.Eagerly, configured)

    fun saveToken(token: String) {
        if (token.isBlank()) secrets.remove(TOKEN) else secrets.put(TOKEN, token.trim())
        tokenChanges.value++
    }

    val hasToken: Boolean get() = token() != null

    /** The entity's state and attributes, as Home Assistant returns them. */
    suspend fun entityJson(entity: String): JsonObject {
        val reply = request("GET", "/api/states/${URLEncoder.encode(entity.trim(), "UTF-8")}", null)
        return runCatching { AutomationJson.json.parseToJsonElement(reply).jsonObject }.getOrNull()
            ?: throw AutomationFailure("Home Assistant sent an unexpected reply for $entity")
    }

    /** The entity's state, or null when Home Assistant is not set up or cannot be reached. */
    suspend fun stateOf(entity: String): String? =
        if (!configured) {
            null
        } else {
            runCatching { entityJson(entity)["state"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        }

    /** Every entity, with its friendly name when it has one, for the builder's entity list. */
    suspend fun entityOptions(): List<PickOption> =
        if (!configured) {
            emptyList()
        } else {
            runCatching {
                entities().map { e -> PickOption(e.id, e.name, e.id.takeIf { e.name != e.id }) }
            }.listedOr("entities")
        }

    override suspend fun entities(): List<HomeEntity> {
        val reply = request("GET", "/api/states", null, MAX_LIST_CHARS)
        return AutomationJson.json
            .parseToJsonElement(reply)
            .jsonArray
            .mapNotNull { (it as? JsonObject)?.let(::homeEntity) }
    }

    override suspend fun entity(id: String): HomeEntity? =
        try {
            homeEntity(entityJson(id))
        } catch (e: AutomationFailure) {
            if (e.message == NO_SUCH_ENTITY) null else throw e
        }

    override suspend fun call(
        service: String,
        entity: String,
        dataJson: String,
    ): String {
        val data =
            runCatching { AutomationJson.json.parseToJsonElement(dataJson.ifBlank { "{}" }).jsonObject }.getOrNull()
                ?: throw AutomationFailure("data must be a JSON object, such as {\"brightness_pct\": 40}")
        return call(service, entity, data)
    }

    private fun homeEntity(json: JsonObject): HomeEntity? {
        val id = json["entity_id"]?.jsonPrimitive?.contentOrNull ?: return null
        val attributes = json["attributes"] as? JsonObject ?: JsonObject(emptyMap())
        val name = (attributes["friendly_name"] as? JsonPrimitive)?.contentOrNull ?: id
        val state = (json["state"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return HomeEntity(id, name, state, attributes.mapValues { it.value.toString() })
    }

    /** The list, sorted; or none, with the reason in the log, so a failure is not just an empty list. */
    private fun Result<List<PickOption>>.listedOr(what: String): List<PickOption> {
        exceptionOrNull()?.let { log.warning("Home Assistant $what could not be listed: ${it.message}") }
        return getOrDefault(emptyList()).sortedBy { it.value }
    }

    /** Every service as "domain.service", for the builder's action list. */
    suspend fun services(): List<PickOption> =
        if (!configured) {
            emptyList()
        } else {
            runCatching {
                val reply = request("GET", "/api/services", null, MAX_LIST_CHARS)
                AutomationJson.json.parseToJsonElement(reply).jsonArray.flatMap { domain ->
                    val json = domain.jsonObject
                    val name = json["domain"]?.jsonPrimitive?.contentOrNull ?: return@flatMap emptyList()
                    (json["services"]?.jsonObject?.keys ?: emptySet()).map { PickOption("$name.$it", "$name.$it") }
                }
            }.listedOr("actions")
        }

    /**
     * Services a rule may not call: they run commands on the host, or restart or stop Home Assistant itself.
     * Entity actions such as light.turn_on are not affected.
     */
    private val hostDomains = setOf("hassio", "shell_command", "python_script", "pyscript", "rest_command")
    private val hostServices = setOf("restart", "stop", "reload_all")

    /** Calls the action [service] ("light.turn_on") with [data], adding [entity] as its target. */
    suspend fun call(
        service: String,
        entity: String,
        data: JsonObject,
    ): String {
        // Home Assistant lowercases both parts, so Shell_Command.x would reach shell_command; only plain names go in the path.
        val domain = service.substringBefore('.', "").trim().lowercase()
        val name = service.substringAfter('.', "").trim().lowercase()
        if (!SERVICE_PART.matches(domain) || !SERVICE_PART.matches(name)) {
            throw AutomationFailure("Give the action as domain.action, like light.turn_on")
        }
        if (domain in hostDomains || (domain == "homeassistant" && name in hostServices)) {
            throw AutomationFailure("$service is not allowed from a rule: it runs commands on the host or restarts Home Assistant")
        }
        val body =
            JsonObject(
                data +
                    if (entity.isBlank()) emptyMap() else mapOf("entity_id" to JsonPrimitive(entity.trim())),
            )
        return request("POST", "/api/services/$domain/$name", body.toString())
    }

    /** Keeps a websocket open for [entities] and calls [emit] with each state change; empty stops it. */
    @Synchronized
    fun watch(
        entities: Set<String>,
        emit: (entity: String, state: String, previous: String) -> Unit,
    ) {
        onChange = emit
        if (entities == watched && watcher?.isActive == true) return
        watcher?.cancel()
        watched = entities
        if (entities.isEmpty()) {
            watcher = null
            return
        }
        watcher =
            scope.launch {
                var backoff = MIN_BACKOFF_MS
                var refusals = 0
                while (isActive) {
                    val url = baseUrl()
                    val token = token()
                    if (url != null && token != null) {
                        try {
                            listen(url, token, entities) { entity, state, previous -> onChange(entity, state, previous) }
                            backoff = MIN_BACKOFF_MS
                            refusals = 0
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Reconnects below; Home Assistant restarts and phone network changes end the socket.
                            refusals = if (e.message == TOKEN_REFUSED) refusals + 1 else 0
                            if (refusals >= MAX_REFUSALS) {
                                // Retrying a refused token only repeats the refusal. Saving the address or token again restarts the watch.
                                log.warning(
                                    "Home Assistant refused the access token $MAX_REFUSALS times; entity triggers stop until it is saved again",
                                )
                                return@launch
                            }
                        }
                    }
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
                }
            }
    }

    fun stop() = watch(emptySet()) { _, _, _ -> }

    /** Connects again with the current address and token, after the owner changed them. */
    @Synchronized
    fun reconnect() {
        val entities = watched
        if (entities.isEmpty()) return
        watcher?.cancel()
        watched = emptySet()
        watch(entities, onChange)
    }

    private suspend fun listen(
        base: String,
        token: String,
        entities: Set<String>,
        emit: (String, String, String) -> Unit,
    ) {
        val socket = base.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/api/websocket"
        client.webSocket(socket) {
            val states = HashMap<String, String>()
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                val message = runCatching { AutomationJson.json.parseToJsonElement(frame.readText()).jsonObject }.getOrNull() ?: continue
                when (message["type"]?.jsonPrimitive?.contentOrNull) {
                    "auth_required" -> {
                        send(
                            Frame.Text(
                                buildJsonObject {
                                    put("type", "auth")
                                    put("access_token", token)
                                }.toString(),
                            ),
                        )
                    }

                    "auth_invalid" -> {
                        throw AutomationFailure(TOKEN_REFUSED)
                    }

                    "auth_ok" -> {
                        send(
                            Frame.Text(
                                buildJsonObject {
                                    put("id", 1)
                                    put("type", "subscribe_entities")
                                    put("entity_ids", JsonArray(entities.map(::JsonPrimitive)))
                                }.toString(),
                            ),
                        )
                    }

                    "event" -> {
                        val event = message["event"] as? JsonObject ?: continue
                        // "a" holds every entity's state on subscribing, "c" the changes since.
                        (event["a"] as? JsonObject)?.forEach { (id, value) ->
                            (value as? JsonObject)
                                ?.get("s")
                                ?.jsonPrimitive
                                ?.contentOrNull
                                ?.let { states[id] = it }
                        }
                        (event["c"] as? JsonObject)?.forEach { (id, value) ->
                            val added = (value as? JsonObject)?.get("+") as? JsonObject ?: return@forEach
                            val state = added["s"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                            val previous = states.put(id, state).orEmpty()
                            if (state != previous) emit(id, state, previous)
                        }
                    }
                }
            }
        }
    }

    /**
     * Sends [method] to [path] and returns the reply, which may be at most [maxChars] long. A longer reply is
     * refused rather than cut short: cut-off JSON does not parse, and the lists would come back empty.
     */
    private suspend fun request(
        method: String,
        path: String,
        body: String?,
        maxChars: Int = MAX_REPLY_CHARS,
    ): String {
        val base = baseUrl() ?: throw AutomationFailure(NOT_SET_UP)
        val token = token() ?: throw AutomationFailure(NOT_SET_UP)
        return withContext(Dispatchers.IO) {
            val connection = URL(base + path).openConnection() as HttpURLConnection
            try {
                // A redirect would send the access token to another host, so redirects are not followed.
                connection.instanceFollowRedirects = false
                connection.requestMethod = method
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("Content-Type", "application/json")
                if (body != null) {
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toByteArray()) }
                }
                val status = connection.responseCode
                val stream = if (status >= HTTP_ERROR) connection.errorStream else connection.inputStream
                val reply =
                    if (stream == null) {
                        ""
                    } else {
                        stream.bufferedReader().use { it.readAtMost(maxChars) }
                            ?: throw AutomationFailure("Home Assistant's reply is over $maxChars characters")
                    }
                when {
                    status == HTTP_UNAUTHORIZED -> throw AutomationFailure(TOKEN_REFUSED)
                    status == HTTP_NOT_FOUND -> throw AutomationFailure(NO_SUCH_ENTITY)
                    status >= HTTP_ERROR -> throw AutomationFailure("Home Assistant answered HTTP $status: ${reply.take(MAX_ERROR_CHARS)}")
                }
                reply
            } finally {
                connection.disconnect()
            }
        }
    }

    /** The address, if it is http(s), and if the token may go to it: a token over plain http to another host is never sent. */
    private fun baseUrl(): String? =
        store.data.value.settings.homeAssistantUrl
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?.takeIf { keyMayBeSentTo(it, token()) }

    private fun token(): String? = secrets.get(TOKEN)?.takeIf { it.isNotBlank() }

    private companion object {
        const val TOKEN = "home_assistant_token"
        const val TOKEN_REFUSED = "Home Assistant refused the access token"
        const val NO_SUCH_ENTITY = "Home Assistant has no such entity or action"
        const val MAX_REFUSALS = 3
        const val NOT_SET_UP = "Home Assistant is not set up; add its address and a token under Automations settings"
        const val PING_MS = 30_000L
        const val MIN_BACKOFF_MS = 5_000L
        const val MAX_BACKOFF_MS = 300_000L
        const val TIMEOUT_MS = 15_000
        const val HTTP_ERROR = 400
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_NOT_FOUND = 404
        const val MAX_REPLY_CHARS = 100_000

        /** Every entity or action: a home with a thousand entities sends about half a megabyte. */
        const val MAX_LIST_CHARS = 8_000_000
        const val MAX_ERROR_CHARS = 200
        val SERVICE_PART = Regex("[a-z0-9_]+")
    }
}

/** Reads the rest of this reader, or returns null once it holds more than [max] characters, without reading further. */
internal fun Reader.readAtMost(max: Int): String? {
    val out = StringBuilder()
    val buffer = CharArray(8 * 1024)
    while (true) {
        val n = read(buffer)
        if (n < 0) return out.toString()
        if (out.length + n > max) return null
        out.appendRange(buffer, 0, n)
    }
}
