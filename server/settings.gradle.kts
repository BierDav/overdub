pluginManagement {
    includeBuild("..") // instead of published versions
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

rootProject.name = "overdub-server"

include(":backend", ":desktop", ":shared", ":web")

includeBuild("..")
