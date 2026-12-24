plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "Hot reload of Overdub: shows changes to the source in the running app"

kotlin {
    jvm()
    iosArm64()
    iosSimulatorArm64()
    macosArm64()

    sourceSets.commonMain.dependencies {
        api(project(":overdub-runtime"))
        implementation(libs.compose.runtime)
        implementation(libs.coroutines.core)
    }
}
