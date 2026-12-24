package app.pocketpilot.capability.shizuku

/**
 * Collects a command's stdout for [PrivilegedService]'s shell calls from raw chunks, so no single line can grow
 * past [max] characters (`cat /dev/zero` has no line breaks). Lines end at `\n`, `\r\n` or `\r`; a line is kept
 * only when [filter] is empty or it contains [filter], ignoring case. With [keepEnd], long output keeps its end
 * rather than its start. Thread safe: one thread feeds it while another may read [result].
 *
 * [AppAdminParsers.Collector] is not reused: it takes whole lines and trims dumps, with no filter, line cap or kept end.
 */
internal class ShellOutputCollector(
    private val filter: String,
    private val keepEnd: Boolean,
    private val max: Int,
) {
    private val out = StringBuilder()
    private val line = StringBuilder()
    private var afterCr = false

    @Synchronized
    fun feed(
        chars: CharArray,
        count: Int,
    ) {
        for (i in 0 until count) {
            val c = chars[i]
            when {
                c == '\n' && afterCr -> {
                    afterCr = false
                }

                c == '\n' || c == '\r' -> {
                    afterCr = c == '\r'
                    endLine()
                }

                else -> {
                    afterCr = false
                    // The rest of an over-long line is read and dropped.
                    if (line.length < max) line.append(c)
                }
            }
        }
    }

    /** Ends the last line when the output did not end with a line break. */
    @Synchronized
    fun finish() {
        if (line.isNotEmpty()) endLine()
    }

    /** The kept lines, each followed by `\n`, at most [max] characters. */
    @Synchronized
    fun result(): String = out.toString().let { if (keepEnd) it.takeLast(max) else it.take(max) }

    private fun endLine() {
        if (filter.isEmpty() || line.contains(filter, ignoreCase = true)) {
            if (keepEnd || out.length < max) out.append(line).append('\n')
            if (keepEnd && out.length > 2 * max) out.delete(0, out.length - max)
        }
        line.setLength(0)
    }
}

/** How [PrivilegedService.text] types text with `input text`. */
internal object InputText {
    /**
     * The arguments for one `input text` call each. `input text` reads %s as a space and cannot take a literal
     * space, so spaces become %s, and a "%s" meant as written is typed as its two characters, one call each, so
     * the command never sees them together.
     */
    fun chunks(text: String): List<String> =
        buildList {
            text.split("%s").forEachIndexed { index, piece ->
                if (index > 0) {
                    add("%")
                    add("s")
                }
                if (piece.isNotEmpty()) add(piece.replace(" ", "%s"))
            }
        }
}
