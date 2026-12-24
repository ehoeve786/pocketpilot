package app.pocketpilot.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ModuleGraphRulesTest {
    private fun violations(
        vararg edges: Pair<String, String>,
        configuration: String = "implementation",
    ) = ModuleGraphRules.violations(edges.map { (from, to) -> ModuleEdge(from, to, configuration) })

    @Test
    fun `allowed graph has no violations`() {
        val result =
            violations(
                ":app" to ":core:model",
                ":app" to ":capability:accessibility",
                ":capability:accessibility" to ":capability:api",
                ":capability:accessibility" to ":core:common",
                ":core:orchestrator" to ":capability:api",
                ":core:orchestrator" to ":core:model",
                ":server:mcp" to ":core:orchestrator",
                ":feature:home" to ":core:designsystem",
            )
        assertEquals(emptyList(), result)
    }

    @Test
    fun `pure kotlin modules cannot depend on anything`() {
        assertTrue(violations(":core:model" to ":core:common").single().contains("core/model and core/common"))
    }

    @Test
    fun `capability cannot depend on another capability`() {
        assertTrue(violations(":capability:shizuku" to ":capability:accessibility").isNotEmpty())
    }

    @Test
    fun `server cannot call a capability directly`() {
        assertTrue(violations(":server:mcp" to ":capability:api").single().contains("core/orchestrator"))
    }

    @Test
    fun `features cannot depend on each other`() {
        assertTrue(violations(":feature:home" to ":feature:doctor").isNotEmpty())
    }

    @Test
    fun `core cannot depend upward`() {
        assertTrue(violations(":core:policy" to ":server:mcp").isNotEmpty())
    }

    @Test
    fun `open modules, the app included, cannot depend on pro`() {
        assertTrue(violations(":core:policy" to ":pro:licensing").isNotEmpty())
        assertTrue(violations(":app" to ":pro:licensing").isNotEmpty())
        assertTrue(violations(":app" to ":pro:licensing", configuration = "proImplementation").isNotEmpty())
        assertEquals(emptyList(), violations(":pro:licensing" to ":core:model"))
    }

    @Test
    fun `a module's own test variants are ignored`() {
        assertEquals(emptyList(), violations(":app" to ":app", configuration = "debugUnitTestCompileClasspath"))
    }

    @Test
    fun `nothing depends on the app`() {
        assertTrue(violations(":feature:home" to ":app").isNotEmpty())
    }

    @Test
    fun `capability api depends only on the pure kotlin modules`() {
        assertEquals(emptyList(), violations(":capability:api" to ":core:model", ":capability:api" to ":core:common"))
        assertTrue(violations(":capability:api" to ":core:policy").single().contains("capability/api may depend only"))
        assertTrue(violations(":capability:api" to ":capability:shizuku").isNotEmpty())
    }

    @Test
    fun `plugin requests are read from the plugins block`() {
        val script =
            """
            plugins {
                alias(libs.plugins.pocketpilot.android.library)
                id("com.android.library")
                kotlin("jvm")
            }

            dependencies {
                implementation(kotlin("stdlib"))
            }
            """.trimIndent()
        val catalog = mapOf("pocketpilot.android.library" to "pocketpilot.android.library")
        val ids = ModuleGraphRules.requestedPlugins(script) { alias -> catalog[alias] }
        assertEquals(setOf("pocketpilot.android.library", "com.android.library", "org.jetbrains.kotlin.jvm"), ids)
    }

    @Test
    fun `an unknown plugin alias fails`() {
        val script = "plugins {\n    alias(libs.plugins.ksp)\n}"
        assertFailsWith<IllegalArgumentException> { ModuleGraphRules.requestedPlugins(script) { null } }
    }

    @Test
    fun `modules apply convention plugins, not AGP or Kotlin directly`() {
        assertEquals(
            emptyList(),
            pluginViolations(
                mapOf(
                    ":core:model" to setOf("pocketpilot.jvm.library", "pocketpilot.kotlin.serialization"),
                    ":feature:home" to setOf("pocketpilot.android.library.compose"),
                ),
            ),
        )
        assertTrue(pluginViolations(mapOf(":feature:home" to emptySet())).single().contains("convention plugin"))
        assertTrue(
            pluginViolations(mapOf(":feature:home" to setOf("pocketpilot.android.library", "com.android.library")))
                .single()
                .contains("directly"),
        )
        assertTrue(
            pluginViolations(mapOf(":core:common" to setOf("pocketpilot.android.library")))
                .single()
                .contains("pocketpilot.jvm.library"),
        )
        assertTrue(pluginViolations(mapOf(":core:policy" to setOf("org.jetbrains.kotlin.jvm"))).size == 2)
    }

    private fun pluginViolations(modulePlugins: Map<String, Set<String>>) =
        ModuleGraphRules.pluginViolations(modulePlugins, "pocketpilot.jvm.library")
}
