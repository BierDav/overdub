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
        // Avoid a request to Central for every artifact that only Google Maven hosts.
        mavenCentral {
            content {
                excludeModule("com.android.tools", "r8")
                excludeGroupAndSubgroups("androidx")
            }
        }
        google()
        // Versions of Overdub that are out: the ZIP with the Maven repository of each.
        ivy("https://github.com/BierDav/overdub/releases/download") {
            patternLayout { artifact("v[revision]/[module]-[revision].[ext]") }
            metadataSources { artifact() }
            content { includeGroup("at.quickme.overdub.released") }
        }
    }
}

rootProject.name = "overdub"

include(
    ":overdub-apk",
    ":overdub-apk-tools",
    ":overdub-cli",
    ":overdub-compiler",
    ":overdub-compiler-kotlin24",
    ":overdub-dev",
    ":overdub-dev-ui",
    ":overdub-scene",
    ":overdub-gradle-plugin",
    ":overdub-runtime",
)

// The JVM, Apple and CLI builds still work without an Android SDK.
if (providers.gradleProperty("overdub.android").orNull == "true") {
    include(":overdub-dev-android", ":overdub-dev-shizuku", ":apk-sample")
}

// The folders have no prefix, the published artifacts do: `overdub-cli` is in `modules/cli`.
for (module in rootProject.children) {
    module.projectDir = file("modules/" + module.name.removePrefix("overdub-"))
}
