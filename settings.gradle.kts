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
        mavenCentral()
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
