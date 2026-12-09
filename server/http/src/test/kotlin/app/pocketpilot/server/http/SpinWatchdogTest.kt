package app.pocketpilot.server.http

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpinWatchdogTest {
    private var now = 0L
    private var cpu = 0L
    private var running = false
    private var requests = 0L
    private var restarts = 0

    // One-minute checks here so the counts read as minutes; the default checks every five.
    private val watchdog =
        SpinWatchdog(
            cpuMillis = { cpu },
            clock = { now },
            automationRunning = { running },
            requests = { requests },
            restart = { restarts++ },
            checkEveryMs = 60_000,
        )

    /** One minute passes with the app using [cores] of CPU, then the watchdog checks. */
    private fun minute(cores: Double): Boolean {
        now += 60_000
        cpu += (60_000 * cores).toLong()
        return watchdog.check()
    }

    @Test
    fun `ten busy minutes with nothing going on restart the server once`() {
        repeat(9) { assertFalse(minute(1.5)) }
        assertTrue(minute(1.5))
        assertEquals(1, restarts)
        assertFalse(minute(1.5), "the count starts again after a restart")
    }

    @Test
    fun `an idle app is never restarted`() {
        repeat(60) { minute(0.05) }
        assertEquals(0, restarts)
    }

    @Test
    fun `an automation run is never interrupted and starts the count again`() {
        repeat(9) { minute(1.5) }
        running = true
        repeat(30) { minute(1.5) }
        assertEquals(0, restarts)
        running = false
        repeat(9) { assertFalse(minute(1.5)) }
        assertTrue(minute(1.5))
    }

    @Test
    fun `an mcp request during the window starts the count again`() {
        repeat(9) { minute(1.5) }
        requests++
        assertFalse(minute(1.5))
        repeat(9) { assertFalse(minute(1.5)) }
        assertTrue(minute(1.5))
    }

    @Test
    fun `a quiet minute in between starts the count again`() {
        repeat(9) { minute(1.5) }
        minute(0.1)
        repeat(9) { assertFalse(minute(1.5)) }
        assertTrue(minute(1.5))
    }

    @Test
    fun `with the default five-minute checks a spin is found after two of them`() {
        val slow =
            SpinWatchdog(
                cpuMillis = { cpu },
                clock = { now },
                automationRunning = { false },
                requests = { 0 },
                restart = { restarts++ },
            )
        now += 300_000
        cpu += 450_000
        assertFalse(slow.check())
        now += 300_000
        cpu += 450_000
        assertTrue(slow.check())
    }
}
