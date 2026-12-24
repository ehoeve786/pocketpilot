package app.pocketpilot.buildlogic

import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalog
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.getByType

internal val Project.libs: VersionCatalog
    get() = extensions.getByType<VersionCatalogsExtension>().named("libs")

internal fun VersionCatalog.lib(alias: String) = findLibrary(alias).get()

internal object PocketPilotSdk {
    const val MIN = 30
    const val COMPILE = 37

    // Compose, androidx.core and HiddenApiBypass need the 37.1 platform; CI reads these two to install it.
    const val COMPILE_MINOR = 1
    const val TARGET = 36
}
