package app.pocketpilot.core.orchestrator

import app.pocketpilot.core.common.Clock
import app.pocketpilot.core.common.UlidGenerator
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.SessionId
import app.pocketpilot.core.model.SessionKind

/** Creates sessions with fresh ULIDs. */
class SessionFactory(
    private val clock: Clock = Clock.System,
    private val ids: UlidGenerator = UlidGenerator(clock),
    /** Scopes the owner turned on for the local token, such as the raw shell. */
    private val localExtraScopes: () -> Set<Scope> = { emptySet() },
    /** Scopes the owner turned on for remote OAuth clients, such as the raw shell; checked for each new session. */
    private val remoteExtraScopes: () -> Set<Scope> = { emptySet() },
) {
    /**
     * A session for the per-install local token used by on-device hosts such as Claude Code in Termux.
     * It holds every scope except the raw shell and Termux ones, which stay behind their own toggles
     * and are added only while [localExtraScopes] holds them.
     */
    fun localTokenSession(): Session =
        Session(
            id = SessionId(ids.next()),
            kind = SessionKind.MCP_CLIENT,
            principal = LOCAL_PRINCIPAL,
            grantedScopes = Scope.KNOWN - (setOf(Scope.SHELL_EXEC, Scope.TERMUX_RUN) - localExtraScopes()),
            createdAtMillis = clock.nowMillis(),
        )

    /**
     * A session for an OAuth client, holding the scopes the owner granted it, plus any [remoteExtraScopes]
     * switched on now. Those are never part of the token, so switching them off takes them away at once.
     */
    fun clientSession(
        clientName: String,
        grantedScopes: Set<Scope>,
    ): Session =
        Session(
            id = SessionId(ids.next()),
            kind = SessionKind.MCP_CLIENT,
            // A client cannot pass for the local token by registering under its name.
            principal = if (clientName == LOCAL_PRINCIPAL) "$clientName (remote)" else clientName,
            grantedScopes = grantedScopes + remoteExtraScopes(),
            createdAtMillis = clock.nowMillis(),
        )

    /**
     * A session for one relay credential (`claude-dispatcher` or `grok-entry`). It can post and read
     * messages and nothing else: shell and other extra scopes are not added.
     */
    fun relaySession(principal: String): Session =
        Session(
            id = SessionId(ids.next()),
            kind = SessionKind.MCP_CLIENT,
            principal = principal,
            grantedScopes = setOf(Scope.AGENT_RELAY),
            createdAtMillis = clock.nowMillis(),
        )

    /** A session for one Agent mode run, acting for the owner with the scopes the run was given. */
    fun agentSession(grantedScopes: Set<Scope>): Session =
        Session(
            id = SessionId(ids.next()),
            kind = SessionKind.AGENT_RUN,
            principal = OWNER_PRINCIPAL,
            grantedScopes = grantedScopes,
            createdAtMillis = clock.nowMillis(),
        )

    companion object {
        const val LOCAL_PRINCIPAL = "local-token"
        const val OWNER_PRINCIPAL = "owner"
    }
}
