plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
    id("org.jetbrains.compose")
}

/** The console in a browser. `desktop` has the same screens, see `../ui`. */
kotlin {
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName = "console"
        browser { commonWebpackConfig { outputFileName = "console.js" } }
        binaries.executable()
    }
    sourceSets.wasmJsMain {
        kotlin.srcDir("../ui") // shared with `desktop`
        dependencies {
            implementation(project(":shared"))
            implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
            implementation("org.jetbrains.compose.material3:material3:1.13.0")
            implementation("org.jetbrains.compose.ui:ui:1.13.0")
            implementation("io.ktor:ktor-client-js:3.6.3")
        }
    }
}
