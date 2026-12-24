plugins { `kotlin-dsl` }

dependencies {
    implementation(libs.detekt.gradle.plugin)
    implementation(libs.kotlin.gradle.plugin)
    implementation(libs.spotless.gradle.plugin)
}

gradlePlugin {
    plugins {
        register("overdubLint") {
            id = "overdub.lint"
            implementationClass = "OverdubLintPlugin"
        }
        register("overdubKotlin") {
            id = "overdub.kotlin"
            implementationClass = "OverdubKotlinPlugin"
        }
        register("overdubPublish") {
            id = "overdub.publish"
            implementationClass = "OverdubPublishPlugin"
        }
    }
}
