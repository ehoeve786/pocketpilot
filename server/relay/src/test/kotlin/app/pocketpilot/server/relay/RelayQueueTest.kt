package app.pocketpilot.server.relay

import app.pocketpilot.core.audit.InMemoryAuditSink
import app.pocketpilot.core.common.Clock
import app.pocketpilot.core.model.Availability
import app.pocketpilot.core.model.Phase
import app.pocketpilot.core.model.PolicyProfile
import app.pocketpilot.core.model.RiskTier
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.ToolCall
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolResult
import app.pocketpilot.core.model.ToolSpec
import app.pocketpilot.core.orchestrator.CallDispatcher
import app.pocketpilot.core.orchestrator.SessionFactory
import app.pocketpilot.core.orchestrator.ToolHandler
import app.pocketpilot.core.orchestrator.ToolRegistry
import app.pocketpilot.core.policy.AppPolicy
import app.pocketpilot.core.policy.ConfirmationAnswer
import app.pocketpilot.core.policy.Confirmer
import app.pocketpilot.core.policy.PolicyEngine
import app.pocketpilot.core.policy.RateLimiter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelayQueueTest {
    private val claude = RelayPrincipals.CLAUDE
    private val grok = RelayPrincipals.GROK

    @Test
    fun `post and read round trip and the next poll does not repeat`() {
        val queue = RelayQueue(InMemoryRelayStore())
        val sent = queue.post(claude, "hello", thread = "task-1", context = buildJsonObject { put("n", 1) })

        val first = queue.readNow(grok, setOf(RelayPrincipals.DEFAULT_CHANNEL), since = null)
        assertEquals(sent.id, first.messages.single().id)
        assertEquals(claude, first.messages.single().from)
        assertEquals(grok, first.messages.single().mailbox)
        assertEquals("task-1", first.messages.single().thread)
        assertEquals(
            1,
            first.messages
                .single()
                .context
                ?.get("n")
                ?.let { (it as JsonPrimitive).content.toInt() },
        )

        val second = queue.readNow(grok, setOf(RelayPrincipals.DEFAULT_CHANNEL), since = null)
        assertTrue(second.messages.isEmpty())
        assertEquals(first.cursor, second.cursor)
    }

    @Test
    fun `each credential reads only its own mailbox`() {
        val queue = RelayQueue(InMemoryRelayStore())
        queue.post(claude, "for grok")
        queue.post(grok, "for claude")

        val toGrok = queue.readNow(grok, emptySet(), since = 0)
        val toClaude = queue.readNow(claude, emptySet(), since = 0)
        assertEquals(listOf("for grok"), toGrok.messages.map { it.text })
        assertEquals(listOf("for claude"), toClaude.messages.map { it.text })
        assertTrue(toGrok.messages.all { it.from == claude })
        assertTrue(toClaude.messages.all { it.from == grok })
    }

    @Test
    fun `a named channel is delivered to both and the default name is bridge`() {
        val queue = RelayQueue(InMemoryRelayStore())
        queue.post(claude, "shared", channel = RelayPrincipals.DEFAULT_CHANNEL)

        assertEquals(
            "shared",
            queue
                .readNow(claude, setOf("bridge"), since = 0)
                .messages
                .single()
                .text,
        )
        assertEquals(
            "shared",
            queue
                .readNow(grok, setOf("bridge"), since = 0)
                .messages
                .single()
                .text,
        )
        assertTrue(queue.readNow(grok, emptySet(), since = 0).messages.isEmpty())
    }

    @Test
    fun `passing since replays and omitting it afterwards does not`() {
        val queue = RelayQueue(InMemoryRelayStore())
        queue.post(claude, "once")
        val acked = queue.readNow(grok, emptySet(), since = null)
        assertEquals(1, acked.messages.size)

        val replay = queue.readNow(grok, emptySet(), since = 0)
        assertEquals("once", replay.messages.single().text)
        assertTrue(queue.readNow(grok, emptySet(), since = null).messages.isEmpty())
    }

    @Test
    fun `reading the mailbox alone does not skip an unread channel message`() {
        val queue = RelayQueue(InMemoryRelayStore())
        queue.post(grok, "on bridge", channel = RelayPrincipals.DEFAULT_CHANNEL)
        queue.post(grok, "to claude")

        assertEquals(listOf("to claude"), queue.readNow(claude, emptySet(), since = null).messages.map { it.text })
        assertEquals(listOf("on bridge"), queue.readNow(claude, setOf("bridge"), since = null).messages.map { it.text })
        assertTrue(queue.readNow(claude, setOf("bridge"), since = null).messages.isEmpty())
    }

    @Test
    fun `a position from before a queue reset starts over instead of skipping the new messages`() {
        val queue = RelayQueue(InMemoryRelayStore())
        queue.post(claude, "a")
        queue.post(claude, "b")
        assertEquals(listOf("a", "b"), queue.readNow(grok, emptySet(), since = 120).messages.map { it.text })

        val stale = RelayQueue(InMemoryRelayStore(RelayState(cursors = mapOf(grok to 120L))))
        stale.post(claude, "c")
        assertEquals(listOf("c"), stale.readNow(grok, emptySet(), since = null).messages.map { it.text })
    }

    @Test
    fun `only the relay credentials post, on a channel too`() {
        val queue = RelayQueue(InMemoryRelayStore())
        assertFailsWith<RelayRejected> { queue.post("Grok (localhost)", "hi", channel = RelayPrincipals.DEFAULT_CHANNEL) }
        assertFailsWith<RelayRejected> { queue.post("Grok (localhost)", "hi") }
        assertTrue(queue.readNow(grok, setOf("bridge"), since = 0).messages.isEmpty())
    }

    @Test
    fun `a channel name with spaces around it reads the same channel`() {
        val queue = RelayQueue(InMemoryRelayStore())
        queue.post(claude, "shared", channel = " bridge ")
        assertEquals(listOf("shared"), queue.readNow(grok, setOf("bridge "), since = null).messages.map { it.text })
    }

    @Test
    fun `caps reject an oversized message and drop the oldest past the queue length and retention`() {
        var now = 0L
        val queue =
            RelayQueue(
                InMemoryRelayStore(),
                clock = Clock { now },
                limits = RelayLimits(maxTextChars = 5, maxMessages = 2, maxContextBytes = 16, retentionMs = 1_000),
            )
        assertFailsWith<RelayRejected> { queue.post(claude, "123456") }
        assertFailsWith<RelayRejected> { queue.post(claude, "ok", context = buildJsonObject { put("blob", "0123456789abcdef") }) }
        assertFailsWith<RelayRejected> { queue.post(claude, "ok", channel = "Grok") }
        assertFailsWith<RelayRejected> { queue.post(claude, "ok", channel = grok) }

        queue.post(claude, "one")
        now = 10
        queue.post(claude, "two")
        now = 20
        queue.post(claude, "three")
        assertEquals(listOf("two", "three"), queue.readNow(grok, emptySet(), since = 0).messages.map { it.text })

        now = 2_000
        assertTrue(queue.readNow(grok, emptySet(), since = 0).messages.isEmpty())
    }

    @Test
    fun `a waiting read returns a message posted while it waits and does not wait when idle`() =
        runBlocking {
            val queue = RelayQueue(InMemoryRelayStore(), limits = RelayLimits(maxWaitMs = 2_000))
            val waiting =
                async(Dispatchers.Default) {
                    queue.read(grok, emptySet(), since = null, waitMs = 2_000)
                }
            delay(50)
            queue.post(claude, "ping")
            val page = withTimeout(2_000) { waiting.await() }
            assertEquals("ping", page.messages.single().text)

            val idle = queue.readNow(grok, emptySet(), since = null)
            assertTrue(idle.messages.isEmpty())
        }

    @Test
    fun `the queue and the read cursor survive a new store on the same file`() {
        val file = Files.createTempDirectory("relay").resolve("relay-queue.json").toFile()
        val first = RelayQueue(FileRelayStore(file))
        first.post(claude, "kept")
        first.readNow(grok, emptySet(), since = null)

        val second = RelayQueue(FileRelayStore(file))
        assertTrue(second.readNow(grok, emptySet(), since = null).messages.isEmpty())
        assertEquals(
            "kept",
            second
                .readNow(grok, emptySet(), since = 0)
                .messages
                .single()
                .text,
        )
    }

    @Test
    fun `the sender is the session principal and a relay session cannot call a phone tool`() =
        runBlocking {
            val queue = RelayQueue(InMemoryRelayStore())
            val sessions = SessionFactory()
            val claudeSession = sessions.relaySession(claude)
            AgentPostTool(queue).execute(
                ToolCall(
                    callId = "c",
                    sessionId = claudeSession.id,
                    tool = "agent.post",
                    arguments = buildJsonObject { put("text", "from-session") },
                ),
                claudeSession,
            )
            assertEquals(
                claude,
                queue
                    .readNow(grok, emptySet(), since = null)
                    .messages
                    .single()
                    .from,
            )

            val phone =
                object : ToolHandler {
                    override val spec =
                        ToolSpec(
                            name = "device.info",
                            title = "Device",
                            description = "Phone status",
                            inputSchema = JsonObject(emptyMap()),
                            riskTier = RiskTier.READ,
                            requiredScopes = setOf(Scope.DEVICE_READ),
                            availability = Availability(Phase.P0),
                        )

                    override suspend fun execute(
                        call: ToolCall,
                        session: Session,
                    ) = ToolResult.success("should not run")
                }
            val registry = ToolRegistry(setOf(phone), PolicyProfile.OSS)
            val dispatcher =
                CallDispatcher(
                    registry,
                    InMemoryAuditSink(),
                    PolicyEngine(
                        AppPolicy(),
                        { null },
                        Confirmer { ConfirmationAnswer.APPROVED },
                        RateLimiter(Int.MAX_VALUE),
                    ),
                )
            val refused = dispatcher.dispatch(claudeSession, "device.info", JsonObject(emptyMap()))
            assertTrue(refused.isError)
            assertEquals(ToolErrorCode.DENIED_BY_POLICY, refused.errorCode)
            assertNull(RelayPrincipals.oauthRelay("Grok", setOf(Scope.SCREEN_READ)))
            assertEquals(grok, RelayPrincipals.oauthRelay("Grok", setOf(Scope.AGENT_RELAY)))
            assertEquals(claude, RelayPrincipals.oauthRelay("Claude", setOf(Scope.AGENT_RELAY)))
        }
}
