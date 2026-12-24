package at.quickme.overdub.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Destroys
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Runs before the compile task, which is the same one in every mode but writes other files. If it
 * finds files of an older run there, Gradle deletes everything that the run before wrote: the
 * manifest and the classes of the installed app, for example. So a mode deletes its own files first
 * when the last run was in another one.
 */
@DisableCachingByDefault(because = "deletes files")
abstract class SwitchMode : DefaultTask() {
    @get:Input abstract val mode: Property<String>

    /**
     * All that the compile task writes in this mode. Gradle has to know that these files go away,
     * otherwise it may still believe that they are there.
     */
    @get:Destroys abstract val written: ConfigurableFileCollection

    /** Remembers the mode of the last run. */
    @get:Internal abstract val last: RegularFileProperty

    @TaskAction
    fun switch() {
        val file = last.get().asFile
        if (file.exists() && file.readText() == mode.get()) return
        written.forEach { it.deleteRecursively() }
        file.parentFile.mkdirs()
        file.writeText(mode.get())
    }
}
