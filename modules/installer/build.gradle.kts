plugins {
    id("com.android.application")
    id("overdub.lint")
}

android {
    namespace = "at.quickme.overdub.installer"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "at.quickme.overdub.installer"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }
}

android.buildFeatures.aidl = true

dependencies {
    implementation(project(":overdub-apk"))
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}

android.sourceSets.getByName("main").kotlin.directories.add("../../android/common")

android.sourceSets.getByName("main").aidl.directories.add("../../android/aidl")
