plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "Interpreter and loader of Overdub updates"

// Apps for macOS do not need the rest, which costs a Mac of CI almost a minute.
val withIos = providers.gradleProperty("overdub.apple").orNull != "macos"

kotlin {
    jvm()
    val ios = if (withIos) listOf(iosArm64(), iosSimulatorArm64()) else emptyList()
    for (target in ios + macosArm64()) {
        target.compilations["main"].cinterops.create("stack") {
            defFile(project.file("src/nativeInterop/stack.def"))
        }
    }
    compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }

    sourceSets.commonTest.dependencies { implementation(kotlin("test")) }
}
