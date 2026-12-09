package app.pocketpilot.core.tools

import app.pocketpilot.core.model.RiskTier
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.ToolAnnotations
import app.pocketpilot.core.model.ToolCall
import app.pocketpilot.core.model.ToolResult
import app.pocketpilot.core.model.ToolSpec
import app.pocketpilot.core.model.boolean
import app.pocketpilot.core.model.int
import app.pocketpilot.core.model.long
import app.pocketpilot.core.model.string
import app.pocketpilot.core.orchestrator.ToolHandler
import kotlinx.coroutines.delay
import java.util.Locale

/** One thread as one sample saw it: its name, state and stack, innermost frame first. */
data class ThreadSnapshot(
    val name: String,
    val state: Thread.State,
    val frames: List<String>,
)

/**
 * `debug.threads`: samples PocketPilot's own threads a few times and groups the stacks of the busy ones, to find code
 * that keeps the coroutine pool working. It reads only this app's process: class and method names, no screen or
 * personal data.
 */
class ThreadStacksTool(
    private val sample: () -> List<ThreadSnapshot> = ::liveThreads,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) : ToolHandler {
    override val spec =
        ToolSpec(
            name = "debug.threads",
            title = "PocketPilot's busy threads",
            description =
                "Samples PocketPilot's own threads several times and groups the stacks of the ones that are running, " +
                    "most seen first, to find what keeps the app busy in the background. prefix picks threads by name " +
                    "(default DefaultDispatcher, the coroutine pool; empty for all). Reads only this app's process.",
            inputSchema =
                schema(
                    """{"type":"object","properties":{
                    "samples":{"type":"integer","minimum":1,"maximum":20,"description":"Default 8"},
                    "intervalMs":{"type":"integer","minimum":100,"maximum":2000,"description":"Default 400"},
                    "prefix":{"type":"string","description":"Thread name prefix, default DefaultDispatcher"},
                    "frames":{"type":"integer","minimum":5,"maximum":60,"description":"Frames per stack, default 25"},
                    "all":{"type":"boolean","description":"Also group threads that are waiting, default false"}
                    },"additionalProperties":false}""",
                ),
            riskTier = RiskTier.READ,
            requiredScopes = setOf(Scope.DEVICE_READ),
            annotations = ToolAnnotations(readOnly = true),
        )

    override val timeoutMs: Long = 60_000

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val count = (call.arguments.int("samples") ?: DEFAULT_SAMPLES).coerceIn(1, MAX_SAMPLES)
        val interval = (call.arguments.long("intervalMs") ?: DEFAULT_INTERVAL_MS).coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        val prefix = call.arguments.string("prefix") ?: DEFAULT_PREFIX
        val frames = (call.arguments.int("frames") ?: DEFAULT_FRAMES).coerceIn(MIN_FRAMES, MAX_FRAMES)
        val all = call.arguments.boolean("all") ?: false
        val samples =
            List(count) { i ->
                if (i > 0) pause(interval)
                sample()
            }
        return ToolResult.success(text = report(samples, prefix, frames, all))
    }

    companion object {
        const val DEFAULT_PREFIX = "DefaultDispatcher"
        private const val DEFAULT_SAMPLES = 8
        private const val MAX_SAMPLES = 20
        private const val DEFAULT_INTERVAL_MS = 400L
        private const val MIN_INTERVAL_MS = 100L
        private const val MAX_INTERVAL_MS = 2_000L
        private const val DEFAULT_FRAMES = 25
        private const val MIN_FRAMES = 5
        private const val MAX_FRAMES = 60
        private const val MAX_GROUPS = 10

        /** Every live thread now; this call's own frames are left in, since they show which thread ran the tool. */
        fun liveThreads(): List<ThreadSnapshot> =
            Thread.getAllStackTraces().map { (thread, stack) ->
                ThreadSnapshot(thread.name, thread.state, stack.map(StackTraceElement::toString))
            }

        /**
         * Groups the stacks of matching threads across [samples] by their first [frames] frames, most seen first.
         * Only RUNNABLE threads count unless [all]: an idle pool worker waits parked and says nothing.
         */
        fun report(
            samples: List<List<ThreadSnapshot>>,
            prefix: String,
            frames: Int,
            all: Boolean = false,
        ): String {
            val matching = samples.map { sample -> sample.filter { it.name.startsWith(prefix) } }
            val picked = matching.map { sample -> sample.filter { all || it.state == Thread.State.RUNNABLE } }
            val threads = matching.flatten().map { it.name }.toSet()
            val groups =
                picked
                    .flatten()
                    .groupBy { it.frames.take(frames) }
                    .entries
                    .sortedByDescending { it.value.size }
            return buildString {
                val label = if (prefix.isEmpty()) "all threads" else "threads named $prefix*"
                append("${samples.size} samples of $label: ${threads.size} threads seen, ")
                val counted = if (all) "listed" else "running"
                append("${picked.sumOf { it.size }} $counted thread-samples")
                if (samples.isNotEmpty()) {
                    val perSample = picked.sumOf { it.size }.toDouble() / samples.size
                    append(String.format(Locale.ROOT, " (%.1f per sample)", perSample))
                }
                append(".\n")
                val states =
                    matching
                        .flatten()
                        .groupingBy { it.state }
                        .eachCount()
                        .entries
                        .sortedByDescending { it.value }
                append("States: ${states.joinToString { "${it.key} ${it.value}" }}\n")
                if (groups.isEmpty()) {
                    append(if (all) "No matching threads.\n" else "No matching thread was running in any sample.\n")
                    return@buildString
                }
                groups.take(MAX_GROUPS).forEachIndexed { index, (stack, seen) ->
                    val names = seen.map { it.name }.toSet()
                    val state = seen.map { it.state }.toSet().joinToString("/")
                    append("\n#${index + 1}: seen ${seen.size} times on ${names.size} threads ($state)\n")
                    if (stack.isEmpty()) append("  (no frames)\n")
                    stack.forEach { append("  at ").append(it).append('\n') }
                }
                if (groups.size > MAX_GROUPS) append("\n${groups.size - MAX_GROUPS} more stacks not shown.\n")
            }
        }
    }
}
