plugins {
    kotlin("multiplatform") version "2.5.0"
    kotlin("plugin.compose") version "2.5.0"
    id("org.jetbrains.compose") version "1.13.0"
    id("com.android.kotlin.multiplatform.library") version "9.5.3"
    id("com.android.application") version "9.5.3" apply false
    id("at.quickme.overdub")
}

val agentTools = providers.gradleProperty("agentTools").orNull == "true"

val controls = !agentTools && providers.gradleProperty("controls").orNull == "true"

overdub {
    release = "1.0.0"
    if (agentTools) sceneMain = "fixtures.FixturesKt"
}

kotlin {
    jvm("desktop")
    android {
        namespace = "at.quickme.overdub.counter.shared"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 26
        // for the images of Compose
        androidResources { enable = true }
    }
    iosArm64 { binaries.executable { entryPoint = "main" } }
    iosSimulatorArm64 { binaries.executable { entryPoint = "main" } }

    sourceSets {
        commonMain {
            val preview = when {
                agentTools -> "paired"
                controls -> "controls"
                else -> "plain"
            }
            kotlin.srcDir("src/$preview/kotlin")
        }
        commonMain.dependencies {
            if (agentTools) implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
            implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
            implementation("org.jetbrains.compose.ui:ui:1.13.0")
            implementation("org.jetbrains.compose.components:components-resources:1.13.0")
            // Only for hot reload. A real app adds it to its debug build.
            val dev = if (controls) "overdub-dev-ui" else "overdub-dev"
            implementation("at.quickme.overdub:$dev:0.1.0-SNAPSHOT")
        }
        named("desktopMain") {
            if (agentTools) kotlin.srcDir("src/agent/kotlin")
            dependencies {
                implementation(compose.desktop.currentOs)
                if (agentTools) implementation("at.quickme.overdub:overdub-scene:0.1.0-SNAPSHOT")
            }
        }
    }
}

compose.desktop.application { mainClass = "MainKt" }

compose.resources { packageOfResClass = "counter.resources" }

/** An app without an Xcode project. For a phone it still has to be signed. */
fun packIosApp(task: String, target: String, description: String) =
    tasks.register<Copy>(task) {
        this.description = description
        val executable =
            kotlin.targets
                .getByName<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>(target)
                .binaries
                .getExecutable("DEBUG")
        from("src/iosMain/app")
        from(executable.linkTaskProvider.map { it.outputFile.get() }) { rename { "Counter" } }
        // in a project with Xcode the plugin of Compose does this
        val resources = "assemble${target.replaceFirstChar(Char::uppercase)}MainResources"
        from(tasks.named(resources)) { into("compose-resources") }
        into(layout.buildDirectory.dir(if (task == "iosApp") "iphone/Counter.app" else "Counter.app"))
    }

packIosApp("iosSimulatorApp", "iosSimulatorArm64", "Packs build/Counter.app for the iOS Simulator.")

packIosApp("iosApp", "iosArm64", "Packs build/iphone/Counter.app for an iPhone.")
