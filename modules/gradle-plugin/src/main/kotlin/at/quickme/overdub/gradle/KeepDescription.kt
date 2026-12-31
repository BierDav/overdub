package at.quickme.overdub.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption

/**
 * Keeps what a compiler plugin says about the source of a module until the update is built. The
 * compile task cannot: before it runs again in another mode, Gradle deletes what it wrote.
 */
@DisableCachingByDefault(because = "copies a small file")
abstract class KeepDescription : DefaultTask() {
    @get:Internal abstract val manifest: RegularFileProperty

    /** For one target. Gradle does not know that this task writes here. */
    @get:Internal abstract val folder: DirectoryProperty

    /** Which plugin it is, see [Describe]. */
    @get:Internal abstract val plugin: Property<String>

    @TaskAction
    fun keep() {
        val to = folder.file(plugin.map { "$it.manifest" }).get().asFile
        val from = manifest.get().asFile
        // Kotlin skips a target that this computer cannot build.
        if (from.exists()) from.copyTo(to, overwrite = true) else to.delete()
    }
}

/** Without a kept release, there is nothing to compare with the source of this target. */
internal fun describeIfReleased(compilation: KotlinCompilation<*>, release: Provider<String>) {
    val project = compilation.target.project
    val name = compilation.target.name
    project.tasks.named("overdubDescribe") {
        val released = project.keptReleases.file(release.map { "$it/$name.manifest" })
        val compile = compilation.compileTaskProvider
        dependsOn(released.map { if (it.asFile.exists()) listOf(compile) else emptyList() })
    }
}

/** What an update build gets of it: nothing if it could be about older source. */
internal fun descriptions(project: Project, folder: Provider<Directory>): List<SubpluginOption> =
    if (project.providers.gradleProperty("overdub.described").orNull != "true") emptyList()
    else listOf(SubpluginOption("described", folder.get().asFile.path))

internal fun registerDescription(
    compilation: KotlinCompilation<*>,
    describe: Describe,
    manifest: Provider<RegularFile>,
    folder: Provider<Directory>,
) {
    val name = compilation.target.name.replaceFirstChar(Char::uppercase)
    val keep =
        compilation.target.project.tasks.register(
            "overdubKeepDescription$name",
            KeepDescription::class.java,
        ) {
            this.manifest.set(manifest)
            this.folder.set(folder)
            plugin.set(describe.name.lowercase())
        }
    compilation.compileTaskProvider.configure { finalizedBy(keep) }
}
