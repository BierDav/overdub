import com.diffplug.gradle.spotless.SpotlessExtension
import dev.detekt.gradle.Detekt
import dev.detekt.gradle.extensions.DetektExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType

/** Formatting with ktfmt and static analysis with detekt. `./gradlew spotlessApply` fixes the first. */
class OverdubLintPlugin : Plugin<Project> {
    override fun apply(target: Project) =
        with(target) {
            pluginManager.apply("com.diffplug.spotless")
            pluginManager.apply("dev.detekt")

            val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")
            val ktfmt = libs.findVersion("ktfmt").get().requiredVersion

            extensions.configure<SpotlessExtension> {
                kotlin {
                    target("src/**/*.kt")
                    targetExclude("src/test/updates/*.kt") // two versions in one file
                    ktfmt(ktfmt).kotlinlangStyle()
                }
                kotlinGradle {
                    target("*.gradle.kts")
                    ktfmt(ktfmt).kotlinlangStyle()
                }
            }

            extensions.configure<DetektExtension> {
                buildUponDefaultConfig.set(true)
                parallel.set(true)
                config.setFrom(rootProject.file("config/detekt/detekt.yml"))
                // Large functions from before detekt ran here. Only ever remove entries.
                baseline.set(rootProject.file("config/detekt/baseline-$name.xml"))
                source.setFrom(
                    fileTree("src") {
                        include("**/*.kt")
                        exclude("conformanceTest/programs", "test/updates") // test data
                    }
                )
            }
            tasks.withType<Detekt>().configureEach {
                reports {
                    html.required.set(true)
                    checkstyle.required.set(false)
                    sarif.required.set(false)
                    markdown.required.set(false)
                }
            }
        }
}
