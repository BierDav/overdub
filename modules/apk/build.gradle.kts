plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "Signed development APK feeds for Overdub"

publishing { publications.create<MavenPublication>("maven") { from(components["java"]) } }

kotlin.compilerOptions.optIn.addAll(
    "at.quickme.overdub.OverdubInternalApi",
    "at.quickme.overdub.OverdubCompilerApi",
)

dependencies {
    implementation(project(":overdub-runtime"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation(kotlin("test"))
}
