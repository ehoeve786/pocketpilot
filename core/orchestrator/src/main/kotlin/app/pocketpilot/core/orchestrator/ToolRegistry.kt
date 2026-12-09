package app.pocketpilot.core.orchestrator

import app.pocketpilot.core.model.ToolSpec

/** All tools this build offers, by name. */
class ToolRegistry(
    handlers: Set<ToolHandler>,
) {
    private val byName: Map<String, ToolHandler>

    init {
        val duplicates = handlers.groupBy { it.spec.name }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "Duplicate tool names: $duplicates" }
        byName =
            handlers
                .associateBy { it.spec.name }
                .toSortedMap()
    }

    val specs: List<ToolSpec> get() = byName.values.map { it.spec }

    fun handler(name: String): ToolHandler? = byName[name]
}
