package app.pocketpilot.server.relay

import app.pocketpilot.core.model.Scope

/**
 * The two relay credentials. The sender of a message is one of these names, taken from the
 * authenticated token, and each one reads only its own mailbox plus named shared channels.
 */
object RelayPrincipals {
    const val CLAUDE = "claude-dispatcher"
    const val GROK = "grok-entry"
    const val DEFAULT_CHANNEL = "bridge"

    val ALL: Set<String> = setOf(CLAUDE, GROK)

    /** The other credential, which receives a direct message. */
    fun peer(principal: String): String? =
        when (principal) {
            CLAUDE -> GROK
            GROK -> CLAUDE
            else -> null
        }

    /**
     * An OAuth grant that is only [Scope.AGENT_RELAY] belongs to the relay credential for that app.
     * A grant that can also use the phone does not, so a normal Claude or Grok client is not the relay.
     */
    fun oauthRelay(
        clientName: String,
        scopes: Set<Scope>,
    ): String? {
        if (scopes != setOf(Scope.AGENT_RELAY)) return null
        return when (clientName) {
            "Claude" -> CLAUDE
            "Grok" -> GROK
            else -> null
        }
    }
}
