package app.pocketpilot.core.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class A11yListenTest {
    @Test
    fun `idle listens for neither content changes nor keys`() {
        val plan =
            A11yListen.plan(
                screenInteractive = true,
                watchingText = false,
                windowListener = false,
                clickListener = false,
                keyListener = false,
                activeUntilElapsedMs = 0,
                nowElapsedMs = 10_000,
                screenReadMillis = 1_000,
            )
        assertFalse(plan.contentChanges)
        assertFalse(plan.clicks)
        assertFalse(plan.keys)
        assertEquals(A11yListen.IDLE_TIMEOUT_MS, plan.notificationTimeoutMs)
        // Window events alone are cheap, and holding them back delays reacting to an app opening.
        assertTrue(plan.notificationTimeoutMs <= A11yListen.ACTIVE_TIMEOUT_MS)
    }

    @Test
    fun `a text watch reads content only while the screen is on, at about half its check rate`() {
        val on =
            A11yListen.plan(
                screenInteractive = true,
                watchingText = true,
                windowListener = false,
                clickListener = false,
                keyListener = false,
                activeUntilElapsedMs = 0,
                nowElapsedMs = 10_000,
                screenReadMillis = 1_000,
            )
        assertTrue(on.contentChanges)
        assertEquals(500L, on.notificationTimeoutMs)

        val screenOff =
            A11yListen.plan(
                screenInteractive = false,
                watchingText = true,
                windowListener = false,
                clickListener = false,
                keyListener = false,
                activeUntilElapsedMs = 0,
                nowElapsedMs = 10_000,
                screenReadMillis = 1_000,
            )
        assertFalse(screenOff.contentChanges)
        assertEquals(A11yListen.IDLE_TIMEOUT_MS, screenOff.notificationTimeoutMs)
    }

    @Test
    fun `the fastest and slowest check rates stay inside their bounds`() {
        assertEquals(A11yListen.MIN_WATCH_TIMEOUT_MS, A11yListen.watchTimeout(500))
        assertEquals(2_500L, A11yListen.watchTimeout(5_000))
    }

    @Test
    fun `a gesture or a window watch asks for content changes at the fast timeout`() {
        val gesture =
            A11yListen.plan(
                screenInteractive = false,
                watchingText = false,
                windowListener = false,
                clickListener = true,
                keyListener = true,
                activeUntilElapsedMs = 5_000,
                nowElapsedMs = 4_000,
                screenReadMillis = 1_000,
            )
        assertTrue(gesture.contentChanges)
        assertTrue(gesture.clicks)
        assertTrue(gesture.keys)
        assertEquals(A11yListen.ACTIVE_TIMEOUT_MS, gesture.notificationTimeoutMs)

        val expired =
            A11yListen.plan(
                screenInteractive = true,
                watchingText = false,
                windowListener = false,
                clickListener = true,
                keyListener = false,
                activeUntilElapsedMs = 5_000,
                nowElapsedMs = 5_000,
                screenReadMillis = 1_000,
            )
        assertFalse(expired.contentChanges)
        assertTrue(expired.clicks)

        val pairing =
            A11yListen.plan(
                screenInteractive = true,
                watchingText = false,
                windowListener = true,
                clickListener = false,
                keyListener = false,
                activeUntilElapsedMs = 0,
                nowElapsedMs = 10_000,
                screenReadMillis = 1_000,
            )
        assertTrue(pairing.contentChanges)
        assertEquals(A11yListen.ACTIVE_TIMEOUT_MS, pairing.notificationTimeoutMs)
    }
}
