plugins {
    kotlin("multiplatform") version "2.5.0" apply false
    kotlin("jvm") version "2.5.0" apply false
    kotlin("plugin.sam.with.receiver") version "2.5.0" apply false
}

allprojects {
    group = "at.quickme.overdub"
    version = "0.1.0-SNAPSHOT"
}

// A repository inside the build folder, for the test of the Gradle plugin.
subprojects {
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories.maven {
                name = "test"
                url = uri(rootProject.layout.buildDirectory.dir("test-repository"))
            }
        }
    }
}
