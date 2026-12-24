// Dependabot cannot bump these: they are transitive, and its Gradle updater only edits direct
// dependencies. The versions below are the minimum releases that clear the open alerts.
// Guava is only on the build classpath (AGP); the app ships just guava:listenablefuture.
// The Kotlin Gradle plugin family follows `kotlin` in libs.versions.toml: Gradle's own kotlin-dsl plugin (used by
// build-logic) asks for the Kotlin it embeds, 2.4.0, which is below the fix for GHSA-r937-wjx7-w2jp.
//
// logback-core 1.3.16 is not forced. It is only used by ktlint-cli, and the advisories that
// still apply to 1.3.16 are patched on the 1.5 line, which logback-classic 1.3.16 cannot take.

// Read from the catalog so the Kotlin version stays in one place; build-logic applies this script from one level down.
val catalogKotlin: String? =
    listOf("gradle/libs.versions.toml", "../gradle/libs.versions.toml")
        .map { settings.settingsDir.resolve(it) }
        .firstOrNull { it.isFile }
        ?.readLines()
        ?.firstNotNullOfOrNull { Regex("""^kotlin\s*=\s*"([^"]+)"""").find(it)?.groupValues?.get(1) }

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

// Compares versions by their leading numbers ("4.1.137.Final" -> 4, 1, 137), a missing part counting as 0. Qualifiers
// (Final, -jre) are ignored: the same numbers with another qualifier compare equal, so they are left alone.
fun compareVersions(a: String, b: String): Int {
    fun parts(version: String) = version.split('.', '-').map(String::toIntOrNull).takeWhile { it != null }.filterNotNull()
    val (left, right) = parts(a) to parts(b)
    for (i in 0 until maxOf(left.size, right.size)) {
        val diff = left.getOrElse(i) { 0 }.compareTo(right.getOrElse(i) { 0 })
        if (diff != 0) return diff
    }
    return 0
}

// The patched version, but only to raise one that is older: a newer request (a direct bump, or a transitive one) wins.
fun patchedVersion(group: String, name: String, version: String?): String? {
    val target =
        when {
            group == "io.netty" && version?.startsWith("4.1.") == true -> patchedVersions.getValue("io.netty")
            group == "org.bouncycastle" && name.endsWith("-jdk18on") -> patchedVersions.getValue("org.bouncycastle")
            group == "org.jetbrains.kotlin" && name.startsWith("kotlin-gradle-plugin") -> catalogKotlin
            else -> patchedVersions["$group:$name"]
        }
    return target?.takeIf { version == null || compareVersions(version, it) < 0 }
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
