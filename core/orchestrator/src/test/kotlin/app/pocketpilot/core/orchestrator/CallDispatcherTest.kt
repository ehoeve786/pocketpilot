package app.pocketpilot.core.orchestrator

import app.pocketpilot.core.audit.AuditDecision
import app.pocketpilot.core.audit.AuditOutcome
import app.pocketpilot.core.audit.InMemoryAuditSink
import app.pocketpilot.core.model.RiskTier
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.ToolCall
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolException
import app.pocketpilot.core.model.ToolResult
import app.pocketpilot.core.model.ToolSpec
import app.pocketpilot.core.policy.AppMode
import app.pocketpilot.core.policy.AppPolicy
import app.pocketpilot.core.policy.PolicyEngine
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CallDispatcherTest {
    private val schema =
        Json
            .parseToJsonElement(
                """{"type":"object","properties":{"text":{"type":"string"},"times":{"type":"integer"}},
                |"required":["text"],"additionalProperties":false}
                """.trimMargin(),
            ).jsonObject

    private fun spec(
        name: String,
        scopes: Set<Scope> = setOf(Scope.DEVICE_READ),
    ) = ToolSpec(
        name = name,
        title = name,
        description = "test tool",
        inputSchema = schema,
        riskTier = RiskTier.READ,
        requiredScopes = scopes,
    )

    private class FakeTool(
        override val spec: ToolSpec,
        override val timeoutMs: Long = 1_000,
        val body: suspend (ToolCall) -> ToolResult = { ToolResult.success("echo ${it.arguments["text"]!!.jsonPrimitive.content}") },
    ) : ToolHandler {
        override suspend fun execute(
            call: ToolCall,
            session: Session,
        ) = body(call)
    }

    private val audit = InMemoryAuditSink()
    private val session = SessionFactory().localTokenSession()

    private fun dispatcher(vararg tools: ToolHandler) = CallDispatcher(ToolRegistry(tools.toSet()), audit, allowingPolicy())

    private fun args(text: String? = "hi") = buildJsonObject { text?.let { put("text", it) } }

    @Test
    fun `runs a valid call and audits it`() =
        runTest {
            val result = dispatcher(FakeTool(spec("test.echo"))).dispatch(session, "test.echo", args())
            assertFalse(result.isError)
            val event = audit.recent.value.single()
            assertEquals(AuditOutcome.SUCCESS, event.outcome)
            assertEquals("test.echo", event.tool)
            assertFalse(event.argumentsRedacted.toString().contains("hi"), "typed text must be redacted")
        }

    @Test
    fun `unknown tools fail with a hint`() =
        runTest {
            val result = dispatcher().dispatch(session, "nope.tool", JsonObject(emptyMap()))
            assertEquals(ToolErrorCode.UNKNOWN_TOOL, result.errorCode)
            assertEquals(
                AuditOutcome.DENIED,
                audit.recent.value
                    .single()
                    .outcome,
            )
        }

    @Test
    fun `missing scope is denied`() =
        runTest {
            val result = dispatcher(FakeTool(spec("test.shell", setOf(Scope.SHELL_EXEC)))).dispatch(session, "test.shell", args())
            assertEquals(ToolErrorCode.DENIED_BY_POLICY, result.errorCode)
        }

    @Test
    fun `invalid arguments are rejected before the tool runs`() =
        runTest {
            var ran = false
            val tool =
                FakeTool(spec("test.echo")) {
                    ran = true
                    ToolResult.success("x")
                }
            val d = dispatcher(tool)
            assertEquals(ToolErrorCode.INVALID_ARGUMENTS, d.dispatch(session, "test.echo", args(null)).errorCode)
            val wrongType = buildJsonObject { put("text", 3) }
            assertEquals(ToolErrorCode.INVALID_ARGUMENTS, d.dispatch(session, "test.echo", wrongType).errorCode)
            val extra =
                buildJsonObject {
                    put("text", "a")
                    put("other", 1)
                }
            assertEquals(ToolErrorCode.INVALID_ARGUMENTS, d.dispatch(session, "test.echo", extra).errorCode)
            assertFalse(ran)
        }

    @Test
    fun `slow tools time out`() =
        runTest {
            val tool = FakeTool(spec("test.slow"), timeoutMs = 50) { awaitCancellation() }
            assertEquals(ToolErrorCode.TIMEOUT, dispatcher(tool).dispatch(session, "test.slow", args()).errorCode)
        }

    @Test
    fun `a call cancelled while it runs is still audited`() =
        runTest {
            val tool = FakeTool(spec("test.slow")) { awaitCancellation() }
            val job = launch { dispatcher(tool).dispatch(session, "test.slow", args()) }
            advanceUntilIdle()
            job.cancelAndJoin()
            val event = audit.recent.value.single()
            assertEquals(AuditDecision.ALLOW, event.decision)
            assertEquals(AuditOutcome.ERROR, event.outcome)
        }

    @Test
    fun `tool exceptions keep their code and hint, other exceptions become internal errors`() =
        runTest {
            val busy = FakeTool(spec("test.busy")) { throw ToolException(ToolErrorCode.DEVICE_BUSY, "busy", "wait") }
            val broken = FakeTool(spec("test.broken")) { error("boom") }
            val d = dispatcher(busy, broken)
            val busyResult = d.dispatch(session, "test.busy", args())
            assertEquals(ToolErrorCode.DEVICE_BUSY, busyResult.errorCode)
            assertEquals("wait", busyResult.recoveryHint)
            assertEquals(ToolErrorCode.INTERNAL_ERROR, d.dispatch(session, "test.broken", args()).errorCode)
        }

    @Test
    fun `local token session never holds shell scopes`() {
        assertTrue(Scope.DEVICE_READ in session.grantedScopes)
        assertFalse(Scope.SHELL_EXEC in session.grantedScopes)
    }

    @Test
    fun `a result withheld because the app in front turned out denied is audited as withheld`() =
        runTest {
            var front = "com.example.settings"
            val policy =
                PolicyEngine(
                    appPolicy = AppPolicy({ mapOf("com.example.bank" to AppMode.DENY) }),
                    foreground = { front },
                )
            val snapshot =
                FakeTool(spec("test.snapshot", setOf(Scope.SCREEN_READ))) {
                    front = "com.example.bank"
                    ToolResult.success("account balance")
                }
            val dispatcher = CallDispatcher(ToolRegistry(setOf(snapshot)), audit, policy)
            val result = dispatcher.dispatch(session, "test.snapshot", args())

            assertEquals(ToolErrorCode.DENIED_BY_POLICY, result.errorCode)
            val event = audit.recent.value.single()
            assertEquals(AuditOutcome.WITHHELD, event.outcome)
            assertEquals(AuditDecision.ALLOW, event.decision)
        }

    /** A tool whose policy steps fail or count their calls. */
    private class StepTool(
        override val spec: ToolSpec,
        val target: suspend () -> String? = { null },
        val detail: suspend () -> String? = { null },
    ) : ToolHandler {
        var details = 0
        var runs = 0

        override suspend fun targetPackage(call: ToolCall) = target()

        override suspend fun confirmationDetail(call: ToolCall): String? {
            details++
            return detail()
        }

        override suspend fun execute(
            call: ToolCall,
            session: Session,
        ): ToolResult {
            runs++
            return ToolResult.success("ran")
        }
    }

    @Test
    fun `a target or detail that fails unexpectedly gives an error result and an audit event`() =
        runTest {
            val sensitive = spec("test.sensitive").copy(riskTier = RiskTier.SENSITIVE)
            val badTarget = StepTool(spec("test.target"), target = { error("boom") })
            val badDetail = StepTool(sensitive, detail = { error("lookup failed") })
            val d = dispatcher(badTarget, badDetail)

            val first = d.dispatch(session, "test.target", args())
            assertEquals(ToolErrorCode.INTERNAL_ERROR, first.errorCode)
            val second = d.dispatch(session, "test.sensitive", args())
            assertEquals(ToolErrorCode.INTERNAL_ERROR, second.errorCode)
            assertEquals(0, badTarget.runs + badDetail.runs)
            assertEquals(listOf(AuditOutcome.DENIED, AuditOutcome.DENIED), audit.recent.value.map { it.outcome })
        }

    @Test
    fun `a target that cannot be resolved is left for execute`() =
        runTest {
            val tool = StepTool(spec("test.target"), target = { throw ToolException(ToolErrorCode.ELEMENT_NOT_FOUND, "no app") })
            assertFalse(dispatcher(tool).dispatch(session, "test.target", args()).isError)
            assertEquals(1, tool.runs)
        }

    @Test
    fun `the confirmation detail is only looked up when the call may be confirmed`() =
        runTest {
            val read = StepTool(spec("test.read"), detail = { "detail" })
            val destructive = StepTool(spec("test.destructive").copy(riskTier = RiskTier.DESTRUCTIVE), detail = { "detail" })
            val d = dispatcher(read, destructive)
            d.dispatch(session, "test.read", args())
            d.dispatch(session, "test.destructive", args())
            assertEquals(0, read.details)
            assertEquals(1, destructive.details)
        }
}
