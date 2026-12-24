package app.pocketpilot.server.oauth

import app.pocketpilot.core.common.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RequestLimitTest {
    private var now = 1_000_000L
    private val limit = RequestLimit(maxRequests = 2, windowMs = 1_000, clock = Clock { now })

    @Test
    fun `each address gets its own allowance`() {
        assertTrue(limit.tryAcquire("a"))
        assertTrue(limit.tryAcquire("a"))
        assertFalse(limit.tryAcquire("a"))
        assertTrue(limit.tryAcquire("b"))
    }

    @Test
    fun `requests older than the window stop counting`() {
        assertTrue(limit.tryAcquire("a"))
        now += 500
        assertTrue(limit.tryAcquire("a"))
        now += 501
        // The first request has aged out, the second has not.
        assertTrue(limit.tryAcquire("a"))
        assertFalse(limit.tryAcquire("a"))
    }

    @Test
    fun `a refused request does not count`() {
        repeat(2) { limit.tryAcquire("a") }
        repeat(5) { assertFalse(limit.tryAcquire("a")) }
        now += 1_001
        assertTrue(limit.tryAcquire("a"))
        assertTrue(limit.tryAcquire("a"))
    }

    @Test
    fun `a request must pass both its address cap and its group cap`() {
        val grouped = RequestLimit(maxRequests = 2, windowMs = 1_000, maxPerGroup = 3, clock = Clock { now })
        assertTrue(grouped.tryAcquire("a", "remote"))
        assertTrue(grouped.tryAcquire("a", "remote"))
        assertFalse(grouped.tryAcquire("a", "remote"))
        assertTrue(grouped.tryAcquire("b", "remote"))
        // The group is full, so a new address is refused too, and the refusal is not counted against it.
        assertFalse(grouped.tryAcquire("c", "remote"))
        // A request outside the group is limited by its address only.
        assertTrue(grouped.tryAcquire("c"))
        now += 1_001
        assertTrue(grouped.tryAcquire("c", "remote"))
    }

    @Test
    fun `the table keeps at most its bound, dropping aged out addresses first`() {
        val bounded = RequestLimit(maxRequests = 1, windowMs = 1_000, clock = Clock { now }, maxTracked = 3)
        assertTrue(bounded.tryAcquire("old"))
        now += 1_001
        assertTrue(bounded.tryAcquire("a"))
        assertTrue(bounded.tryAcquire("b"))
        assertTrue(bounded.tryAcquire("c"))
        assertEquals(3, bounded.trackedAddresses())
        // "old" had aged out, so "a" to "c" are still limited.
        assertFalse(bounded.tryAcquire("a"))
        assertTrue(bounded.tryAcquire("d"))
        assertEquals(3, bounded.trackedAddresses())
    }
}
