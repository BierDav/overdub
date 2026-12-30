plugins {
    alias(libs.plugins.kotlin.jvm)
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "Overdub compiler plugin for Kotlin ${libs.versions.kotlin24.get()}"

kotlin {
    compilerOptions {
        optIn.add("org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
    }
    sourceSets.main {
        kotlin.srcDir("../compiler/src/main/kotlin")
        kotlin.srcDir("../runtime/src/commonMain/kotlin/at/quickme/overdub/op")
        resources.srcDir("../compiler/src/main/resources")
    }
}

dependencies {
    compileOnly("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin24.get()}")
}

publishing { publications.create<MavenPublication>("maven") { from(components["java"]) } }
