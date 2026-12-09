pluginManagement {
    repositories {
        // Maven Central through Google's mirror: repo.maven.apache.org answers shared CI runners with HTTP 429.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        gradlePluginPortal()
        google()
    }
}

apply(from = "../gradle/force-patched-versions.settings.gradle.kts")

dependencyResolutionManagement {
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
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"
include(":convention")
