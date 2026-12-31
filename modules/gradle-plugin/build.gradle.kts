plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.samWithReceiver)
    `java-gradle-plugin`
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "Gradle plugin that sets up Overdub in a Kotlin Multiplatform module"

// Lambdas for Gradle's Action work as in build files.
samWithReceiver { annotation("org.gradle.api.HasImplicitReceiver") }

// What build files use, see the one of the runtime.
kotlin {
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation {
        filters {
            include { byNames.add("at.quickme.overdub.gradle.*Extension") }
        }
    }
}

val templates = configurations.dependencyScope("templates")
val templateFiles =
    configurations.resolvable("templateFiles") {
        extendsFrom(templates.get())
        attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("overdub-templates")) }
    }

dependencies {
    compileOnly(libs.kotlin.gradle.plugin)
    compileOnly("com.android.tools.build:gradle-api:9.5.3") { isTransitive = false }
    templates(project(":overdub-compiler"))

    testImplementation(kotlin("test"))
    testImplementation(gradleTestKit())
}

gradlePlugin {
    plugins.create("apk") {
        id = "at.quickme.overdub.apk"
        implementationClass = "at.quickme.overdub.gradle.ApkPlugin"
        displayName = "Overdub APK updates"
        description = "Install signed development builds in the Android debug variant"
    }
    plugins.create("overdub") {
        id = "at.quickme.overdub"
        implementationClass = "at.quickme.overdub.gradle.OverdubPlugin"
        displayName = "Overdub"
        description = "Over-the-air updates for Compose Multiplatform apps"
    }
}

tasks.test {
    // Reuse the runner's downloaded dependencies and Kotlin DSL caches in fixture builds.
    if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true")
        systemProperty("org.gradle.testkit.dir", gradle.gradleUserHomeDir.absolutePath)

    providers.gradleProperty("overdub.pluginTests").orNull?.let { group ->
        val groups =
            mapOf(
                "plugin" to listOf("OverdubPluginTest"),
                "updates" to listOf("UpdateCommandTest"),
                "modules" to listOf("SeveralModulesTest"),
                "resources" to listOf("ResourcesTest", "UniversalTest"),
            )
        when (group) {
            "apple-resources",
            "apple-modules",
            "apple-kotlin24",
            "apple-apps" -> useJUnitPlatform { includeTags(group) }
            "other" -> groups.values.flatten().forEach { filter.excludeTestsMatching(it) }
            else -> groups.getValue(group).forEach { filter.includeTestsMatching(it) }
        }
    }

    // Every test has an app and a Gradle daemon of its own, which leave a computer with four cores
    // idle most of the time. A Mac of GitHub has no memory left for a second linker.
    val isMac = System.getProperty("os.name").startsWith("Mac")
    systemProperty("junit.jupiter.execution.parallel.enabled", !isMac)
    systemProperty("junit.jupiter.execution.parallel.mode.default", "concurrent")
    systemProperty("junit.jupiter.execution.parallel.config.strategy", "fixed")
    systemProperty("junit.jupiter.execution.parallel.config.fixed.parallelism", 2)
    // Without a limit JUnit starts another test whenever one waits for Gradle, so all at once.
    systemProperty("junit.jupiter.execution.parallel.config.fixed.max-pool-size", 2)

    // The times in the log of CI show which group has room for another test.
    testLogging { events("passed") }

    // It uses the other modules through a repository, which Gradle does not know as an input.
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("it tests the other modules, too") { true }
    // the same files as in a release, as far as this computer can build them
    dependsOn(":releaseFiles", ":overdub-cli:installDist")
    val repository = rootProject.layout.buildDirectory.dir("static-repository").get().asFile
    systemProperty("overdub.repository", repository.path)
    systemProperty(
        "overdub.android",
        providers.gradleProperty("overdub.android").getOrElse("false"),
    )
    val release = rootProject.layout.buildDirectory.dir("release").get().asFile
    systemProperty("overdub.release", release.path)
    systemProperty("overdub.version", project.version.toString())
    val cli = project(":overdub-cli").layout.buildDirectory.file("install/overdub/bin/overdub")
    systemProperty("overdub.cli", cli.get().asFile.path)
}

tasks.processResources {
    from(templateFiles) { into("templates") }
    val version = project.version.toString()
    val compilers =
        mapOf("kotlin" to libs.versions.kotlin.get(), "kotlin24" to libs.versions.kotlin24.get())
    inputs.properties(compilers)
    filesMatching("overdub-compilers.txt") { expand(compilers) }
    inputs.property("version", version)
    filesMatching("overdub-version.txt") { expand("version" to version) }
}
