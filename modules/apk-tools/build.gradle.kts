plugins {
    alias(libs.plugins.kotlin.jvm)
    id("overdub.kotlin")
}

description = "Reads and signs APKs, for the command line and the deployment server"

dependencies {
    api(project(":overdub-apk"))
    implementation("com.android.tools.build:apksig:9.5.3")
    testImplementation(kotlin("test"))
}
