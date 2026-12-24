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

// A file of every release, see `releaseFiles`. Others download it by this name.
tasks.distZip {
    archiveFileName = "overdub-cli-$version.zip"
    destinationDirectory = rootProject.layout.buildDirectory.dir("release")
}

dependencies {
    implementation(project(":overdub-runtime"))
    implementation(libs.clikt)

    testImplementation(kotlin("test"))
}
