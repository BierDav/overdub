plugins {
    kotlin("jvm") version "2.5.0" apply false
    kotlin("multiplatform") version "2.5.0" apply false
    kotlin("plugin.compose") version "2.5.0" apply false
    kotlin("plugin.serialization") version "2.5.0" apply false
    id("org.jetbrains.compose") version "1.13.0" apply false
    id("at.quickme.overdub") apply false
    id("com.diffplug.spotless") version "8.12.0"
    id("dev.detekt") version "2.0.0-alpha.8"
}

repositories { mavenCentral() }

// The same rules as in the rest of Overdub, see OverdubLintPlugin.
spotless {
    kotlin {
        target("*/src/**/*.kt", "ui/*.kt")
        ktfmt("0.64").kotlinlangStyle()
    }
    kotlinGradle {
        target("*.gradle.kts", "*/*.gradle.kts")
        ktfmt("0.64").kotlinlangStyle()
    }
}

detekt {
    buildUponDefaultConfig = true
    parallel = true
    config.setFrom("../config/detekt/detekt.yml", "detekt.yml")
    source.setFrom(fileTree(".") { include("*/src/**/*.kt", "ui/*.kt") })
}
