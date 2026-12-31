plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "Windowless Compose fixtures for Overdub development builds"

publishing { publications.create<MavenPublication>("maven") { from(components["java"]) } }

kotlin.compilerOptions.optIn.addAll(
    "at.quickme.overdub.OverdubInternalApi",
    "at.quickme.overdub.OverdubCompilerApi",
)

dependencies {
    api(project(":overdub-dev"))
    implementation("org.jetbrains.compose.ui:ui-desktop:${libs.versions.compose.get()}")
    implementation(libs.coroutines.core)
    testImplementation(kotlin("test"))
}

configurations
    .matching { it.isCanBeResolved && it.name.endsWith("Classpath") }
    .configureEach {
        attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21) }
    }
