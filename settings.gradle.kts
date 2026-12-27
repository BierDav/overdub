pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositories {
        // A 429 from Central would stop Gradle before it reaches R8 on Google Maven.
        mavenCentral { content { excludeModule("com.android.tools", "r8") } }
        google()
    }
}

rootProject.name = "overdub"

include(
    ":overdub-cli",
    ":overdub-compiler",
    ":overdub-dev",
    ":overdub-gradle-plugin",
    ":overdub-runtime",
)

// The folders have no prefix, the published artifacts do: `overdub-cli` is in `modules/cli`.
for (module in rootProject.children) {
    module.projectDir = file("modules/" + module.name.removePrefix("overdub-"))
}
