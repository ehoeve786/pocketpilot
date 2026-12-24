package app.pocketpilot.capability.shizuku

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProcessGroupsTest {
    @Test
    fun `a running group leader is signalled by its negative pid`() {
        assertEquals(-1234, ProcessGroups.target(leader = true, alive = true) { 1234 })
    }

    @Test
    fun `a process not started as a leader gets no group signal`() {
        assertNull(ProcessGroups.target(leader = false, alive = true) { 1234 })
    }

    @Test
    fun `an ended leader gets no group signal and its pid is not read`() {
        assertNull(ProcessGroups.target(leader = true, alive = false) { error("pid read") })
    }

    @Test
    fun `an unknown or invalid pid gets no group signal`() {
        assertNull(ProcessGroups.target(leader = true, alive = true) { null })
        assertNull(ProcessGroups.target(leader = true, alive = true) { 0 })
    }
}
