package at.quickme.overdub.gradle

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation

/** In the other modules a task for a whole app has nothing to do. */
internal fun Task.onlyForApp(target: Project, overdub: OverdubExtension) {
    val modules = AppModules(target)
    val isApp = overdub.release.map { true }.orElse(false)
    val hasApp = target.provider { modules.hasApp }
    onlyIf("only the module that starts the app has a release") { isApp.get() || !hasApp.get() }
    doFirst {
        if (!hasApp.get())
            throw GradleException(
                "Overdub: set overdub { release = \"…\" } in the module that starts the app"
            )
    }
}

internal fun registerRelease(
    compilation: KotlinCompilation<*>,
    folder: Directory,
    version: Provider<String>,
    files: KeepRelease.() -> Unit,
) {
    val name = compilation.target.name
    val tasks = compilation.target.project.tasks
    val keep =
        tasks.register(
            "overdubRelease" + name.replaceFirstChar(Char::uppercase),
            KeepRelease::class.java,
        ) {
            group = "overdub"
            description = "Keeps what updates of the store build for $name need."
            dependsOn(compilation.compileTaskProvider)
            releases.set(folder)
            release.set(version)
            target.set(name)
            val overdub =
                compilation.target.project.extensions.getByType(OverdubExtension::class.java)
            publicKeys.set(overdub.publicKeys)
            server.set(overdub.server)
            files()
        }
    tasks.named("overdubRelease") { dependsOn(keep) }
}

/** The compile tasks have other names for Android than for the rest, these do not. */
internal fun registerUpdate(
    compilation: KotlinCompilation<*>,
    manifest: Provider<RegularFile>,
    output: Provider<Directory>,
    compare: Provider<DevCompare>?,
) {
    val name = compilation.target.name
    val project = compilation.target.project
    val update =
        project.tasks.register(
            "overdubUpdate" + name.replaceFirstChar(Char::uppercase),
            CheckUpdate::class.java,
        ) {
            group = "overdub"
            description = "Builds an update for $name."
            dependsOn(compare ?: compilation.compileTaskProvider)
            this.output.set(output)
            target.set(name)
            // only for `overdub update`, which reads the reasons itself
            enabled = project.providers.gradleProperty("overdub.refused").orNull != "ok"
        }
    project.tasks.named("overdubUpdate") {
        // A release does not have a target that was added after it.
        dependsOn(manifest.map { if (it.asFile.exists()) listOf(update) else emptyList() })
    }
}
