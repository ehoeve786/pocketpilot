package app.pocketpilot.capability.shizuku

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccessibilityListTest {
    private val ours = "app.pocketpilot.oss/${AccessibilityList.SERVICE_CLASS}"

    private val dumpsys =
        """
        ACCESSIBILITY MANAGER (dumpsys accessibility)

        currentUserId=0
        hasWindowMagnificationConnection=false
        User state[
             attributes:{id=0, touchExplorationEnabled=false, serviceHandlesDoubleTap=false, requestMultiFingerGestures=false}
                         shortcutKey:{}
             installed services: {
                0 : com.a/com.a.S
                1 : $ours
             }
             Bound services:{Service[label=A, feedbackType[FEEDBACK_GENERIC], capabilities=1, eventTypes=TYPES_ALL_MASK]}
             Enabled services:{{com.a/com.a.S}, {$ours}, {com.b/com.b.T}}
             Binding services:{}
             Crashed services:{}
        ]
        """.trimIndent()

    @Test
    fun `reads the manager's enabled set`() {
        assertEquals(setOf("com.a/com.a.S", ours, "com.b/com.b.T"), AccessibilityList.enabledInManager(dumpsys, 0))
    }

    @Test
    fun `an entry can span lines and use short names`() {
        val text = "User state[\n attributes:{id=0}\n Enabled services:{{com.a/com.a.S},\n   {com.c/.Svc\n}}\n Binding services:{}\n]"
        assertEquals(setOf("com.a/com.a.S", "com.c/com.c.Svc"), AccessibilityList.enabledInManager(text, 0))
    }

    @Test
    fun `an empty enabled set is known and empty`() {
        val text = dumpsys.replace("Enabled services:{{com.a/com.a.S}, {$ours}, {com.b/com.b.T}}", "Enabled services:{}")
        assertEquals(emptySet(), AccessibilityList.enabledInManager(text, 0))
    }

    @Test
    fun `picks the block of the asked user`() {
        val text =
            "User state[\n attributes:{id=0}\n Enabled services:{{com.a/com.a.S}}\n]\n" +
                "User state[\n attributes:{id=10}\n Enabled services:{{$ours}}\n]"
        assertEquals(setOf("com.a/com.a.S"), AccessibilityList.enabledInManager(text, 0))
        assertEquals(setOf(ours), AccessibilityList.enabledInManager(text, 10))
        assertNull(AccessibilityList.enabledInManager(text, 11))
    }

    @Test
    fun `no entry is unknown`() {
        assertNull(AccessibilityList.enabledInManager("ACCESSIBILITY MANAGER (dumpsys accessibility)\n", 0))
        assertNull(AccessibilityList.enabledInManager("Enabled services:{{com.a/com.a.S}", 0))
        // Without a "User state" block the user is unknown.
        assertNull(AccessibilityList.enabledInManager("Enabled services:{{com.a/com.a.S}}", 0))
        assertNull(AccessibilityList.enabledInManager("User state[\n attributes:{id=0}\n Enabled services:{{com.a/com.a.S}\n]", 0))
    }

    @Test
    fun `entries skip null and blanks`() {
        assertEquals(emptyList(), AccessibilityList.entries(null))
        assertEquals(emptyList(), AccessibilityList.entries("null"))
        assertEquals(listOf("a/.A", "b/b.B"), AccessibilityList.entries("a/.A::b/b.B:"))
    }

    @Test
    fun `contains matches full and short forms`() {
        assertTrue(AccessibilityList.contains("x/.X:$ours", ours))
        assertTrue(AccessibilityList.contains("com.example/.a11y.Service", "com.example/com.example.a11y.Service"))
        // The class is not in the application id's package, so a short form names another class.
        assertFalse(AccessibilityList.contains("app.pocketpilot.oss/.capability.accessibility.PocketPilotA11yService", ours))
        assertFalse(AccessibilityList.contains("x/.X", ours))
        assertFalse(AccessibilityList.contains(null, ours))
        assertFalse(AccessibilityList.contains("$ours.Other", ours))
    }

    @Test
    fun `moves our entry to the other end`() {
        assertEquals("com.a/com.a.S:com.b/com.b.T:$ours", AccessibilityList.moved("$ours:com.a/com.a.S:com.b/com.b.T", ours))
        assertEquals("$ours:com.a/com.a.S:com.b/com.b.T", AccessibilityList.moved("com.a/com.a.S:com.b/com.b.T:$ours", ours))
        assertEquals("$ours:com.a/com.a.S:com.b/com.b.T", AccessibilityList.moved("com.a/com.a.S:$ours:com.b/com.b.T", ours))
    }

    @Test
    fun `moving twice gives back the same set`() {
        val list = "com.a/com.a.S:$ours:com.b/com.b.T"
        val once = AccessibilityList.moved(list, ours)!!
        val twice = AccessibilityList.moved(once, ours)!!
        assertTrue(once != list && twice != once)
        assertEquals(AccessibilityList.entries(list).toSet(), AccessibilityList.entries(twice).toSet())
    }

    @Test
    fun `a list of only our entry toggles a trailing colon`() {
        assertEquals("$ours:", AccessibilityList.moved(ours, ours))
        assertEquals(ours, AccessibilityList.moved("$ours:", ours))
    }

    @Test
    fun `short forms match and are kept as written`() {
        val cls = "com.example.a11y.Service"
        assertEquals("x/.X:com.example/.a11y.Service", AccessibilityList.moved("com.example/.a11y.Service:x/.X", "com.example/$cls"))
        assertTrue(AccessibilityList.contains("x/.X:com.example/.a11y.Service", "com.example/$cls"))
    }

    @Test
    fun `never adds an unlisted service`() {
        assertNull(AccessibilityList.moved("com.a/com.a.S", ours))
        assertNull(AccessibilityList.moved(null, ours))
        assertNull(AccessibilityList.moved("null", ours))
    }

    @Test
    fun `plan writes the fresh setting with our entry moved when the manager dropped it`() {
        val enabled = setOf("com.a/com.a.S")
        assertEquals(AccessibilityList.Restore.Write("com.a/com.a.S:$ours"), AccessibilityList.plan("$ours:com.a/com.a.S", enabled, ours))
    }

    @Test
    fun `plan does nothing when the manager already has the service`() {
        assertEquals(AccessibilityList.Restore.AlreadyEnabled, AccessibilityList.plan("$ours:com.a/com.a.S", setOf(ours), ours))
    }

    @Test
    fun `plan does nothing without a manager entry or when not listed`() {
        assertEquals(AccessibilityList.Restore.NoManagerEntry, AccessibilityList.plan(ours, null, ours))
        assertEquals(AccessibilityList.Restore.NotListed, AccessibilityList.plan("com.a/com.a.S", emptySet(), ours))
        assertEquals(AccessibilityList.Restore.NotListed, AccessibilityList.plan(null, emptySet(), ours))
    }

    @Test
    fun `the budget allows a fixed number of automatic calls`() {
        val budget = RestoreBudget(3)
        assertEquals(listOf(1, 2, 3, null, null), List(5) { budget.take() })
    }

    @Test
    fun `the rate limit allows a fixed number of runs per window`() {
        var t = 0L
        val limit = RestoreRateLimit(max = 5, windowMs = 600_000L) { t }
        assertEquals(true, limit.take())
        t = 60_000L
        assertEquals(listOf(true, true, true, true, false), List(5) { limit.take() })
        // A refused run is not counted; only the run at 0 has left the window.
        t = 600_000L
        assertEquals(listOf(true, false), List(2) { limit.take() })
        t = 660_000L
        assertEquals(listOf(true, true, true, true, false), List(5) { limit.take() })
    }
}
