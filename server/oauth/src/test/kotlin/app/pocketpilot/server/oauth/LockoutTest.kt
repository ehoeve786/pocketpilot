package app.pocketpilot.server.oauth

import app.pocketpilot.core.common.Clock
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LockoutTest {
    private var now = 1_000_000L
    private val lockout = Lockout(Clock { now }, maxFailures = 3, windowMs = 1_000, blockMs = 10_000)

    @Test
    fun `enough failures within the window block the address for the block time`() {
        repeat(2) { lockout.recordFailure("a") }
        assertFalse(lockout.isBlocked("a"))
        lockout.recordFailure("a")
        assertTrue(lockout.isBlocked("a"))
        assertFalse(lockout.isBlocked("b"))
        now += 10_000
        assertFalse(lockout.isBlocked("a"))
    }

    @Test
    fun `failures older than the window do not count`() {
        repeat(2) { lockout.recordFailure("a") }
        now += 1_001
        lockout.recordFailure("a")
        assertFalse(lockout.isBlocked("a"))
        lockout.recordFailure("a")
        lockout.recordFailure("a")
        assertTrue(lockout.isBlocked("a"))
    }

    @Test
    fun `a block that ended starts the count afresh`() {
        repeat(3) { lockout.recordFailure("a") }
        now += 10_000
        assertFalse(lockout.isBlocked("a"))
        lockout.recordFailure("a")
        assertFalse(lockout.isBlocked("a"))
    }
}
