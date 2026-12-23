import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    kotlin("plugin.sam.with.receiver")
    `java-gradle-plugin`
    `maven-publish`
}

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// Lambdas for Gradle's Action work as in build files.
samWithReceiver { annotation("org.gradle.api.HasImplicitReceiver") }

dependencies {
    compileOnly("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")

    testImplementation(kotlin("test"))
    testImplementation(gradleTestKit())
}

gradlePlugin {
    plugins.create("overdub") {
        id = "at.quickme.overdub"
        implementationClass = "at.quickme.overdub.gradle.OverdubPlugin"
    }
}

tasks.test {
    useJUnitPlatform()
    dependsOn(
        "publishAllPublicationsToTestRepository",
        ":overdub-compiler:publishAllPublicationsToTestRepository",
        ":overdub-runtime:publishKotlinMultiplatformPublicationToTestRepository",
        ":overdub-runtime:publishJvmPublicationToTestRepository",
    )
    val repository = rootProject.layout.buildDirectory.dir("test-repository").get().asFile
    systemProperty("overdub.repository", repository.path)
    systemProperty("overdub.version", project.version.toString())
}

tasks.processResources {
    // The plugin adds these to every app, so they travel inside it.
    from(rootProject.file("overdub-templates/src")) { into("templates") }
    from(rootProject.file("surface/compose-1.13.txt")) {
        into("surface")
        rename { "default.txt" }
    }
    val version = project.version.toString()
    inputs.property("version", version)
    filesMatching("overdub-version.txt") { expand("version" to version) }
}
