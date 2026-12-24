plugins {
    id("com.android.application")
    kotlin("plugin.compose")
}

android {
    namespace = "at.quickme.overdub.counter"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "at.quickme.overdub.counter"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"
    }
}

dependencies {
    implementation(project(":"))
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("at.quickme.overdub:overdub-dev:0.1.0-SNAPSHOT")
}
