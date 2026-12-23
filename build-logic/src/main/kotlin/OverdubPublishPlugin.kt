import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.withType

/** Metadata of the published artifacts and a repository inside the build folder for tests. */
class OverdubPublishPlugin : Plugin<Project> {
    override fun apply(target: Project) =
        with(target) {
            pluginManager.apply("maven-publish")
            extensions.configure<PublishingExtension> {
                repositories.maven {
                    name = "test"
                    url = uri(rootProject.layout.buildDirectory.dir("test-repository"))
                }
                publications.withType<MavenPublication>().configureEach {
                    pom {
                        name.set(target.name)
                        description.set(provider { target.description })
                        url.set("https://github.com/BierDav/overdub")
                        licenses {
                            license {
                                name.set("Apache License, Version 2.0")
                                url.set("https://www.apache.org/licenses/LICENSE-2.0")
                            }
                        }
                        developers { developer { id.set("BierDav") } }
                        scm { url.set("https://github.com/BierDav/overdub") }
                    }
                }
            }
        }
}
