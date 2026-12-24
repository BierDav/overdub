package at.quickme.overdub.gradle

import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/** Keeps what updates of a store build need: its manifest and the list of its libraries. */
@DisableCachingByDefault(because = "copies two small files")
abstract class KeepRelease : DefaultTask() {
    /** Missing if Kotlin skips the target, like those for iOS on anything but a Mac. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val manifest: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val libraries: RegularFileProperty

    /** The manifests of the other modules that updates can change, by path of the module. */
    @get:Internal abstract val modules: MapProperty<String, File>

    /** Belongs to the user, who commits it. */
    @get:Internal abstract val releases: DirectoryProperty

    @get:Internal abstract val release: Property<String>

    @get:Internal abstract val target: Property<String>

    @TaskAction
    fun keep() {
        val dir = releases.dir(release).get().asFile
        val kept = File(dir, "${target.get()}.manifest")
        val new = manifest.get().asFile
        if (!new.exists()) {
            logger.warn(
                "Overdub: ${target.get()} cannot be built on this computer, so nothing is kept " +
                    "for it. Its updates need `overdubRelease` from a computer that can."
            )
            return
        }
        val keptLibraries = File(dir, "${target.get()}.libraries")
        val newLibraries = libraries.get().asFile
        if (
            kept.exists() &&
                (buildOf(kept) != buildOf(new) ||
                    keptLibraries.exists() && keptLibraries.readLines() != newLibraries.readLines())
        )
            throw GradleException(
                "Overdub: $kept belongs to another build of ${release.get()}. If that one is in " +
                    "the store, its updates need this file: set a new `release`. If nobody has " +
                    "it, delete the file and run this task again."
            )
        dir.mkdirs()
        new.copyTo(kept, overwrite = true)
        newLibraries.copyTo(keptLibraries, overwrite = true)
        for ((path, file) in modules.get()) file.copyTo(
            File(dir, "${AppModules.folderOf(path)}/${file.name}"),
            overwrite = true,
        )
        logger.lifecycle("Overdub: keep $dir in Git, updates of ${release.get()} need it")
    }

    /** The first line of a manifest names the build. */
    private fun buildOf(manifest: File) = manifest.useLines { it.first() }
}
