pluginManagement {
    includeBuild("../..") // instead of published versions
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

rootProject.name = "counter"

include(":androidApp")

includeBuild("../..")
