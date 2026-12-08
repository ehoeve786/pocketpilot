package app.pocketpilot.server.http

/**
 * Which credential opened each MCP session. The SDK keeps the server it built at initialize and
 * runs later requests on it, so a different valid token presented with that session id would
 * otherwise act as the opener. A mismatch is rejected. An unknown id is left for the SDK, which
 * answers 404.
 *
 * Entries are removed when the client deletes the session. There is no expiry timer: an idle
 * server does not wake up to sweep this map. It grows only with sessions the SDK is already keeping.
 */
class McpSessionBindings {
    private val bound = LinkedHashMap<String, String>()

    /** Records [sessionId] as opened by [identityKey]. Does not replace an existing binding. */
    @Synchronized
    fun bind(
        sessionId: String,
        identityKey: String,
    ) {
        if (sessionId.isEmpty() || bound.containsKey(sessionId)) return
        bound[sessionId] = identityKey
    }

    /**
     * Whether [identityKey] may use [sessionId]. True when it opened it, false when someone else did,
     * null when this server has not seen the id.
     */
    @Synchronized
    fun allows(
        sessionId: String,
        identityKey: String,
    ): Boolean? = bound[sessionId]?.let { it == identityKey }

    @Synchronized
    fun unbind(sessionId: String) {
        bound.remove(sessionId)
    }
}
