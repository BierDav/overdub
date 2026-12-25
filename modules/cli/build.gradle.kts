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
    implementation(libs.coroutines.core)
    implementation(libs.iroh)

    testImplementation(kotlin("test"))
}

// iroh is made for Java 21. Only `overdub dev` loads it, and says so on an older one. Everything
// else runs on Java 17.
configurations
    .matching { it.isCanBeResolved && it.name.endsWith("Classpath") }
    .configureEach { attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21) } }
