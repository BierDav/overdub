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

kotlin {
    jvm()
    iosArm64()
    iosSimulatorArm64()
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
        jvmTest.dependencies {
            implementation(kotlin("test"))
            implementation(project(":overdub-apk"))
            val os =
                when {
                    System.getProperty("os.name").startsWith("Mac") -> "macos"
                    System.getProperty("os.name").startsWith("Windows") -> "windows"
                    else -> "linux"
                }
            val arch =
                if (System.getProperty("os.arch") in listOf("arm64", "aarch64")) "arm64" else "x64"
            runtimeOnly(
                "org.jetbrains.compose.desktop:desktop-jvm-$os-$arch:${libs.versions.compose.get()}"
            )
        }
    }
}

configurations
    .matching { it.isCanBeResolved && it.name.startsWith("jvm") && it.name.endsWith("Classpath") }
    .configureEach {
        attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21) }
    }
