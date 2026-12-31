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
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
        optIn.addAll(
            "at.quickme.overdub.OverdubInternalApi",
            "at.quickme.overdub.OverdubCompilerApi",
        )
    }

    // What apps are compiled against is in `api/`. `updateKotlinAbi` writes it after a change.
    // All native targets are for Apple, so both need a Mac.
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation {
        filters {
            exclude {
                annotatedWith.add("at.quickme.overdub.OverdubInternalApi")
                byNames.add("at.quickme.overdub.op.**")
            }
        }
    }

    sourceSets.commonTest.dependencies { implementation(kotlin("test")) }
}
