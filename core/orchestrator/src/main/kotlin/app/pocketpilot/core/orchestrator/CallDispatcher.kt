package app.pocketpilot.core.orchestrator

import app.pocketpilot.core.audit.AuditDecision
import app.pocketpilot.core.audit.AuditEvent
import app.pocketpilot.core.audit.AuditOutcome
import app.pocketpilot.core.audit.AuditSink
import app.pocketpilot.core.audit.Redactor
import app.pocketpilot.core.common.Clock
import app.pocketpilot.core.common.UlidGenerator
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.ToolCall
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolException
import app.pocketpilot.core.model.ToolResult
import app.pocketpilot.core.policy.Decision
import app.pocketpilot.core.policy.PolicyEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

/**
 * The single entry point for every tool call, from MCP clients, the agent and plugins alike. It runs
 * the call lifecycle from spec section 4: look up, check scopes, validate arguments, ask the policy
 * engine, execute with a timeout, check the policy again, and write one audit event whatever the
 * outcome.
 *
 * Not yet here: the device lease.
 */
class CallDispatcher(
    private val registry: ToolRegistry,
    private val auditSink: AuditSink,
    private val policy: PolicyEngine,
    private val clock: Clock = Clock.System,
    private val ids: UlidGenerator = UlidGenerator(clock),
    private val redactor: Redactor = Redactor(),
) {
    suspend fun dispatch(
        session: Session,
        tool: String,
        arguments: JsonObject,
    ): ToolResult {
        val call = ToolCall(callId = ids.next(), sessionId = session.id, tool = tool, arguments = arguments)
        val started = clock.nowMillis()
        var allowed = false
        val settled =
            try {
                run(call, session) { allowed = true }
            } catch (e: CancellationException) {
                // A cancelled call may already have acted, such as a tap, so it is recorded too.
                val decision = if (allowed) AuditDecision.ALLOW else AuditDecision.DENY
                val cancelled = Settled(ToolResult.error(ToolErrorCode.INTERNAL_ERROR, "$tool was cancelled"), decision)
                withContext(NonCancellable) { record(call, session, arguments, started, cancelled) }
                throw e
            }
        record(call, session, arguments, started, settled)
        return settled.result
    }

    private suspend fun record(
        call: ToolCall,
        session: Session,
        arguments: JsonObject,
        started: Long,
        settled: Settled,
    ) {
        val result = settled.result
        auditSink.record(
            AuditEvent(
                id = call.callId,
                timestampMillis = started,
                sessionId = session.id.value,
                principal = session.principal,
                sessionKind = session.kind,
                tool = call.tool,
                argumentsRedacted = redactor.redact(arguments, call.tool),
                decision = settled.decision,
                backend = null,
                durationMs = clock.nowMillis() - started,
                outcome =
                    when {
                        settled.decision == AuditDecision.DENY -> AuditOutcome.DENIED
                        settled.withheld -> AuditOutcome.WITHHELD
                        result.isError -> AuditOutcome.ERROR
                        else -> AuditOutcome.SUCCESS
                    },
                errorCode = result.errorCode?.name,
            ),
        )
    }

    /** What a call ended with: the result returned to the client and whether the call was allowed to run. */
    private class Settled(
        val result: ToolResult,
        val decision: AuditDecision,
        /** Set when the call ran but its result was replaced by a policy refusal afterwards. */
        val withheld: Boolean = false,
    )

    private fun refused(result: ToolResult) = Settled(result, AuditDecision.DENY)

    private suspend fun run(
        received: ToolCall,
        session: Session,
        onAllowed: () -> Unit,
    ): Settled {
        val handler =
            registry.handler(received.tool)
                ?: return refused(
                    ToolResult.error(
                        ToolErrorCode.UNKNOWN_TOOL,
                        "No tool named '${received.tool}'",
                        "Call tools/list for the tools this phone offers.",
                    ),
                )

        val missing = handler.spec.requiredScopes - session.grantedScopes
        if (missing.isNotEmpty()) {
            return refused(
                ToolResult.error(
                    ToolErrorCode.DENIED_BY_POLICY,
                    "This client lacks the scope ${missing.joinToString()} needed for ${received.tool}",
                    "Ask the phone's owner to grant ${missing.joinToString()} to this client.",
                ),
            )
        }

        // Clients with an old copy of a tool's schema, and some models, send "true" or "5" as text.
        val call = received.copy(arguments = ArgumentValidator.coerce(handler.spec.inputSchema, received.arguments))
        ArgumentValidator.validate(handler.spec.inputSchema, call.arguments)?.let { problem ->
            return refused(ToolResult.error(ToolErrorCode.INVALID_ARGUMENTS, problem, "Check the tool's input schema."))
        }

        // A target that cannot be resolved (an unknown label) fails in execute with a proper error instead. The
        // handler's own steps run with its timeout and error handling, so a failure in any of them gives an
        // error result and an audit event rather than escaping the dispatcher.
        val decision =
            try {
                val target =
                    step(call, handler) {
                        try {
                            handler.targetPackage(call)
                        } catch (e: ToolException) {
                            null
                        }
                    }
                // The detail can cost a lookup, so the policy asks for it only when it may confirm the call.
                policy.before(session, handler.spec, target) { step(call, handler) { handler.confirmationDetail(call) } }
            } catch (e: StepFailed) {
                return refused(e.result)
            }
        if (decision is Decision.Deny) {
            return refused(ToolResult.error(decision.code, decision.message, decision.hint))
        }
        onAllowed()

        val result =
            try {
                step(call, handler) { handler.execute(call, session) }
            } catch (e: StepFailed) {
                e.result
            }
        // The call has run by now, so the audit records it as allowed and says its result was withheld.
        val after = policy.after(handler.spec, call)
        if (after is Decision.Deny) {
            return Settled(ToolResult.error(after.code, after.message, after.hint), AuditDecision.ALLOW, withheld = true)
        }
        return Settled(result, AuditDecision.ALLOW)
    }

    /** A handler step that failed, with the error result the client gets for it. */
    private class StepFailed(
        val result: ToolResult,
    ) : Exception(null, null, false, false)

    /** Runs one of [handler]'s steps within its timeout, turning any failure but cancellation into [StepFailed]. */
    private suspend fun <T> step(
        call: ToolCall,
        handler: ToolHandler,
        block: suspend () -> T,
    ): T =
        try {
            withTimeout(handler.timeoutMs) { block() }
        } catch (e: TimeoutCancellationException) {
            throw StepFailed(
                ToolResult.error(
                    ToolErrorCode.TIMEOUT,
                    "${call.tool} did not finish within ${handler.timeoutMs} ms",
                    "Try again; if it keeps timing out, the phone may be busy.",
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: StepFailed) {
            throw e
        } catch (e: ToolException) {
            throw StepFailed(ToolResult.error(e.code, e.message ?: e.code.name, e.recoveryHint))
        } catch (e: Exception) {
            throw StepFailed(ToolResult.error(ToolErrorCode.INTERNAL_ERROR, "${call.tool} failed: ${e.message ?: e::class.simpleName}"))
        }
}
