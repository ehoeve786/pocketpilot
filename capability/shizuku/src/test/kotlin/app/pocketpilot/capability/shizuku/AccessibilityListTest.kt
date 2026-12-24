package app.pocketpilot.capability.shizuku

import app.pocketpilot.capability.shizuku.AccessibilityList.Restore.Why
import java.time.Instant
import java.util.TimeZone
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
    fun `moves our entry first, or rotates the others when it already is`() {
        assertEquals("$ours:com.b/com.b.T:com.a/com.a.S", AccessibilityList.moved("$ours:com.a/com.a.S:com.b/com.b.T", ours))
        assertEquals("$ours:com.a/com.a.S:", AccessibilityList.moved("$ours:com.a/com.a.S", ours))
        assertEquals("$ours:com.a/com.a.S", AccessibilityList.moved("$ours:com.a/com.a.S:", ours))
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
        assertEquals("com.example/.a11y.Service:x/.X", AccessibilityList.moved("x/.X:com.example/.a11y.Service", "com.example/$cls"))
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
        assertEquals(AccessibilityList.Restore.Write("$ours:com.a/com.a.S:"), AccessibilityList.plan("$ours:com.a/com.a.S", enabled, ours))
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
    fun `added puts the service first and keeps the other entries`() {
        assertEquals("$ours:com.a/com.a.S", AccessibilityList.added("com.a/com.a.S", ours))
        assertEquals("$ours:com.a/com.a.S:com.b/.T", AccessibilityList.added("com.a/com.a.S:com.b/.T", ours))
        assertEquals(ours, AccessibilityList.added(null, ours))
        assertEquals(ours, AccessibilityList.added("null", ours))
        assertEquals(ours, AccessibilityList.added("", ours))
        assertEquals("$ours:com.a/com.a.S", AccessibilityList.added("com.a/com.a.S:", ours))
        assertEquals("$ours:com.a/com.a.S", AccessibilityList.added("$ours:com.a/com.a.S", ours))
        // Already listed (even last): left where it is.
        assertEquals("com.a/com.a.S:$ours", AccessibilityList.added("com.a/com.a.S:$ours", ours))
    }

    /** `dumpsys settings` as the owner's Samsung (Android 17) prints it, with [writers] as the history's writers. */
    private fun settingsDump(vararg writers: String): String =
        buildString {
            appendLine("SETTINGS PROVIDER (dumpsys settings)")
            appendLine("  SECURE SETTINGS (user 0)")
            appendLine("  _id:123 name:enabled_accessibility_services pkg:android value:com.arlosoft.macrodroid/.x default:null")
            appendLine("  History (accessibility_enabled)")
            appendLine("    time:12-24 14:20:01.000 mode:update oldValue:0 newValue:1 package:com.android.settings")
            appendLine("")
            appendLine("  History (enabled_accessibility_services)")
            writers.forEachIndexed { i, writer ->
                appendLine(
                    "    time:12-24 14:2$i:22.369 mode:update oldValue:app.pocketpilot.oss/app.pocke... " +
                        "newValue:com.arlosoft.macrodroid/com.arlosoft.macrodroid.... package:$writer",
                )
            }
            appendLine("")
            appendLine("  History (enabled_input_methods)")
            appendLine("    time:12-24 14:29:00.000 mode:update oldValue:a newValue:b package:android")
        }

    private fun writerIn(dump: String): String? = AccessibilityList.lastWriter(AccessibilityList.historyBlock(dump.lineSequence(), 0))

    @Test
    fun `the last writer is read from the end of the last history line`() {
        assertEquals("android", writerIn(settingsDump("com.android.shell", "android")))
        assertEquals("com.android.settings", writerIn(settingsDump("android", "com.android.settings")))
        assertEquals("com.android.settings.intelligence", writerIn(settingsDump("android", "com.android.settings.intelligence")))
        assertEquals("com.android.shell", writerIn(settingsDump("android", "com.android.shell")))
    }

    @Test
    fun `the last writer is unknown without the block or its package field`() {
        assertNull(writerIn(settingsDump()))
        assertNull(writerIn(settingsDump("android").replace("History (enabled_accessibility_services)", "History (other)")))
        assertNull(writerIn(""))
        // A last line cut before its package field does not fall back to an earlier line.
        val cut =
            settingsDump("android").replace(
                "package:android\n\n",
                "package:android\n    time:12-24 14:25:14.553 mode:update oldValue:app.pocketpilot.oss/app.pocke... newValue:com.arlo\n\n",
            )
        assertTrue("newValue:com.arlo\n" in cut)
        assertNull(writerIn(cut))
        assertNull(AccessibilityList.lastWriter("time:12-24 14:25:14.553 mode:update oldValue:x newValue:y package:"))
    }

    @Test
    fun `the last line gives its time, old value and writer`() {
        val history = AccessibilityList.historyBlock(settingsDump("com.android.shell", "android").lineSequence(), 0)
        assertEquals(
            AccessibilityList.HistoryLine("12-24 14:21:22.369", "app.pocketpilot.oss/app.pocke...", "android"),
            AccessibilityList.lastChange(history),
        )
        // Cut inside the old value: neither it nor the writer is known.
        assertEquals(
            AccessibilityList.HistoryLine("12-24 14:21:22.369", null, null),
            AccessibilityList.lastChange("time:12-24 14:21:22.369 mode:update oldValue:app.pocke"),
        )
        assertNull(AccessibilityList.lastChange("History (enabled_accessibility_services)"))
        // Samsung appends the calling frame after the writer.
        assertEquals(
            "android",
            AccessibilityList
                .lastChange(
                    "time:12-24 14:21:22.369 mode:update oldValue:a newValue:b package:android caller:com.x.Y.z(qb/1 [masked]:7)",
                )?.writer,
        )
    }

    @Test
    fun `the history block keeps only its own lines and the newest when capped`() {
        val block = AccessibilityList.historyBlock(settingsDump("com.android.shell", "com.android.settings", "android").lineSequence(), 0)
        assertEquals(4, block.lines().size)
        assertTrue(block.startsWith("History (enabled_accessibility_services)"))
        assertFalse("enabled_input_methods" in block)
        val capped =
            AccessibilityList.historyBlock(
                settingsDump(*Array(9) { "com.android.shell" }, "android").lineSequence(),
                0,
                max = 400,
            )
        assertTrue(capped.length <= 400)
        assertEquals("android", AccessibilityList.lastWriter(capped))
    }

    /** Two users' secure sections, user 0 last written by Settings and user 10 by the system. */
    private val twoUsers =
        """
        SETTINGS PROVIDER (dumpsys settings)
          SECURE SETTINGS (user 0)
          History (enabled_accessibility_services)
            time:12-24 14:20:00.000 mode:update oldValue:app.pocketpilot.oss/x newValue:null package:com.android.settings
          SYSTEM SETTINGS (user 0)
          History (screen_brightness)
            time:12-24 14:21:00.000 mode:update oldValue:1 newValue:2 package:android
          SECURE SETTINGS (user 10)
          History (enabled_accessibility_services)
            time:12-24 14:22:00.000 mode:update oldValue:app.pocketpilot.oss/x newValue:null package:android
          SYSTEM SETTINGS (user 10)
        """.trimIndent()

    @Test
    fun `the history block comes from the asked user's section only`() {
        assertEquals("com.android.settings", AccessibilityList.lastWriter(AccessibilityList.historyBlock(twoUsers.lineSequence(), 0)))
        val user10 = AccessibilityList.historyBlock(twoUsers.lineSequence(), 10)
        assertEquals("android", AccessibilityList.lastWriter(user10))
        assertEquals(2, user10.lines().size)
        assertEquals("", AccessibilityList.historyBlock(twoUsers.lineSequence(), 11))
        // A block outside any user section is not taken.
        assertEquals(
            "",
            AccessibilityList.historyBlock(
                twoUsers
                    .lines()
                    .drop(1)
                    .filter { "SETTINGS (user" !in it }
                    .asSequence(),
                0,
            ),
        )
    }

    private val utc = TimeZone.getTimeZone("UTC")

    private fun utcMs(text: String): Long = Instant.parse(text).toEpochMilli()

    @Test
    fun `history times are read in the device's zone and the nearest year`() {
        assertEquals(
            utcMs("2026-12-24T14:21:22.369Z"),
            AccessibilityList.historyTimeMs("12-24 14:21:22.369", utcMs("2026-12-24T14:21:30Z"), utc),
        )
        // A write just before midnight on 12-31 read against a stop just after it on 01-01 is in the year before.
        assertEquals(
            utcMs("2026-12-31T23:59:59.900Z"),
            AccessibilityList.historyTimeMs("12-31 23:59:59.900", utcMs("2027-01-01T00:00:05Z"), utc),
        )
        // And the other way round.
        assertEquals(
            utcMs("2027-01-01T00:00:01.000Z"),
            AccessibilityList.historyTimeMs("01-01 00:00:01.000", utcMs("2026-12-31T23:59:58Z"), utc),
        )
        val berlin = TimeZone.getTimeZone("Europe/Berlin")
        assertEquals(
            utcMs("2026-12-24T13:21:22.369Z"),
            AccessibilityList.historyTimeMs("12-24 14:21:22.369", utcMs("2026-12-24T13:21:30Z"), berlin),
        )
        assertNull(AccessibilityList.historyTimeMs("12-24 14:21:22", utcMs("2026-12-24T14:21:30Z"), utc))
        assertNull(AccessibilityList.historyTimeMs("13-40 14:21:22.369", utcMs("2026-12-24T14:21:30Z"), utc))
        // 02-29 exists only in leap years: 2028 here.
        assertEquals(
            utcMs("2028-02-29T12:00:00Z"),
            AccessibilityList.historyTimeMs("02-29 12:00:00.000", utcMs("2028-03-01T00:00:00Z"), utc),
        )
    }

    @Test
    fun `the evidence window is 15 s either way`() {
        val stop = utcMs("2026-12-24T14:21:30Z")
        assertTrue(AccessibilityList.withinEvidenceWindow(stop, stop))
        assertTrue(AccessibilityList.withinEvidenceWindow(stop - 15_000, stop))
        assertTrue(AccessibilityList.withinEvidenceWindow(stop + 15_000, stop))
        assertFalse(AccessibilityList.withinEvidenceWindow(stop - 15_001, stop))
        assertFalse(AccessibilityList.withinEvidenceWindow(stop + 15_001, stop))
    }

    @Test
    fun `the visible old value must name us`() {
        assertTrue(AccessibilityList.oldValueNamesUs("com.a/com.a.S:$ours", ours))
        assertTrue(AccessibilityList.oldValueNamesUs("$ours:com.a/com.a.S", ours))
        // Cut, with our entry first (where every add puts it) or our package inside the visible part.
        assertTrue(AccessibilityList.oldValueNamesUs("app.pocketpilot.oss/app.pocke...", ours))
        assertTrue(AccessibilityList.oldValueNamesUs("com.a/com.a.S:app.pocketpilot.oss/...", ours))
        // Cut inside our entry: a partial last entry of at least 8 characters that starts our component.
        assertTrue(AccessibilityList.oldValueNamesUs("com.a/com.a.S:app.pock...", ours))
        assertTrue(AccessibilityList.oldValueNamesUs("com.a/com.a.S:app.pocketpilot.o...", ours))
        assertFalse(AccessibilityList.oldValueNamesUs("com.a/com.a.S:app.poc...", ours))
        assertFalse(AccessibilityList.oldValueNamesUs("com.a/com.a.S:app.other...", ours))
        // A cut value that does not show us is not ours, whatever was cut off.
        assertFalse(AccessibilityList.oldValueNamesUs("com.a/com.a.S:com.b/com.b.T...", ours))
        assertFalse(AccessibilityList.oldValueNamesUs("com.a/com.a.S:...", ours))
        assertFalse(AccessibilityList.oldValueNamesUs("...", ours))
        assertFalse(AccessibilityList.oldValueNamesUs("com.a/com.a.S:com.b/com.b.T", ours))
        assertFalse(AccessibilityList.oldValueNamesUs("xapp.pocketpilot.oss/x", ours))
        // Only a cut value has a partial entry: a whole value's last entry must be ours in full.
        assertFalse(AccessibilityList.oldValueNamesUs("com.a/com.a.S:app.pock", ours))
        assertFalse(AccessibilityList.oldValueNamesUs("null", ours))
        // Samsung cuts at exactly 100 characters with no "...": a 100-character value counts as cut.
        val samsungCut = ("com.a/com.a.S:".repeat(6) + ours).take(100)
        assertEquals(100, samsungCut.length)
        assertTrue(AccessibilityList.oldValueNamesUs(samsungCut, ours))
        assertFalse(AccessibilityList.oldValueNamesUs(samsungCut.dropLast(1), ours))
    }

    @Test
    fun `when not listed an automatic add needs matching evidence`() {
        val setting = "com.a/com.a.S"
        val add = AccessibilityList.Restore.Add("$ours:com.a/com.a.S")
        val stop = utcMs("2026-12-24T14:21:30Z")

        fun line(
            writer: String? = "android",
            time: String? = "12-24 14:21:22.369",
            old: String? = "app.pocketpilot.oss/app.pocke...",
        ) = AccessibilityList.HistoryLine(time, old, writer)

        fun plan(
            last: AccessibilityList.HistoryLine?,
            evidence: Long = stop,
            owner: Boolean = false,
        ) = AccessibilityList.planNotListed(setting, ours, owner, last, evidence, utc)

        fun off(reason: Why) = AccessibilityList.Restore.LeftOff(reason)
        assertEquals(add, plan(line()))
        assertEquals(add, plan(line(old = "com.a/com.a.S:$ours")))
        assertEquals(off(Why.NOT_OURS), plan(line(old = "com.a/com.a.S:com.b/com.b.T")))
        assertEquals(off(Why.NOT_OURS), plan(line(old = "com.a/com.a.S:com.b/com.b.T...")))
        assertEquals(add, plan(line(old = "com.a/com.a.S:app.pock...")))
        assertEquals(off(Why.NOT_SYSTEM), plan(line(writer = "com.android.settings")))
        assertEquals(off(Why.NOT_SYSTEM), plan(line(writer = "com.android.settings.intelligence")))
        assertEquals(off(Why.NOT_SYSTEM), plan(line(writer = "androidx")))
        assertEquals(off(Why.OUTSIDE_WINDOW), plan(line(time = "12-24 14:21:14.000")))
        assertEquals(off(Why.OUTSIDE_WINDOW), plan(line(), evidence = stop + 60_000))
        assertEquals(off(Why.UNREADABLE), plan(line(writer = null)))
        assertEquals(off(Why.UNREADABLE), plan(line(time = null)))
        assertEquals(off(Why.UNREADABLE), plan(line(old = null)))
        assertEquals(off(Why.UNREADABLE), plan(null))
        assertEquals(off(Why.NO_EVIDENCE), plan(line(), evidence = 0))
        // Only a definite other writer may be remembered.
        assertTrue(Why.NOT_SYSTEM.definite)
        assertFalse(Why.UNREADABLE.definite || Why.OUTSIDE_WINDOW.definite || Why.NOT_OURS.definite || Why.NO_EVIDENCE.definite)
        // The owner's button needs no evidence.
        assertEquals(add, plan(null, evidence = 0, owner = true))
        assertEquals(add, plan(line(writer = "com.android.settings"), owner = true))
    }

    @Test
    fun `each piece of evidence adds once per user`() {
        val evidence = AddEvidence()
        assertFalse(evidence.used(0, 1_000L))
        evidence.record(0, 1_000L)
        assertTrue(evidence.used(0, 1_000L))
        assertFalse(evidence.used(10, 1_000L))
        assertFalse(evidence.used(0, 2_000L))
        evidence.record(0, 2_000L)
        assertTrue(evidence.used(0, 2_000L))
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
        // Nothing ran for a whole window: all five are free again.
        t = 1_300_000L
        assertEquals(listOf(true, true, true, true, true, false), List(6) { limit.take() })
    }
}
