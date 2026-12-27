plugins {
    id("com.android.library")
    alias(libs.plugins.kotlin.compose)
    id("overdub.publish")
    id("overdub.lint")
}

description = "Development APK updates for Android"

android {
    namespace = "at.quickme.overdub.android"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig { minSdk = 26 }
    publishing { singleVariant("release") { withSourcesJar() } }
}

afterEvaluate {
    publishing.publications.create<MavenPublication>("release") { from(components["release"]) }
}

dependencies {
    api(project(":overdub-apk"))
    api(project(":overdub-dev"))
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.compose.material3:material3:1.4.0")
}

android.buildFeatures.aidl = true

android.sourceSets.getByName("main").kotlin.directories.add("../../android/common")

android.sourceSets.getByName("main").aidl.directories.add("../../android/aidl")
