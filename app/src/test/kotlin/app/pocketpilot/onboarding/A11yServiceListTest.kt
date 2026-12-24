package app.pocketpilot.onboarding

import app.pocketpilot.capability.accessibility.PocketPilotA11yService
import app.pocketpilot.capability.shizuku.AccessibilityList
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class A11yServiceListTest {
    private val pkg = "app.pocketpilot.oss"
    private val cls = "app.pocketpilot.capability.accessibility.PocketPilotA11yService"
    private val full = "$pkg/$cls"

    @Test
    fun addPutsTheServiceFirst() {
        val add = A11yServiceList.addCommand(pkg, cls)
        assertEquals(listOf("put $full:x/.X:y/.Y", "enabled 1"), run("x/.X:y/.Y", add))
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
    fun aReorderLeavesThePackagesHardwareWatchComparesUnchanged() {
        val list = "x/.X:$full:y/y.Y"
        val written = AccessibilityList.moved(list, full)!!
        assertTrue(written != list)
        assertEquals(setOf("x", pkg, "y"), A11yServiceList.packages(list))
        assertEquals(A11yServiceList.packages(list), A11yServiceList.packages(written))
    }

    @Test
    fun privilegedProcessNamesTheSameServiceClass() {
        assertEquals(PocketPilotA11yService::class.java.name, AccessibilityList.SERVICE_CLASS)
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
