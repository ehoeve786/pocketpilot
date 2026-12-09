package app.pocketpilot.core.common

import kotlin.test.Test
import kotlin.test.assertEquals

class FrontAppTest {
    private val uber = "com.ubercab.driver"
    private val dasher = "com.doordash.driverapp"
    private val own = "app.pocketpilot.oss"

    /** Replays window-state events: (event package, application window on screen) → front app after each. */
    private fun replay(vararg events: Pair<String, String?>): List<String?> {
        var front: String? = null
        return events.map { (pkg, window) ->
            front = FrontApp.afterStateChange(pkg, own = pkg == own, appWindow = window, current = front)
            front
        }
    }

    @Test
    fun `another app's popup over the app in front does not move the front app`() {
        assertEquals(listOf(uber, uber), replay(uber to uber, dasher to uber))
    }

    @Test
    fun `the real switch after a popup is still a change of front app`() {
        // Uber in front, a DoorDash popup over it, then DoorDash really comes to the front: Uber closes only at the switch.
        assertEquals(listOf(uber, uber, dasher), replay(uber to uber, dasher to uber, dasher to dasher))
    }

    @Test
    fun `an app's floating bubble over another app does not open it`() {
        assertEquals(listOf(dasher, dasher), replay(dasher to dasher, uber to dasher))
    }

    @Test
    fun `our own overlay keeps the app below`() {
        assertEquals(listOf(uber, uber), replay(uber to uber, own to uber))
    }

    @Test
    fun `our own activity in front is the front app`() {
        assertEquals(listOf(uber, own), replay(uber to uber, own to own))
    }

    @Test
    fun `without the windows, another app's event names the front app and ours keeps it`() {
        assertEquals(listOf(uber, dasher, dasher), replay(uber to null, dasher to null, own to null))
    }
}
