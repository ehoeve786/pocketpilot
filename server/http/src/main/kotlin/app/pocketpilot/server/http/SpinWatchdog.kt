package app.pocketpilot.server.http

import kotlinx.coroutines.delay

/**
 * Restarts the MCP server's engine when the app keeps burning CPU with nothing to show for it. Ktor's CIO selector
 * was seen spinning on every IO thread (about 1.5 cores) until the engine was restarted; [McpAuth] now refuses the
 * GET stream that left connections half-closed, and this is the backstop if it happens another way.
 *
 * Once a [checkEveryMs], it compares the process's CPU time with the time passed. When the app has used at least
 * [busyCores] the whole time for [forMs], with no automation run going and no MCP request in that span, it calls
 * [restart]. A check during an automation run or right after an MCP request starts the count again, so a run is never
 * cut short and real work never triggers a restart.
 */
class SpinWatchdog(
    /** The process's CPU time so far, in milliseconds. */
    private val cpuMillis: () -> Long,
    /** Monotonic milliseconds. */
    private val clock: () -> Long,
    /** True while an automation run is in progress. */
    private val automationRunning: () -> Boolean,
    /** How long ago an MCP client last sent a request. */
    private val millisSinceRequest: () -> Long,
    private val restart: () -> Unit,
    private val checkEveryMs: Long = 60_000,
    private val busyCores: Double = 0.5,
    private val forMs: Long = 10 * 60_000,
) {
    private var lastCpu = cpuMillis()
    private var lastAt = clock()
    private var busySince: Long? = null

    /** Checks every [checkEveryMs] until cancelled. */
    suspend fun run() {
        while (true) {
            delay(checkEveryMs)
            check()
        }
    }

    /** One check. Returns true when it restarted the server. */
    fun check(): Boolean {
        val cpu = cpuMillis()
        val now = clock()
        val elapsed = (now - lastAt).coerceAtLeast(1)
        val cores = (cpu - lastCpu).toDouble() / elapsed
        val since = lastAt
        lastCpu = cpu
        lastAt = now
        // Work someone asked for: a rule running, or a client that sent a request during this interval.
        val working = automationRunning() || millisSinceRequest() <= elapsed
        if (working || cores < busyCores) {
            busySince = null
            return false
        }
        val start = busySince ?: since.also { busySince = it }
        if (now - start < forMs) return false
        busySince = null
        restart()
        return true
    }
}
