import java.security.MessageDigest

plugins {
    alias(libs.plugins.kotlin.jvm)
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "Kotlin compiler plugin of Overdub: instruments the store build and writes updates"

@OptIn(
    org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class,
    org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi::class,
)
kotlin {
    compilerVersion.set(libs.versions.kotlin)
    compilerOptions {
        optIn.add("org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
    }
    // The instruction set is shared source, so that the plugin and the interpreter always agree on
    // it.
    sourceSets.main {
        kotlin.srcDir("../runtime/src/commonMain/kotlin/at/quickme/overdub/op")
    }
}

publishing { publications.create<MavenPublication>("maven") { from(components["java"]) } }

// Kotlin sources that are compiled into every app. The Gradle plugin takes them along.
val templates = layout.projectDirectory.dir("src/templates/kotlin")

configurations.consumable("templates") {
    attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("overdub-templates")) }
    outgoing.artifact(templates)
}

val fixtureClasspath = configurations.create("fixtureClasspath")

// The Gradle plugin adds its own scripting plugin even when the compiler version differs.
// There are no scripts in this module and the 2.4 plugin cannot run in the 2.5 compiler.
configurations
    .matching { it.name.startsWith("kotlinCompilerPluginClasspath") }
    .configureEach {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-scripting-compiler-embeddable")
    }

dependencies {
    implementation(kotlin("stdlib", libs.versions.kotlin.get()))
    compileOnly(libs.kotlin.compiler)

    testImplementation(kotlin("test", libs.versions.kotlin.get()))
    testImplementation(libs.kotlin.compiler)
    testImplementation(libs.r8)
    // The compiler loads its plugins anew every time, unless the test process has them already.
    testRuntimeOnly(libs.compose.compiler)
    testRuntimeOnly(libs.serialization.compiler)

    // What the small apps in the tests are compiled against.
    fixtureClasspath(kotlin("stdlib", libs.versions.kotlin.get()))
    fixtureClasspath(project(":overdub-dev"))
    fixtureClasspath(project(":overdub-runtime"))
    fixtureClasspath(libs.compose.runtime.desktop)
    fixtureClasspath(libs.compose.ui.text.desktop)
    fixtureClasspath(libs.coroutines.core.jvm)
    fixtureClasspath(libs.compose.compiler)
    fixtureClasspath(libs.serialization.compiler)
    fixtureClasspath(libs.serialization.core.jvm)
}

// A version that apps in the store were built with. It makes the apps in `src/test/frozen`, and all
// store builds of the tests with `-Poverdub.otherPlugin=released`.
val releasedVersion = "0.1.0-beta.10"
val releasedChecksum = "7e1198363e961b51248cee833b531575bd2e532f09f644fbf15e8a25f793b955"
val released = configurations.create("released")

dependencies { released("at.quickme.overdub.released:overdub-maven:$releasedVersion@zip") }

val unpackReleased =
    tasks.register<Sync>("unpackReleased") {
        description = "Unpacks the plugin and the runtime of the version that is out."
        val zip: FileCollection = released
        val checksum = releasedChecksum
        inputs.property("checksum", checksum)
        from(provider { zipTree(zip.singleFile) }) {
            include("**/overdub-compiler-$releasedVersion.jar")
            include("**/overdub-runtime-jvm-$releasedVersion.jar")
            eachFile { path = name.replace("-$releasedVersion", "") }
            includeEmptyDirs = false
        }
        into(layout.buildDirectory.dir("released"))
        doFirst {
            val digest = MessageDigest.getInstance("SHA-256")
            val found = digest.digest(zip.singleFile.readBytes()).toHexString()
            check(found == checksum) { "${zip.singleFile} has the checksum $found, not $checksum" }
        }
    }

/** What the test harness needs to know, see `Compiler.kt`. */
fun Test.useHarness(classpath: FileCollection) {
    val plugin = tasks.jar.flatMap { it.archiveFile }
    val templateFiles = templates
    inputs.files(plugin, templateFiles, classpath)
    maxHeapSize = "3g"
    jvmArgs("-XX:ReservedCodeCacheSize=1g")
    systemProperty("overdub.classes", layout.buildDirectory.get().asFile.path)
    doFirst {
        systemProperty("overdub.plugin", plugin.get().asFile.path)
        systemProperty("overdub.templates", templateFiles.asFile.path)
        systemProperty("overdub.classpath", classpath.asPath)
    }
}

tasks.test {
    useHarness(fixtureClasspath)
    // Another plugin makes all store builds, see `Compiler.OTHER_PLUGIN`.
    val otherPlugin = providers.gradleProperty("overdub.otherPlugin").orElse("false")
    inputs.property("otherPlugin", otherPlugin)
    systemProperty("overdub.otherPlugin", otherPlugin.get())
    val freeze = providers.gradleProperty("overdub.freeze").getOrElse("false")
    systemProperty("overdub.freeze", freeze)
    if (freeze == "true" || otherPlugin.get() == "released") {
        inputs.files(unpackReleased)
        val folder = layout.buildDirectory.dir("released").get().asFile
        systemProperty("overdub.released", folder.path)
    }
    // Hot reload needs the same plugin on both sides and refuses every other one.
    if (otherPlugin.get() == "released")
        filter { listOf("*HotReload*", "*.LaterTest").forEach { excludeTestsMatching(it) } }
    // The test would otherwise be up to date with another app.
    inputs.dir("src/test/frozen").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("overdub.frozen", file("src/test/frozen").path)
    // Keep an unfiltered local run and put any new test classes in the last CI group. Several
    // groups
    // can run together, such as `files,moduleFiles`.
    providers.gradleProperty("overdub.compilerTests").orNull?.split(',')?.let { chosen ->
        val groups =
            mapOf(
                "changes" to
                    listOf("ChangesTest", "BuildIdTest", "AndroidReleaseTest", "DevComparisonTest"),
                "modules" to listOf("NamesTest", "ModulesTest", "CompiledCodeTest"),
                "files" to listOf("ResourceFilesTest", "StartOrderTest"),
                "moduleFiles" to listOf("ModuleFilesTest"),
                "classes" to
                    listOf(
                        "ExtendedClassTest",
                        "HotReloadLambdaTest",
                        "HotReloadArgumentTest",
                        "SameNameTest",
                    ),
                "programs" to listOf("UpdateProgramsTest"),
                "patches" to listOf("PatchTest", "RefusedPatchTest"),
            )
        for (group in chosen) require(group == "other" || group in groups) { "no group $group" }
        filter {
            if ("other" in chosen)
                (groups - chosen).values.flatten().forEach { excludeTestsMatching(it) }
            else chosen.flatMap(groups::getValue).forEach { includeTestsMatching(it) }
        }
    }
    // Such as `0/3` for the first third of the programs in `src/test/updates`.
    systemProperty(
        "overdub.programs",
        providers.gradleProperty("overdub.programs").getOrElse("0/1"),
    )

    // For `ReleasedFailures`.
    systemProperty("junit.jupiter.extensions.autodetection.enabled", "true")

    // One warm compiler for all tests, used by several threads like in a Kotlin daemon. Every
    // compilation needs several hundred megabytes, so more threads would only collect garbage.
    systemProperty("junit.jupiter.execution.parallel.enabled", "true")
    systemProperty("junit.jupiter.execution.parallel.mode.default", "concurrent")
    systemProperty("junit.jupiter.execution.parallel.config.strategy", "fixed")
    systemProperty("junit.jupiter.execution.parallel.config.fixed.parallelism", "4")
}

// The programs that JetBrains tests the Kotlin compiler with, see docs/testing.md.
val conformanceTest = sourceSets.create("conformanceTest")

kotlin.target.compilations.named("conformanceTest").configure {
    associateWith(kotlin.target.compilations["test"])
}

val conformanceClasspath = configurations.create("conformanceClasspath")

dependencies {
    // Only the JAR: with its dependencies it looks for JUnit inside of the programs.
    conformanceClasspath("org.jetbrains.kotlin:kotlin-test:${libs.versions.kotlin.get()}@jar")
}

val fetchKotlinTests =
    tasks.register<FetchKotlinTests>("fetchKotlinTests") {
        version = libs.versions.kotlin
        directory = layout.buildDirectory.dir("kotlin-tests")
    }

tasks.register<Test>("conformanceTest") {
    description = "Runs the tests of the Kotlin compiler natively and interpreted."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = conformanceTest.output.classesDirs
    classpath = conformanceTest.runtimeClasspath
    useHarness(fixtureClasspath + conformanceClasspath)
    val programs = fetchKotlinTests.flatMap { it.directory }
    val own = layout.projectDirectory.dir("src/conformanceTest/programs")
    val only = providers.gradleProperty("overdub.conformance.programs")
    inputs.dir(own)
    inputs.property("only", only.orElse(""))
    val known = layout.projectDirectory.file("src/conformanceTest/known-failures.txt")
    val report = layout.buildDirectory.file("reports/conformance.txt")
    inputs.dir(programs)
    inputs.file(known)
    outputs.file(report)
    providers.gradleProperty("overdub.conformance.shard").orNull?.let {
        systemProperty("overdub.conformance.shard", it)
    }
    val filter = providers.gradleProperty("overdub.conformance").getOrElse("")
    // not "filter": the task has one of its own, and Gradle then forgets this one
    inputs.property("programFilter", filter)
    testLogging { showStandardStreams = true }
    doFirst {
        val root = programs.get().asFile
        systemProperty(
            "overdub.conformance.programs",
            only.orNull
                ?: files(
                        root.resolve(FetchKotlinTests.PROGRAMS),
                        root.resolve(FetchKotlinTests.INLINE),
                        own,
                    )
                    .asPath,
        )
        systemProperty("overdub.conformance.helpers", root.resolve(FetchKotlinTests.HELPERS))
        systemProperty("overdub.conformance.known", known.asFile.path)
        systemProperty("overdub.conformance.report", report.get().asFile.path)
        systemProperty("overdub.conformance.filter", filter)
    }
}
