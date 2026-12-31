plugins {
    alias(libs.plugins.kotlin.jvm)
    application
    id("overdub.kotlin")
}

description = "Command line of Overdub: keys, publishing, inspecting and hot reload"

application {
    applicationName = "overdub"
    mainClass = "at.quickme.overdub.cli.MainKt"
}

// A file of every release, see `releaseFiles`. Others download it by this name.
tasks.distZip {
    archiveFileName = "overdub-cli-$version.zip"
    destinationDirectory = rootProject.layout.buildDirectory.dir("release")
}

// Both linkers emit the same on-device format. No compiler dependency in the CLI.
kotlin.sourceSets.main {
    kotlin.srcDir("../compiler/src/main/kotlin/at/quickme/overdub/compiler/format")
}

kotlin.compilerOptions.optIn.addAll(
    "at.quickme.overdub.OverdubInternalApi",
    "at.quickme.overdub.OverdubCompilerApi",
)

dependencies {
    implementation(project(":overdub-runtime"))
    implementation(project(":overdub-apk-tools"))
    implementation(libs.clikt)
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation(libs.coroutines.core)
    implementation(libs.iroh)

    testImplementation(kotlin("test"))
}

// iroh is made for Java 21. Only `overdub dev` loads it, and says so on an older one. Everything
// else runs on Java 17.
configurations
    .matching { it.isCanBeResolved && it.name.endsWith("Classpath") }
    .configureEach { attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21) } }

// `-Poverdub.testJava=<its JAVA_HOME>` runs the tests with another Java than the build. Each writes
// the encrypted keys in its own way.
providers.gradleProperty("overdub.testJava").orNull?.let { home ->
    tasks.test { executable(File(home, "bin/java")) }
}

tasks.processResources {
    val version = project.version.toString()
    // The setup preview must accept exactly the compiler versions the plugin will select.
    val compilers =
        mapOf("kotlin" to libs.versions.kotlin.get(), "kotlin24" to libs.versions.kotlin24.get())
    inputs.properties(compilers)
    from("../gradle-plugin/src/main/resources/overdub-compilers.txt") { expand(compilers) }
    inputs.property("version", version)
    filesMatching("overdub-cli-version.txt") { expand("version" to version) }
}
