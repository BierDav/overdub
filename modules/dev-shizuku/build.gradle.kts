plugins {
    id("com.android.library")
    id("overdub.publish")
    id("overdub.lint")
}

description = "Optional Shizuku self-updates for Android development builds"

android {
    namespace = "at.quickme.overdub.shizuku"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }
    buildFeatures.aidl = true
    publishing { singleVariant("release") { withSourcesJar() } }
}

afterEvaluate {
    publishing.publications.create<MavenPublication>("release") { from(components["release"]) }
}

dependencies {
    api(project(":overdub-dev-android"))
    implementation(libs.coroutines.core)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
