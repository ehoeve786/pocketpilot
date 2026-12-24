import app.pocketpilot.buildlogic.ModuleEdge
import app.pocketpilot.buildlogic.ModuleGraphRules
import app.pocketpilot.buildlogic.libs
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType

/**
 * Applied to the root project. Registers `checkModuleGraph`, which fails the build when a
 * declared project dependency breaks a rule in [ModuleGraphRules], or a module's build script requests
 * a plugin the rules do not allow.
 */
abstract class ModuleGraphConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        check(target == target.rootProject) { "pocketpilot.module.graph must be applied to the root project" }
        val subprojects = target.subprojects
        target.tasks.register<CheckModuleGraphTask>("checkModuleGraph") {
            group = "verification"
            description = "Checks project dependencies against the module rules in spec section 2."
            edges.set(
                target.provider {
                    subprojects.flatMap { project ->
                        project.configurations.flatMap { configuration ->
                            configuration.dependencies.withType<ProjectDependency>().map { dependency ->
                                "${project.path}|${dependency.path}|${configuration.name}"
                            }
                        }
                    }
                },
            )
            modulePlugins.set(
                target.provider {
                    val catalog = target.libs
                    subprojects.filter { it.buildFile.isFile }.associate { project ->
                        project.path to
                            ModuleGraphRules.requestedPlugins(project.buildFile.readText()) { alias ->
                                catalog.findPlugin(alias).map { it.get().pluginId }.orElse(null)
                            }
                    }
                },
            )
            jvmLibraryPlugin.set(
                target.provider {
                    target.libs
                        .findPlugin("pocketpilot.jvm.library")
                        .get()
                        .get()
                        .pluginId
                },
            )
        }
    }
}

abstract class CheckModuleGraphTask : DefaultTask() {
    /** Edges encoded as `from|to|configuration` so the input stays configuration-cache friendly. */
    @get:Input
    abstract val edges: ListProperty<String>

    /** Plugin ids each module's build script requests, keyed by project path. */
    @get:Input
    abstract val modulePlugins: MapProperty<String, Set<String>>

    @get:Input
    abstract val jvmLibraryPlugin: Property<String>

    @TaskAction
    fun check() {
        val parsed =
            edges.get().map { encoded ->
                val (from, to, configuration) = encoded.split("|")
                ModuleEdge(from, to, configuration)
            }
        val plugins = modulePlugins.get()
        val violations =
            ModuleGraphRules.violations(parsed) + ModuleGraphRules.pluginViolations(plugins, jvmLibraryPlugin.get())
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Module graph rules broken:\n" + violations.joinToString("\n") { "  - $it" },
            )
        }
        logger.lifecycle("Module graph OK: ${parsed.size} project dependencies and ${plugins.size} build scripts checked.")
    }
}
