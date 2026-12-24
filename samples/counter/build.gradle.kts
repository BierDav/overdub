plugins {
    kotlin("multiplatform") version "2.5.0"
    kotlin("plugin.compose") version "2.5.0"
    id("org.jetbrains.compose") version "1.13.0"
    id("com.android.kotlin.multiplatform.library") version "9.5.3"
    id("com.android.application") version "9.5.3" apply false
    id("at.quickme.overdub")
}

overdub { release = "1.0.0" }

kotlin {
    jvm("desktop")
    android {
        namespace = "at.quickme.overdub.counter.shared"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 26
    }
    iosSimulatorArm64 { binaries.executable { entryPoint = "main" } }

    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
            implementation("org.jetbrains.compose.ui:ui:1.13.0")
            // Only for hot reload. A real app adds it to its debug build.
            implementation("at.quickme.overdub:overdub-dev:0.1.0-SNAPSHOT")
        }
        named("desktopMain") { dependencies { implementation(compose.desktop.currentOs) } }
    }
}

compose.desktop.application { mainClass = "MainKt" }

val executable = kotlin.iosSimulatorArm64().binaries.getExecutable("DEBUG")

tasks.register<Copy>("iosSimulatorApp") {
    description = "Packs build/Counter.app for the iOS Simulator."
    from("src/iosMain/app")
    from(executable.linkTaskProvider.map { it.outputFile.get() }) { rename { "Counter" } }
    into(layout.buildDirectory.dir("Counter.app"))
}
