plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
    id("org.jetbrains.compose")
    id("at.quickme.overdub")
}

overdub {
    release = "0.1.0"
    api.addAll("kotlinx.serialization.internal", "io.ktor.client.request")
}

/**
 * The console as an app of its own. It gets its updates through Overdub, from the server that it
 * shows. All of its code is in this module, because an update contains no other.
 */
kotlin {
    jvm("desktop")
    sourceSets {
        commonMain {
            kotlin.srcDirs("../ui", "../shared/src/commonMain/kotlin")
            dependencies {
                implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
                implementation("org.jetbrains.compose.material3:material3:1.13.0")
                implementation("org.jetbrains.compose.ui:ui:1.13.0")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
                implementation("io.ktor:ktor-client-core:3.6.3")
            }
        }
        named("desktopMain") {
            resources.srcDir("../web/src/wasmJsMain/resources").include("*.ttf")
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation("io.ktor:ktor-client-java:3.6.3")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")
            }
        }
    }
}

compose.desktop.application { mainClass = "MainKt" }
