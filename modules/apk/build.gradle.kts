plugins {
    alias(libs.plugins.kotlin.jvm)
    kotlin("plugin.serialization") version "2.5.0"
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "Signed development APK feeds for Overdub"

publishing { publications.create<MavenPublication>("maven") { from(components["java"]) } }

dependencies {
    implementation(project(":overdub-runtime"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation(kotlin("test"))
}
