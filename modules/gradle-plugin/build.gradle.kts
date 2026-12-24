import org.gradle.internal.os.OperatingSystem

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.samWithReceiver)
    `java-gradle-plugin`
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "Gradle plugin that sets up Overdub in a Kotlin Multiplatform module"

// Lambdas for Gradle's Action work as in build files.
samWithReceiver { annotation("org.gradle.api.HasImplicitReceiver") }

val templates = configurations.dependencyScope("templates")
val templateFiles =
    configurations.resolvable("templateFiles") {
        extendsFrom(templates.get())
        attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("overdub-templates")) }
    }

dependencies {
    compileOnly(libs.kotlin.gradle.plugin)
    templates(project(":overdub-compiler"))

    testImplementation(kotlin("test"))
    testImplementation(gradleTestKit())
}

gradlePlugin {
    plugins.create("overdub") {
        id = "at.quickme.overdub"
        implementationClass = "at.quickme.overdub.gradle.OverdubPlugin"
        displayName = "Overdub"
        description = "Over-the-air updates for Compose Multiplatform apps"
    }
}

tasks.test {
    // It uses the other modules through a repository, which Gradle does not know as an input.
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("it tests the other modules, too") { true }
    dependsOn(
        "publishAllPublicationsToTestRepository",
        ":overdub-compiler:publishAllPublicationsToTestRepository",
        ":overdub-runtime:publishKotlinMultiplatformPublicationToTestRepository",
        ":overdub-runtime:publishJvmPublicationToTestRepository",
        ":overdub-cli:installDist",
    )
    // NativeAppTest only runs on a Mac
    if (OperatingSystem.current().isMacOsX)
        for (module in listOf(":overdub-runtime", ":overdub-dev")) dependsOn(
            "$module:publishKotlinMultiplatformPublicationToTestRepository",
            "$module:publishMacosArm64PublicationToTestRepository",
        )
    val repository = rootProject.layout.buildDirectory.dir("test-repository").get().asFile
    systemProperty("overdub.repository", repository.path)
    systemProperty("overdub.version", project.version.toString())
    val cli = project(":overdub-cli").layout.buildDirectory.file("install/overdub/bin/overdub")
    systemProperty("overdub.cli", cli.get().asFile.path)
}

tasks.processResources {
    from(templateFiles) { into("templates") }
    val version = project.version.toString()
    inputs.property("version", version)
    filesMatching("overdub-version.txt") { expand("version" to version) }
}
