plugins {
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.samWithReceiver) apply false
    id("overdub.lint")
}

allprojects {
    group = "at.quickme.overdub"
    version = "0.1.0-SNAPSHOT"
}
