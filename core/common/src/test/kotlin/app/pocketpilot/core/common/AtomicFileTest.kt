package app.pocketpilot.core.common

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class AtomicFileTest {
    @Test
    fun `writes a new file in a folder that does not exist yet and replaces it later`() {
        val file =
            Files
                .createTempDirectory("atomic")
                .resolve("nested/state.json")
                .toFile()
        writeAtomically(file, "one")
        assertEquals("one", file.readText())

        writeAtomically(file, "two")
        assertEquals("two", file.readText())
        assertFalse(file.resolveSibling("state.json.tmp").exists(), "the temporary file is moved, not left behind")
    }
}
