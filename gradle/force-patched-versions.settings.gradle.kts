// Dependabot cannot bump these: they are transitive, and its Gradle updater only edits direct
// dependencies. The versions below are the minimum releases that clear the open alerts.
// Guava is only on the build classpath (AGP); the app ships just guava:listenablefuture.
//
// logback-core 1.3.16 is not forced. It is only used by ktlint-cli, and the advisories that
// still apply to 1.3.16 are patched on the 1.5 line, which logback-classic 1.3.16 cannot take.

val patchedVersions =
    mapOf(
        "io.netty" to "4.1.137.Final",
        "com.google.guava:guava" to "33.7.2-jre",
        "org.bouncycastle" to "1.85",
        "org.apache.commons:commons-lang3" to "3.18.0",
        "org.apache.httpcomponents:httpclient" to "4.5.14",
        "org.bitbucket.b_c:jose4j" to "0.9.6",
        "org.jdom:jdom2" to "2.0.6.1",
    )

fun patchedVersion(group: String, name: String, version: String?): String? {
    val target =
        when {
            group == "io.netty" && version?.startsWith("4.1.") == true -> patchedVersions.getValue("io.netty")
            group == "org.bouncycastle" && name.endsWith("-jdk18on") -> patchedVersions.getValue("org.bouncycastle")
            else -> patchedVersions["$group:$name"]
        }
    return target?.takeUnless { it == version }
}

val patchConfiguration: org.gradle.api.artifacts.Configuration.() -> Unit = {
    resolutionStrategy.eachDependency {
        patchedVersion(requested.group, requested.name, requested.version)?.let { version ->
            useVersion(version)
            because("minimum version that clears the Dependabot alert")
        }
    }
}

gradle.beforeProject {
    buildscript.configurations.configureEach(patchConfiguration)
    configurations.configureEach(patchConfiguration)
}
