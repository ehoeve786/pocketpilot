package app.pocketpilot.capability.shizuku

/** Which process group [PrivilegedService] may signal when it kills a command. */
internal object ProcessGroups {
    /**
     * The negative pid that addresses the group of a process started as its group leader (setsid execs in place, so
     * the group id is its pid), or null when there is none to signal: it was not started as a leader, it has ended
     * (its pid may belong to another process by now), or its pid cannot be read.
     */
    fun target(
        leader: Boolean,
        alive: Boolean,
        pid: () -> Int?,
    ): Int? {
        if (!leader || !alive) return null
        return pid()?.takeIf { it > 0 }?.let { -it }
    }
}
