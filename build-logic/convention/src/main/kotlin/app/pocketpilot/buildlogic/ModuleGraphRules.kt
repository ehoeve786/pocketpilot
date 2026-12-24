package app.pocketpilot.buildlogic

/** One declared project-to-project dependency, e.g. `:app` -> `:core:model` via `implementation`. */
data class ModuleEdge(
    val from: String,
    val to: String,
    val configuration: String,
)

/**
 * The dependency rules from spec section 2, checked on every pull request by `checkModuleGraph`.
 * Paths are Gradle project paths, which mirror the folder layout (`:core:policy`).
 */
object ModuleGraphRules {
    private val pureKotlin = setOf(":core:model", ":core:common")
    private val capabilityAllowed = setOf(":capability:api", ":core:model", ":core:common")
    private val orchestratorOnly = setOf("server", "agent", "network")

    fun violations(edges: Iterable<ModuleEdge>): List<String> =
        edges
            .distinct()
            // AGP wires each module's test variants to the module itself; that is not a real edge.
            .filter { it.from != it.to }
            .flatMap(::check)
            .distinct()
            .sorted()

    private fun check(edge: ModuleEdge): List<String> {
        val (from, to, configuration) = edge
        val problems = mutableListOf<String>()

        fun fail(rule: String) {
            problems += "$from -> $to ($configuration): $rule"
        }

        if (from in pureKotlin) {
            fail("core/model and core/common must not depend on any other module")
        }
        if (from == ":capability:api" && to !in pureKotlin) {
            fail("capability/api may depend only on core/model and core/common")
        }
        if (from.startsWith(":capability:") && from != ":capability:api" && to !in capabilityAllowed) {
            fail("capability implementations may depend only on capability/api, core/model and core/common")
        }
        if (from.topLevel() in orchestratorOnly && to.startsWith(":capability:")) {
            fail("${from.topLevel()} must reach device actions through core/orchestrator, not a capability")
        }
        if (from.startsWith(":core:") && !to.startsWith(":core:") && to != ":capability:api") {
            fail("core modules may depend only on other core modules and capability/api")
        }
        if (from.startsWith(":feature:") && to.startsWith(":feature:")) {
            fail("feature modules must not depend on each other; shared UI goes in designsystem")
        }
        if (to == ":app") {
            fail("no module may depend on the app module")
        }
        // The app has no pro or play flavor any more, so nothing outside pro/ may use a pro module, the app included.
        if (to.startsWith(":pro:") && !from.startsWith(":pro:")) {
            fail("open modules must not depend on pro modules")
        }
        return problems
    }

    private val pluginsBlock = Regex("""(?ms)^plugins\s*\{(.*?)^}""")
    private val pluginRequest = Regex("""\b(?:alias\(libs\.plugins\.([\w.]+)\)|id\("([^"]+)"\)|kotlin\("([^"]+)"\))""")

    /**
     * The plugin ids a build script's top-level `plugins {}` block requests: by catalog alias (resolved with
     * [resolveAlias]), `id("...")` or `kotlin("...")`. An alias the catalog does not know fails.
     */
    fun requestedPlugins(
        script: String,
        resolveAlias: (String) -> String?,
    ): Set<String> =
        pluginsBlock
            .findAll(script)
            .flatMap { pluginRequest.findAll(it.groupValues[1]) }
            .map { match ->
                val (alias, id, kotlinId) = match.destructured
                when {
                    alias.isNotEmpty() -> requireNotNull(resolveAlias(alias)) { "Unknown plugin alias libs.plugins.$alias" }
                    id.isNotEmpty() -> id
                    else -> "org.jetbrains.kotlin.$kotlinId"
                }
            }.toSet()

    /**
     * Checks the plugins each module's build script requests, keyed by project path: every module applies a
     * `pocketpilot.*` convention plugin and never AGP or a Kotlin plugin itself, and core/model and core/common
     * apply [jvmLibrary], the `pocketpilot.jvm.library` plugin.
     */
    fun pluginViolations(
        modulePlugins: Map<String, Set<String>>,
        jvmLibrary: String,
    ): List<String> =
        modulePlugins
            .flatMap { (module, plugins) ->
                buildList {
                    if (plugins.none { it.startsWith("pocketpilot.") }) {
                        add("$module: must apply a pocketpilot.* convention plugin")
                    }
                    plugins.filter { it.startsWith("com.android.") || it.startsWith("org.jetbrains.kotlin.") }.forEach {
                        add("$module: applies $it directly; use a pocketpilot.* convention plugin")
                    }
                    if (module in pureKotlin && jvmLibrary !in plugins) {
                        add("$module: core/model and core/common must apply $jvmLibrary")
                    }
                }
            }.sorted()

    private fun String.topLevel(): String = removePrefix(":").substringBefore(":")
}
