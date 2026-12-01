plugins {
    alias(libs.plugins.pocketpilot.android.library)
}

android {
    namespace = "app.pocketpilot.capability.accessibility"
}

dependencies {
    api(projects.capability.api)
    implementation(projects.core.common)
    implementation(libs.kotlinx.coroutines.core)
}
