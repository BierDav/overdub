import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    kotlin("multiplatform") version "2.5.0"
    kotlin("plugin.compose") version "2.5.0"
    id("org.jetbrains.compose") version "1.13.0"
    id("at.quickme.overdub")
}

// Unchanged functions that an update contains anyway, to compare them with native code.
val interpret = providers.gradleProperty("interpret")

overdub { release = "benchmark" }

kotlin {
    jvm("desktop")
    macosArm64()
    iosArm64()
    targets.withType<KotlinNativeTarget>().configureEach {
        binaries.executable { entryPoint = "main" }
    }

    compilerOptions {
        optIn.add("at.quickme.overdub.OverdubInternalApi")
        if (interpret.isPresent && providers.gradleProperty("overdub.mode").orNull == "patch")
            freeCompilerArgs.addAll("-P", "plugin:at.quickme.overdub:also=${interpret.get()}")
    }

    sourceSets {
        commonMain {
            kotlin.srcDir("app") // run.py writes it
            dependencies {
                implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
                implementation("org.jetbrains.compose.material3:material3:1.13.0")
                implementation("org.jetbrains.compose.ui:ui:1.13.0")
                implementation("at.quickme.overdub:overdub-dev:0.1.0-SNAPSHOT")
            }
        }
        named("desktopMain") { dependencies { implementation(compose.desktop.currentOs) } }
    }
}

/** What `java -cp` needs besides the classes of the app. */
tasks.register("classpath") {
    val file = layout.buildDirectory.file("classpath.txt")
    val files = files(configurations.named("desktopRuntimeClasspath"))
    inputs.files(files)
    outputs.file(file)
    doLast { file.get().asFile.writeText(files.asPath) }
}
