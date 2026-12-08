package app.pocketpilot.server.relay

import app.pocketpilot.core.model.Availability
import app.pocketpilot.core.model.Phase
import app.pocketpilot.core.model.RiskTier
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.ToolAnnotations
import app.pocketpilot.core.model.ToolCall
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolException
import app.pocketpilot.core.model.ToolResult
import app.pocketpilot.core.model.ToolSpec
import app.pocketpilot.core.orchestrator.ToolHandler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private fun schema(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

/**
 * `agent.post`: leave a message for the other relay credential, or on a shared channel.
 * The sender is the authenticated credential. The body cannot name a sender.
 */
class AgentPostTool(
    private val queue: RelayQueue,
) : ToolHandler {
    override val spec: ToolSpec =
        ToolSpec(
            name = "agent.post",
            title = "Post a relay message",
            description =
                "Leaves a message for the other relay credential, or on a shared channel. " +
                    "The sender is this connection's credential (claude-dispatcher or grok-entry), never a field in the arguments. " +
                    "Omit channel to deliver to the other credential's mailbox. " +
                    "Set channel to a name such as \"bridge\" (the default shared channel) so both credentials can read it. " +
                    "text is required. context is an optional JSON object. thread is an optional task id.",
            inputSchema =
                schema(
                    """
                    {"type":"object","properties":{
                    "text":{"type":"string","maxLength":8000,"description":"The message"},
                    "context":{"type":"object","description":"Optional JSON the other agent can use"},
                    "thread":{"type":"string","maxLength":128,"description":"Optional task id shared by related messages"},
                    "channel":{"type":"string","maxLength":64,"description":"Shared channel name. Omit to write the other credential's mailbox. bridge is the usual shared channel"}
                    },"required":["text"],"additionalProperties":false}
                    """.trimIndent(),
                ),
            riskTier = RiskTier.READ,
            requiredScopes = setOf(Scope.AGENT_RELAY),
            annotations = ToolAnnotations(readOnly = false, idempotent = false),
            availability = Availability(Phase.P1),
        )

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val message =
            try {
                queue.post(
                    from = session.principal,
                    text = call.arguments.string("text").orEmpty(),
                    context = call.arguments["context"] as? JsonObject,
                    thread = call.arguments.string("thread"),
                    channel = call.arguments.string("channel"),
                )
            } catch (e: RelayRejected) {
                throw ToolException(ToolErrorCode.INVALID_ARGUMENTS, e.message ?: "Message refused")
            }
        return ToolResult.success(messageSummary(message), message.toJson())
    }
}

/**
 * `agent.read`: poll this credential's mailbox and named channels.
 * PocketPilot does not call out when a message arrives. Webhook delivery is not provided.
 */
class AgentReadTool(
    private val queue: RelayQueue,
) : ToolHandler {
    override val timeoutMs: Long = READ_TIMEOUT_MS

    override val spec: ToolSpec =
        ToolSpec(
            name = "agent.read",
            title = "Read relay messages",
            description =
                "Reads this credential's mailbox, plus the named shared channels (bridge when channels is omitted). " +
                    "It does not read the other credential's mailbox. " +
                    "Pass since as the cursor from the previous response to skip messages already returned. " +
                    "Omit since to continue from the cursor stored for this credential. " +
                    "That cursor moves forward when messages are returned, so a poll does not repeat them. " +
                    "wait_ms waits up to that many milliseconds (at most 20000) when nothing is new, then returns. " +
                    "PocketPilot does not send a webhook when a message arrives; poll this tool.",
            inputSchema =
                schema(
                    """
                    {"type":"object","properties":{
                    "since":{"type":"string","description":"Cursor from a previous read. Omit to use the stored cursor"},
                    "channels":{"type":"array","items":{"type":"string"},"description":"Shared channels to include. Defaults to bridge. Pass an empty array for the mailbox only"},
                    "wait_ms":{"type":"integer","minimum":0,"maximum":20000,"description":"How long to wait for a new message. 0 returns at once"}
                    },"additionalProperties":false}
                    """.trimIndent(),
                ),
            riskTier = RiskTier.READ,
            requiredScopes = setOf(Scope.AGENT_RELAY),
            annotations = ToolAnnotations(readOnly = true, idempotent = true),
            availability = Availability(Phase.P1),
        )

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val since =
            call.arguments.string("since")?.let { raw ->
                raw.toLongOrNull()
                    ?: invalid("since must be a cursor from a previous read")
            }
        val channels =
            when (val value = call.arguments["channels"]) {
                null -> setOf(RelayPrincipals.DEFAULT_CHANNEL)
                is JsonArray -> value.map { it.jsonPrimitive.content }.toSet()
                else -> invalid("channels must be an array of names")
            }
        val wait = call.arguments.long("wait_ms")?.coerceAtLeast(0L) ?: 0L
        val page =
            try {
                queue.read(session.principal, channels, since, wait)
            } catch (e: RelayRejected) {
                throw ToolException(ToolErrorCode.INVALID_ARGUMENTS, e.message ?: "Read refused")
            }
        val structured =
            buildJsonObject {
                put("cursor", page.cursor.toString())
                put(
                    "messages",
                    buildJsonArray {
                        page.messages.forEach { add(it.toJson()) }
                    },
                )
            }
        val text =
            if (page.messages.isEmpty()) {
                "No messages. Cursor ${page.cursor}."
            } else {
                page.messages.joinToString("\n\n") { messageSummary(it) } + "\nCursor ${page.cursor}."
            }
        return ToolResult.success(text, structured)
    }

    private companion object {
        /** Above the longest wait, so the dispatcher does not cancel a poll that is still waiting. */
        const val READ_TIMEOUT_MS = 25_000L
    }
}

private fun messageSummary(message: RelayMessage): String =
    buildString {
        append(message.from)
        if (message.channel != null) append(" on ").append(message.channel) else append(" to ").append(message.mailbox)
        message.thread?.let { append(" [").append(it).append(']') }
        append(": ").append(message.text)
    }

private fun RelayMessage.toJson(): JsonObject =
    buildJsonObject {
        put("id", id)
        put("cursor", seq.toString())
        put("from", from)
        mailbox?.let { put("to", it) }
        channel?.let { put("channel", it) }
        thread?.let { put("thread", it) }
        put("text", text)
        context?.let { put("context", it) }
        put("at", createdAtMillis)
    }

private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.longOrNull

private fun invalid(message: String): Nothing = throw ToolException(ToolErrorCode.INVALID_ARGUMENTS, message)
