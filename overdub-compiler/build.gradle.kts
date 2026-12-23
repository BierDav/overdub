import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    `maven-publish`
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        optIn.add("org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
    }
    // The instruction set is shared source, so that the plugin and the interpreter always agree on
    // it.
    sourceSets.main {
        kotlin.srcDir("../overdub-runtime/src/commonMain/kotlin/at/quickme/overdub/op")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

publishing { publications.create<MavenPublication>("maven") { from(components["java"]) } }

val fixtureClasspath by configurations.creating

dependencies {
    compileOnly("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.5.0")

    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.5.0")

    // What the small apps in the tests are compiled against.
    fixtureClasspath(project(":overdub-runtime"))
    fixtureClasspath("org.jetbrains.compose.runtime:runtime-desktop:1.13.0")
    fixtureClasspath("org.jetbrains.compose.ui:ui-text-desktop:1.13.0")
    fixtureClasspath("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.11.0")
    fixtureClasspath("org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:2.5.0")
}

tasks.test {
    useJUnitPlatform()
    maxParallelForks = 3 // one per test class
    val plugin = tasks.jar.flatMap { it.archiveFile }
    val templates = rootProject.file("overdub-templates/src")
    val surface = rootProject.file("surface/compose-1.13.txt")
    inputs.files(plugin, surface)
    inputs.dir(templates)
    inputs.files(fixtureClasspath)
    doFirst {
        systemProperty("overdub.plugin", plugin.get().asFile.path)
        systemProperty("overdub.templates", templates.path)
        systemProperty("overdub.surface", surface.path)
        systemProperty("overdub.classpath", fixtureClasspath.asPath)
    }
}
