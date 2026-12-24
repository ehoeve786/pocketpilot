package app.pocketpilot.capability.shizuku

import kotlin.test.Test
import kotlin.test.assertEquals

class ShellOutputTest {
    private fun collect(
        vararg chunks: String,
        filter: String = "",
        keepEnd: Boolean = false,
        max: Int = 100,
    ): String {
        val collector = ShellOutputCollector(filter, keepEnd, max)
        chunks.forEach { collector.feed(it.toCharArray(), it.length) }
        collector.finish()
        return collector.result()
    }

    @Test
    fun `splits lines across chunks and line endings`() {
        assertEquals("one\ntwo\nthree\nfour\n", collect("on", "e\ntw", "o\r", "\nthree\rfour"))
    }

    @Test
    fun `keeps only lines with the filter, ignoring case`() {
        assertEquals("an Error\nERROR again\n", collect("ok\nan Error\nfine\nERROR again\n", filter = "error"))
    }

    @Test
    fun `a line without breaks is capped`() {
        val zeros = "0".repeat(1_000)
        assertEquals("0".repeat(10), collect(zeros, zeros, max = 10))
        assertEquals("0".repeat(9) + "\n", collect(zeros, zeros, keepEnd = true, max = 10))
    }

    @Test
    fun `long output keeps its start or its end`() {
        val lines = (1..50).joinToString("") { "line $it\n" }
        assertEquals(lines.take(30), collect(lines, max = 30))
        assertEquals(lines.takeLast(30), collect(lines, keepEnd = true, max = 30))
    }

    @Test
    fun `input text chunks turn spaces into percent s and split a literal percent s`() {
        assertEquals(listOf("a%sb"), InputText.chunks("a b"))
        assertEquals(listOf("50", "%", "s", "%soff"), InputText.chunks("50%s off"))
        assertEquals(listOf("%", "s"), InputText.chunks("%s"))
        assertEquals(emptyList(), InputText.chunks(""))
    }
}
