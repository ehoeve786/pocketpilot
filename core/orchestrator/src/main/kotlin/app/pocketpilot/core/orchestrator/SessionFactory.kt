package app.pocketpilot.core.orchestrator

import app.pocketpilot.core.common.Clock
import app.pocketpilot.core.common.UlidGenerator
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.SessionId
import app.pocketpilot.core.model.SessionKind
import java.text.Normalizer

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
            principal = remoteName(clientName),
            grantedScopes = grantedScopes + remoteExtraScopes(),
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

    /**
     * A client cannot pass for the local token, the owner or one of the owner's rules by registering under a name
     * like theirs, which approval cards and the audit log show; such a name is marked as remote.
     */
    private fun remoteName(clientName: String): String {
        val name = comparable(clientName)
        val reserved = RESERVED_PREFIXES.any { name.startsWith(it) } || AUTOMATION.containsMatchIn(name)
        return if (reserved) "$clientName (remote)" else clientName
    }

    /**
     * [name] as a person reads it: full-width and other compatibility forms mapped (NFKC), invisible format
     * characters such as zero-width spaces dropped, any space character made a plain space, runs of whitespace
     * collapsed, and lowercased.
     */
    private fun comparable(name: String): String {
        val folded = Normalizer.normalize(name, Normalizer.Form.NFKC)
        val visible = StringBuilder(folded.length)
        var i = 0
        while (i < folded.length) {
            val cp = folded.codePointAt(i)
            when (Character.getType(cp).toByte()) {
                Character.FORMAT -> Unit
                Character.SPACE_SEPARATOR -> visible.append(' ')
                else -> visible.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        return visible
            .toString()
            .replace(WHITESPACE, " ")
            .trim()
            .lowercase()
    }

    companion object {
        const val LOCAL_PRINCIPAL = "local-token"
        const val OWNER_PRINCIPAL = "owner"

        /** Starts of names PocketPilot gives its own sessions, compared after [comparable]: the local token, the owner and automation runs. */
        private val RESERVED_PREFIXES = listOf(LOCAL_PRINCIPAL, OWNER_PRINCIPAL, "a pocketpilot automation")

        /** "Automation:" and look-alikes such as "Automation -" or "automation" alone: the word followed by anything but a letter. */
        private val AUTOMATION = Regex("^automation(?!\\p{L})")

        private val WHITESPACE = Regex("\\s+")
    }
}
