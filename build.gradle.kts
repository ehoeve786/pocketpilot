// Every plugin used in the build is declared here once, so all modules share one classpath.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.compose) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.ktlint)
    alias(libs.plugins.pocketpilot.module.graph)
}

// The root build and settings scripts; each module's own scripts are checked by its convention plugin.
ktlint {
    version.set(libs.versions.ktlint)
}
