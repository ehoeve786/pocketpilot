package app.pocketpilot.server.http

/**
 * Which credential opened each MCP session. The SDK keeps the server it built at initialize and
 * runs later requests on it, so a different valid token presented with that session id would
 * otherwise act as the opener. A mismatch is rejected, and so is an id with no entry: [McpAuth] answers 404 for both.
 *
 * Entries are added only when a session opens and removed when the client deletes it. A session that just
 * stops being used is never told to this map, so it keeps at most [capacity] entries and drops the least recently used
 * one (each [allows] check counts as a use, so a session in steady use is not dropped for its age). A dropped
 * session that was still in use is then refused, and its client opens a new one.
 * There is no expiry timer: an idle server does not wake up to sweep this map. The SDK keeps its session-close
 * callbacks (the transport's and the server's) for its own bookkeeping, so a client DELETE is the only end seen here.
 */
class McpSessionBindings(
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    // Access order: get() moves an entry to the end, so the first key is the least recently used.
    private val bound = LinkedHashMap<String, String>(16, 0.75f, true)

    /** Records [sessionId] as opened by [identityKey]. Does not replace an existing binding. */
    @Synchronized
    fun bind(
        sessionId: String,
        identityKey: String,
    ) {
        if (sessionId.isEmpty() || bound.containsKey(sessionId)) return
        bound[sessionId] = identityKey
        // The least recently used entry is most likely a session already gone from the client.
        while (bound.size > capacity) bound.remove(bound.keys.first())
    }

    @Synchronized
    fun size(): Int = bound.size

    /** Whether [identityKey] opened [sessionId]. False when someone else did, or when this server has no binding for it. */
    @Synchronized
    fun allows(
        sessionId: String,
        identityKey: String,
    ): Boolean = bound[sessionId] == identityKey

    @Synchronized
    fun unbind(sessionId: String) {
        bound.remove(sessionId)
    }

    private companion object {
        const val DEFAULT_CAPACITY = 512
    }
}
