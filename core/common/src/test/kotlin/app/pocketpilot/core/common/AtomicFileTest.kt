package app.pocketpilot.core.common

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
        assertEquals(listOf("state.json"), file.parentFile.list()?.toList(), "the temporary file is moved, not left behind")
    }

    @Test
    fun `writers at the same time each leave a whole file`() {
        val file = Files.createTempDirectory("atomic").resolve("state.json").toFile()
        val texts = (1..8).map { "writer $it ".repeat(10_000) }
        texts.map { text -> Thread { repeat(20) { writeAtomically(file, text) } }.apply { start() } }.forEach(Thread::join)

        assertTrue(file.readText() in texts, "the file holds one writer's text, not a mix")
        assertEquals(listOf("state.json"), file.parentFile.list()?.toList(), "no temporary file is left behind")
    }
}
