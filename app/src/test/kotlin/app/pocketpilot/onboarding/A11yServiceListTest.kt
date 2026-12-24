package app.pocketpilot.onboarding

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class A11yServiceListTest {
    private val pkg = "app.pocketpilot.oss"
    private val cls = "app.pocketpilot.capability.accessibility.PocketPilotA11yService"
    private val full = "$pkg/$cls"

    @Test
    fun entriesSkipNullAndBlanks() {
        assertEquals(emptyList(), A11yServiceList.entries(null))
        assertEquals(emptyList(), A11yServiceList.entries("null"))
        assertEquals(listOf("a/.A", "b/b.B"), A11yServiceList.entries("a/.A::b/b.B:"))
    }

    @Test
    fun containsMatchesFullAndShortForms() {
        assertTrue(A11yServiceList.contains("x/.X:$full", pkg, cls))
        assertTrue(A11yServiceList.contains("com.example/.a11y.Service", "com.example", "com.example.a11y.Service"))
        // The class is not in the application id's package, so a short form names another class.
        assertFalse(A11yServiceList.contains("$pkg/.capability.accessibility.PocketPilotA11yService", pkg, cls))
        assertFalse(A11yServiceList.contains("x/.X", pkg, cls))
        assertFalse(A11yServiceList.contains(null, pkg, cls))
        assertFalse(A11yServiceList.contains("$full.Other", pkg, cls))
    }

    @Test
    fun removeKeepsTheOtherServicesInOrder() {
        assertEquals(listOf("put x/.X:y/.Y"), run("x/.X:$full:y/.Y", A11yServiceList.removeCommand(pkg, cls)))
    }

    @Test
    fun removeTakesOutTheShortForm() {
        val command = A11yServiceList.removeCommand("com.example", "com.example.a11y.Service")
        assertEquals(listOf("put x/.X"), run("com.example/.a11y.Service:x/.X", command))
    }

    @Test
    fun removeWithNoOtherServicesDeletes() {
        for (current in listOf(full, "null", "")) {
            assertEquals(listOf("delete"), run(current, A11yServiceList.removeCommand(pkg, cls)), current)
        }
    }

    @Test
    fun addAppendsTheService() {
        val add = A11yServiceList.addCommand(pkg, cls)
        assertEquals(listOf("put x/.X:y/.Y:$full", "enabled 1"), run("x/.X:y/.Y", add))
        assertEquals(listOf("put $full", "enabled 1"), run("null", add))
        assertEquals(listOf("put $full", "enabled 1"), run("", add))
    }

    @Test
    fun addLeavesAListedServiceWhereItIs() {
        val add = A11yServiceList.addCommand(pkg, cls)
        assertEquals(listOf("put $full:x/.X", "enabled 1"), run("$full:x/.X", add))
        val short = A11yServiceList.addCommand("com.example", "com.example.a11y.Service")
        assertEquals(listOf("put x/.X:com.example/.a11y.Service", "enabled 1"), run("x/.X:com.example/.a11y.Service", short))
    }

    @Test
    fun removeThenAddRebinds() {
        val remove = A11yServiceList.removeCommand(pkg, cls)
        val add = A11yServiceList.addCommand(pkg, cls)
        assertEquals(listOf("put x/.X:y/.Y", "put x/.X:y/.Y:$full", "enabled 1"), run("x/.X:$full:y/.Y", "$remove\n$add"))
    }

    @Test
    fun restoreOnlyWhenTheServiceIsMissing() {
        assertNull(A11yServiceList.restoreCommand("x/.X:$full", "x/.X:$full", pkg, cls))
        assertNull(A11yServiceList.restoreCommand("x/.X:$full", "$full", pkg, cls))
        // Removed and not added back: the original list returns, once.
        assertEquals(
            "settings put secure enabled_accessibility_services 'x/.X:$full:y/.Y'",
            A11yServiceList.restoreCommand("x/.X:$full:y/.Y", "x/.X:y/.Y", pkg, cls),
        )
        assertEquals(
            "settings put secure enabled_accessibility_services '$full'",
            A11yServiceList.restoreCommand(full, null, pkg, cls),
        )
        // An original list without the service (changed under us) gets it appended.
        assertEquals(
            "settings put secure enabled_accessibility_services 'x/.X:$full'",
            A11yServiceList.restoreCommand("x/.X", "null", pkg, cls),
        )
    }

    @Test
    fun restoreCommandPutsTheList() {
        val restore = A11yServiceList.restoreCommand("x/.X:$full", "x/.X", pkg, cls)!!
        assertEquals(listOf("put x/.X:$full"), run("x/.X", restore))
    }

    @Test
    fun keepPackageHidesOwnChangesOnly() {
        val before = setOf("x", pkg)
        assertEquals(setOf("x", "y", pkg), A11yServiceList.keepPackage(before, setOf("x", "y"), pkg))
        assertEquals(setOf("x"), A11yServiceList.keepPackage(setOf("x"), setOf("x", pkg), pkg))
        assertEquals(setOf(pkg), A11yServiceList.keepPackage(before, setOf(pkg), pkg))
    }

    /** Runs the command in sh with `settings` and `sleep` stubbed, returning the writes it made in order. */
    private fun run(
        current: String,
        command: String,
    ): List<String> {
        val stub =
            """
            CUR='$current'
            settings() {
              case "${'$'}1 ${'$'}3" in
                "get enabled_accessibility_services") printf '%s\n' "${'$'}CUR" ;;
                "put enabled_accessibility_services") CUR="${'$'}4"; echo "put ${'$'}4" ;;
                "delete enabled_accessibility_services") CUR=null; echo delete ;;
                "put accessibility_enabled") echo "enabled ${'$'}4" ;;
              esac
            }
            sleep() { :; }
            """.trimIndent()
        val script = File.createTempFile("a11y", ".sh")
        try {
            script.writeText(stub + "\n" + command + "\n")
            val process = ProcessBuilder("sh", script.path).redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), out)
            return out.lines().filter { it.isNotBlank() }
        } finally {
            script.delete()
        }
    }
}
