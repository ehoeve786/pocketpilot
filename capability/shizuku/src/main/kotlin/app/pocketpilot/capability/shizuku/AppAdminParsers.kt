package app.pocketpilot.capability.shizuku

import app.pocketpilot.capability.api.apps.ActivityEntry

/** Reads `dumpsys package` and `appops get` output. */
internal object AppAdminParsers {
    /**
     * Shortens `dumpsys package <pkg>` to [max] characters. Big system apps such as Settings dump more than
     * that, mostly resolver tables, so the head (activities) and the "Packages:" section (the install
     * record and permissions) each keep up to half.
     */
    fun trimDump(
        dump: String,
        max: Int,
    ): String {
        if (dump.length <= max) return dump
        val packages = dump.indexOf("\nPackages:\n")
        if (packages < 0) return dump.take(max)
        val tail = dump.substring(packages + 1).take(max / 2)
        return dump.take(minOf(packages, max - tail.length - 1)) + "\n" + tail
    }

    /**
     * Collects command output line by line, keeping what [trimDump] would keep from the whole text, so a large dump
     * never sits in memory whole. Without a [marker] it keeps the first [max] characters. Lines past the caps are
     * read and dropped, which the caller must keep doing so the process never blocks on a full pipe.
     *
     * With [keepBlock], each block under a line reading exactly that (such as "runtime permissions:") is also kept
     * whole when the marker's section is cut, within a quarter of [max]: Settings' runtime permissions start about
     * 360,000 characters into its "Packages:" section, far past the half that [trimDump] keeps.
     */
    class Collector(
        private val max: Int,
        private val marker: String? = null,
        private val keepBlock: String? = null,
    ) {
        private class Block(
            val start: Long,
            val end: Long,
            val text: String,
        )

        private val head = StringBuilder()
        private var tail: StringBuilder? = null
        private var length = 0L
        private var headCut = false
        private var sectionLength = 0L
        private val blocks = mutableListOf<Block>()
        private var blockChars = 0
        private var open: StringBuilder? = null
        private var openIndent = 0
        private var openStart = 0L

        fun line(text: String) {
            length += text.length + 1
            val section = tail
            when {
                section != null -> {
                    val offset = sectionLength
                    sectionLength += text.length + 1
                    if (section.length <= max) section.append(text).append('\n')
                    if (keepBlock != null) track(text, offset)
                }

                marker != null && text == marker && length > text.length + 1 -> {
                    tail = StringBuilder(text).append('\n')
                    sectionLength = text.length + 1L
                }

                head.length <= max -> {
                    head.append(text).append('\n')
                }

                else -> {
                    headCut = true
                }
            }
        }

        private fun track(
            text: String,
            offset: Long,
        ) {
            val indent = text.indexOfFirst { !it.isWhitespace() }
            open?.let { block ->
                if (text.isNotBlank() && indent > openIndent) {
                    if (blockChars + block.length < max / 4) block.append(text).append('\n')
                    return
                }
                close(offset)
            }
            if (text.trim() == keepBlock && blockChars < max / 4) {
                open = StringBuilder(text).append('\n')
                openIndent = indent
                openStart = offset
            }
        }

        private fun close(end: Long) {
            val block = open ?: return
            blocks += Block(openStart, end, block.toString())
            blockChars += block.length
            open = null
        }

        /** The kept text: all of it when it fits in [max], else the head and, with a marker, its section. */
        fun result(): String {
            close(sectionLength)
            val section = tail
            if (length <= max) return head.toString() + (section ?: "")
            if (section == null) return head.take(max).toString()
            // A kept block that the cut would split starts the dropped part instead, so it is never half there.
            var cut = (max / 2).toLong()
            blocks.filter { it.start < cut && it.end > cut }.minOfOrNull { it.start }?.let { cut = it }
            val extra = blocks.filter { it.end > cut }.joinToString("") { it.text }
            val cutSection = section.take(cut.toInt()).toString()
            // The cut can fall mid-line; the kept blocks start on a line of their own so their headers still read.
            val kept = if (extra.isEmpty() || cutSection.endsWith('\n')) cutSection + extra else cutSection + "\n" + extra
            val before = if (headCut || head.length > max) head.toString() else head.toString().removeSuffix("\n")
            return before.take(minOf(before.length, max - kept.length - 1)) + "\n" + kept
        }
    }

    private val GRANT = Regex("^\\s+([A-Za-z0-9_.]+): granted=(true|false)")
    private val OP = Regex("^\\s*(?:Uid mode: )?([A-Z][A-Z0-9_]+): ([a-z]+)")

    /** Runtime permissions from `dumpsys package <pkg>`, for the first user listed. */
    fun runtimePermissions(dump: String): Map<String, Boolean> {
        val result = LinkedHashMap<String, Boolean>()
        var headerIndent = -1
        for (line in dump.lineSequence()) {
            val indent = line.indexOfFirst { !it.isWhitespace() }
            if (headerIndent >= 0) {
                if (line.isBlank() || indent <= headerIndent) {
                    if (result.isNotEmpty()) break
                    headerIndent = -1
                } else {
                    GRANT.find(line)?.let { result.putIfAbsent(it.groupValues[1], it.groupValues[2] == "true") }
                    continue
                }
            }
            if (line.trim() == "runtime permissions:") headerIndent = indent
        }
        return result
    }

    /** App op modes from `appops get <pkg>`; package modes win over uid modes. */
    fun appOps(output: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (line in output.lineSequence()) {
            val match = OP.find(line) ?: continue
            val (op, mode) = match.destructured
            if (line.trimStart().startsWith("Uid mode:")) result.putIfAbsent(op, mode) else result[op] = mode
        }
        return result
    }

    private val COMPONENT = Regex("^\\s+[0-9a-f]+ ([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)")
    private val FILTER_LINE = Regex("^\\s+(Action|Category|Scheme): \"([^\"]+)\"")

    /** Activities with intent filters, from the "Activity Resolver Table" of `dumpsys package <pkg>`. */
    fun activities(
        dump: String,
        packageName: String,
    ): List<ActivityEntry> {
        val found = LinkedHashMap<String, Triple<MutableSet<String>, MutableSet<String>, MutableSet<String>>>()
        var inTable = false
        var current: String? = null
        for (line in dump.lineSequence()) {
            if (line.startsWith("Activity Resolver Table:")) {
                inTable = true
                continue
            }
            if (!inTable) continue
            if (line.isNotEmpty() && !line[0].isWhitespace()) break
            val component = COMPONENT.find(line)?.groupValues?.get(1)
            if (component != null) {
                current = component.takeIf { it.startsWith("$packageName/") }
                current?.let { found.getOrPut(it) { Triple(LinkedHashSet(), LinkedHashSet(), LinkedHashSet()) } }
                continue
            }
            val entry = current?.let(found::get) ?: continue
            val match = FILTER_LINE.find(line) ?: continue
            val (kind, value) = match.destructured
            when (kind) {
                "Action" -> entry.first += value
                "Category" -> entry.second += value
                else -> entry.third += value
            }
        }
        return found.map { (component, sets) -> ActivityEntry(component, sets.first.toList(), sets.second.toList(), sets.third.toList()) }
    }
}
