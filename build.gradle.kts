buildscript {
    if (providers.gradleProperty("overdub.android").orNull == "true") {
        repositories {
            google()
            mavenCentral()
        }
        dependencies { classpath("com.android.tools.build:gradle:9.5.3") }
    }
}

plugins {
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.samWithReceiver) apply false
    id("overdub.lint")
}

allprojects {
    group = "at.quickme.overdub"
    // A release gets its version from the tag, see .github/workflows/release.yml.
    version = providers.gradleProperty("overdub.version").getOrElse("0.1.0-SNAPSHOT")
}

val staticRepository = layout.buildDirectory.dir("static-repository")

tasks.register<Delete>("emptyStaticRepository") { delete(staticRepository) }

val publishStaticRepository =
    tasks.register("publishStaticRepository") {
        description = "Publishes everything that this computer can build into the build folder."
    }

subprojects {
    plugins.withId("overdub.publish") {
        publishStaticRepository {
            dependsOn("${this@subprojects.path}:publishAllPublicationsToStaticRepository")
        }
    }
}

val mavenArchive =
    tasks.register<Zip>("mavenArchive") {
        dependsOn(publishStaticRepository)
        from(staticRepository)
        archiveFileName = "overdub-maven-$version.zip"
        destinationDirectory = layout.buildDirectory.dir("release")
    }

tasks.register("releaseFiles") {
    description = "Builds the files of a GitHub release in build/release."
    dependsOn(mavenArchive, ":overdub-cli:distZip")
}

if (findProject(":installer") != null) {
    val installerArchive =
        tasks.register<Zip>("installerArchive") {
            dependsOn(":installer:assembleRelease")
            from("modules/installer/build/outputs/apk/release") { include("*.apk") }
            archiveFileName = "overdub-installer-unsigned-$version.zip"
            destinationDirectory = layout.buildDirectory.dir("release")
        }
    tasks.named("releaseFiles") { dependsOn(installerArchive) }
}

spotless {
    kotlin {
        target("android/common/**/*.kt")
    }
}
