import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.jvm.tasks.Jar
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType
import org.gradle.plugins.signing.SigningExtension

/**
 * Everything that Maven Central asks for, and a static repository inside the build folder. The
 * tests of the Gradle plugin use the same repository that a release consists of.
 */
class OverdubPublishPlugin : Plugin<Project> {
    override fun apply(target: Project) =
        with(target) {
            pluginManager.apply("maven-publish")
            // Kotlin Multiplatform does this by itself.
            plugins.withId("org.jetbrains.kotlin.jvm") {
                extensions.configure<JavaPluginExtension> { withSourcesJar() }
            }
            extensions.configure<PublishingExtension> {
                repositories.maven {
                    name = "static"
                    url = uri(rootProject.layout.buildDirectory.dir("static-repository"))
                }
                publications.withType<MavenPublication>().configureEach {
                    // The marker that leads from a plugin ID to the plugin is only a POM.
                    if (!name.endsWith("PluginMarkerMaven")) artifact(placeholderForJavadoc(name))
                    pom {
                        name.set(target.name)
                        description.set(provider { target.description })
                        url.set(HOME)
                        licenses {
                            license {
                                name.set("Apache License, Version 2.0")
                                url.set("https://www.apache.org/licenses/LICENSE-2.0")
                            }
                        }
                        developers {
                            developer {
                                id.set("BierDav")
                                name.set("BierDav")
                                url.set("https://github.com/BierDav")
                            }
                        }
                        scm {
                            url.set(HOME)
                            connection.set("scm:git:$HOME.git")
                            developerConnection.set("scm:git:$HOME.git")
                        }
                    }
                }
                signWithKeyFromEnvironment(this)
            }
            // Otherwise files of older versions would get into a release.
            tasks.withType<PublishToMavenRepository>().configureEach {
                dependsOn(":emptyStaticRepository")
            }
        }

    /** Central wants a JAR for Javadoc. One for each publication, as each has its own signature. */
    private fun Project.placeholderForJavadoc(publication: String) =
        tasks.register<Jar>("${publication}JavadocJar") {
            archiveBaseName.set("${project.name}-$publication")
            archiveClassifier.set("javadoc")
            from(rootProject.file("README.md"))
        }

    /** Only a release is signed. Nobody needs a key to build and test. */
    private fun Project.signWithKeyFromEnvironment(publishing: PublishingExtension) {
        val key = providers.environmentVariable("SIGNING_KEY").orNull
        if (key.isNullOrEmpty()) return
        pluginManager.apply("signing")
        extensions.configure<SigningExtension> {
            useInMemoryPgpKeys(key, providers.environmentVariable("SIGNING_PASSWORD").orNull)
            sign(publishing.publications)
        }
    }

    private companion object {
        const val HOME = "https://github.com/BierDav/overdub"
    }
}
