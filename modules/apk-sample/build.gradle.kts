plugins {
    alias(libs.plugins.kotlin.compose)
    id("com.android.application")
    id("overdub.lint")
}

val sampleMode = providers.gradleProperty("sampleMode").getOrElse("ASK")

android {
    namespace = "at.quickme.overdub.apksample"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "at.quickme.overdub.apksample"
        minSdk = 26
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = providers.gradleProperty("sampleCode").getOrElse("1").toInt()
        versionName = "1.$versionCode"
    }
    // the build of a branch, see docs/testing.md
    buildTypes.getByName("release") {
        val server = providers.gradleProperty("sampleServer").getOrElse("http://127.0.0.1:18873/x")
        versionNameSuffix = providers.gradleProperty("sampleName").getOrElse("-main")
        manifestPlaceholders.putAll(
            mapOf(
                "overdubApkChannel" to "main",
                "overdubApkKey" to providers.gradleProperty("sampleKey").getOrElse("unset"),
                "overdubApkServer" to server,
                "overdubApkMode" to "ASK",
                "overdubApkTracks" to "true",
                "overdubApkTrackKey" to
                    providers.gradleProperty("sampleTrackKey").getOrElse("unset"),
                "overdubApkMigrations" to
                    providers.gradleProperty("sampleMigrations").getOrElse("0000000000000001"),
                "overdubApkHost" to "overdub.invalid",
                "overdubApkPath" to "/sample",
            )
        )
    }
    buildTypes.getByName("debug") {
        manifestPlaceholders.putAll(
            mapOf(
                "overdubApkChannel" to "development",
                "overdubApkKey" to providers.gradleProperty("sampleKey").getOrElse("unset"),
                "overdubApkServer" to "http://127.0.0.1:18872",
                "overdubApkMode" to sampleMode,
                "overdubApkTracks" to "false",
                "overdubApkTrackKey" to "",
                "overdubApkMigrations" to "",
                "overdubApkHost" to "overdub.invalid",
                "overdubApkPath" to "",
            )
        )
    }
}

dependencies {
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:core:1.7.0")
    // API 37 removed InputManager.getInstance, used by older Espresso.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.8.0-alpha04")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.12.1")
    androidTestImplementation("junit:junit:4.13.2")
    debugImplementation("androidx.compose.material3:material3:1.4.0")
    debugImplementation(
        project(if (sampleMode == "SHIZUKU") ":overdub-dev-shizuku" else ":overdub-dev-android")
    )
    debugImplementation("androidx.activity:activity-compose:1.13.1")
    releaseImplementation("androidx.compose.material3:material3:1.4.0")
    releaseImplementation(project(":overdub-dev-android"))
    releaseImplementation("androidx.activity:activity-compose:1.13.1")
}
