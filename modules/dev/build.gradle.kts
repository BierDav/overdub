import org.gradle.api.attributes.java.TargetJvmEnvironment
import org.gradle.api.attributes.java.TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "Hot reload of Overdub: shows changes to the source in the running app"

// Kotlin skips the targets of Apple elsewhere, but not what they depend on.
val onMac = System.getProperty("os.name").startsWith("Mac")

val fetchIroh =
    tasks.register<FetchIroh>("fetchIroh") {
        version = libs.versions.iroh
        libraryHash = "7efda4522c6a8b527a3a9f98520b0dedadde132f601947aa9c7d2bf16acf17ad"
        sourceHash = "05af0d13067edd5cc12ccc6cc6c72d81720b841388e84a88402c544460cf90c3"
        directory = layout.buildDirectory.dir("iroh/${libs.versions.iroh.get()}")
        enabled = onMac
    }

kotlin {
    jvm()

    class Slice(val name: String, val sdk: String, val target: String)
    val slices = buildMap {
        // See the runtime.
        if (providers.gradleProperty("overdub.apple").orNull != "macos") {
            put(iosArm64(), Slice("ios-arm64", "iphoneos", "arm64-apple-ios17.5"))
            put(
                iosSimulatorArm64(),
                Slice(
                    "ios-arm64_x86_64-simulator",
                    "iphonesimulator",
                    "arm64-apple-ios17.5-simulator",
                ),
            )
        }
        put(macosArm64(), Slice("macos-arm64", "macosx", "arm64-apple-macosx14.5"))
    }
    for ((target, slice) in slices) {
        val suffix = target.name.replaceFirstChar(Char::uppercase)
        val compileShim =
            tasks.register<CompileIrohShim>("compileIrohShim$suffix") {
                iroh = fetchIroh.flatMap { it.directory }
                shim = layout.projectDirectory.file("src/appleMain/swift/Shim.swift")
                this.slice = slice.name
                sdk = slice.sdk
                this.target = slice.target
                output = layout.buildDirectory.dir("iroh/${target.name}")
                compiler =
                    providers
                        .exec { commandLine("xcrun", "swiftc", "--version") }
                        .standardOutput
                        .asText
                enabled = onMac
            }
        target.compilations["main"].cinterops.create("iroh") {
            defFile(project.file("src/nativeInterop/iroh.def"))
            includeDirs(project.file("src/nativeInterop"))
            val libraries = layout.buildDirectory.dir("iroh/${target.name}").get().asFile.path
            extraOpts("-libraryPath", libraries)
            extraOpts("-staticLibrary", CompileIrohShim.SHIM)
            extraOpts("-staticLibrary", CompileIrohShim.LIBRARY)
            tasks.named(interopProcessingTaskName) {
                dependsOn(compileShim)
                inputs.dir(libraries).withPropertyName("overdub.iroh")
            }
        }
    }
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
        optIn.addAll(
            "at.quickme.overdub.OverdubInternalApi",
            "at.quickme.overdub.OverdubCompilerApi",
        )
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":overdub-runtime"))
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
            implementation(libs.compose.runtime)
            implementation(libs.compose.runtime.saveable)
            implementation(libs.coroutines.core)
        }
        jvmMain.dependencies { implementation(libs.iroh) }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.savedstate)
        }
    }
}

// Android runs the same classes but needs other machine code of iroh. So this offers them a second
// time, for Android. A target of its own would need the Android SDK to build Overdub.
val iroh = configurations.dependencyScope("androidIroh")

dependencies { iroh(libs.iroh.android) }

// A file of its own, because each publication signs its files next to them.
val androidJar =
    tasks.register<Jar>("androidJar") {
        from(kotlin.jvm().compilations["main"].output.allOutputs)
        archiveClassifier = "android"
    }

for (kind in listOf("Api", "Runtime")) {
    val forJvm = configurations.named("jvm${kind}Elements").get()
    val forAndroid =
        configurations.consumable("android${kind}Elements") {
            extendsFrom(configurations["commonMainApi"])
            if (kind == "Runtime")
                extendsFrom(configurations["commonMainImplementation"], iroh.get())
            attributes {
                addAllLater(forJvm.attributes)
                attribute(
                    TARGET_JVM_ENVIRONMENT_ATTRIBUTE,
                    objects.named(TargetJvmEnvironment.ANDROID),
                )
            }
            outgoing.artifact(androidJar)
        }
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
    kotlin.publishing.adhocSoftwareComponent {
        addVariantsFromConfiguration(forAndroid.get()) {}
    }
}
