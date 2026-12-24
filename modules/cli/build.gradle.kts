plugins {
    alias(libs.plugins.kotlin.jvm)
    application
    id("overdub.kotlin")
}

description = "Command line of Overdub: keys, publishing, inspecting and hot reload"

application {
    applicationName = "overdub"
    mainClass = "at.quickme.overdub.cli.MainKt"
}

// overdub-cli-<version>.zip is a file of every release, see `releaseFiles`.
tasks.distZip { destinationDirectory = rootProject.layout.buildDirectory.dir("release") }

dependencies {
    implementation(project(":overdub-runtime"))
    implementation(libs.clikt)

    testImplementation(kotlin("test"))
}
