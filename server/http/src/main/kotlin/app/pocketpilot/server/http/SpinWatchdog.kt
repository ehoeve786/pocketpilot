package app.pocketpilot.server.http

import kotlinx.coroutines.delay

/**
 * Restarts the MCP server's engine when the app keeps burning CPU with nothing to show for it. Ktor's CIO selector
 * was seen spinning on every IO thread (about 1.5 cores) until the engine was restarted; [McpAuth] now refuses the
 * GET stream that left connections half-closed, and this is the backstop if it happens another way.
 *
 * Every [checkEveryMs] it compares the process's CPU time with the time passed. When the app has used at least
 * [busyCores] for [forMs] in a row, with no automation run going and no MCP request served in that span, it calls
 * [restart]. A check during an automation run, after a request, or below the threshold starts the count again, so a
 * run is never cut short and real work never triggers a restart. A spin averages well above the threshold over any
 * interval, so checking every few minutes finds it without waking the phone every minute.
 */
class SpinWatchdog(
    /** The process's CPU time so far, in milliseconds. */
    private val cpuMillis: () -> Long,
    /** Monotonic milliseconds. */
    private val clock: () -> Long,
    /** True while an automation run is in progress. */
    private val automationRunning: () -> Boolean,
    /** MCP requests served so far; any change between checks counts as work. */
    private val requests: () -> Long,
    private val restart: () -> Unit,
    private val checkEveryMs: Long = 5 * 60_000,
    private val busyCores: Double = 0.5,
    private val forMs: Long = 10 * 60_000,
) {
    private var lastCpu = cpuMillis()
    private var lastAt = clock()
    private var lastRequests = requests()

    /** When the current busy, idle-for-the-owner span began; null when there is none. */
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
        val served = requests()
        val cores = (cpu - lastCpu).toDouble() / (now - lastAt).coerceAtLeast(1)
        val working = automationRunning() || served != lastRequests
        val start = if (working || cores < busyCores) null else busySince ?: lastAt
        lastCpu = cpu
        lastAt = now
        lastRequests = served
        busySince = start
        if (start == null || now - start < forMs) return false
        busySince = null
        restart()
        return true
    }
}
