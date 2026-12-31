plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "In-app hot reload controls for Compose Multiplatform development builds"

if (providers.gradleProperty("overdub.android").orNull == "true") {
    apply(from = "android.gradle")
}

val desktopNatives = run {
    val name = System.getProperty("os.name")
    val os =
        when {
            name.startsWith("Mac") -> "macos"
            name.startsWith("Windows") -> "windows"
            else -> "linux"
        }
    val arch = if (System.getProperty("os.arch") in listOf("arm64", "aarch64")) "arm64" else "x64"
    "org.jetbrains.compose.desktop:desktop-jvm-$os-$arch:${libs.versions.compose.get()}"
}

kotlin {
    compilerOptions {
        optIn.addAll(
            "at.quickme.overdub.OverdubInternalApi",
            "at.quickme.overdub.OverdubCompilerApi",
        )
    }
    jvm {
        // Only these tests have Nucleus on their classpath, as only some apps do.
        val main = compilations.getByName("main")
        val nucleusTest =
            compilations.create("nucleusTest") {
                associateWith(main)
                defaultSourceSet.dependencies {
                    implementation(kotlin("test-junit5"))
                    implementation(libs.nucleus)
                    implementation(libs.jna)
                    runtimeOnly(desktopNatives)
                }
            }
        testRuns.create("nucleus") {
            setExecutionSourceFrom(nucleusTest)
            executionTask.configure {
                setForkEvery(1) // Tao runs only once in a process.
                // On Windows only one app at a time has the keyboard.
                val isWindows = System.getProperty("os.name").startsWith("Windows")
                maxParallelForks = if (isWindows) 1 else 3
                systemProperty("nucleus.tao.fatalErrorDialog", "false")
            }
        }
    }
    // See the runtime.
    if (providers.gradleProperty("overdub.apple").orNull != "macos") {
        iosArm64()
        iosSimulatorArm64()
    }
    macosArm64()
    sourceSets {
        commonMain.dependencies {
            api(project(":overdub-dev"))
            api(libs.compose.runtime)
            api("org.jetbrains.compose.ui:ui:${libs.versions.compose.get()}")
            implementation(
                "org.jetbrains.compose.foundation:foundation:${libs.versions.compose.get()}"
            )
            implementation(
                "org.jetbrains.compose.material3:material3:${libs.versions.compose.get()}"
            )
            implementation(libs.coroutines.core)
        }
        jvmMain.dependencies {
            // The app brings it, see NucleusHost.kt.
            compileOnly(libs.nucleus)
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":overdub-apk"))
            runtimeOnly(desktopNatives)
        }
    }
}

// Like the Kotlin code next to it.
tasks.withType<JavaCompile>().configureEach { options.release = 17 }

configurations
    .matching { it.isCanBeResolved && it.name.startsWith("jvm") && it.name.endsWith("Classpath") }
    .configureEach {
        attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21) }
    }
