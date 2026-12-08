package app.pocketpilot.server.http

/**
 * Which credential opened each MCP session. The SDK keeps the server it built at initialize and
 * runs later requests on it, so a different valid token presented with that session id would
 * otherwise act as the opener. A mismatch is rejected. An unknown id is left for the SDK, which
 * answers 404.
 *
 * Entries are added only when a session opens and removed when the client deletes it. A session that just
 * stops being used is never told to this map, so it keeps at most [capacity] entries and drops the oldest.
 * There is no expiry timer: an idle server does not wake up to sweep this map.
 */
class McpSessionBindings(
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val bound = LinkedHashMap<String, String>()

    /** Records [sessionId] as opened by [identityKey]. Does not replace an existing binding. */
    @Synchronized
    fun bind(
        sessionId: String,
        identityKey: String,
    ) {
        if (sessionId.isEmpty() || bound.containsKey(sessionId)) return
        bound[sessionId] = identityKey
        // The oldest entry is a session opened long ago, most likely already gone from the client.
        while (bound.size > capacity) bound.remove(bound.keys.first())
    }

    @Synchronized
    fun size(): Int = bound.size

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

    private companion object {
        const val DEFAULT_CAPACITY = 512
    }
}
