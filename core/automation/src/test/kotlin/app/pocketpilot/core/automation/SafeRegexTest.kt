package app.pocketpilot.core.automation

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SafeRegexTest {
    @Test
    fun `ordinary patterns match as before`() =
        runBlocking<Unit> {
            assertEquals("42", SafeRegex.find("(\\d+)", "order 42 now")?.value)
            assertTrue(SafeRegex.matches("door", "front door open"))
            // The second use of a pattern comes from the cache and matches the same.
            assertEquals("7", SafeRegex.find("(\\d+)", "gate 7")?.value)
            assertFalse(SafeRegex.matches("door", "window"))
        }

    @Test
    fun `a search that reads more text than the budget is stopped`() =
        runBlocking<Unit> {
            // A character class is tried at every position, so this reads the whole text.
            assertFailsWith<SafeRegex.TooSlow> { SafeRegex.matches("[z]", "a".repeat(5_000_000)) }
        }

    @Test
    fun `a pattern that is not valid fails as before`() =
        runBlocking<Unit> {
            assertFailsWith<IllegalArgumentException> { SafeRegex.matches("(", "text") }
        }
}
