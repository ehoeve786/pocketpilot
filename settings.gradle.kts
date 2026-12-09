pluginManagement {
    includeBuild("build-logic")
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Maven Central through Google's mirror: repo.maven.apache.org answers shared CI runners with HTTP 429.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        gradlePluginPortal()
    }
}

apply(from = "gradle/force-patched-versions.settings.gradle.kts")

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Maven Central through Google's mirror: repo.maven.apache.org answers shared CI runners with HTTP 429.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
    }
}

rootProject.name = "pocketpilot"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

include(":app")
include(":agent:model-registry")
include(":agent:providers-api")
include(":agent:providers:anthropic")
include(":agent:providers:gemini")
include(":agent:providers:openai")
include(":agent:providers:openai-compatible")
include(":agent:runtime")
include(":capability:accessibility")
include(":capability:api")
include(":capability:apps")
include(":capability:device")
include(":capability:files")
include(":capability:notifications")
include(":capability:screencapture")
include(":capability:shizuku")
include(":core:audit")
include(":core:automation")
include(":feature:automations")
include(":core:capabilities")
include(":core:common")
include(":core:designsystem")
include(":core:imaging")
include(":core:model")
include(":core:orchestrator")
include(":core:policy")
include(":core:tools")
include(":feature:agent")
include(":feature:approvals")
include(":feature:clients")
include(":feature:network")
include(":feature:onboarding")
include(":network:api")
include(":network:certificates")
include(":network:gonet")
include(":network:public-access")
include(":network:ssh")
include(":network:tailscale")
include(":network:wireguard")
include(":server:http")
include(":server:mcp")
include(":server:oauth")
include(":server:relay")
